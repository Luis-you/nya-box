package dev.kuangjia.container.runtime

import android.content.Context
import android.util.AtomicFile
import dev.kuangjia.container.store.LaunchPurpose
import dev.kuangjia.container.store.ModulePolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Permanent owners of the real ordinary Service components; not a record of Android's running services. */
internal class ServiceProxySlots(private val file: File) {
    data class Key(val packageName: String, val purpose: LaunchPurpose, val process: String, val target: String)
    private data class Row(val key: Key, val slot: Int)
    private val disk = AtomicFile(file)
    private var failed: Throwable? = null

    fun allocate(key: Key): String {
        validate(key)
        return locked { marker, rows ->
            rows.firstOrNull { it.key == key }?.let { return@locked className(it.slot) }
            val index = (0 until CAPACITY).firstOrNull { slot -> rows.none { it.slot == slot } }
                ?: return@locked null
            val next = rows + Row(key, index)
            write(next)
            check(read() == next) { "Service proxy mapping commit could not be verified" }
            checkMarker(marker, next)
            // No component is submitted before this commit. Once committed the owner is kept,
            // even on Binder failure: AMS may have accepted a request whose reply was lost.
            className(index)
        } ?: error("Ordinary Service proxy capacity exhausted ($CAPACITY permanent slots)")
    }

    fun find(key: Key): String? = locked { _, rows -> rows.firstOrNull { it.key == key }?.let { className(it.slot) } }

    private fun <T> locked(action: (RandomAccessFile, List<Row>) -> T): T = synchronized(processLock) {
        failed?.let { throw IllegalStateException("Service proxy registry is unavailable until restart", it) }
        try {
            val parent = checkNotNull(file.parentFile)
            check(parent.isDirectory || parent.mkdirs() || parent.isDirectory) { "Cannot create Service proxy metadata directory" }
            RandomAccessFile(File(file.path + ".lock"), "rw").use { marker ->
                marker.channel.lock().use {
                    val rows = read()
                    checkMarker(marker, rows)
                    action(marker, rows)
                }
            }
        } catch (failure: Throwable) {
            // Do not retry an uncertain read or write in this process and hand out a possibly reused component.
            failed = failure
            throw failure
        }
    }

    private fun checkMarker(marker: RandomAccessFile, rows: List<Row>) {
        val committed = when (marker.length()) {
            0L -> 0
            1L -> {
                marker.seek(0)
                marker.read().also { check(it in 1..CAPACITY) { "Invalid Service proxy allocation marker" } }
            }
            else -> error("Invalid Service proxy allocation marker")
        }
        // A crash can leave one additional row after the atomic write but before the marker sync.
        // No Binder call can have used that row yet. A missing or rolled-back committed row is unsafe.
        check(rows.size in committed..(committed + 1)) { "Service proxy metadata was lost or rolled back; refusing reassignment" }
        if (rows.size > committed) {
            marker.seek(0)
            marker.writeByte(rows.size)
            marker.fd.sync()
        }
    }

    private fun read(): List<Row> {
        if (!file.exists() && !File(file.path + ".bak").exists()) {
            check(!File(file.path + ".new").exists()) { "Incomplete Service proxy metadata" }
            return emptyList()
        }
        val text = disk.openRead().use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(output.size() + count <= MAX_BYTES) { "Oversized Service proxy metadata" }
                output.write(buffer, 0, count)
            }
            output.toString(Charsets.UTF_8.name())
        }
        val json = JSONObject(text)
        check(json.get("schema") == 1) { "Unsupported Service proxy metadata schema" }
        val array = json.getJSONArray("rows")
        check(array.length() in 1..CAPACITY) { "Invalid Service proxy row count" }
        val rows = (0 until array.length()).map { i ->
            val row = array.getJSONObject(i)
            fun string(name: String) = row.get(name) as? String ?: error("Invalid Service proxy field $name")
            val key = Key(string("package"), LaunchPurpose.valueOf(string("purpose")), string("process"), string("target"))
            validate(key)
            val slot = row.get("slot") as? Int ?: error("Invalid Service proxy slot")
            check(slot in 0 until CAPACITY) { "Service proxy slot out of range" }
            Row(key, slot)
        }
        check(rows.map { it.key }.toSet().size == rows.size && rows.map { it.slot }.toSet().size == rows.size) {
            "Duplicate Service proxy ownership"
        }
        check(json.get("sha256") == digest(encode(rows).toString())) { "Service proxy metadata checksum mismatch" }
        return rows
    }

    private fun write(rows: List<Row>) {
        val encoded = encode(rows)
        val bytes = JSONObject().put("schema", 1).put("rows", encoded)
            .put("sha256", digest(encoded.toString())).toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= MAX_BYTES)
        val stream = disk.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            disk.finishWrite(stream)
        } catch (failure: Throwable) {
            try { disk.failWrite(stream) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    companion object {
        const val CAPACITY = 16
        private const val MAX_BYTES = 128 * 1024
        private val processLock = Any()
        fun file(context: Context) = File(context.filesDir, "runtime/service-proxies-v1.json")
        fun className(slot: Int): String {
            require(slot in 0 until CAPACITY)
            return OrdinaryServiceProxy::class.java.name + "\$S" + slot.toString().padStart(2, '0')
        }
        private fun validate(key: Key) {
            require(ModulePolicy.safePackage(key.packageName) && key.packageName.length <= 255) { "Invalid Service proxy package" }
            require(key.process.length in 1..512 && !key.process.startsWith(':') && key.process.all {
                it.isLetterOrDigit() || it in "._$:"
            }) { "Invalid Service proxy process" }
            require(key.target.length in 1..1024 && key.target.all { it.isLetterOrDigit() || it in "._$" }) { "Invalid Service proxy target" }
        }
        private fun encode(rows: List<Row>) = JSONArray().apply { rows.forEach { row -> put(JSONObject()
            .put("package", row.key.packageName).put("purpose", row.key.purpose.name).put("process", row.key.process)
            .put("target", row.key.target).put("slot", row.slot)) } }
        private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}
