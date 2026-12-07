package dev.kuangjia.container.runtime

import android.annotation.SuppressLint
import android.os.Build
import java.lang.reflect.Method
import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface.*
import java.util.concurrent.atomic.AtomicBoolean

/** Adapt caller identity at the concrete Binder proxy, after any SDK service wrappers. */
internal object NotificationQueries {
    private const val PROXY = "android.app.INotificationManager\$Stub\$Proxy"
    private const val METHOD = "areNotificationsEnabled"
    private var binding: Binding? = null

    // Android 17 removed this Binder transaction. NotificationManager now checks
    // POST_NOTIFICATIONS through Context.checkSelfPermission; GuestContext already delegates
    // that check to the host Context, so no package-identity hook is needed on that path.
    @SuppressLint("SoonBlockedPrivateApi")
    internal fun legacyQueryMethod(sdk: Int, proxy: () -> Class<*> = { Class.forName(PROXY) }): Method? {
        if (sdk >= 37) return null
        return proxy().getDeclaredMethod(METHOD, String::class.java).also { method ->
            check(method.returnType == Boolean::class.javaPrimitiveType) { "Unsupported notification query signature: $method" }
        }
    }

    @Synchronized fun install() {
        val identity = checkNotNull(GuestProcesses.currentIdentityOrNull()) { "Notification query requires an active guest identity" }
        binding?.let { check(it.isBoundTo(identity)) { "Notification query session cannot change" }; return }
        val method = legacyQueryMethod(Build.VERSION.SDK_INT) ?: return
        val next = Binding(identity, GuestProcesses::currentIdentityOrNull)
        next.install { hook ->
            HookEngine.builder(method, this).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(hook)
        }
        binding = next
    }

    @Synchronized fun clear() {
        val previous = binding
        binding = null
        previous?.close()
    }

    internal class Binding(
        private val identity: GuestProcesses.Identity,
        private val currentIdentity: () -> GuestProcesses.Identity?,
        private val diagnostic: (String, Throwable?) -> Unit = { message, failure ->
            if (failure == null) RuntimeLog.line(message) else RuntimeLog.error(message, failure)
        }
    ) {
        @Volatile private var active = false
        private var attempted = false
        private var handle: HookHandle? = null
        private val observed = AtomicBoolean()

        fun isBoundTo(value: GuestProcesses.Identity): Boolean = active && identity === value

        fun install(register: (Hooker) -> HookHandle) {
            check(!attempted) { "Notification query binding must not be installed twice" }
            attempted = true
            try {
                handle = register(Hooker { chain ->
                    // Identity is shared with GuestProcesses, not inferred from the caller's class loader.
                    if (!active || currentIdentity() !== identity) return@Hooker chain.proceed()
                    val originalPackage = chain.getArg(0)
                    val mapped = originalPackage == identity.packageName
                    val arguments = if (mapped) chain.args.toTypedArray().also {
                        it[0] = identity.physical.hostPackageName
                    } else null
                    val first = observed.compareAndSet(false, true)
                    if (first) observe {
                        diagnostic("NOTIFICATION_QUERY begin method=$METHOD original=$originalPackage " +
                            "system=${if (mapped) identity.physical.hostPackageName else originalPackage} mapped=$mapped " +
                            "pid=${identity.physical.pid} uid=${identity.physical.uid}", null)
                    }
                    try {
                        val result = if (arguments == null) chain.proceed() else chain.proceed(arguments)
                        if (first) observe { diagnostic("NOTIFICATION_QUERY end method=$METHOD enabled=$result", null) }
                        result
                    } catch (failure: Throwable) {
                        if (first) observe { diagnostic("NOTIFICATION_QUERY failed method=$METHOD", failure) }
                        throw failure
                    }
                })
                active = true
                observe { diagnostic("NOTIFICATION_QUERY_POLICY method=$PROXY.$METHOD package=${identity.packageName} " +
                    "host=${identity.physical.hostPackageName} result=system-state", null) }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        private inline fun observe(action: () -> Unit) { runCatching(action) }

        fun close() {
            active = false
            val previous = handle
            handle = null
            previous?.unhook()
        }
    }
}
