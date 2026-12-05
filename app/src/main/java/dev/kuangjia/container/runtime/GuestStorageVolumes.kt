package dev.kuangjia.container.runtime

import android.os.Environment
import android.os.Process
import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface.*
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** Volume properties for the guest's existing virtual external tree, without moving its files. */
internal object GuestStorageVolumes {
    internal val queries = listOf("isExternalStorageRemovable", "isExternalStorageEmulated", "getExternalStorageState")
    private var binding: Binding? = null

    @Synchronized fun install(dataDir: File) {
        val identity = checkNotNull(GuestProcesses.currentIdentityOrNull()) { "Storage volumes require an active guest" }
        check(identity.physical.pid == Process.myPid() && identity.physical.uid == Process.myUid()) {
            "Storage volume identity does not belong to this process"
        }
        binding?.let { check(it.isBoundTo(identity)) { "Storage volume session cannot change" }; return }
        val next = Binding(identity, Roots(dataDir, primaryExternalRoot()), GuestProcesses::currentIdentityOrNull)
        next.install { api, hook ->
            val method = Environment::class.java.getDeclaredMethod(api, File::class.java)
            val result = if (api == "getExternalStorageState") String::class.java else Boolean::class.javaPrimitiveType
            check(Modifier.isStatic(method.modifiers) && method.returnType == result) {
                "Unsupported storage volume query: $method"
            }
            HookEngine.builder(method, this).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(hook)
        }
        binding = next
    }

    // These are precisely the legacy File-based Environment APIs. Capture their real current-user
    // primary root once; do not change Context paths, platform globals or the guest's resource data.
    @Suppress("DEPRECATION")
    private fun primaryExternalRoot(): File = Environment.getExternalStorageDirectory()

    @Synchronized fun clear() {
        val previous = binding
        previous?.invalidate()
        binding = null
        previous?.close()
    }

    internal class Roots(private val dataDir: File, primaryExternalRoot: File) {
        private val guestRoot = dataDir.canonicalFile
        private val externalDir = File(dataDir, "external")
        private val externalRoot = externalDir.canonicalFile
        private val primaryRoot = primaryExternalRoot.canonicalFile

        init {
            require(externalRoot != guestRoot && externalRoot.toPath().startsWith(guestRoot.toPath())) {
                "Guest external tree is outside its data directory"
            }
            require(!primaryRoot.toPath().startsWith(externalRoot.toPath())) {
                "Primary external volume cannot be the virtual guest tree"
            }
        }

        /** No existence or directory creation is required for a volume-property query. */
        fun project(file: File): File? {
            // Recheck the anchors so a replaced directory or new symlink cannot widen this session.
            val currentExternalRoot = externalDir.canonicalFile
            if (dataDir.canonicalFile != guestRoot || currentExternalRoot != externalRoot ||
                currentExternalRoot == guestRoot || !currentExternalRoot.toPath().startsWith(guestRoot.toPath())) return null
            val path = file.canonicalFile.toPath()
            return primaryRoot.takeIf { path.startsWith(externalRoot.toPath()) }
        }
    }

    internal class Binding(private val identity: GuestProcesses.Identity, private val roots: Roots,
                           private val currentIdentity: () -> GuestProcesses.Identity?,
                           private val diagnostic: (String) -> Unit = RuntimeLog::line) : AutoCloseable {
        @Volatile private var active = false
        private var attempted = false
        private val handles = mutableListOf<HookHandle>()
        private val observed = ConcurrentHashMap.newKeySet<String>()

        fun isBoundTo(value: GuestProcesses.Identity) = active && identity === value
        fun invalidate() { active = false }

        fun install(register: (String, Hooker) -> HookHandle) {
            check(!attempted) { "Storage volume binding must not be installed twice" }
            attempted = true
            try {
                for (api in queries) handles += register(api, Hooker { chain ->
                    val replacement = try {
                        if (!active || currentIdentity() !== identity) null
                        else {
                            val arguments = chain.args
                            val file = arguments.singleOrNull() as? File
                            val projected = file?.let(roots::project)
                            if (projected == null || !active || currentIdentity() !== identity) null
                            else arguments.toTypedArray().also { it[0] = projected }
                        }
                    } catch (failure: Throwable) {
                        observe(api, "unavailable type=${failure.javaClass.name}")
                        null
                    }
                    if (replacement == null) chain.proceed() else {
                        observe(api, "mapped package=${identity.packageName} source=guest-external target=primary-volume")
                        // A failed diagnostic must not execute the platform method twice. Recheck
                        // session validity after observation, then keep the platform result/throwable.
                        val stillBound = try { active && currentIdentity() === identity } catch (_: Throwable) { false }
                        if (stillBound) chain.proceed(replacement) else chain.proceed()
                    }
                })
                active = true
                runCatching { diagnostic("STORAGE_VOLUME_READY package=${identity.packageName} fileQueries=3 scope=guest-external") }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        private fun observe(api: String, detail: String) {
            runCatching { if (observed.add(api)) diagnostic("STORAGE_VOLUME_QUERY method=$api $detail") }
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
