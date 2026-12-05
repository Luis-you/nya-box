package dev.kuangjia.container.runtime

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.EditText
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Opt-in, once per guest session. Never hooks input or acquires UI/IMM locks. */
object InputStallSampler {
    private var armed = false
    fun arm(enabled: Boolean) { armed = enabled }
    fun editorFocused(view: View?) {
        if (!armed || view !is EditText) return
        armed = false
        val handler = Handler(Looper.getMainLooper())
        val main = Looper.getMainLooper().thread
        val acknowledged = java.util.concurrent.atomic.AtomicLong(SystemClock.uptimeMillis())
        val pending = java.util.concurrent.atomic.AtomicBoolean(false)
        val heartbeat = Runnable { acknowledged.set(SystemClock.uptimeMillis()); pending.set(false) }
        val started = SystemClock.uptimeMillis()
        val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"InputStallSampler").apply { isDaemon=true } }
        var samples = 0
        RuntimeLog.line("INPUT_SAMPLE_BEGIN pid=${android.os.Process.myPid()} durationMs=10000")
        executor.scheduleWithFixedDelay({
            try {
                val now=SystemClock.uptimeMillis()
                if(now-started>=10000) {
                    handler.removeCallbacks(heartbeat)
                    executor.shutdown()
                    RuntimeLog.line("INPUT_SAMPLE_END samples=$samples")
                } else {
                    val delay=now-acknowledged.get()
                    if(delay>500 && samples<32) {
                        samples++
                        val stack=main.stackTrace.joinToString("\n") { "  at $it" }
                        RuntimeLog.line("INPUT_STALL sample=$samples delayMs=$delay state=${main.state}\n$stack")
                    }
                    if(pending.compareAndSet(false,true)) handler.post(heartbeat)
                }
            } catch(_: Throwable) {
                handler.removeCallbacks(heartbeat); executor.shutdown()
            }
        },0,250,TimeUnit.MILLISECONDS)
    }
}
