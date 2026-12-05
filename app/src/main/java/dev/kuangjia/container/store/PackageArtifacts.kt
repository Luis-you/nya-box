package dev.kuangjia.container.store

import dev.kuangjia.container.runtime.NativeLibraryCache
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal data class ArtifactCleanup(val files: Int = 0, val bytes: Long = 0,
                                    val failures: List<String> = emptyList(), val nativeFiles: Int = 0) {
    operator fun plus(other: ArtifactCleanup) = ArtifactCleanup(
        files + other.files, bytes + other.bytes, failures + other.failures, nativeFiles + other.nativeFiles)
    fun summary() = "已清理 $files 个旧 APK、$nativeFiles 个旧原生库缓存，共释放 $bytes 字节" +
        if (failures.isEmpty()) "" else "；${failures.size} 项未完成：${failures.take(3).joinToString("；")}"
}

/** Deletes recognized, unreferenced artifacts under the APK and native cache roots only. */
internal object PackageArtifacts {
    private val hash = Regex("[a-f0-9]{64}")
    private val temporary = Regex("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}\\.apk")

    fun validate(root: File, records: List<PackageRecord>): Set<File> {
        check(root.isDirectory && !Files.isSymbolicLink(root.toPath())) { "安装包目录无效，未清理" }
        check(records.map { it.name }.distinct().size == records.size) { "安装包索引有重复记录，未清理" }
        val protected = records.flatMap { record ->
            val digests = listOfNotNull(record.sha256, record.previousSha256)
            check(ModulePolicy.safePackage(record.name) && digests.all(hash::matches) &&
                digests.distinct().size == digests.size) { "安装包索引路径无效，未清理" }
            digests.map { digest ->
                val expected = File(root, "${record.name}/$digest/base.apk")
                val file = if (digest == record.sha256) File(record.apk) else expected
                check(file.canonicalFile == expected.canonicalFile && file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) {
                    "安装包索引不在预期目录，未清理"
                }
                check(safe(root, expected) && Files.isRegularFile(expected.toPath(), NOFOLLOW_LINKS) && expected.canRead()) {
                    "当前或保留 APK 缺失或不可读，未清理：${record.name}"
                }
                file.canonicalFile
            }
        }.toSet()
        return protected
    }

    private fun safe(root: File, file: File): Boolean {
        val base = root.absoluteFile.toPath().normalize()
        val path = file.absoluteFile.toPath().normalize()
        if (!path.startsWith(base) || path == base || Files.isSymbolicLink(base)) return false
        var current = base
        for (part in base.relativize(path)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return false
        }
        return file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())
    }

    fun discard(root: File, file: File, protected: Set<File> = emptySet(), delete: (File) -> Boolean = File::delete): ArtifactCleanup {
        return try {
            if (!safe(root, file)) return ArtifactCleanup(failures = listOf("路径不安全：${file.name}"))
            val relative = root.absoluteFile.toPath().normalize().relativize(file.absoluteFile.toPath().normalize())
            val recognized = relative.nameCount == 1 && temporary.matches(file.name) ||
                relative.nameCount == 3 && ModulePolicy.safePackage(relative.getName(0).toString()) &&
                hash.matches(relative.getName(1).toString()) && file.name == "base.apk"
            check(recognized) { "未知安装包路径，保留文件" }
            if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return ArtifactCleanup()
            if (file.canonicalFile in protected) return ArtifactCleanup()
            check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) { "不是普通 APK 文件" }
            val size = file.length()
            if (delete(file) && !Files.exists(file.toPath(), NOFOLLOW_LINKS)) ArtifactCleanup(1, size)
            else ArtifactCleanup(failures = listOf("删除失败：${file.name}"))
        } catch (failure: Exception) {
            ArtifactCleanup(failures = listOf("${file.name}：${failure.javaClass.simpleName}"))
        }
    }

    fun clean(root: File, records: List<PackageRecord>, guests: File? = null,
              delete: (File) -> Boolean = File::delete): ArtifactCleanup {
        val protected = validate(root, records)
        var result = ArtifactCleanup()
        val entries = root.listFiles() ?: error("无法读取安装包目录，未清理")
        for (entry in entries) try {
            if (temporary.matches(entry.name)) {
                result += discard(root, entry, protected, delete)
            } else if (ModulePolicy.safePackage(entry.name) && Files.isDirectory(entry.toPath(), NOFOLLOW_LINKS) && safe(root, entry)) {
                val versions = entry.listFiles()
                if (versions == null) {
                    result += ArtifactCleanup(failures = listOf("无法读取目录：${entry.name}")); continue
                }
                for (version in versions) {
                    if (!hash.matches(version.name) || !Files.isDirectory(version.toPath(), NOFOLLOW_LINKS) || !safe(root, version)) continue
                    result += discard(root, File(version, "base.apk"), protected, delete)
                    if (version.list()?.isEmpty() == true && !delete(version))
                        result += ArtifactCleanup(failures = listOf("无法删除空目录：${version.name}"))
                }
                if (entry.list()?.isEmpty() == true && !delete(entry))
                    result += ArtifactCleanup(failures = listOf("无法删除空目录：${entry.name}"))
            }
        } catch (failure: Exception) {
            result += ArtifactCleanup(failures = listOf("${entry.name}：${failure.javaClass.simpleName}"))
        }
        if (guests != null) result += cleanNative(guests, records, delete)
        return result
    }

    private fun cleanNative(guests: File, records: List<PackageRecord>, delete: (File) -> Boolean): ArtifactCleanup {
        if (!Files.exists(guests.toPath(), NOFOLLOW_LINKS)) return ArtifactCleanup()
        check(Files.isDirectory(guests.toPath(), NOFOLLOW_LINKS)) { "应用数据目录无效，未清理原生库" }
        var result = ArtifactCleanup()
        fun directory(parent: File, name: String): File? = File(parent, name).takeIf {
            safe(guests, it) && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS)
        }
        fun children(folder: File): Array<File> = folder.listFiles() ?: run {
            result += ArtifactCleanup(failures = listOf("无法读取原生库目录：${folder.name}"))
            emptyArray()
        }
        fun removeEmpty(folder: File) {
            if (safe(guests, folder) && folder.list()?.isEmpty() == true && !delete(folder))
                result += ArtifactCleanup(failures = listOf("无法删除原生库空目录：${folder.name}"))
        }
        // Protect both current and retained APK digests, including modules and either ABI.
        // Preparation success alone is not proof of game-resource compatibility. The one
        // previous digest remains protected until explicit removal of the imported package.
        // Never descend into game-owned files, preferences or other guest data.
        for (record in records) try {
            val data = directory(guests, record.name) ?: continue
            val native = directory(data, "native") ?: continue
            for (candidate in children(native)) {
                if (!hash.matches(candidate.name) || candidate.name == record.sha256 || candidate.name == record.previousSha256) continue
                val version = directory(native, candidate.name) ?: continue
                val lib = directory(version, "lib") ?: continue
                for (instructionSet in NativeLibraryCache.instructionSets) {
                    val abi = directory(lib, instructionSet) ?: continue
                    for (file in children(abi)) {
                        if (!NativeLibraryCache.isExtractedCacheName(file.name) || !safe(guests, file) ||
                            !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) continue
                        val size = file.length()
                        result += if (delete(file) && !Files.exists(file.toPath(), NOFOLLOW_LINKS))
                            ArtifactCleanup(bytes = size, nativeFiles = 1)
                        else ArtifactCleanup(failures = listOf("原生库缓存删除失败：${file.name}"))
                    }
                    removeEmpty(abi)
                }
                removeEmpty(lib)
                removeEmpty(version)
            }
        } catch (failure: Exception) {
            result += ArtifactCleanup(failures = listOf("${record.name} 原生库缓存：${failure.javaClass.simpleName}"))
        }
        return result
    }
}
