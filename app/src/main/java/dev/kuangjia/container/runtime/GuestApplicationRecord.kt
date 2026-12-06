package dev.kuangjia.container.runtime

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.res.Resources
import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface.*
import java.util.Collections
import java.util.IdentityHashMap

/** Only the Application base exposes this reflection contract; Activity contexts stay unchanged. */
internal class GuestApplicationContext(base: Context, info: ApplicationInfo, loader: ClassLoader, resources: Resources) :
    GuestContext(base, info, loader, resources) {
    @JvmField @Volatile var mOuterContext: Context? = null
    @JvmField var mPackageInfo: Any? = null
    @Volatile private var record: GuestApplicationRecord? = null
    internal fun bindApplicationRecord(value: GuestApplicationRecord) {
        check(record == null && super.currentApplicationOrNull() == null)
        record = value; mPackageInfo = value.loadedApk
    }
    internal fun clearApplicationRecord(value: GuestApplicationRecord) {
        if (record === value) { record = null; mPackageInfo = null; clearApplication() }
    }
    override fun bindApplication(instance: Application) {
        check(super.currentApplicationOrNull() == null) { "Guest Application has already been registered" }
        record?.publish(instance)
        super.bindApplication(instance); mOuterContext = instance
    }
    override fun currentApplicationOrNull(): Application? {
        if (super.currentApplicationOrNull() == null) return null
        val source = record
        return if (source != null) source.currentApplicationOrNull() else super.currentApplicationOrNull()
    }
    override fun getClassLoader(): ClassLoader = record?.classLoader ?: super.getClassLoader()
    override fun clearApplication() { super.clearApplication(); mOuterContext = null }
}

/** Per-guest LoadedApk metadata. SDK Application replacement updates the same record we read. */
internal class GuestApplicationRecord internal constructor(
    private val context: GuestApplicationContext,
    internal val loadedApk: Any,
    private val thread: Any,
    private val identityCurrent: () -> Boolean
) : AutoCloseable {
    private val applicationField = Reflection.field(loadedApk, "mApplication")
    private val loaderField = Reflection.field(loadedApk, "mClassLoader")
    private val initialField = Reflection.field(thread, "mInitialApplication")
    private val applicationsField = Reflection.field(thread, "mAllApplications")
    private val previousInitial = initialField.get(thread)
    @Suppress("UNCHECKED_CAST")
    private val applications = applicationsField.get(thread) as MutableList<Application>
    private val previousApplications = applications.toList()
    private val attached = Collections.synchronizedMap(IdentityHashMap<Application, Any?>())
    private var handle: HookHandle? = null
    @Volatile private var initial: Application? = null
    @Volatile private var active = false
    private var closed = false

    val classLoader: ClassLoader get() = loaderField.get(loadedApk) as ClassLoader

    fun install(register: (Hooker) -> HookHandle) {
        check(!active && !closed)
        try {
            handle = register(Hooker { chain ->
                val target = chain.thisObject as? Application
                val base = chain.args.firstOrNull() as? Context
                val ours = active && identityCurrent() && target != null && isGuestContext(base)
                // Preserve the original attach (including delegate creation and its exceptions).
                val result = chain.proceed()
                if (ours && active && identityCurrent()) {
                    val field = Reflection.field(target!!, "mLoadedApk")
                    attached[target] = field.get(target)
                    field.set(target, loadedApk)
                }
                result
            })
            context.bindApplicationRecord(this)
            active = true
        } catch (failure: Throwable) {
            try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    fun publish(application: Application) {
        check(active && identityCurrent() && initial == null)
        applicationField.set(loadedApk, application)
        initial = application // Publish only after the shared record contains the instance.
    }

    fun currentApplicationOrNull(): Application? {
        if (!active || !identityCurrent() || initial == null) return null
        check(context.mPackageInfo === loadedApk) { "Guest package record changed unexpectedly" }
        val value = applicationField.get(loadedApk) ?: return null
        check(value is Application && owns(value)) { "Guest LoadedApk contains an unrelated Application" }
        return value
    }

    private fun isGuestContext(value: Context?): Boolean {
        var current = value
        val seen = Collections.newSetFromMap(IdentityHashMap<Context, Boolean>())
        while (current != null && seen.add(current)) {
            if (current === context) return true
            current = (current as? ContextWrapper)?.baseContext
        }
        return false
    }

    private fun owns(value: Any?): Boolean = value is Application &&
        (value === initial || attached.containsKey(value) || isGuestContext(value.baseContext))

    override fun close() {
        if (closed) return
        closed = true; active = false
        var failure: Throwable? = null
        fun restore(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        val previousHandle = handle; handle = null
        restore { previousHandle?.unhook() }
        // Some SDKs publish their replacement directly to ActivityThread. Undo only this guest's
        // publications on preparation failure, retaining unrelated Application additions.
        restore { if (owns(initialField.get(thread))) initialField.set(thread, previousInitial) }
        restore {
            if (applicationsField.get(thread) === applications) {
                applications.removeAll { owns(it) }
                previousApplications.forEachIndexed { index, application ->
                    if (applications.none { it === application }) applications.add(index.coerceAtMost(applications.size), application)
                }
            }
        }
        synchronized(attached) {
            attached.forEach { (application, previous) -> restore {
                val field = Reflection.field(application, "mLoadedApk")
                if (field.get(application) === loadedApk) field.set(application, previous)
            } }
            attached.clear()
        }
        restore { applicationField.set(loadedApk, null) }
        context.clearApplicationRecord(this)
        initial = null
        failure?.let { throw it }
    }

    companion object {
        fun create(context: GuestApplicationContext, info: ApplicationInfo, loader: ClassLoader, resources: Resources): GuestApplicationRecord {
            val identity = checkNotNull(GuestProcesses.currentIdentityOrNull())
            val thread = Reflection.thread()
            val type = Class.forName("android.app.LoadedApk")
            val compatibility = Class.forName("android.content.res.CompatibilityInfo")
            val defaultCompatibility = compatibility.getField("DEFAULT_COMPATIBILITY_INFO").get(null)
            val constructor = type.getDeclaredConstructor(thread.javaClass, ApplicationInfo::class.java,
                compatibility, ClassLoader::class.java, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            // This is a new guest record, never the host LoadedApk. Do not register a new package
            // with ActivityManager or ask the platform to create a second guest code loader.
            val loaded = constructor.newInstance(thread, ApplicationInfo(info), defaultCompatibility, loader, false, false, false)
            Reflection.set(loaded, "mClassLoader", loader)
            Reflection.set(loaded, "mResources", resources)
            val record = GuestApplicationRecord(context, loaded, thread) { GuestProcesses.currentIdentityOrNull() === identity }
            val attach = Application::class.java.getDeclaredMethod("attach", Context::class.java)
            record.install { hook -> HookEngine.builder(attach, record).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(hook) }
            return record
        }
    }
}
