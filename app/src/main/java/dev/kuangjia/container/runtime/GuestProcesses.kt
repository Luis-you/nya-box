package dev.kuangjia.container.runtime

import android.app.ActivityManager
import android.app.Application
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageInfo
import android.os.Parcel
import android.os.Process
import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface.*
import java.util.concurrent.ConcurrentHashMap

/** One logical identity for manifest routing, module callbacks and Java process queries. */
object GuestProcesses {
    internal data class Physical(val name: String, val pid: Int, val uid: Int, val hostPackageName: String)
    internal data class Identity(val packageName: String, val processName: String, val physical: Physical)
    @Volatile private var physical: Physical? = null
    @Volatile private var binding: QueryBinding? = null

    @Synchronized internal fun capturePhysical(hostPackage: String) {
        if (physical != null) return
        val name = Application.getProcessName()
        check(name == "$hostPackage:guest") { "Process queries may only be adapted in the guest process: $name" }
        physical = Physical(name, Process.myPid(), Process.myUid(), hostPackage)
    }

    val physicalProcessName: String get() = checkNotNull(physical) { "Physical process identity not captured" }.name
    internal fun currentIdentityOrNull(): Identity? = binding?.takeIf { it.active }?.identity
    val currentProcessName: String get() = checkNotNull(currentIdentityOrNull()) { "Guest process identity is not active" }.processName

    @Synchronized internal fun activate(packageName: String, processName: String) {
        val identity = Identity(packageName, processName, checkNotNull(physical) { "Physical process identity not captured" })
        binding?.let { check(it.active && it.identity == identity) { "Guest process identity cannot change within a session" }; return }
        val next = QueryBinding(identity)
        next.install { api, hooker ->
            val method = when (api) {
                "Application.getProcessName" -> Application::class.java.getDeclaredMethod("getProcessName")
                "ActivityThread.currentProcessName" -> Class.forName("android.app.ActivityThread").getDeclaredMethod("currentProcessName")
                "ActivityManager.getRunningAppProcesses" -> ActivityManager::class.java.getDeclaredMethod("getRunningAppProcesses")
                else -> error("Unknown process query: $api")
            }
            HookEngine.builder(method, this).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(hooker)
        }
        binding = next
    }

    @Synchronized internal fun clearQueries() {
        val previous = binding
        binding = null
        previous?.close()
    }

    /** Session lifetime is independent of native hook backups; inactive callbacks always proceed. */
    internal class QueryBinding(val identity: Identity, private val diagnostic: (String) -> Unit = RuntimeLog::line) {
        @Volatile var active = false; private set
        private val handles = mutableListOf<HookHandle>()
        private val observed = ConcurrentHashMap.newKeySet<String>()
        private var attempted = false

        fun install(register: (String, Hooker) -> HookHandle) {
            check(!attempted) { "Process query binding must not be installed twice" }
            attempted = true
            try {
                for (api in arrayOf("Application.getProcessName", "ActivityThread.currentProcessName")) {
                    handles += register(api, Hooker { chain ->
                        if (!active) chain.proceed() else {
                            observe(api) { "physical=${identity.physical.name} logical=${identity.processName}" }
                            identity.processName
                        }
                    })
                }
                val api = "ActivityManager.getRunningAppProcesses"
                handles += register(api, Hooker { chain ->
                    // The system owns/cache-shares these records. Never mutate the original result.
                    val raw = chain.proceed()
                    if (!active) raw else {
                        @Suppress("UNCHECKED_CAST")
                        val processes = raw as List<ActivityManager.RunningAppProcessInfo>?
                        val result = snapshot(processes, identity)
                        observe(api) { "result=${if (processes == null) "null" else if (processes.any { matches(it, identity) }) "mapped-current" else "current-missing"} physical=${identity.physical.name} logical=${identity.processName}" }
                        result
                    }
                })
                active = true
                runCatching { diagnostic("PROCESS_QUERY_POLICY package=${identity.packageName} logical=${identity.processName} physical=${identity.physical.name} pid=${identity.physical.pid} uid=${identity.physical.uid} javaQueriesOnly=true") }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        private fun observe(api: String, detail: () -> String) {
            runCatching { if (observed.add(api)) diagnostic("PROCESS_QUERY api=$api ${detail()}") }
        }

        fun close() {
            active = false
            var failure: Throwable? = null
            val installed = handles.toList()
            handles.clear()
            for (handle in installed.asReversed()) try { handle.unhook() } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
            observed.clear()
            failure?.let { throw it }
        }
    }

    private fun matches(record: ActivityManager.RunningAppProcessInfo, identity: Identity) =
        record.pid == identity.physical.pid && record.uid == identity.physical.uid

    internal fun snapshot(source: List<ActivityManager.RunningAppProcessInfo>?, identity: Identity): List<ActivityManager.RunningAppProcessInfo>? =
        source?.map { record ->
            val parcel = Parcel.obtain()
            try {
                record.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                ActivityManager.RunningAppProcessInfo.CREATOR.createFromParcel(parcel).apply {
                    if (matches(record, identity)) {
                        processName = identity.processName
                        pkgList = arrayOf(identity.packageName)
                    }
                }
            } finally { parcel.recycle() }
        }

    private fun normalize(value: String?, packageName: String, fallback: String): String =
        when { value.isNullOrEmpty() -> fallback; value.startsWith(":") -> packageName + value; else -> value }

    @JvmStatic fun application(info: ApplicationInfo): String = normalize(info.processName, info.packageName, info.packageName)
    @JvmStatic fun component(info: ComponentInfo): String = normalize(info.processName, info.packageName, application(info.applicationInfo))
    @JvmStatic fun isLocal(info: ComponentInfo, current: String): Boolean = component(info) == current
    @JvmStatic fun requireLocal(info: ComponentInfo, current: String) {
        check(isLocal(info, current)) {
            "Cross-process guest component is not supported: ${info.packageName}/${info.name} declared=${component(info)} current=$current"
        }
    }

    /** The alias keeps its identity/metadata; its implementation and process come from the target. */
    @JvmStatic fun activity(info: PackageInfo, name: String): ActivityInfo {
        val declared = dev.kuangjia.container.store.ActivityDeclarations.resolve(info.activities.orEmpty(), info.packageName, name)
            ?: error("Unknown guest activity: ${info.packageName}/$name")
        val target = declared.targetActivity?.let { targetName ->
            dev.kuangjia.container.store.ActivityDeclarations.resolve(info.activities.orEmpty(), info.packageName, targetName)
                ?.takeIf { it.targetActivity == null }
                ?: error("Missing activity-alias target: $targetName")
        } ?: declared
        return ActivityInfo(declared).apply { processName = component(target) }
    }

    @JvmStatic fun initial(info: PackageInfo, entry: String?): String =
        if (entry == null) application(info.applicationInfo!!) else component(activity(info, entry))
}
