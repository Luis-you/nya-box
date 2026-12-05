package dev.kuangjia.container.runtime

import android.app.Activity
import android.content.ComponentName
import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Keep Autofill's component consistent with the real Activity token and Binder UID. */
object AutofillIdentity {
    private val components=WeakHashMap<Any,ComponentName>()
    private val installed=mutableSetOf<Method>()
    fun bind(activity: Activity, systemComponent: ComponentName) {
        val client=Activity::class.java.getMethod("getAutofillClient").invoke(activity)
            ?: error("Activity has no Autofill client")
        val method=client.javaClass.getMethod("autofillClientGetComponentName")
        if(method !in installed) {
            HookEngine.builder(method).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
                val component=synchronized(components) { components[chain.thisObject] }
                component ?: chain.proceed()
            }
            installed.add(method)
        }
        synchronized(components) { components[client]=systemComponent }
        RuntimeLog.line("AUTOFILL_IDENTITY component=${systemComponent.flattenToShortString()} client=${client.javaClass.name}")
    }
}
