package dev.kuangjia.container.runtime

import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.IdentityHashMap

/** Guest OkHttp observation only. Never changes a request, response or original exception. */
internal object GuestHttpObserver {
    private const val CALL = "okhttp3.RealCall"

    internal fun methods(type: Class<*>,loader: ClassLoader): List<Method> {
        if(type.name!=CALL || type.classLoader!==loader) return emptyList()
        return type.declaredMethods.filter { method ->
            if(java.lang.reflect.Modifier.isAbstract(method.modifiers) ||
                java.lang.reflect.Modifier.isStatic(method.modifiers)) false
            else when(method.name) {
                "execute" -> method.parameterCount==0 && method.returnType.name=="okhttp3.Response" &&
                    method.returnType.classLoader===loader
                "enqueue" -> method.returnType==Void.TYPE && method.parameterTypes.let { args ->
                    args.size==1 && args[0].name=="okhttp3.Callback" && args[0].classLoader===loader
                }
                else -> false
            }
        }
    }
    fun install(loader: ClassLoader) {
        var observed=0
        val observer=Observer()
        runCatching {
            val type=Class.forName(CALL,false,loader)
            methods(type,loader).forEach { method ->
                runCatching { hook(method,observer); observed++ }.onFailure { failure ->
                    runCatching { RuntimeLog.line("GUEST_HTTP_OBSERVER_UNAVAILABLE operation=${method.name} error=${failure.javaClass.name}") }
                }
            }
        }.onFailure { failure ->
            runCatching { RuntimeLog.line("GUEST_HTTP_OBSERVER_UNAVAILABLE error=${failure.javaClass.name}") }
        }
        runCatching { RuntimeLog.line("GUEST_HTTP_OBSERVER hooks=$observed api=okhttp-only scope=guest-call internalChainHooks=false bounded=true asynchronous=submission-only coverage=${if(observed==0) "unavailable" else "call-boundary"}") }
    }

    private fun hook(method: Method,observer: Observer) {
        HookEngine.builder(method, this).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
            .intercept { chain -> observer.intercept(method.name,chain) }
    }

    internal class Observer(private val output: (String) -> Unit = RuntimeLog::line) {
        private val depth=ThreadLocal<Int>()
        private val failures=IdentityHashMap<Throwable,Boolean>()
        private val fingerprints=linkedSetOf<String>()
        private val responses=linkedSetOf<String>()

        fun intercept(operation: String,chain: XposedInterface.Chain): Any? {
            val nested=runCatching {
                val previous=depth.get() ?: 0
                depth.set(previous+1)
                previous
            }.getOrNull() ?: return chain.proceed()
            val host=if(nested==0) runCatching {
                NetworkDiagnostics.safeHost(hostOf(chain.thisObject))
            }.getOrDefault("unavailable") else "unavailable"
            try {
                val result=chain.proceed()
                if(nested==0) runCatching { response(operation,host,result) }
                return result
            } catch(failure: Throwable) {
                if(nested==0) runCatching { recordFailure(operation,host,failure) }
                throw failure
            } finally {
                runCatching { if(nested==0) depth.remove() else depth.set(nested) }
            }
        }
        private fun response(operation: String,host: String,result: Any?) {
            val status=if(operation=="enqueue") "submitted" else statusOf(result)
            val key="$operation|$host|$status"
            val first=synchronized(this) { responses.size<32 && responses.add(key) }
            if(first) output("GUEST_HTTP operation=$operation host=$host result=$status")
        }
        private fun recordFailure(operation: String,host: String,error: Throwable) {
            val type=error.javaClass.name
            val frames=error.stackTrace.take(12).joinToString("|") { frame(it) }
            val key="$host|$type|$frames"
            val first=synchronized(this) {
                if(failures.containsKey(error) || fingerprints.size>=12) false
                else {
                    if(failures.size<64) failures[error]=true
                    fingerprints.add(key)
                }
            }
            if(!first) return
            val causes=mutableListOf<String>()
            val visited=IdentityHashMap<Throwable,Boolean>()
            var current: Throwable?=error
            while(current!=null && causes.size<4 && visited.put(current,true)==null) {
                val item=current
                causes += "  cause=${item.javaClass.name} reason=${reason(item)}\n" +
                    item.stackTrace.take(if(causes.isEmpty()) 36 else 12).joinToString("\n") { "    at ${frame(it)}" }
                current=item.cause
            }
            output("GUEST_HTTP_FAILURE operation=$operation host=$host category=${NetworkDiagnostics.category(error)} " +
                "type=$type reason=${reason(error)}\n${causes.joinToString("\n")}")
        }
    }

    internal fun reason(error: Throwable): String {
        if(error !is IllegalStateException) return "UNCLASSIFIED"
        val message=error.message.orEmpty()
        return when {
            message=="Already Executed" -> "CALL_ALREADY_EXECUTED"
            message.contains("must call proceed() exactly once") -> "CHAIN_PROCEED_COUNT"
            message.contains("must retain the same host and port") -> "CHAIN_HOST_PORT_CHANGED"
            message.contains("returned a response with no body") -> "RESPONSE_BODY_MISSING"
            message.startsWith("interceptor ") && message.endsWith(" returned null") -> "NULL_INTERCEPTOR_RESPONSE"
            message=="Hook registration is not complete" -> "HOOK_BACKUP_NOT_READY"
            else -> "UNCLASSIFIED"
        }
    }
    private fun frame(value: StackTraceElement): String {
        fun identifier(text: String)=text.takeIf { it.length<=240 && it.all { c -> c.isLetterOrDigit() || c in ".$<>_-" } } ?: "unavailable"
        // Do not output filenames or arbitrary Throwable messages, which may contain URLs or input.
        return "${identifier(value.className)}.${identifier(value.methodName)}:${value.lineNumber}"
    }
    private fun hostOf(receiver: Any?): String? {
        val request=runCatching {
            receiver?.javaClass?.methods?.firstOrNull { it.name=="request" && it.parameterCount==0 }?.invoke(receiver)
        }.getOrNull()
        return runCatching {
            val url=request?.javaClass?.methods?.firstOrNull { it.name=="url" && it.parameterCount==0 }?.invoke(request)
            url?.javaClass?.methods?.firstOrNull { it.name=="host" && it.parameterCount==0 }?.invoke(url) as? String
        }.getOrNull()
    }
    private fun statusOf(result: Any?): Any = runCatching {
        val code=result?.javaClass?.methods?.firstOrNull { it.name=="code" && it.parameterCount==0 }?.invoke(result) as? Int
        code ?: "returned"
    }.getOrDefault("unavailable")
}
