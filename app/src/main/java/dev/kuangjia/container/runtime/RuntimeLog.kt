package dev.kuangjia.container.runtime

import android.content.Context
import android.util.Log
import java.io.File

object RuntimeLog {
    private var file: File? = null
    private var sessionLog: SessionLog? = null
    private var sessionId: String? = null

    @Synchronized fun session(context: Context, id: String, process: String) {
        sessionLog = null
        sessionId = null
        runCatching {
            require(id.matches(Regex("[a-zA-Z0-9-]+")) && process in setOf("guest", "control"))
            sessionLog = SessionLog(File(context.filesDir, "sessions/$id/$process.log").apply { parentFile!!.mkdirs() })
            sessionId = id
        }
    }

    @Synchronized internal fun clearSession(id: String) {
        if (sessionId == id) { sessionLog = null; sessionId = null }
    }

    @Synchronized fun init(context: Context) {
        runCatching {
            val process = if (android.app.Application.getProcessName().endsWith(":guest")) "guest" else "control"
            file = File(context.filesDir, "$process.log")
        }
    }

    @Synchronized fun line(message: String) {
        runCatching { Log.i("Kuangjia", message) }
        val line = runCatching { SessionLog.line(System.currentTimeMillis(), message) }.getOrNull() ?: return
        runCatching {
            file?.let {
                if (it.length() + line.size > 1024 * 1024) it.writeText("[进程日志已轮转]\n")
                it.appendBytes(line)
            }
        }
        runCatching { sessionLog?.append(line) }
    }

    fun error(message: String, error: Throwable) {
        runCatching { line("$message\n${Log.getStackTraceString(error)}") }
    }
}
