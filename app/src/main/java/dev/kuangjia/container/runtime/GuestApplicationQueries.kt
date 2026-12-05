package dev.kuangjia.container.runtime

import android.app.Application
import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface.*
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/** One global Application query; never rewrites ActivityThread or an SDK-published instance. */
internal object GuestApplicationQueries {
    private var binding: Binding? = null

    @Synchronized fun install() {
        val identity=checkNotNull(GuestProcesses.currentIdentityOrNull()) { "Application query requires an active guest identity" }
        binding?.let { check(it.isBoundTo(identity)) { "Application query session cannot change" }; return }
        val next=Binding(identity,GuestRuntime.host,GuestRuntime::currentApplicationOrNull)
        next.install { hook ->
            val method=Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
            check(Modifier.isStatic(method.modifiers) && method.parameterCount==0 && method.returnType==Application::class.java) {
                "Unsupported current Application query signature"
            }
            HookEngine.builder(method,this).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(hook)
        }
        binding=next
    }

    @Synchronized fun clear() {
        val previous=binding
        binding=null
        previous?.close()
    }

    internal class Binding(private val identity: GuestProcesses.Identity,private val host: Application,
                           private val application: () -> Application?,
                           private val currentIdentity: () -> GuestProcesses.Identity? = GuestProcesses::currentIdentityOrNull,
                           private val output: (String) -> Unit = RuntimeLog::line) : AutoCloseable {
        @Volatile private var active=false
        private var attempted=false
        private var handle: HookHandle?=null
        private val observed=AtomicBoolean()
        private val unavailable=AtomicBoolean()

        fun isBoundTo(value: GuestProcesses.Identity): Boolean = active && identity===value

        fun install(register: (Hooker) -> HookHandle) {
            check(!attempted) { "Application query binding must not be installed twice" }
            attempted=true
            try {
                handle=register(Hooker { chain ->
                    val original=chain.proceed()
                    val guest=runCatching {
                        if(!active || currentIdentity()!==identity || original!==host) null
                        else application()?.takeIf { it!==host && active && currentIdentity()===identity }
                    }.getOrElse { failure ->
                        runCatching { if(unavailable.compareAndSet(false,true)) output("APPLICATION_QUERY_UNAVAILABLE error=${failure.javaClass.name}") }
                        null
                    }
                    if(guest==null) original else {
                        runCatching { if(observed.compareAndSet(false,true)) output("APPLICATION_QUERY_MAPPED package=${identity.packageName} instance=${guest.javaClass.name} original=host") }
                        guest
                    }
                })
                active=true
                runCatching { output("APPLICATION_QUERY_READY method=ActivityThread.currentApplication scope=current-guest instance=registered-only") }
            } catch(failure: Throwable) {
                try { close() } catch(cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        override fun close() {
            active=false
            val previous=handle
            handle=null
            previous?.unhook()
        }
    }
}
