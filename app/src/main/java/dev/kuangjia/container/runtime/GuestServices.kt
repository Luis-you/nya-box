package dev.kuangjia.container.runtime

import android.app.Notification
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Method

/** Manifest resolution, system component selection and real Service ownership. */
internal object GuestServices {
    private const val ACTION_PREFIX = "dev.kuangjia.SERVICE."
    private const val SESSION = "dev.kuangjia.service.session.v1"
    private const val APK = "dev.kuangjia.service.apk"
    private const val RESOLVED_TYPE = "dev.kuangjia.service.resolvedType"

    class Request(val target: ComponentName, val envelope: Intent, val dataSync: Boolean)
    private class Target(val component: ComponentName, val info: ServiceInfo, val dataSync: Boolean, val resolvedType: String?)
    class Delivery(val session: DownloadRuntime.Session, val component: ComponentName, val info: ServiceInfo,
                   val original: Intent, val dataSync: Boolean)
    class Record(val identity: GuestProcesses.Identity, val component: ComponentName, val info: ServiceInfo,
                 val proxy: Service, val token: IBinder, val target: Service, val dataSync: Boolean) {
        val systemComponent = ComponentName(identity.physical.hostPackageName, proxy.javaClass.name)
        var created = false
        var destroying = false
        @Volatile var foreground = false
    }

    /** Locks protect membership only. No application callback or Binder call runs under this lock. */
    class Registry(val identity: GuestProcesses.Identity) {
        private class Claim(val component: ComponentName, var pending: Int, var retained: Boolean = false)
        private var dataSync: Claim? = null
        private val records = linkedMapOf<ComponentName, Record>()
        private var closed = false

        @Synchronized fun reserveDataSync(component: ComponentName) {
            check(!closed) { "Service session is closed" }
            val claim = dataSync
            if (claim == null) dataSync = Claim(component, 1) else {
                check(claim.component == component) { "The dataSync proxy already belongs to another target this session" }
                claim.pending++
            }
        }

        @Synchronized fun submittedDataSync(component: ComponentName, retained: Boolean) {
            val claim = dataSync ?: return // The entire session may have closed while Android was handling the call.
            check(claim.component == component && claim.pending > 0)
            claim.pending--
            claim.retained = claim.retained || retained
            if (claim.pending == 0 && !claim.retained) dataSync = null
        }

        @Synchronized fun ownsDataSync(component: ComponentName): Boolean = !closed && dataSync?.component == component
        @Synchronized fun find(component: ComponentName): Record? = records[component]

        @Synchronized fun add(record: Record) {
            check(!closed && record.identity === identity) { "Stale service session" }
            check(record.component !in records && records.values.none {
                it.systemComponent == record.systemComponent || it.proxy === record.proxy || it.token === record.token
            }) { "Duplicate service component or token" }
            if (record.dataSync) {
                val claim = checkNotNull(dataSync?.takeIf { it.component == record.component }) { "Unowned dataSync service" }
                claim.retained = true
            }
            records[record.component] = record
        }

        @Synchronized fun forToken(component: ComponentName, token: Any?): Record? =
            if (closed) null else records[component]?.takeIf { token === it.token && it.identity === identity }

        @Synchronized fun forProxy(proxy: Service): Record? = records.values.firstOrNull { it.proxy === proxy }
        @Synchronized fun all(): List<Record> = records.values.toList()
        @Synchronized fun removing(record: Record): Boolean {
            if (records[record.component] !== record || record.destroying) return false
            record.destroying = true
            return true
        }
        @Synchronized fun remove(record: Record) {
            if (records[record.component] === record) records.remove(record.component)
            // onDestroy does not establish the absence of queued work or another call to AMS. The
            // shared dataSync component cannot be handed to another target after successful/uncertain use.
        }
        @Synchronized fun close() { closed = true; records.clear(); dataSync = null }
    }

    internal fun belongsToGuest(intent: Intent, packageName: String): Boolean =
        (intent.component?.packageName ?: intent.`package`) == packageName

    /** Resolve only the current guest's declarations, even if another copy is installed. */
    private fun resolve(intent: Intent, session: DownloadRuntime.Session, resolveType: () -> String?): Target? {
        val name = session.identity.packageName
        if (!belongsToGuest(intent, name)) return null
        val explicit = intent.component
        val services = GuestRuntime.info.services.orEmpty()
        var matchedType: String? = null
        val declaration = if (explicit == null) {
            session.serviceIntents.getOrThrow().resolve(intent, name, services) { resolveType().also { matchedType = it } }
        } else {
            services.firstOrNull { it.name == explicit.className }
        } ?: return null
        val component = ComponentName(name, declaration.name)
        require((intent.`package` == null || intent.`package` == name) && intent.selector == null) { "Service Intent package or selector conflicts with target" }
        require(declaration.enabled && declaration.applicationInfo.enabled) { "Guest service is disabled: ${component.className}" }
        GuestProcesses.requireLocal(declaration, session.identity.processName)
        require(declaration.flags and (ServiceInfo.FLAG_ISOLATED_PROCESS or ServiceInfo.FLAG_EXTERNAL_SERVICE) == 0) {
            "Isolated or external guest Service declarations are not supported"
        }
        val dataSync = Build.VERSION.SDK_INT >= 29 && declaration.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC != 0
        return Target(component, declaration, dataSync, matchedType)
    }

    private fun ordinaryKey(target: ComponentName, session: DownloadRuntime.Session) =
        ServiceProxySlots.Key(target.packageName, GuestRuntime.launchPurpose, session.identity.processName, target.className)

    private fun proxyComponent(target: Target, session: DownloadRuntime.Session, allocate: Boolean): ComponentName? {
        val name = if (target.dataSync) {
            if (!allocate && !session.services.ownsDataSync(target.component)) return null
            DataSyncService::class.java.name
        } else ordinaryKey(target.component, session).let { key ->
            if (allocate) session.ordinarySlots.allocate(key) else session.ordinarySlots.find(key) ?: return null
        }
        return ComponentName(session.identity.physical.hostPackageName, name)
    }

    private fun proxyAction(session: DownloadRuntime.Session, target: ComponentName, original: Intent): String {
        val scope = if (original.component == null) "implicit" else if (original.`package` == null) "explicit" else "explicit-packaged"
        return "$ACTION_PREFIX${session.serviceDispatchId}/${target.className}/$scope" + (original.action?.let { "/$it" } ?: "")
    }

    fun isBusinessEnvelope(intent: Intent): Boolean = intent.action?.startsWith(ACTION_PREFIX) == true || intent.hasExtra(GuestRuntime.COMPONENT)

    private fun envelope(intent: Intent, target: Target, proxy: ComponentName, session: DownloadRuntime.Session): Intent =
        Intent(intent).replaceExtras(null as Bundle?).setPackage(proxy.packageName).setComponent(proxy)
            .setAction(proxyAction(session, target.component, intent)).putExtra(SESSION, session.serviceDispatchId)
            .putExtra(APK, session.apkSha256).putExtra(RESOLVED_TYPE, target.resolvedType)
            .putExtra(GuestRuntime.PACKAGE, target.component.packageName).putExtra(GuestRuntime.COMPONENT, target.component.className)
            .putExtra(GuestRuntime.PURPOSE, GuestRuntime.launchPurpose.name)
            .putExtra(GuestRuntime.ENTRY, GuestRuntime.entryName()).putExtra(GuestRuntime.PROCESS, session.identity.processName)
            .putExtra(GuestRuntime.ORIGINAL, Intent(intent))

    fun <T> submit(intent: Intent, operation: String, accepted: (T) -> Boolean, call: (Request) -> T, passthrough: () -> T,
                   notFound: T, foreground: Boolean = false): T {
        val session = DownloadRuntime.current() ?: return passthrough()
        if (!belongsToGuest(intent, session.identity.packageName)) {
            session.diagnostic.count("SERVICE_PASSTHROUGH_$operation")
            return passthrough()
        }
        val target = resolve(intent, session) { session.resolveServiceType(intent) } ?: run {
            session.diagnostic.count("SERVICE_TARGET_NOT_FOUND_$operation")
            return notFound
        }
        SettingsShutdown.requireOpen()
        require(!foreground || target.dataSync) { "Only declared dataSync foreground services are supported" }
        val proxy = checkNotNull(proxyComponent(target, session, allocate = true))
        val request = Request(target.component, envelope(intent, target, proxy, session), target.dataSync)
        if (target.dataSync) session.services.reserveDataSync(target.component)
        var retained = true // An exception during the system call is not proof of non-submission.
        try {
            session.diagnostic.event("SERVICE_REQUEST operation=$operation target=${request.target.flattenToShortString()} proxy=${proxy.className} dataSync=${request.dataSync}")
            val result = call(request)
            retained = accepted(result) // Documented false/null is a definite rejection.
            return result
        } catch (failure: Throwable) {
            session.diagnostic.failure("SERVICE_$operation", failure)
            throw failure
        } finally {
            if (target.dataSync) session.services.submittedDataSync(target.component, retained)
        }
    }

    fun start(base: Context, intent: Intent, foreground: Boolean): ComponentName? =
        submit(intent, if (foreground) "START_FOREGROUND" else "START", { it != null },
            call = { request ->
                val result = if (foreground) base.startForegroundService(request.envelope) else base.startService(request.envelope)
                if (result == request.envelope.component) request.target else result
            },
            passthrough = { if (foreground) base.startForegroundService(intent) else base.startService(intent) },
            notFound = null, foreground = foreground)

    fun stop(base: Context, intent: Intent): Boolean {
        val session = DownloadRuntime.current() ?: return base.stopService(intent)
        if (!belongsToGuest(intent, session.identity.packageName)) return base.stopService(intent)
        val target = resolve(intent, session) { session.resolveServiceType(intent) } ?: return false
        SettingsShutdown.requireOpen()
        val component = proxyComponent(target, session, allocate = false) ?: return false
        // A durable ordinary owner may still have scheduled work when this process has no record.
        // Let AMS decide based on its real component, started state and bindings; never call onDestroy here.
        return base.stopService(envelope(intent, target, component, session)).also {
            session.diagnostic.event("SERVICE_STOP requested=${target.component.flattenToShortString()} proxy=${component.className} result=$it")
        }
    }

    /** No Service delivery (including old dataSync envelopes) can implicitly prepare a fresh guest. */
    fun delivery(proxy: Service, envelope: Intent): Delivery? {
        val session = DownloadRuntime.current() ?: return null
        if (SettingsShutdown.closing) return null
        val system = ComponentName(session.identity.physical.hostPackageName, proxy.javaClass.name)
        return try {
            if (envelope.component != system || envelope.`package` != system.packageName ||
                envelope.getStringExtra(SESSION) != session.serviceDispatchId || envelope.getStringExtra(APK) != session.apkSha256 ||
                envelope.getStringExtra(GuestRuntime.PACKAGE) != session.identity.packageName ||
                envelope.getStringExtra(GuestRuntime.PROCESS) != session.identity.processName ||
                envelope.getStringExtra(GuestRuntime.PURPOSE) != GuestRuntime.launchPurpose.name ||
                envelope.getStringExtra(GuestRuntime.ENTRY) != GuestRuntime.entryName()) return null
            val original = GuestRuntime.originalIntent(envelope)
            if (original === envelope) return null
            val target = resolve(original, session) { envelope.getStringExtra(RESOLVED_TYPE) } ?: return null
            if (target.component.className != envelope.getStringExtra(GuestRuntime.COMPONENT) ||
                envelope.action != proxyAction(session, target.component, original) ||
                proxyComponent(target, session, allocate = false) != system) return null
            Delivery(session, target.component, target.info, original, target.dataSync)
        } catch (failure: Exception) {
            // Reject corrupt/stale transport metadata, not application lifecycle exceptions.
            session.diagnostic.failure("SERVICE_ENVELOPE", failure)
            null
        }
    }

    fun obtain(proxy: Service, delivery: Delivery): Service {
        val session = delivery.session
        val component = delivery.component
        val token = Reflection.get(proxy, "mToken") as IBinder
        session.services.find(component)?.let {
            check(it.proxy === proxy && it.token === token && it.created && !it.destroying) { "Service reentered creation or changed proxy" }
            return it.target
        }
        val target = try {
            GuestRuntime.loader.loadClass(component.className).asSubclass(Service::class.java).getDeclaredConstructor().newInstance()
        } catch (failure: Throwable) {
            session.diagnostic.failure("SERVICE_CONSTRUCT", failure)
            throw failure
        }
        val record = Record(session.identity, component, ServiceInfo(delivery.info), proxy, token, target, delivery.dataSync)
        session.services.add(record)
        try {
            val attach = Service::class.java.declaredMethods.single { it.name == "attach" }
            val arguments = arrayOf(GuestRuntime.context, Reflection.thread(), component.className,
                token, GuestRuntime.application, Reflection.get(proxy, "mActivityManager"))
            check(attach.parameterCount == arguments.size) { "Unsupported Service.attach on SDK ${Build.VERSION.SDK_INT}" }
            DownloadRuntime.invoke(attach, target, *arguments)
            target.onCreate()
            record.created = true
            session.diagnostic.event("SERVICE_CREATED target=${component.flattenToShortString()} proxy=${record.systemComponent.className} token=system dataSync=${record.dataSync}")
            return target
        } catch (failure: Throwable) {
            session.services.remove(record)
            session.diagnostic.failure("SERVICE_CREATE", failure)
            throw failure
        }
    }

    fun existing(proxy: Service, delivery: Delivery): Service? = delivery.session.services.find(delivery.component)?.takeIf {
        it.proxy === proxy && it.created && !it.destroying && it.token === Reflection.get(proxy, "mToken")
    }?.target

    fun destroyForProxy(proxy: Service, session: DownloadRuntime.Session? = DownloadRuntime.current()) {
        if (session == null) return
        session.services.forProxy(proxy)?.let { destroy(session, listOf(it)) }
    }

    fun destroyAll(session: DownloadRuntime.Session = DownloadRuntime.requireSession()) = destroy(session, session.services.all())

    private fun destroy(session: DownloadRuntime.Session, records: List<Record>) {
        var failure: Throwable? = null
        records.forEach { record ->
            if (session.services.removing(record)) {
                try { if (record.created) record.target.onDestroy() }
                catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
                finally {
                    session.services.remove(record)
                    session.diagnostic.event("SERVICE_DESTROYED target=${record.component.flattenToShortString()} proxy=${record.systemComponent.className}")
                }
            }
        }
        failure?.let { throw it }
    }

    fun callbacks(proxy: Service, action: (Service) -> Unit) {
        DownloadRuntime.current()?.services?.forProxy(proxy)?.takeIf { it.created && !it.destroying }?.let { action(it.target) }
    }

    fun intercept(session: DownloadRuntime.Session, method: Method, chain: Chain): Any? {
        val component = chain.args[0] as? ComponentName ?: return chain.proceed()
        if (component.packageName != session.identity.packageName) return chain.proceed()
        val record = session.services.forToken(component, chain.args[1]) ?: run {
            // Wrong, stale or cross-target tokens must reach the system unchanged.
            session.diagnostic.count("SERVICE_TOKEN_UNMAPPED")
            return chain.proceed()
        }
        val args = chain.args.toTypedArray()
        args[0] = record.systemComponent
        val foreground = method.name == "setServiceForeground"
        val starting = foreground && args[2] != 0
        if (starting) {
            require(record.dataSync) { "Only the dedicated dataSync service can enter foreground" }
            if (Build.VERSION.SDK_INT >= 29 && args.size == 6) {
                val requested = args[5] as Int
                val effective = if (requested == ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST) record.info.foregroundServiceType else requested
                require(effective == ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) { "Only the declared dataSync foreground type is supported" }
                args[5] = effective
            }
            val notification = session.notifications.foreground(args[2] as Int, args[3] as Notification)
            args[2] = notification.first; args[3] = notification.second
        }
        val result = chain.proceed(args)
        if (foreground && record.foreground != starting) {
            record.foreground = starting
            session.diagnostic.event("SERVICE_FOREGROUND method=${method.name} target=${component.flattenToShortString()} proxy=${record.systemComponent.className} requested=$starting systemCall=returned")
        } else session.diagnostic.count("SERVICE_${method.name}")
        return result
    }

    fun validate(method: Method) {
        val prefix = listOf(ComponentName::class.java, IBinder::class.java)
        val types = when (method.name) {
            "setServiceForeground" -> prefix + listOf(Int::class.javaPrimitiveType!!, Notification::class.java, Int::class.javaPrimitiveType!!) +
                if (Build.VERSION.SDK_INT >= 29) listOf(Int::class.javaPrimitiveType!!) else emptyList()
            "getForegroundServiceType" -> prefix
            "stopServiceToken" -> prefix + Int::class.javaPrimitiveType!!
            else -> error("Unknown service Binder method")
        }
        check(method.parameterTypes.contentEquals(types.toTypedArray())) { "Unsupported service Binder signature: $method" }
    }
}
