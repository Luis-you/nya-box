package dev.kuangjia.container.runtime

import android.os.Parcel
import android.os.Process
import android.view.WindowManager
import dev.kuangjia.container.hook.HookEngine
import dev.kuangjia.container.hook.NativeBridge
import io.github.libxposed.api.XposedInterface.*
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** Map the current guest's window attribution at the concrete Binder proxy. */
internal object GuestWindowIdentity {
    private const val PROXY = "android.view.IWindowSession\$Stub\$Proxy"
    internal val operations = setOf("addToDisplay", "addToDisplayAsUser",
        "addToDisplayWithoutInputChannel", "relayout", "relayoutAsync", "relayout2", "relayoutAsync2")
    private var binding: Binding? = null

    internal data class Signature(val name: String, val count: Int, val attributes: Int, val user: Int?)

    /** AIDL has an optional legacy sequence before attrs; newer out parameters vary by release. */
    internal fun signature(name: String, parameters: List<String>, result: String,
                           isStatic: Boolean = false): Signature? {
        if (name !in operations) return null
        val attrs = WindowManager.LayoutParams::class.java.name
        val index = parameters.indexOf(attrs)
        val integers = when (name) {
            "addToDisplayAsUser" -> 3 // visibility, display, user
            "relayout", "relayoutAsync", "relayout2", "relayoutAsync2" -> 4 // width, height, visibility, flags
            else -> 2 // visibility, display
        }
        require(!isStatic && parameters.firstOrNull() == "android.view.IWindow" &&
            parameters.count { it == attrs } == 1 &&
            (index == 1 || (index == 2 && parameters[1] == "int")) &&
            parameters.size > index + integers &&
            (1..integers).all { parameters[index + it] == "int" } &&
            result == if (name == "relayoutAsync" || name == "relayoutAsync2") "void" else "int") {
            "Unsupported window session signature: $name($parameters):$result"
        }
        return Signature(name, parameters.size, index, if (name == "addToDisplayAsUser") index + 3 else null)
    }

    @Synchronized fun install() {
        check(NativeBridge.ensureHiddenApiExemptions()) { "Window identity requires Hidden API access" }
        val identity = checkNotNull(GuestProcesses.currentIdentityOrNull()) { "Window identity requires an active guest" }
        check(identity.physical.pid == Process.myPid() && identity.physical.uid == Process.myUid()) {
            "Window identity does not belong to this process"
        }
        binding?.let { check(it.isBoundTo(identity)) { "Window identity session cannot change" }; return }
        val methods = Class.forName(PROXY).declaredMethods.filter { it.name in operations }.sortedBy { it.name }
        val signatures = methods.map { method ->
            checkNotNull(signature(method.name, method.parameterTypes.map { it.name }, method.returnType.name,
                Modifier.isStatic(method.modifiers)))
        }
        check(signatures.map { it.name }.distinct().size == signatures.size &&
            signatures.any { it.name == "addToDisplay" || it.name == "addToDisplayAsUser" } &&
            signatures.any { it.name == "relayout" || it.name == "relayout2" }) { "Window session add/relayout endpoints are missing or ambiguous" }
        val next = Binding(identity, GuestProcesses::currentIdentityOrNull)
        next.install(signatures) { endpoint, hook ->
            HookEngine.builder(methods.single { it.name == endpoint.name }, this)
                .setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(hook)
        }
        binding = next
    }

    @Synchronized fun clear() {
        val previous = binding
        previous?.invalidate()
        binding = null
        previous?.close()
    }

    /** Preserve exactly the platform's wire fields, including OEM additions and Binder tokens. */
    internal fun copyForBinder(source: WindowManager.LayoutParams): WindowManager.LayoutParams {
        val parcel = Parcel.obtain()
        return try {
            source.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            WindowManager.LayoutParams.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
    }

    internal class Binding(private val identity: GuestProcesses.Identity,
                           private val currentIdentity: () -> GuestProcesses.Identity?,
                           private val diagnostic: (String) -> Unit = RuntimeLog::line,
                           private val copy: (WindowManager.LayoutParams) -> WindowManager.LayoutParams = ::copyForBinder) : AutoCloseable {
        @Volatile private var active = false
        private var attempted = false
        private val handles = mutableListOf<HookHandle>()
        private val observed = ConcurrentHashMap.newKeySet<String>()

        fun isBoundTo(value: GuestProcesses.Identity) = active && identity === value
        fun invalidate() { active = false }
        private fun current(): Boolean = active && currentIdentity() === identity &&
            identity.physical.pid == Process.myPid() && identity.physical.uid == Process.myUid()

        fun install(signatures: List<Signature>, register: (Signature, Hooker) -> HookHandle) {
            check(!attempted) { "Window identity must not be installed twice" }
            attempted = true
            try {
                for (endpoint in signatures) handles += register(endpoint, Hooker { chain ->
                    val replacement = try {
                        if (!current()) null else {
                            val args = chain.args
                            val source = args.getOrNull(endpoint.attributes) as? WindowManager.LayoutParams
                            if (args.size != endpoint.count || source?.packageName != identity.packageName ||
                                (endpoint.user != null && args.getOrNull(endpoint.user) != identity.physical.uid / 100000)) null
                            else args.toTypedArray().also { values ->
                                values[endpoint.attributes] = copy(checkNotNull(source)).apply {
                                    packageName = identity.physical.hostPackageName
                                }
                            }
                        }
                    } catch (failure: Throwable) {
                        observe(endpoint.name, "unavailable", "error=${failure.javaClass.name}")
                        null
                    }
                    if (replacement == null) chain.proceed() else {
                        observe(endpoint.name, "prepared", "package=${identity.packageName} host=${identity.physical.hostPackageName}")
                        // Logging and mapping never enclose proceed: original results/exceptions pass once.
                        val stillCurrent = runCatching { current() }.getOrDefault(false)
                        if (stillCurrent) chain.proceed(replacement) else chain.proceed()
                    }
                })
                active = true
                runCatching { diagnostic("WINDOW_IDENTITY_READY package=${identity.packageName} methods=${signatures.joinToString(",") { it.name }}") }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        private fun observe(method: String, state: String, detail: String) {
            runCatching { if (observed.add("$method:$state")) diagnostic("WINDOW_IDENTITY_REQUEST method=$method state=$state $detail") }
        }

        override fun close() {
            invalidate()
            val installed = handles.toList()
            handles.clear()
            var failure: Throwable? = null
            for (handle in installed.asReversed()) try { handle.unhook() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
            failure?.let { throw it }
        }
    }
}
