package dev.kuangjia.container.runtime

import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** The extracted libraries are a rebuildable cache of the already imported APK. */
internal object NativeLibraryCache {
    private const val BUFFER_BYTES = 64 * 1024
    private const val VERIFIED = ".verified.json"
    private val extractLock = Any()
    private val digest = Regex("[a-f0-9]{64}")
    internal val instructionSets = setOf("arm64", "x86_64")

    fun directory(data: File, sha256: String, abi: String): File {
        require(digest.matches(sha256)) { "Invalid APK digest" }
        val instructionSet = when (abi) {
            "arm64-v8a" -> "arm64"
            "x86_64" -> "x86_64"
            else -> error("Unsupported native process ABI: $abi")
        }
        return File(data, "native/$sha256/lib/$instructionSet")
    }

    fun isLibraryName(name: String): Boolean = name.length > 3 && name.endsWith(".so") &&
        name.none { it == '/' || it == '\\' || it == '\u0000' }

    private val partName = Regex("extract-[0-9]+\\.part")
    fun isExtractedCacheName(name: String): Boolean = name == VERIFIED || isLibraryName(name) ||
        (name.endsWith(".part") && isLibraryName(name.removeSuffix(".part"))) || partName.matches(name)

    // This is a free-space preflight. The write is still authoritative, and launch must not
    // trigger cache eviction via StorageManager.getAllocatableBytes.
    @Suppress("UsableSpace")
    fun extract(data: File, apk: File, sha256: String, abi: String): File = synchronized(extractLock) {
        val actual = directory(data, sha256, abi)
        val started = SystemClock.elapsedRealtime()
        prepareDirectories(data, actual)
        val verified = readVerified(actual)
        var files = 0
        var bytes = 0L
        var fullChecks = 0
        var statChecks = 0
        val buffer = ByteArray(BUFFER_BYTES)
        ZipFile(apk).use { zip ->
            val prefix = "lib/$abi/"
            val entries = zip.entries().asSequence()
                .filter { !it.isDirectory && it.name.startsWith(prefix) }
                .map { entry ->
                    val name = entry.name.removePrefix(prefix)
                    require(isLibraryName(name)) { "Invalid native entry: ${entry.name}" }
                    require(NativeLibraryPolicy.acceptsDeclaredSize(entry.name, entry.size)) {
                        "Native library rejected for size: ${entry.name} size=${entry.size} limit=${NativeLibraryPolicy.MAX_LIBRARY_BYTES}"
                    }
                    entry to File(actual, name)
                }.toList()
            require(entries.map { it.second.name }.toSet().size == entries.size) { "Duplicate native library names in the APK" }
            // A completed extraction is recorded with each file's size/mtime. Re-reading every
            // .so for CRC made large Unity games spend seconds here on every launch; a stat match
            // is enough until the file changes, and any mismatch falls back to the full check.
            val rebuild = entries.filterNot { (entry, file) ->
                if (matchesVerified(file, entry, verified)) {
                    statChecks++
                    ensureReadOnly(file)
                    true
                } else {
                    fullChecks++
                    valid(file, entry, buffer)
                }
            }
            val needed = rebuild.sumOf { (entry, _) -> entry.size.coerceAtLeast(0) }
            val usable = data.usableSpace
            if (usable > 0) require(needed <= usable) {
                "Not enough space for native libraries: need=$needed usable=$usable"
            }
            rebuild.forEach { (entry, file) ->
                bytes += rebuild(zip, entry, file, buffer)
                files++
            }
            if (files > 0 || fullChecks > 0) writeVerified(actual, entries.map { it.second })
            RuntimeLog.line("NATIVE_CACHE_READY digest=${sha256.take(12)} abi=$abi entries=${entries.size} " +
                "rebuilt=$files fullChecks=$fullChecks statChecks=$statChecks bytes=$bytes elapsedMs=${SystemClock.elapsedRealtime() - started}")
        }
        if (files > 0) RuntimeLog.line("NATIVE_EXTRACT digest=${sha256.take(12)} abi=$abi files=$files bytes=$bytes elapsedMs=${SystemClock.elapsedRealtime() - started} directory=${actual.path}")
        actual
    }

    private fun prepareDirectories(data: File, actual: File) {
        val parent = checkNotNull(data.absoluteFile.parentFile)
        // First launch may need to create the guests directory. Check it and every cache segment
        // without following a symlink, while retaining any platform alias above filesDir.
        ensureDirectory(parent)
        var current = parent
        for (segment in parent.toPath().relativize(actual.absoluteFile.toPath())) {
            current = File(current, segment.toString())
            ensureDirectory(current)
        }
    }

    private fun ensureDirectory(file: File) {
        val path = file.toPath()
        if (!Files.exists(path, NOFOLLOW_LINKS)) Files.createDirectory(path)
        check(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Invalid native cache directory: ${file.name}" }
    }

    private fun ensureReadOnly(file: File) {
        if (!file.canWrite()) return
        check(file.setReadOnly()) { "Cannot make native cache read-only: ${file.name}" }
    }

    private fun matchesVerified(file: File, entry: ZipEntry, verified: Map<String, Pair<Long, Long>>): Boolean = try {
        val record = verified[file.name]
        val path = file.toPath()
        record != null && entry.size >= 0 && Files.exists(path, NOFOLLOW_LINKS) &&
            Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == record.first &&
            Files.getLastModifiedTime(path).toMillis() == record.second
    } catch (_: Exception) { false }

    private fun readVerified(actual: File): Map<String, Pair<Long, Long>> = try {
        val json = JSONObject(File(actual, VERIFIED).readText())
        val files = json.getJSONObject("files")
        files.keys().asSequence().associateWith { name ->
            val item = files.getJSONObject(name)
            item.getLong("size") to item.getLong("mtime")
        }
    } catch (_: Exception) { emptyMap() }

    private fun writeVerified(actual: File, files: List<File>) {
        runCatching {
            val json = JSONObject()
            for (file in files) {
                val path = file.toPath()
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) continue
                json.put(file.name, JSONObject().put("size", Files.size(path))
                    .put("mtime", Files.getLastModifiedTime(path).toMillis()))
            }
            val marker = File(actual, VERIFIED)
            val temp = File(actual, "$VERIFIED.tmp")
            temp.writeText(JSONObject().put("version", 1).put("files", json).toString())
            check(temp.renameTo(marker)) { "Cannot write native cache marker" }
        }
    }

    private fun valid(file: File, entry: ZipEntry, buffer: ByteArray): Boolean {
        val path = file.toPath()
        if (!Files.exists(path, NOFOLLOW_LINKS)) return false
        check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Native cache entry is not a regular file: ${file.name}" }
        if (entry.size < 0 || entry.crc < 0 || Files.size(path) != entry.size) return false
        val crc = CRC32()
        var bytes = 0L
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                bytes += count
                if (bytes > entry.size) return false
                crc.update(buffer, 0, count)
            }
        }
        if (bytes != entry.size || crc.value != entry.crc) return false
        ensureReadOnly(file)
        return true
    }

    private fun rebuild(zip: ZipFile, entry: ZipEntry, file: File, buffer: ByteArray): Long {
        val part = File.createTempFile("extract-", ".part", file.parentFile)
        try {
            val written = zip.getInputStream(entry).use { input ->
                FileOutputStream(part).use { output ->
                    val size = copy(input, output, entry, buffer)
                    output.fd.sync()
                    size
                }
            }
            check(part.setReadOnly()) { "Cannot make native cache read-only: ${file.name}" }
            Files.move(part.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            return written
        } catch (failure: Throwable) {
            try { Files.deleteIfExists(part.toPath()) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun copy(input: InputStream, output: OutputStream, entry: ZipEntry, buffer: ByteArray): Long {
        val crc = CRC32()
        var written = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            written += count
            require(NativeLibraryPolicy.acceptsStreamedBytes(entry.name, written) &&
                (entry.size < 0 || written <= entry.size)) { "Native ZIP entry exceeds declared size or limit: ${entry.name}" }
            crc.update(buffer, 0, count)
            output.write(buffer, 0, count)
        }
        require((entry.size < 0 || written == entry.size) && (entry.crc < 0 || crc.value == entry.crc)) {
            "Native ZIP entry size or checksum mismatch: ${entry.name}"
        }
        return written
    }
}
