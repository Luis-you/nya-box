package dev.kuangjia.container.runtime

import android.app.Service
import android.content.Intent
import android.os.*

/** The original system class is retained for the manager only, not as a Service slot. */
class GuestService : Service() {
    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            if(message.what == QUIESCE) {
                val recipient=message.replyTo
                SettingsShutdown.request { failure ->
                    val result=Message.obtain().apply { what=QUIESCE; data=Bundle().apply {
                        putInt("pid",Process.myPid()); putBoolean("ok",failure==null)
                        if(failure!=null) putString("error",failure.toString())
                    } }
                    runCatching { recipient?.send(result) }
                }
                return
            }
            val reply = Message.obtain().apply { what = message.what }
            try {
                when (message.what) {
                    PREPARE -> {
                        LaunchSessions.guest(applicationContext,message.data.getString("session").orEmpty())
                        InputStallSampler.arm(message.data.getBoolean("sampleInput",false))
                        reply.data.putInt("pid",Process.myPid())
                        val name = message.data.getString("package")!!
                        val purpose = dev.kuangjia.container.store.LaunchPurpose.valueOf(message.data.getString("purpose") ?: "APPLICATION")
                        val entry = message.data.getString("entry") ?: GuestRuntime.selectLaunchEntry(name, purpose)
                        check(dev.kuangjia.container.store.PackageStore(applicationContext).launchers(name, purpose).any { it.name == entry }) { "启动入口已失效" }
                        // Every stage is oneway-reported so the management page shows real progress
                        // instead of a single frozen string while a large APK is set up on this
                        // thread. A failing send must never abort the launch.
                        val recipient = message.replyTo
                        val warm = GuestRuntime.isPrepared(name, purpose)
                        GuestRuntime.prepare(name, purpose, entry) { stage ->
                            runCatching {
                                recipient?.send(Message.obtain().apply { what = PROGRESS; data = Bundle().apply {
                                    putString("stage", stage); putInt("pid", Process.myPid())
                                } })
                            }
                        }
                        // Clearing the task destroys the running Unity activity and can take the
                        // whole guest process with it. A warm relaunch only brings the task back.
                        val intent = GuestRuntime.routeActivity(GuestRuntime.launchIntent())
                        if (!warm) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        reply.data.putParcelable("intent", intent)
                    }
                    else -> error("Unknown command")
                }
                reply.data.putBoolean("ok", true)
            } catch (t: Throwable) { RuntimeLog.error("BINDER_COMMAND_FAILED", t); reply.data.putString("error", t.toString()) }
            runCatching { message.replyTo?.send(reply) }
        }
    })
    override fun onBind(intent: Intent): IBinder? {
        if (!runCatching { GuestServices.isBusinessEnvelope(intent) }.getOrDefault(true)) return messenger.binder
        runCatching { RuntimeLog.line("SERVICE_LEGACY_MANAGEMENT_BIND_REJECTED") }
        return null
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching { RuntimeLog.line("SERVICE_LEGACY_MANAGEMENT_START_REJECTED") }
        // Remove only the start request; a live manager binding remains valid.
        stopSelf(startId)
        return START_NOT_STICKY
    }
    companion object { const val PREPARE = 1; const val QUIESCE = 2; const val PROGRESS = 3 }
}
