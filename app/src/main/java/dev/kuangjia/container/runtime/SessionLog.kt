package dev.kuangjia.container.runtime

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** A fixed startup segment and two rolling tail segments, with one writer per process log. */
internal class SessionLog(private val head: File, private val headLimit: Int = 1024 * 1024,
                          private val tailLimit: Int = 1536 * 1024) {
    private val tail = File(head.path + ".tail")
    private val previous = File(head.path + ".tail.prev")

    fun append(line: ByteArray) {
        require(line.size <= minOf(headLimit, tailLimit))
        if (!tail.exists() && !previous.exists() && head.length() + line.size <= headLimit) {
            head.appendBytes(line)
            return
        }
        if (tail.length() + line.size > tailLimit) {
            Files.move(tail.toPath(), previous.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
        tail.appendBytes(line)
    }

    fun read(): String {
        if (!head.exists() && !tail.exists() && !previous.exists()) return "暂无记录"
        return buildString {
            // Older deliveries wrote a single file up to 4 MiB plus its last entry.
            append(readSegment(head, LEGACY_LIMIT, missing = "[启动段不可取得]\n"))
            if (previous.exists()) {
                append("\n[日志已轮转：仅保留启动段和最近两个尾段]\n")
                append(readSegment(previous, tailLimit, missing = "[较早尾段不可取得]\n"))
                append(readSegment(tail, tailLimit, missing = "[最新尾段暂不可取得]\n"))
            } else if (tail.exists()) {
                append("\n[日志续段]\n")
                append(readSegment(tail, tailLimit, missing = "[最新尾段暂不可取得]\n"))
            } else if (head.length() >= LEGACY_LIMIT) {
                append("\n[旧版会话日志达到其写入上限，后续记录可能缺失]\n")
            }
        }
    }

    private fun readSegment(file: File, limit: Int, missing: String): String = try {
        file.inputStream().use { input ->
            val text = readBounded(input, limit).toString(Charsets.UTF_8)
            if (input.read() < 0) text else "$text\n[日志段读取已截断]\n"
        }
    } catch (_: java.io.IOException) { missing }

    companion object {
        private const val LEGACY_LIMIT = 4 * 1024 * 1024
        private const val MAX_MESSAGE_CHARS = 16 * 1024

        fun line(time: Long, message: String): ByteArray =
            "$time ${limitText(message, MAX_MESSAGE_CHARS, " [单条记录已截断]")}\n".toByteArray(Charsets.UTF_8)

        fun limitText(value: String, limit: Int, suffix: String): String {
            if (value.length <= limit) return value
            val end = if (value[limit - 1].isHighSurrogate()) limit - 1 else limit
            return value.substring(0, end) + suffix
        }

        fun readBounded(input: InputStream, limit: Int): ByteArray {
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (output.size() < limit) {
                val count = input.read(buffer, 0, minOf(buffer.size, limit - output.size()))
                if (count < 0) break
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }
}
