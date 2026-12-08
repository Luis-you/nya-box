package dev.kuangjia.container.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Owns deletion of the flat session archive; never walks app data or follows links. */
internal object SessionHistory {
    private val idPattern = Regex("[a-zA-Z0-9-]+")
    private val files = setOf("session.json", "pid", "stop-requested", "exit.txt",
        "control.log", "control.log.tail", "control.log.tail.prev",
        "guest.log", "guest.log.tail", "guest.log.tail.prev") +
        SessionDiagnostics.logNames.flatMap { listOf(it, "$it.tail", "$it.tail.prev") }

    data class Result(val removed: Int, val retained: Int, val failures: List<String>) {
        fun summary(): String = "已清理 $removed 条历史会话" +
            (if (retained > 0) "，保留 $retained 条运行中的会话" else "") +
            (if (failures.isNotEmpty()) "；${failures.size} 项未完成：${failures.take(3).joinToString("；")}" else "")
    }

    fun existing(root: File, id: String): File? {
        if (!idPattern.matches(id) || Files.isSymbolicLink(root.toPath()) || !root.isDirectory) return null
        val directory = File(root, id)
        return directory.takeIf {
            Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) &&
                Files.isRegularFile(File(it, "session.json").toPath(), NOFOLLOW_LINKS)
        }
    }

    fun clear(root: File, protectedIds: Set<String>, protectLatest: Boolean,
              beforeRemove: (String) -> Unit = {}, delete: (File) -> Boolean = File::delete): Result {
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) return Result(0, 0, emptyList())
        check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) { "会话目录无效，未清理" }
        val latestFile = File(root, "latest")
        val latest = if (Files.exists(latestFile.toPath(), NOFOLLOW_LINKS)) {
            check(Files.isRegularFile(latestFile.toPath(), NOFOLLOW_LINKS)) { "会话索引无效，未清理" }
            latestFile.readText().trim().also { check(idPattern.matches(it)) { "会话索引无效，未清理" } }
        } else null
        check(!protectLatest || latest != null) { "运行中的会话暂不可确认，未清理" }
        val protected = protectedIds + if (protectLatest) setOfNotNull(latest) else emptySet()
        val directories = root.listFiles() ?: error("会话目录不可读取，未清理")
        var removed = 0
        var retained = 0
        val failures = mutableListOf<String>()
        for (directory in directories) {
            val id = directory.name
            if (id == "latest" || !idPattern.matches(id)) continue
            if (id in protected) { retained++; continue }
            if (existing(root, id) == null) continue
            try {
                val children = directory.listFiles() ?: error("会话不可读取")
                check(children.all { it.name in files && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }) {
                    "包含未知文件或链接，已保留"
                }
                beforeRemove(id)
                // Keep metadata until all log segments have been removed, so a partial failure
                // stays visible in history and can be retried rather than reported as success.
                for (file in children.filter { it.name != "session.json" }) check(delete(file)) { "文件删除失败" }
                if (id == latest) check(delete(latestFile)) { "会话索引删除失败" }
                check(delete(File(directory, "session.json"))) { "会话记录删除失败" }
                check(delete(directory)) { "会话目录删除失败" }
                removed++
            } catch (failure: Exception) { failures += "$id：${failure.message ?: failure.javaClass.simpleName}" }
        }
        return Result(removed, retained, failures)
    }
}
