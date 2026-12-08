package dev.kuangjia.container.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.security.NetworkSecurityPolicy
import dev.kuangjia.container.hook.HookEngine
import dev.kuangjia.container.hook.NativeBridge
import io.github.libxposed.api.XposedInterface.*
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** APK-owned cleartext rules; TLS providers, trust managers and the host manifest stay intact. */
internal object GuestNetworkPolicy {
    private var binding: Binding? = null
    internal enum class Query { ALL_HOSTS, HOST }

    // The existing JNI bootstrap must complete Hidden API setup before either reflection call.
    // This does not waive missing/OEM-changed APIs; those still fail the NETWORK_POLICY stage.
    @SuppressLint("BlockedPrivateApi")
    @Synchronized fun install(context: Context) {
        val identity = checkNotNull(GuestProcesses.currentIdentityOrNull()) { "Network policy requires an active guest session" }
        check(identity.packageName == context.packageName) { "Network policy context does not belong to the guest" }
        binding?.let { check(it.isBoundTo(identity)) { "Network policy session cannot change" }; return }
        val rules = Rules.read(context) // Eager XML validation before any target or module code executes.
        val policy = Class.forName("libcore.net.NetworkSecurityPolicy").getDeclaredMethod("getInstance").invoke(null)!!
        val originalAll = NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted
        val next = Binding(identity, policy, rules, GuestProcesses::currentIdentityOrNull)
        next.install { query, hook ->
            val parameters = if (query == Query.ALL_HOSTS) emptyArray() else arrayOf(String::class.java)
            val method = policy.javaClass.getMethod("isCleartextTrafficPermitted", *parameters)
            check(method.returnType == Boolean::class.javaPrimitiveType) { "Unsupported network policy method: $method" }
            HookEngine.builder(method, this).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(hook)
        }
        binding = next
        runCatching { RuntimeLog.line("NETWORK_POLICY_INSTALLED package=${identity.packageName} source=apk-manifest " +
            "originalAll=$originalAll guestAll=${rules.allHostsAllowed} perDomain=${rules.perDomain} tls=unchanged") }
    }

    @Synchronized fun clear() {
        val previous = binding
        binding = null
        previous?.close()
    }

    /** Android's parser owns defaults, nested domain precedence and XML validation. */
    internal class Rules private constructor(private val config: Any, private val global: Method,
                                              private val hostname: Method, val perDomain: Boolean) {
        val allHostsAllowed: Boolean = call(global, config) as Boolean
        fun allows(query: Query, host: String?): Boolean =
            if (query == Query.ALL_HOSTS) allHostsAllowed else call(hostname, config, host) as Boolean

        companion object {
            // Direct use by compiled regression fixtures still needs the Hidden API exemption.
            fun read(context: Context): Rules {
                check(NativeBridge.ensureHiddenApiExemptions()) { "Network rules require Hidden API exemption" }
                val config = call(applicationConfigMethod(), null, context, context.packageName)!!
                val type = config.javaClass
                return Rules(config, type.getMethod("isCleartextTrafficPermitted"),
                    type.getMethod("isCleartextTrafficPermitted", String::class.java),
                    call(type.getMethod("hasPerDomainConfigs"), config) as Boolean)
            }

            // Android 17 moved the entry point to ApplicationConfig; earlier releases expose it on
            // NetworkSecurityPolicy. Both resolve the guest through createPackageContext and
            // getApplicationInfo, which the container context already answers for the guest APK.
            // Rules.read checks the existing JNI Hidden API setup before resolving either entry.
            @SuppressLint("SoonBlockedPrivateApi")
            private fun applicationConfigMethod(): Method {
                val moved = try {
                    Class.forName("android.security.net.config.ApplicationConfig").getDeclaredMethod(
                        "createInstanceForPackage", Context::class.java, String::class.java)
                } catch (_: ClassNotFoundException) { null } catch (_: NoSuchMethodException) { null }
                return moved ?: NetworkSecurityPolicy::class.java.getDeclaredMethod(
                    "getApplicationConfigForPackage", Context::class.java, String::class.java)
            }
        }
    }

    internal class Binding(private val identity: GuestProcesses.Identity, private val policy: Any,
                           private val rules: Rules, private val currentIdentity: () -> GuestProcesses.Identity?,
                           private val diagnostic: (String) -> Unit = RuntimeLog::line) {
        @Volatile private var active = false
        private var attempted = false
        private val handles = mutableListOf<HookHandle>()
        private val observed = linkedSetOf<String>()
        private val fallbacks = linkedSetOf<String>()
        fun isBoundTo(value: GuestProcesses.Identity): Boolean = active && identity === value

        fun install(register: (Query, Hooker) -> HookHandle) {
            check(!attempted) { "Network policy binding must not be installed twice" }
            attempted = true
            try {
                for (query in Query.entries) handles += register(query, Hooker { chain ->
                    if (!active || currentIdentity() !== identity || chain.thisObject !== policy) return@Hooker chain.proceed()
                    val host = if (query == Query.HOST) chain.getArg(0) as String? else null
                    // A policy adapter is an observation of the guest's own manifest. If evaluating it
                    // fails (platform signature drift, unexpected host string, reflection error), the
                    // original platform answer is the only safe result: propagating here would abort
                    // every connection the guest makes, which is a far larger behaviour change than
                    // falling back to the unmodified platform policy.
                    val allowed = runCatching { rules.allows(query, host) }.getOrElse { failure ->
                        runCatching {
                            val key = if (query == Query.ALL_HOSTS) "all-hosts" else NetworkDiagnostics.safeHost(host)
                            if (synchronized(fallbacks) { fallbacks.size < 4 && fallbacks.add(key) })
                                diagnostic("NETWORK_POLICY_FALLBACK query=$query host=$key type=${failure.javaClass.name}")
                        }
                        return@Hooker chain.proceed()
                    }
                    runCatching {
                        val key = if (query == Query.ALL_HOSTS) "all-hosts" else NetworkDiagnostics.safeHost(host)
                        val first = synchronized(observed) { observed.size < 8 && observed.add(key) }
                        if (first) diagnostic("NETWORK_POLICY_QUERY query=$query host=$key permitted=$allowed")
                    }
                    allowed
                })
                active = true
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        fun close() {
            active = false
            val previous = handles.toList()
            handles.clear()
            var failure: Throwable? = null
            for (handle in previous.asReversed()) try { handle.unhook() } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
            synchronized(observed) { observed.clear() }
            synchronized(fallbacks) { fallbacks.clear() }
            failure?.let { throw it }
        }
    }

    private fun call(method: Method, receiver: Any?, vararg arguments: Any?): Any? =
        try { method.invoke(receiver, *arguments) }
        catch (failure: InvocationTargetException) { throw failure.targetException }
}
