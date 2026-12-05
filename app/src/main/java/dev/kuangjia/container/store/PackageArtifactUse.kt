package dev.kuangjia.container.store

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException

/** Keeps a cold guest preparation and artifact reclamation from using the same files at once. */
internal object PackageArtifactUse {
    fun acquire(context: Context): RandomAccessFile {
        val lockFile = File(context.filesDir, "runtime/package-artifacts.lock")
        val directory = checkNotNull(lockFile.parentFile)
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "无法创建运行时目录" }
        val handle = RandomAccessFile(lockFile, "rw")
        try {
            val lock = try { handle.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            check(lock != null) { "正在清理应用文件或运行应用，请稍后重试" }
            return handle // Closing the channel, or process death, releases the OS lock.
        } catch (failure: Throwable) {
            try { handle.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
}
