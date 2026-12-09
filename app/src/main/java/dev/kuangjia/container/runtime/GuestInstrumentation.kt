package dev.kuangjia.container.runtime

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Resources
import android.view.ContextThemeWrapper
import android.os.Bundle
import android.view.ViewTreeObserver
import dev.kuangjia.container.hook.HookEngine
import dev.kuangjia.container.hook.NativeBridge
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/** Adapts dispatch without replacing an application's Instrumentation or delegate chain. */
object GuestInstrumentation {
    internal class Launch(val resolved: ActivityProxyRegistry.Resolved) {
        val proxy: String get() = resolved.envelope.proxy
        val info: ActivityInfo get() = resolved.info
        val entry: String get() = resolved.envelope.entry
        val process: String get() = resolved.envelope.process
        val original: Intent = Intent(resolved.envelope.original)
        val envelope: Intent get() = resolved.envelope.outer
        val target: String get() = resolved.target
        var creating = false
        var created: Activity? = null
        var hasCustomIntent = false
        var customIntent: Intent? = null
    }
    private class Binding(val launch: Launch) {
        var prepared = false
        var created = false
        val callbacks = mutableSetOf<String>()
        var cleanup: (() -> Unit)? = null
    }
    private val bindings = IdentityHashMap<Activity, Binding>()
    private val methods = mutableSetOf<Method>()
    private val adaptedTypes = mutableSetOf<Class<*>>()
    private val configurationHooks = mutableSetOf<Method>()
    private val launches = ThreadLocal<Launch?>()
    private var installed = false
    private var lastInstrumentation: Instrumentation? = null
    private val activityResources by lazy {
        ContextThemeWrapper::class.java.getDeclaredField("mResources").apply { isAccessible = true }
    }

    /** Core dispatch is installed at the end of host Application initialization, before a cold
     * system task can create a proxy. It is independent of user module scope. */
    @Synchronized fun install() {
        if (installed) return
        check(NativeBridge.ensureHiddenApiExemptions()) { "Hidden API initialization failed before Activity dispatch\n${NativeBridge.diagnostics()}" }
        val launch = Class.forName("android.app.ActivityThread").declaredMethods.filter {
            it.name == "performLaunchActivity" &&
            it.parameterTypes.firstOrNull()?.name == "android.app.ActivityThread\$ActivityClientRecord"
        }.singleOrNull() ?: error("Activity dispatch unsupported: performLaunchActivity signature unavailable")
        hook(launch) { chain ->
            check(launch.returnType == Activity::class.java) {
                "Activity dispatch unsupported: performLaunchActivity returns ${launch.returnType}"
            }
            val intent = Reflection.get(chain.args[0]!!, "intent") as Intent
            val proxy = intent.component?.className
            if (!ProxyActivity.isProxy(proxy)) return@hook chain.proceed()
            val request = prepareLaunch(proxy!!, intent)
            val customIndex = launch.parameterTypes.indexOf(Intent::class.java)
            if (customIndex >= 0) {
                (chain.args[customIndex] as? Intent)?.let { custom ->
                    request.hasCustomIntent = true
                    request.customIntent = ActivityProxyRegistry.restoreCustomIntent(request.resolved, custom)
                }
            }
            val previous = launches.get()
            launches.set(request)
            try {
                observeCurrent("launch")
                val result = chain.proceed()
                check(result is Activity && result === request.created && binding(result)?.created == true) {
                    "ACTIVITY_DISPATCH_INCOMPLETE target=${request.target} proxy=$proxy"
                }
                result
            } catch (failure: Throwable) {
                request.created?.let { release(it) }
                diagnostic { RuntimeLog.error("ACTIVITY_LAUNCH_FAILED target=${request.target}", failure) }
                throw failure
            } finally {
                if (previous == null) launches.remove() else launches.set(previous)
            }
        }
        // attachBaseContext can replace Instrumentation again before onCreate.
        val attaches = Activity::class.java.declaredMethods.filter {
            it.name == "attach" && it.parameterTypes.contains(Instrumentation::class.java)
        }
        check(attaches.isNotEmpty()) { "Activity dispatch unsupported: Activity.attach unavailable" }
        attaches.forEach { method -> hook(method) { chain ->
            val activity = chain.thisObject as Activity
            if (binding(activity) == null) return@hook chain.proceed()
            try {
                val result = chain.proceed()
                observeCurrent("activity-attached")
                result
            } catch (failure: Throwable) { release(activity); throw failure }
        } }
        adapt(Instrumentation::class.java)
        observeCurrent("install")
        installed = true
    }

    internal fun prepareLaunch(proxy: String, intent: Intent): Launch {
        val envelope = ActivityProxyRegistry.readEnvelope(proxy, intent)
        ActivityProxyRegistry.checkBeforePreparation(envelope)
        ActivityProxyRegistry.withRestoration(envelope) {
            GuestRuntime.prepare(envelope.packageName, envelope.purpose, envelope.entry, envelope.process)
        }
        return Launch(ActivityProxyRegistry.validateCurrent(envelope))
    }

    fun callApplicationOnCreate(application: Application) {
        observeCurrent("application-onCreate-before").callApplicationOnCreate(application)
        observeCurrent("application-onCreate-after")
    }

    fun observeCurrent(stage: String): Instrumentation {
        val current = Reflection.get(Reflection.thread(), "mInstrumentation") as Instrumentation
        adapt(current.javaClass)
        if (lastInstrumentation !== current || stage == "launch") {
            diagnostic { RuntimeLog.line("INSTRUMENTATION_DISPATCH stage=$stage class=${current.javaClass.name}") }
            lastInstrumentation = current
        }
        return current
    }

    @Synchronized internal fun adapt(type: Class<out Instrumentation>) {
        if (type in adaptedTypes) return
        var owner: Class<*>? = type
        while (owner != null && Instrumentation::class.java.isAssignableFrom(owner)) {
            owner.declaredMethods.filter { !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers) }.forEach { method ->
                if (method.name == "newActivity" && method.parameterTypes.contentEquals(arrayOf(ClassLoader::class.java, String::class.java, Intent::class.java))) {
                    hook(method, ::instantiate)
                } else if (method.name.startsWith("callActivityOn") && method.parameterTypes.firstOrNull() == Activity::class.java) {
                    hook(method, ::lifecycle)
                } else if (method.name in setOf("execStartActivity", "execStartActivities", "execStartActivityAsCaller", "execStartActivityAsUser", "execStartActivitiesAsUser") &&
                    method.parameterTypes.any { it == Intent::class.java || it == Array<Intent>::class.java }) {
                    hook(method, ::startActivity)
                }
            }
            owner = owner.superclass
        }
        adaptedTypes.add(type)
    }

    private fun startActivity(chain: XposedInterface.Chain): Any? {
        if (GuestProcesses.currentIdentityOrNull() == null) return chain.proceed()
        val args = chain.args.toTypedArray()
        val parameters = (chain.executable as Method).parameterTypes
        for (index in args.indices) {
            if (parameters[index] == Intent::class.java && args[index] is Intent) {
                args[index] = GuestRuntime.routeActivity(args[index] as Intent)
            } else if (parameters[index] == Array<Intent>::class.java && args[index] != null) {
                val source = args[index] as Array<*>
                args[index] = source.map { value -> if (value == null) null else GuestRuntime.routeActivity(value as Intent) }.toTypedArray()
            }
        }
        // Nested SDK delegates are idempotent: an existing envelope is validated, never allocated
        // again. Do not suppress a distinct reentrant start issued from an SDK callback.
        return chain.proceed(args)
    }

    private fun instantiate(chain: XposedInterface.Chain): Any? {
        val className = chain.args[1] as String
        val pending = launches.get()
        // Nested SDK delegates execute untouched with the converted name.
        if (pending?.creating == true) return chain.proceed()
        if (!ProxyActivity.isProxy(className)) return chain.proceed()
        val request = pending ?: prepareLaunch(className, chain.args[2] as Intent)
        check(className == request.proxy) { "Activity proxy changed within launch" }
        val previous = launches.get()
        launches.set(request)
        request.creating = true
        try {
            val args = chain.args.toTypedArray()
            args[0] = GuestRuntime.loader
            args[1] = request.target
            args[2] = request.original.apply { setExtrasClassLoader(GuestRuntime.loader) }
            diagnostic { RuntimeLog.line("ACTIVITY_INSTANTIATE declared=${request.info.name} actual=${request.target} proxy=$className instrumentation=${chain.thisObject?.javaClass?.name}") }
            val activity = chain.proceed(args) as? Activity ?: error("Activity factory returned no Activity: ${request.target}")
            requireTarget(activity.javaClass, request.target)
            ActivityProxyRegistry.requireOriginalTarget(request.original,
                ComponentName(request.resolved.envelope.packageName, request.resolved.envelope.component))
            // ActivityThread attaches its original envelope after this call. Carry SDK edits in
            // the nested guest Intent, without changing the system proxy component/token.
            request.envelope.putExtra(GuestRuntime.ORIGINAL, Intent(request.original))
            synchronized(bindings) {
                check(!bindings.containsKey(activity)) { "Activity factory reused an existing instance" }
                bindings[activity] = Binding(request)
            }
            request.created = activity
            observeCurrent("activity-instantiated")
            diagnostic { RuntimeLog.line("ACTIVITY_INSTANCE target=${request.target} actual=${activity.javaClass.name} loader=${activity.javaClass.classLoader?.javaClass?.name} entry=${request.entry} process=${request.process}") }
            return activity
        } catch (failure: Throwable) {
            request.created?.let { release(it) }
            diagnostic { RuntimeLog.error("ACTIVITY_INSTANTIATE_FAILED target=${request.target}", failure) }
            throw failure
        } finally {
            request.creating = false
            if (previous == null) launches.remove() else launches.set(previous)
        }
    }

    internal fun requireTarget(actual: Class<*>, target: String) {
        check(!ProxyActivity.isProxy(actual.name) && generateSequence(actual) { it.superclass }.any { it.name == target }) {
            "Activity factory returned wrong target: expected=$target actual=${actual.name}"
        }
    }

    private fun lifecycle(chain: XposedInterface.Chain): Any? {
        val activity = chain.args[0] as Activity
        val binding = binding(activity) ?: return chain.proceed()
        val name = (chain.executable as Method).name
        if (!binding.callbacks.add(name)) return chain.proceed()
        val stage = if (name == "callActivityOnNewIntent") "NEW_INTENT"
            else name.removePrefix("callActivityOn").uppercase(java.util.Locale.ROOT)
        try {
            val args = chain.args.toTypedArray()
            if (name == "callActivityOnCreate") {
                check(!binding.created) { "Activity onCreate already completed: ${activity.javaClass.name}" }
                prepareActivity(activity, binding)
            }
            if (name == "callActivityOnNewIntent") {
                val index = args.indexOfFirst { it is Intent }
                check(index >= 0) { "Activity onNewIntent dispatch has no Intent" }
                val incoming = args[index] as Intent
                if (ProxyActivity.isProxy(incoming.component?.className)) {
                    val envelope = ActivityProxyRegistry.readEnvelope(binding.launch.proxy, incoming)
                    val resolved = ActivityProxyRegistry.validateCurrent(envelope)
                    ActivityProxyRegistry.requireSameActivity(binding.launch.resolved, resolved)
                    args[index] = restoreIntent(incoming, (chain.executable as Method).parameterTypes[index],
                        activity.javaClass.classLoader ?: GuestRuntime.loader)
                } else {
                    // A nested SDK delegate receives the already-unwrapped Intent. At this outer
                    // boundary a raw guest Intent has no proxy ownership proof and must be rejected.
                    error("Missing Activity proxy envelope for onNewIntent")
                }
            }
            args.filterIsInstance<Bundle>().forEach { it.classLoader = activity.javaClass.classLoader ?: GuestRuntime.loader }
            diagnostic { RuntimeLog.line("ACTIVITY_$stage begin class=${activity.javaClass.name} instance=${System.identityHashCode(activity)}") }
            val result = chain.proceed(args)
            if (name == "callActivityOnCreate") {
                binding.created = true
                finishActivitySetup(activity, binding)
                diagnostic { WindowDiagnostics.activityCreated(activity) }
            }
            observeCurrent("activity-$stage")
            diagnostic { RuntimeLog.line("ACTIVITY_$stage end class=${activity.javaClass.name} finishing=${activity.isFinishing} changingConfiguration=${activity.isChangingConfigurations}") }
            return result
        } catch (failure: Throwable) {
            if (name == "callActivityOnCreate") release(activity)
            diagnostic { RuntimeLog.error("ACTIVITY_$stage failed class=${activity.javaClass.name}", failure) }
            throw failure
        } finally {
            binding.callbacks.remove(name)
            if (name == "callActivityOnDestroy") release(activity)
        }
    }

    internal fun restoreIntent(intent: Intent, expected: Class<*>, loader: ClassLoader): Intent {
        val original = GuestRuntime.originalIntent(intent, loader)
        if (expected.isInstance(original)) return original
        // Preserve ReferrerIntent and the caller overload rather than erasing system argument types.
        check(expected.name == "com.android.internal.content.ReferrerIntent") { "Unsupported Intent dispatch type: ${expected.name}" }
        val constructor = expected.constructors.singleOrNull {
            it.parameterTypes.contentEquals(arrayOf(Intent::class.java, String::class.java, android.os.IBinder::class.java))
        }
        return if (constructor != null) constructor.newInstance(original, Reflection.get(intent, "mReferrer"),
            Reflection.get(intent, "mCallerToken")) as Intent
        else expected.getConstructor(Intent::class.java, String::class.java)
            .newInstance(original, Reflection.get(intent, "mReferrer")) as Intent
    }

    private fun prepareActivity(activity: Activity, binding: Binding) {
        if (binding.prepared) return
        val request = binding.launch
        ActivityProxyRegistry.validateCurrent(ActivityProxyRegistry.readEnvelope(request.proxy, request.envelope))
        check(request.process == GuestRuntime.processName) { "Activity logical process changed" }
        val info = GuestProcesses.activity(GuestRuntime.info, request.info.name)
        GuestProcesses.requireLocal(info, request.process)
        AutofillIdentity.bind(activity, activity.componentName)
        val activityContext = GuestActivityContext(activity.baseContext, activity.javaClass.classLoader ?: GuestRuntime.loader)
        Reflection.set(activity, "mBase", activityContext)
        Reflection.set(activity, "mApplication", GuestRuntime.application)
        bindResources(activity, activityContext.resources)
        Reflection.set(activity, "mTheme", null)
        Reflection.set(activity, "mActivityInfo", info)
        Reflection.set(activity, "mComponent", ComponentName(info.packageName, info.name))
        activity.requestedOrientation = info.screenOrientation
        activity.window.setSoftInputMode(info.softInputMode)
        activity.intent = if (request.hasCustomIntent) checkNotNull(request.customIntent).apply {
            setExtrasClassLoader(activity.javaClass.classLoader ?: GuestRuntime.loader)
        } else GuestRuntime.originalIntent(activity.intent, activity.javaClass.classLoader ?: GuestRuntime.loader)
        activity.setTheme(GuestContext.selectTheme(info.themeResource, GuestRuntime.info.applicationInfo!!.targetSdkVersion))
        installConfigurationHook(activity)
        binding.prepared = true
        diagnostic { RuntimeLog.line("ACTIVITY_CREATE ${info.name}") }
    }
    /**
     * Deferred until the guest's onCreate ran. Reading decorView before it installs the platform
     * ActionBar first, so a Unity activity's requestWindowFeature(FEATURE_NO_TITLE) can no longer
     * remove it and a stray title bar covers the top of the game.
     */
    private fun finishActivitySetup(activity: Activity, binding: Binding) {
        val info = binding.launch.info
        val decor = activity.window.decorView
        val observer = decor.viewTreeObserver
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused -> diagnostic {
            (activity.baseContext as? GuestActivityContext)?.syncResources()
            RuntimeLog.line("ACTIVITY_WINDOW ${info.name} focus=$focused requested=${activity.requestedOrientation} orientation=${activity.resources.configuration.orientation} softInput=${activity.window.attributes.softInputMode}")
        } }
        binding.cleanup = { WindowDiagnostics.removeFocusObservers(decor, observer, focus) }
        diagnostic { observer.addOnWindowFocusChangeListener(focus); WindowDiagnostics.track(activity) }
    }

    private fun binding(activity: Activity): Binding? = synchronized(bindings) { bindings[activity] }
    internal fun contains(activity: Activity): Boolean = binding(activity) != null
    private fun release(activity: Activity) {
        val binding = synchronized(bindings) { bindings.remove(activity) }
        if (binding == null) return
        (activity.baseContext as? GuestActivityContext)?.let { owner ->
            runCatching { GuestBroadcasts.clearContext(owner) }.onFailure {
                diagnostic { RuntimeLog.error("ACTIVITY_RECEIVER_CLEANUP_FAILED", it) }
            }
        }
        diagnostic { binding.cleanup?.invoke() }
        diagnostic { WindowDiagnostics.untrack(activity) }
        diagnostic { RuntimeLog.line("ACTIVITY_RELEASE class=${activity.javaClass.name}") }
    }
    fun clearActivities() {
        val activities = synchronized(bindings) { bindings.keys.toList() }
        activities.forEach { release(it) }
    }
    internal fun bindResources(activity: Activity, resources: Resources) {
        // getAssets reads the platform cache directly; AppCompat has a separate field of this name.
        activityResources.set(activity, resources)
    }
    private fun installConfigurationHook(activity: Activity) {
        val method = activity.javaClass.getMethod("onConfigurationChanged", android.content.res.Configuration::class.java)
        synchronized(configurationHooks) {
            if (method in configurationHooks) return
            hook(method) { chain ->
                val target = chain.thisObject as? Activity
                val base = target?.takeIf { contains(it) }?.baseContext as? GuestActivityContext
                if (base != null) bindResources(target!!, base.resources)
                chain.proceed()
            }
            configurationHooks.add(method)
        }
    }
    @Synchronized private fun hook(method: Method, action: (XposedInterface.Chain) -> Any?) {
        if (method in methods) return
        HookEngine.builder(method, this).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(action)
        methods.add(method)
    }
    private inline fun diagnostic(action: () -> Unit) { runCatching(action) }
}
