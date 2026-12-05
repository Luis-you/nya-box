package dev.kuangjia.container.runtime

import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.os.IBinder

/** Each real system instance dispatches only to its validated guest target. */
abstract class GuestProxyService : Service() {
    private var hasCurrentStart = false

    private inline fun <T> dispatch(stage: String, call: () -> T): T = try { call() } catch (failure: Throwable) {
        DownloadRuntime.current()?.diagnostic?.failure("SERVICE_$stage", failure)
        throw failure
    }

    override fun onBind(intent: Intent): IBinder? {
        val delivery = GuestServices.delivery(this, intent) ?: run {
            noteRejected("SERVICE_BIND_REJECTED")
            return null
        }
        val target = GuestServices.obtain(this, delivery)
        return dispatch("BIND") { target.onBind(delivery.original) }.also {
            delivery.session.diagnostic.event("SERVICE_BOUND target=${target.javaClass.name} binder=${it?.javaClass?.name} originalBinder=true")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val delivery = intent?.let { GuestServices.delivery(this, it) }
        if (delivery == null) {
            noteRejected(if (intent == null) "SERVICE_RESTART_UNSUPPORTED" else "SERVICE_START_REJECTED")
            // A stale callback on a real proxy must not stop its already-started current owner.
            if (!hasCurrentStart) stopSelf(startId)
            return START_NOT_STICKY
        }
        hasCurrentStart = true
        return dispatch("START") { GuestServices.obtain(this, delivery).onStartCommand(delivery.original, flags, startId) }
    }

    private fun noteRejected(stage: String) {
        val session = DownloadRuntime.current()
        if (session == null) runCatching { RuntimeLog.line("$stage proxy=${javaClass.name} activeSession=false") }
        else session.diagnostic.count(stage)
    }

    override fun onUnbind(intent: Intent): Boolean = dispatch("UNBIND") {
        val delivery = GuestServices.delivery(this, intent) ?: return@dispatch false
        GuestServices.existing(this, delivery)?.onUnbind(delivery.original) ?: false
    }
    override fun onRebind(intent: Intent) {
        dispatch("REBIND") {
            val delivery = GuestServices.delivery(this, intent) ?: return@dispatch
            GuestServices.existing(this, delivery)?.onRebind(delivery.original)
            Unit
        }
    }
    override fun onTaskRemoved(rootIntent: Intent?) { GuestServices.callbacks(this) { it.onTaskRemoved(rootIntent?.let(GuestRuntime::originalIntent)) } }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); GuestServices.callbacks(this) { it.onConfigurationChanged(newConfig) } }
    override fun onLowMemory() { super.onLowMemory(); GuestServices.callbacks(this) { it.onLowMemory() } }
    override fun onTrimMemory(level: Int) { super.onTrimMemory(level); GuestServices.callbacks(this) { it.onTrimMemory(level) } }
    @android.annotation.TargetApi(34)
    override fun onTimeout(startId: Int) { dispatch("TIMEOUT") { GuestServices.callbacks(this) { it.onTimeout(startId) } } }
    @android.annotation.TargetApi(35)
    override fun onTimeout(startId: Int, fgsType: Int) { dispatch("TIMEOUT") { GuestServices.callbacks(this) { it.onTimeout(startId, fgsType) } } }
    override fun onDestroy() {
        try { dispatch("DESTROY") { GuestServices.destroyForProxy(this) } } finally { super.onDestroy() }
    }
}

/** One dataSync target per session, separate from all ordinary and management tokens. */
class DataSyncService : GuestProxyService()

/** Manifest-registered components; neither the base nor the management Service is a business slot. */
abstract class OrdinaryServiceProxy : GuestProxyService() {
    class S00 : OrdinaryServiceProxy()
    class S01 : OrdinaryServiceProxy()
    class S02 : OrdinaryServiceProxy()
    class S03 : OrdinaryServiceProxy()
    class S04 : OrdinaryServiceProxy()
    class S05 : OrdinaryServiceProxy()
    class S06 : OrdinaryServiceProxy()
    class S07 : OrdinaryServiceProxy()
    class S08 : OrdinaryServiceProxy()
    class S09 : OrdinaryServiceProxy()
    class S10 : OrdinaryServiceProxy()
    class S11 : OrdinaryServiceProxy()
    class S12 : OrdinaryServiceProxy()
    class S13 : OrdinaryServiceProxy()
    class S14 : OrdinaryServiceProxy()
    class S15 : OrdinaryServiceProxy()
}
