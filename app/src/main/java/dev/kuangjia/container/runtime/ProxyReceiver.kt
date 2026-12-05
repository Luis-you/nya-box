package dev.kuangjia.container.runtime

import android.content.*

class ProxyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        GuestRuntime.prepare(intent.getStringExtra(GuestRuntime.PACKAGE) ?: return,
            dev.kuangjia.container.store.LaunchPurpose.valueOf(intent.getStringExtra(GuestRuntime.PURPOSE) ?: "APPLICATION"),
            intent.getStringExtra(GuestRuntime.ENTRY), intent.getStringExtra(GuestRuntime.PROCESS))
        GuestRuntime.broadcast(GuestRuntime.originalIntent(intent))
    }
}
