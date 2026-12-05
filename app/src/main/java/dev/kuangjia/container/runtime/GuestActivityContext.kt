package dev.kuangjia.container.runtime

import android.content.Context
import android.content.res.Resources
import android.view.LayoutInflater

/** Keeps the framework Activity ContextImpl (display, token and system attribution). */
class GuestActivityContext @JvmOverloads constructor(base: Context, activityLoader: ClassLoader = GuestRuntime.loader) : GuestContext(
    base, GuestRuntime.info.applicationInfo!!, activityLoader,
    GuestRuntime.windowResources(base.resources.displayMetrics, base.resources.configuration)
) {
    private val inflater by lazy { LayoutInflater.from(baseContext).cloneInContext(this) }
    init { bindApplication(GuestRuntime.application) }
    fun syncResources() {
        val source = baseContext.resources
        super.getResources().updateConfiguration(source.configuration, source.displayMetrics)
    }
    override fun getResources(): Resources {
        syncResources()
        return super.getResources()
    }
    override fun getSystemService(name: String): Any? =
        if (name == Context.LAYOUT_INFLATER_SERVICE) inflater else super.getSystemService(name)
}
