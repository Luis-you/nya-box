package dev.kuangjia.container.runtime

import android.app.Activity

/** Android allocates the token; GuestInstrumentation adapts the current SDK's Activity factory. */
open class ProxyActivity : Activity() {
    final override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // A real proxy instance means core dispatch did not replace it. Surface the failure.
        GuestRuntime.requireInstalled()
        error("Activity dispatch did not instantiate a guest target. Reopen the app from the manager.")
    }

    class O0 : ProxyActivity()
    class C0 : ProxyActivity()
    class O1 : ProxyActivity()
    class C1 : ProxyActivity()
    class O2 : ProxyActivity()
    class C2 : ProxyActivity()
    class O3 : ProxyActivity()
    class C3 : ProxyActivity()
    class O4 : ProxyActivity()
    class C4 : ProxyActivity()
    class O5 : ProxyActivity()
    class C5 : ProxyActivity()
    class O6 : ProxyActivity()
    class C6 : ProxyActivity()
    class O7 : ProxyActivity()
    class C7 : ProxyActivity()
    class O8 : ProxyActivity()
    class C8 : ProxyActivity()
    class O9 : ProxyActivity()
    class C9 : ProxyActivity()
    class O10 : ProxyActivity()
    class C10 : ProxyActivity()
    class O11 : ProxyActivity()
    class C11 : ProxyActivity()
    class O12 : ProxyActivity()
    class C12 : ProxyActivity()
    class O13 : ProxyActivity()
    class C13 : ProxyActivity()
    class O14 : ProxyActivity()
    class C14 : ProxyActivity()
    companion object {
        private val orientations = arrayOf(O0::class.java, O1::class.java, O2::class.java, O3::class.java, O4::class.java, O5::class.java, O6::class.java, O7::class.java, O8::class.java, O9::class.java, O10::class.java, O11::class.java, O12::class.java, O13::class.java, O14::class.java)
        private val configured = arrayOf(C0::class.java, C1::class.java, C2::class.java, C3::class.java, C4::class.java, C5::class.java, C6::class.java, C7::class.java, C8::class.java, C9::class.java, C10::class.java, C11::class.java, C12::class.java, C13::class.java, C14::class.java)
        /** Original 32-component mapping, retained only to validate envelopes from old tasks. */
        fun select(orientation: Int, configChanges: Int): Class<out Activity> {
            val mask = android.content.pm.ActivityInfo.CONFIG_ORIENTATION or android.content.pm.ActivityInfo.CONFIG_SCREEN_SIZE
            val handles = configChanges and mask == mask
            return (if(handles) configured else orientations).getOrNull(orientation)
                ?: if(handles) ProxyConfigActivity::class.java else ProxyActivity::class.java
        }
        fun isLegacyProxy(name: String?) = name == ProxyActivity::class.java.name || name == ProxyConfigActivity::class.java.name ||
            orientations.any { it.name == name } || configured.any { it.name == name }
        fun isProxy(name: String?) = isLegacyProxy(name) || ActivityProxyPool.parse(name) != null
    }
}

class ProxyConfigActivity : ProxyActivity()
