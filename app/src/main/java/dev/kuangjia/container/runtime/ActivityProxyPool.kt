package dev.kuangjia.container.runtime

import android.content.Context
import android.util.AtomicFile
import dev.kuangjia.container.store.LaunchPurpose
import dev.kuangjia.container.store.ModulePolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Permanent system component ownership. No eviction, package-removal cleanup or hash allocation. */
internal class ActivityProxyPool(private val file: File) {
    data class Key(val packageName: String, val purpose: LaunchPurpose, val process: String, val target: String)
    data class Slot(val bucket: Int, val mode: Int, val index: Int) {
        init { require(bucket in 0 until BUCKETS && mode in 0 until MODES && index in 0 until SLOTS) }
        val className: String get() = "${PREFIX}B${bucket.toString().padStart(2, '0')}_M${mode}_S${index.toString().padStart(2, '0')}"
    }
    data class Row(val key: Key, val slot: Slot)
    private val disk = AtomicFile(file)
    private var failed: Throwable? = null
    private class AllocationRejected(message: String) : IllegalStateException(message)

    fun allocate(key: Key, bucket: Int, mode: Int): Slot = locked { lockFile ->
        validate(key)
        require(bucket in 0 until BUCKETS && mode in 0 until MODES)
        val rows = read()
        checkCommittedCount(lockFile, rows.size)
        rows.singleOrNull { it.key == key && it.slot.bucket == bucket && it.slot.mode == mode }
            ?.let { return@locked it.slot }
        val used = rows.filter { it.slot.bucket == bucket && it.slot.mode == mode }.map { it.slot.index }.toSet()
        val index = (0 until SLOTS).firstOrNull { it !in used }
            ?: throw AllocationRejected("Activity proxy capacity exhausted: bucket=$bucket mode=$mode slots=$SLOTS")
        val slot = Slot(bucket, mode, index)
        val next = rows + Row(key, slot)
        // Nothing may reach ActivityManager until both the atomic commit and read-back succeeded.
        save(next)
        check(read() == next) { "Activity proxy mapping commit was not durable" }
        checkCommittedCount(lockFile, next.size)
        slot
    }

    fun owner(className: String): Row = locked { lockFile ->
        val slot = parse(className) ?: error("Unknown persistent Activity proxy: $className")
        val rows = read()
        checkCommittedCount(lockFile, rows.size)
        rows.singleOrNull { it.slot == slot } ?: error("Activity proxy has no durable owner: $className")
    }

    private fun checkCommittedCount(lockFile: RandomAccessFile, rows: Int) {
        val committed = when (lockFile.length()) {
            0L -> 0
            4L -> {
                lockFile.seek(0)
                lockFile.readInt().also { check(it in 1..(BUCKETS * MODES * SLOTS)) { "Invalid Activity proxy allocation count" } }
            }
            else -> error("Invalid Activity proxy allocation marker")
        }
        // Only one unpublished row can survive a process death before its count was synced.
        check(rows in committed..(committed + 1)) { "Activity proxy metadata was lost or rolled back; refusing reassignment" }
        if (rows > committed) {
            lockFile.seek(0)
            lockFile.writeInt(rows)
            lockFile.fd.sync()
        }
    }

    private fun <T> locked(action: (RandomAccessFile) -> T): T = synchronized(processLock) {
        failed?.let { throw IllegalStateException("Activity proxy registry is unavailable; restart required", it) }
        try {
            val directory = checkNotNull(file.parentFile)
            check(directory.isDirectory || directory.mkdirs()) { "Cannot create Activity proxy metadata directory" }
            RandomAccessFile(File(file.path + ".lock"), "rw").use { lockFile ->
                lockFile.channel.lock().use { action(lockFile) }
            }
        } catch (failure: AllocationRejected) {
            throw failure
        } catch (failure: Throwable) {
            // An uncertain write/read must not be followed by a fresh allocation in this process.
            failed = failure
            throw failure
        }
    }

    private fun read(): List<Row> {
        if (!file.exists() && !File(file.path + ".bak").exists()) {
            check(!File(file.path + ".new").exists()) { "Incomplete Activity proxy metadata; refusing reassignment" }
            return emptyList()
        }
        val bytes = disk.openRead().use { input ->
            val data = input.readBytesBounded(MAX_BYTES)
            check(data.isNotEmpty()) { "Empty Activity proxy metadata" }
            data
        }
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        check(json.get("schema") == 1) { "Unsupported Activity proxy metadata schema" }
        val saved = json.getJSONArray("rows")
        check(saved.length() <= BUCKETS * MODES * SLOTS) { "Activity proxy metadata exceeds capacity" }
        val rows = (0 until saved.length()).map { i -> saved.getJSONObject(i).let { row ->
            fun text(name: String): String = row.get(name) as? String ?: error("Invalid Activity proxy field: $name")
            fun integer(name: String): Int = row.get(name) as? Int ?: error("Invalid Activity proxy field: $name")
            val key = Key(text("package"), LaunchPurpose.valueOf(text("purpose")), text("process"), text("target"))
            validate(key)
            Row(key, Slot(integer("bucket"), integer("mode"), integer("slot")))
        } }
        check(rows.distinctBy { Triple(it.key, it.slot.bucket, it.slot.mode) }.size == rows.size &&
            rows.distinctBy { it.slot }.size == rows.size) {
            "Duplicate Activity proxy ownership; refusing reassignment"
        }
        check(json.get("sha256") == digest(encode(rows).toString())) { "Activity proxy metadata checksum mismatch" }
        return rows
    }

    private fun save(rows: List<Row>) {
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

    private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) return output.toByteArray()
            check(output.size() + count <= limit) { "Activity proxy metadata is too large" }
            output.write(buffer, 0, count)
        }
    }

    companion object {
        const val BUCKETS = 32
        const val MODES = 3
        const val SLOTS = 16
        private const val MAX_BYTES = 2 * 1024 * 1024
        private const val PREFIX = "dev.kuangjia.container.runtime.ActivityProxy_"
        private val pattern = Regex("${Regex.escape(PREFIX)}B([0-9]{2})_M([0-2])_S([0-9]{2})")
        private val processLock = Any()
        fun file(context: Context) = File(context.filesDir, "runtime/activity-proxies-v1.json")
        fun parse(name: String?): Slot? {
            val match = name?.let { pattern.matchEntire(it) } ?: return null
            val bucket = match.groupValues[1].toInt()
            val mode = match.groupValues[2].toInt()
            val slot = match.groupValues[3].toInt()
            return if (bucket in 0 until BUCKETS && slot in 0 until SLOTS) Slot(bucket, mode, slot) else null
        }
        private fun validate(key: Key) {
            require(ModulePolicy.safePackage(key.packageName) && key.packageName.length <= 255) { "Invalid Activity proxy package" }
            require(key.process.length in 1..512 && !key.process.startsWith(':') && key.process.all {
                it.isLetterOrDigit() || it in "._$:"
            }) { "Invalid Activity proxy process" }
            require(key.target.length in 1..1024 && key.target.all { it.isLetterOrDigit() || it in "._$" }) { "Invalid Activity proxy target" }
        }
        private fun encode(rows: List<Row>) = JSONArray().apply { rows.forEach { row -> put(JSONObject()
            .put("package", row.key.packageName).put("purpose", row.key.purpose.name)
            .put("process", row.key.process).put("target", row.key.target)
            .put("bucket", row.slot.bucket).put("mode", row.slot.mode).put("slot", row.slot.index)) } }
        private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}
