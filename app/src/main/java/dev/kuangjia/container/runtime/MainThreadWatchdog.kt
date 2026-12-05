package dev.kuangjia.container.runtime

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Reports whether the guest main thread is still making progress.
 *
 * This exists because "the game shows a spinner and nothing happens" cannot be told apart from
 * "the guest main thread is blocked in a framework call" without a stack. The 0.2.32 endfield
 * session ended with `reason=OTHER code=13` and no trace at all, so the only remaining way to
 * name a hang is to observe the loop from inside.
 *
 * Diagnostic only: it returns nothing to business code, swallows every failure, and stops after a
 * bounded number of dumps. It is not [InputStallSampler] — that one is opt-in, focused and
 * one-shot; this one is always on after PACKAGE_READY and only reports liveness.
 */
object MainThreadWatchdog {
    /** A legitimately busy onCreate/first-frame can exceed a couple of seconds; stay above that. */
    private const val STALL_MS = 5000L
    private const val HEARTBEAT_MS = 1000L
    /** Hard cap: a permanently blocked process must not fill the session log. */
    private const val MAX_DUMPS = 3
    private const val MAX_FRAMES = 60

    private val running = AtomicBoolean(false)
    private val lastBeat = AtomicLong(0L)
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    private val beat = object : Runnable {
        override fun run() {
            runCatching {
                lastBeat.set(SystemClock.uptimeMillis())
                if (running.get()) handler.postDelayed(this, HEARTBEAT_MS)
            }
        }
    }

    /** Started once, after the guest Application has been created. Repeat calls are ignored. */
    fun start(packageName: String) {
        if (!running.compareAndSet(false, true)) return
        try {
            lastBeat.set(SystemClock.uptimeMillis())
            handler.postDelayed(beat, HEARTBEAT_MS)
            val main = Looper.getMainLooper().thread
            val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "MainThreadWatchdog").apply { isDaemon = true }
            }
            executor.scheduleWithFixedDelay({
                runCatching {
                    val silent = SystemClock.uptimeMillis() - lastBeat.get()
                    if (silent >= STALL_MS) report(packageName, silent, main)
                }
            }, HEARTBEAT_MS * 2, HEARTBEAT_MS, TimeUnit.MILLISECONDS)
            RuntimeLog.line("MAIN_THREAD_WATCHDOG package=$packageName stallMs=$STALL_MS maxDumps=$MAX_DUMPS")
        } catch (failure: Throwable) {
            running.set(false)
            runCatching { RuntimeLog.line("MAIN_THREAD_WATCHDOG_UNAVAILABLE error=${failure.javaClass.name}") }
        }
    }

    private var dumps = 0

    private fun report(packageName: String, silent: Long, main: Thread) {
        synchronized(this) {
            if (dumps >= MAX_DUMPS) return
            dumps++
            val stack = main.stackTrace.take(MAX_FRAMES).joinToString("\n") { "  at $it" }
            // Unity and third-party SDKs block on network or storage without any exception, so the
            // frames themselves are the evidence; nothing here interprets or retries.
            RuntimeLog.line("MAIN_THREAD_STALL package=$packageName silentMs=$silent state=${main.state} dump=$dumps/$MAX_DUMPS\n$stack")
        }
    }
}
