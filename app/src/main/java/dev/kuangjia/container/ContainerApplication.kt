package dev.kuangjia.container

import android.app.Application
import dev.kuangjia.container.runtime.GuestRuntime
import dev.kuangjia.container.runtime.RuntimeLog

class ContainerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        RuntimeLog.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { RuntimeLog.error("Uncaught exception in ${thread.name}", error) }
            previous?.uncaughtException(thread, error)
        }
        if (getProcessName().endsWith(":guest")) GuestRuntime.install(this)
    }
}
