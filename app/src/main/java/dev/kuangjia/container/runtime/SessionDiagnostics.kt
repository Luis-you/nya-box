package dev.kuangjia.container.runtime

import android.os.Process
import dev.kuangjia.container.BuildConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Bounded, process-owned evidence. Never attaches a debugger or changes guest callbacks. */
internal object SessionDiagnostics {
    private var current: Capture? = null
    internal val logNames = listOf("platform.log", "threads.log")
    private const val DURATION_SECONDS = 300L

    @Synchronized fun start(directory: File, id: String) {
        runCatching {
            if (current?.id == id) return
            current?.close()
            current = null
            val capture = Capture(directory, id, Process.myPid(), System.currentTimeMillis())
            current = capture
            try { capture.start() } catch (failure: Throwable) {
                capture.note("CAPTURE_UNAVAILABLE type=${failure.javaClass.name}")
                capture.close()
            }
        }.onFailure { RuntimeLog.line("SESSION_DIAGNOSTICS_UNAVAILABLE type=${it.javaClass.name}") }
    }

    internal fun command(pid: Int): List<String> {
        require(pid > 0)
        // No shell or READ_LOGS request. Framework logs stay in guest.log.
        return listOf("/system/bin/logcat", "-b", "main", "-b", "crash", "-v", "threadtime",
            "-v", "epoch", "--pid=$pid", "-T", "1", "Unity:I", "AndroidRuntime:E", "*:W", "Kuangjia:S")
    }

    private class Capture(private val directory: File, val id: String, private val pid: Int,
                          private val since: Long) {
        private val closed = AtomicBoolean(false)
        private val process = AtomicReference<java.lang.Process?>()
        private val platform = SessionLog(File(directory, "platform.log"), 128 * 1024, 256 * 1024)
        private val threads = SessionLog(File(directory, "threads.log"), 64 * 1024, 128 * 1024)
        private val writer = Any()
        private val timer = Executors.newSingleThreadScheduledExecutor { action ->
            Thread(action, "SessionDiagnostics-deadline").apply { isDaemon = true }
        }
        private val samples = Executors.newSingleThreadExecutor { action ->
            Thread(action, "SessionDiagnostics-samples").apply { isDaemon = true }
        }

        fun start() {
            note("CAPTURE_START session=$id pid=$pid version=${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE} " +
                "durationSeconds=$DURATION_SECONDS scope=own-pid levels=Unity-info-and-warnings " +
                "queryAndCredentialRedaction=true nativeBacktrace=false")
            timer.schedule({ close() }, DURATION_SECONDS, TimeUnit.SECONDS)
            for (delay in listOf(15L, 30L, 60L, 120L, 180L, 240L)) {
                timer.schedule({ runCatching {
                    samples.execute { runCatching { snapshot(delay) }.onFailure {
                        write(threads, "SNAPSHOT_UNAVAILABLE afterSeconds=$delay type=${it.javaClass.name}")
                    } }
                } }, delay, TimeUnit.SECONDS)
            }
            Thread({ readPlatform() }, "SessionDiagnostics-logcat").apply { isDaemon = true; start() }
        }

        fun note(message: String) = write(platform, message, terminal = true)

        private fun write(log: SessionLog, message: String, terminal: Boolean = false) {
            runCatching {
                if (closed.get() && !terminal) return
                synchronized(writer) {
                    if ((closed.get() && !terminal) || !directory.isDirectory) return
                    // A retired writer must not recreate a cleared archive or join a new PID.
                    if (File(directory, "pid").readText().trim().toIntOrNull() != pid) return
                    log.append(SessionLog.line(System.currentTimeMillis(), message))
                }
            }
        }

        private fun readPlatform() {
            var accepted = 0
            var unmatched = 0
            var limited = 0
            var window = System.nanoTime()
            var inWindow = 0
            var child: java.lang.Process? = null
            try {
                if (closed.get()) return
                val started = ProcessBuilder(command(pid)).redirectErrorStream(true).start()
                child = started
                process.set(started)
                if (closed.get()) { started.destroy(); return }
                started.inputStream.bufferedReader().use { reader ->
                    while (!closed.get()) {
                        val line = reader.readLine() ?: break
                        val entry = PlatformLine.parse(line)
                        if (entry == null) {
                            if (unmatched++ < 3 && !line.startsWith("---------"))
                                write(platform, "LOGCAT_NOTICE ${redact(line)}")
                            continue
                        }
                        if (!entry.belongsTo(pid, since)) continue
                        val now = System.nanoTime()
                        if (now - window >= 1_000_000_000L) {
                            window = now; inWindow = 0
                        }
                        if (++inWindow > 150) {
                            if (limited++ == 0) write(platform, "LOGCAT_RATE_LIMIT linesPerSecond=150 excess=omitted")
                            continue
                        }
                        write(platform, "logcatTime=${entry.time} pid=${entry.pid} tid=${entry.tid} " +
                            "level=${entry.level} tag=${redact(entry.tag)} ${redact(entry.message)}")
                        accepted++
                    }
                }
                val status = runCatching { started.exitValue().toString() }.getOrDefault("running")
                note("LOGCAT_END status=$status accepted=$accepted unparsed=$unmatched rateLimited=$limited " +
                    "coverage=${if (accepted == 0) "no-matching-output" else "emitted-platform-lines-only"}")
            } catch (failure: Throwable) {
                note("${if (closed.get()) "LOGCAT_STOPPED" else "LOGCAT_UNAVAILABLE"} " +
                    "type=${failure.javaClass.name} accepted=$accepted rateLimited=$limited")
            } finally {
                child?.let { process.compareAndSet(it, null); runCatching { it.destroy() } }
            }
        }

        private fun snapshot(delay: Long) {
            if (closed.get()) return
            write(threads, "SNAPSHOT_BEGIN session=$id pid=$pid afterSeconds=$delay " +
                "javaFrames=true nativeStateOnly=true nativeBacktrace=false")
            // Standard in-process snapshots; no signals, debugger attachment or guest calls.
            runCatching {
                val all = Thread.getAllStackTraces()
                val selected = all.entries.sortedWith(compareBy({ priority(it.key.name) }, { it.key.id })).take(96)
                write(threads, "JAVA_THREADS total=${all.size} captured=${selected.size} frameLimit=32")
                for ((thread, stack) in selected) {
                    if (closed.get()) return
                    val frames = stack.take(32).joinToString("\n") {
                        "  at ${redact(it.className + "." + it.methodName)}:${it.lineNumber} native=${it.isNativeMethod}"
                    }
                    write(threads, "JAVA_THREAD id=${thread.id} name=${label(thread.name)} state=${thread.state}\n$frames")
                }
            }.onFailure { write(threads, "JAVA_THREADS_UNAVAILABLE type=${it.javaClass.name}") }
            runCatching {
                val tasks = File("/proc/self/task").listFiles()?.filter { it.name.toIntOrNull() != null }
                    ?: error("Task directory unavailable")
                val named = tasks.take(256).map { it to readSmall(File(it, "comm"), 128).trim() }
                val selected = named.sortedWith(compareBy({ priority(it.second) }, { it.first.name.toInt() })).take(96)
                write(threads, "NATIVE_THREADS total=${tasks.size} inspected=${named.size} captured=${selected.size}")
                for ((task, name) in selected) {
                    if (closed.get()) return
                    val status = readSmall(File(task, "stat"), 2048)
                    val state = status.substringAfterLast(") ", "unavailable").substringBefore(' ')
                    write(threads, "NATIVE_THREAD tid=${task.name} name=${label(name)} state=${label(state)} " +
                        "wchan=${label(readSmall(File(task, "wchan"), 256).trim())}")
                }
            }.onFailure { write(threads, "NATIVE_THREADS_UNAVAILABLE type=${it.javaClass.name}") }
            write(threads, "SNAPSHOT_END afterSeconds=$delay")
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { timer.shutdownNow() }
            runCatching { samples.shutdownNow() }
            // Do not wait or close a reader lock on the application's main thread.
            process.getAndSet(null)?.let { runCatching { it.destroy() } }
            note("CAPTURE_STOP session=$id pid=$pid budgetSeconds=$DURATION_SECONDS")
        }
    }

    internal data class PlatformLine(val time: String, val timeMillis: Long, val pid: Int, val tid: Int,
                                     val level: String, val tag: String, val message: String) {
        fun belongsTo(expectedPid: Int, since: Long): Boolean = pid == expectedPid && timeMillis >= since && tag != "Kuangjia"
        companion object {
            private val format = Regex("^\\s*(\\d{1,12})\\.(\\d{3,9})\\s+(\\d+)\\s+(\\d+)\\s+([VDIWEFSA])\\s+([^:]+): ?(.*)$")
            fun parse(line: String): PlatformLine? {
                val fields = format.matchEntire(line)?.groupValues ?: return null
                val seconds = fields[1].toLongOrNull() ?: return null
                val pid = fields[3].toIntOrNull() ?: return null
                val tid = fields[4].toIntOrNull() ?: return null
                return PlatformLine("${fields[1]}.${fields[2]}", seconds * 1000 + fields[2].take(3).toInt(),
                    pid, tid, fields[5], fields[6].trim(), fields[7])
            }
        }
    }

    private val url = Regex("https?://[^\\s\"<>]+", RegexOption.IGNORE_CASE)
    private val userInfo = Regex("(?<=://)[^/@\\s]+@")
    private val headers = Regex("(?im)(\\b(?:authorization|cookie|set-cookie)\\s*[:=]\\s*)[^\\r\\n]*")
    private val credential = Regex("(?i)([\"']?(?:authorization|cookie|password|passwd|access[_-]?token|refresh[_-]?token|token|secret|session[_-]?id|device[_-]?id|openid|phone|email)[\"']?\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;}]+)")
    internal fun redact(value: String): String {
        val bounded = SessionLog.limitText(value, 4096, " [line-truncated]")
        val urls = url.replace(bounded) { match ->
            val text = match.value
            userInfo.replace(text.substringBefore('?').substringBefore('#'), "[redacted]@") +
                if ('?' in text || '#' in text) "?[redacted]" else ""
        }
        val headerSafe = headers.replace(urls) { it.groupValues[1] + "[redacted]" }
        return credential.replace(headerSafe) { it.groupValues[1] + "[redacted]" }
            .replace(Regex("(?i)\\bBearer\\s+[^\\s,;\"']+"), "Bearer [redacted]")
    }
    private fun label(value: String) = redact(value).take(128).map { if (it.isISOControl()) ' ' else it }.joinToString("")
    private fun priority(name: String): Int = when {
        name == "main" || name.contains("Unity", true) -> 0
        listOf("http", "net", "pool", "worker").any { name.contains(it, true) } -> 1
        else -> 2
    }
    private fun readSmall(file: File, limit: Int): String = runCatching {
        file.inputStream().use { SessionLog.readBounded(it, limit).toString(Charsets.UTF_8) }
    }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
}
