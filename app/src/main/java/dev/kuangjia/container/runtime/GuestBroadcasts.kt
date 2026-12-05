package dev.kuangjia.container.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.lang.reflect.InvocationTargetException
import java.util.IdentityHashMap

/** Only supplements unordered broadcasts addressed to this uninstalled guest package. */
internal object GuestBroadcasts {
    private class Registration(val filter: IntentFilter, val permission: String?)
    private class Dispatcher(
        val owner: Context,
        val platform: Context,
        val packageName: String,
        val receiver: BroadcastReceiver,
        val scheduler: Handler,
    ) : BroadcastReceiver() {
        var active = false // All registry state is guarded by lock.
        var filters = emptyList<Registration>()
        override fun onReceive(context: Context, intent: Intent) {
            // Transfer the real PendingResult, including initial-sticky/goAsync state. LoadedApk
            // remains responsible for finishing it (or the guest owns it after goAsync()).
            val pending = goAsync()
            forward(this, intent, pending) { Pending.set(this, it) }
        }
    }

    private val lock = Any()
    private val owners = IdentityHashMap<Context, IdentityHashMap<BroadcastReceiver, Dispatcher>>()
    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun register(owner: Context, platform: Context, packageName: String, receiver: BroadcastReceiver?,
                 filter: IntentFilter, permission: String?, scheduler: Handler?, flags: Int): Intent? {
        if (receiver == null) return platform.registerReceiver(null, filter, permission, scheduler, flags)
        // Validate the one private adapter before making a platform registration.
        Pending.ensureAvailable()
        val copied = Registration(IntentFilter(filter), permission)
        val sticky = synchronized(lock) {
            val existing = owners[owner]?.get(receiver)
            val dispatcher = existing ?: Dispatcher(owner, platform, packageName, receiver, scheduler ?: main)
            // AMS keeps the first filter for an equivalent re-registration by the same
            // receiver. Preserve its sender permission in the local registry as well.
            val filters = if (dispatcher.filters.any { sameFilter(it.filter, copied.filter) })
                dispatcher.filters else dispatcher.filters + copied
            val result = try {
                platform.registerReceiver(dispatcher, copied.filter, permission, scheduler, flags)
            } catch (failure: Throwable) {
                if (existing == null) {
                    // ContextImpl can allocate a LoadedApk dispatcher before AMS rejects it.
                    // Never unregister an existing dispatcher's earlier successful filters.
                    try { platform.unregisterReceiver(dispatcher) }
                    catch (cleanup: IllegalArgumentException) { /* Nothing registered with AMS. */ }
                    catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                }
                throw failure
            }
            // Commit only after the platform accepted it. Original failures leave no local entry.
            val receivers = owners[owner] ?: IdentityHashMap<BroadcastReceiver, Dispatcher>().also { owners[owner] = it }
            dispatcher.filters = filters
            dispatcher.active = true
            receivers[receiver] = dispatcher
            result
        }
        diagnostic { RuntimeLog.line("RECEIVER_REGISTERED package=$packageName receiver=${receiver.javaClass.name} flags=$flags") }
        return sticky
    }

    /** Compare the filter fields used by the platform to identify repeated registrations. */
    private fun sameFilter(first: IntentFilter, second: IntentFilter): Boolean {
        fun <T, K> equal(left: Iterator<T>?, right: Iterator<T>?, key: (T) -> K): Boolean {
            val a = left?.asSequence()?.map(key)?.toList().orEmpty()
            val b = right?.asSequence()?.map(key)?.toList().orEmpty()
            return a.size == b.size && a.toSet() == b.toSet()
        }
        return equal(first.actionsIterator(), second.actionsIterator()) { it } &&
            equal(first.categoriesIterator(), second.categoriesIterator()) { it } &&
            equal(first.typesIterator(), second.typesIterator()) { it } &&
            equal(first.schemesIterator(), second.schemesIterator()) { it } &&
            equal(first.authoritiesIterator(), second.authoritiesIterator()) { it.host to it.port } &&
            equal(first.pathsIterator(), second.pathsIterator()) { it.type to it.path } &&
            equal(first.schemeSpecificPartsIterator(), second.schemeSpecificPartsIterator()) { it.type to it.path }
    }

    fun unregister(owner: Context, platform: Context, receiver: BroadcastReceiver?) {
        synchronized(lock) {
            val dispatcher = receiver?.let { owners[owner]?.get(it) }
            // A wrong Context must not unregister another guest or a raw host registration,
            // even if both happen to wrap the very same host ContextImpl.
            if (dispatcher == null && receiver != null) throw IllegalArgumentException("Receiver not registered in this Context")
            platform.unregisterReceiver(dispatcher ?: receiver)
            if (dispatcher != null) remove(dispatcher)
        }
    }

    /** Activity destruction: invalidate posted callbacks and release the matching platform bridge. */
    fun clearContext(owner: Context) {
        val dispatchers = synchronized(lock) { owners.remove(owner)?.values?.toList().orEmpty().also { list -> list.forEach { it.active = false } } }
        cleanup(dispatchers)
    }

    /** prepare failure: invalidates all callbacks before attempting platform cleanup. */
    fun clearAll() {
        val dispatchers = synchronized(lock) {
            owners.values.flatMap { it.values }.also { list -> list.forEach { it.active = false }; owners.clear() }
        }
        cleanup(dispatchers)
    }

    private fun cleanup(dispatchers: List<Dispatcher>) {
        var failure: Throwable? = null
        for (dispatcher in dispatchers) try { dispatcher.platform.unregisterReceiver(dispatcher) }
        catch (t: Throwable) { if (failure == null) failure = t else failure.addSuppressed(t) }
        failure?.let { throw it }
    }

    private fun remove(dispatcher: Dispatcher) {
        dispatcher.active = false
        owners[dispatcher.owner]?.let { receivers ->
            receivers.remove(dispatcher.receiver)
            if (receivers.isEmpty()) owners.remove(dispatcher.owner)
        }
    }
    private fun current(dispatcher: Dispatcher) = synchronized(lock) {
        dispatcher.active && owners[dispatcher.owner]?.get(dispatcher.receiver) === dispatcher
    }

    /** True means this guest-addressed intent is consumed, including zero matching receivers. */
    fun deliver(sender: Context, packageName: String, intent: Intent, receiverPermission: String?): Boolean {
        // Android never resolves an explicit component against dynamically registered receivers.
        if (intent.component != null || intent.`package` != packageName) return false
        val snapshot = Intent(intent)
        val resolvedType = snapshot.resolveTypeIfNeeded(sender.contentResolver)
        val targets = synchronized(lock) {
            owners.values.flatMap { it.values }.filter { it.active && it.packageName == packageName }
                .map { it to it.filters.toList() }
        }
        for ((dispatcher, filters) in targets) {
            // sendBroadcast(permission) requires the *receiver* to hold that permission.
            // Dynamic registerReceiver(permission) instead requires the *sender* to hold it.
            // BroadcastSkipPolicy uses owningUid=-1 for these checks, even for the same UID;
            // only the NOT_EXPORTED ownership check gets a same-UID exemption.
            if (!hasPermission(dispatcher.platform, receiverPermission)) continue
            val matches = filters.any { registration ->
                hasPermission(sender, registration.permission) && registration.filter.match(
                    snapshot.action, resolvedType, snapshot.scheme, snapshot.data, snapshot.categories, TAG
                ) >= 0
            }
            if (!matches) continue
            val copy = Intent(snapshot)
            dispatcher.scheduler.post {
                if (current(dispatcher)) forward(dispatcher, copy, Pending.local(copy.flags)) { it?.finish() }
            }
        }
        return true
    }

    /** Real host permission/PID/UID, never declarations in an imported guest manifest. */
    internal fun hasPermission(context: Context, permission: String?): Boolean = permission == null ||
        context.checkPermission(permission, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED

    private fun forward(dispatcher: Dispatcher, intent: Intent, pending: BroadcastReceiver.PendingResult?,
                        complete: (BroadcastReceiver.PendingResult?) -> Unit) {
        if (!current(dispatcher)) { complete(pending); return }
        // PendingResult belongs to the receiver instance. Our dispatchers must not overwrite
        // one another when the same receiver was registered with two Contexts/Handlers.
        synchronized(dispatcher.receiver) {
            if (!current(dispatcher)) { complete(pending); return }
            val previous = Pending.get(dispatcher.receiver)
            Pending.set(dispatcher.receiver, pending)
            var original: Throwable? = null
            try {
                dispatcher.receiver.onReceive(dispatcher.owner, Intent(intent))
            } catch (failure: Throwable) {
                original = failure
                throw failure
            } finally {
                try {
                    val remaining = Pending.get(dispatcher.receiver)
                    Pending.set(dispatcher.receiver, previous)
                    complete(remaining)
                } catch (cleanup: Throwable) {
                    val failure = original
                    if (failure == null) throw cleanup else failure.addSuppressed(cleanup)
                }
            }
            // Platform delivery goes through LoadedApk/Instrumentation; a local receiver
            // exception escapes on its Handler thread with any cleanup failure suppressed.
        }
    }

    // No AMS token is invented. Only unordered, non-sticky local delivery is supported.
    // TYPE_UNREGISTERED lets goAsync().finish() complete without acknowledging a real AMS token.
    @android.annotation.SuppressLint("BlockedPrivateApi", "SoonBlockedPrivateApi")
    private object Pending {
        private val get = BroadcastReceiver::class.java.getDeclaredMethod("getPendingResult").apply { isAccessible = true }
        private val set = BroadcastReceiver::class.java.getDeclaredMethod("setPendingResult", BroadcastReceiver.PendingResult::class.java).apply { isAccessible = true }
        private val constructor = BroadcastReceiver.PendingResult::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType, String::class.java, Bundle::class.java, Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, IBinder::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        fun ensureAvailable() = Unit
        fun get(receiver: BroadcastReceiver) = invoke { get.invoke(receiver) as BroadcastReceiver.PendingResult? }
        fun set(receiver: BroadcastReceiver, result: BroadcastReceiver.PendingResult?) { invoke { set.invoke(receiver, result) } }
        fun local(flags: Int): BroadcastReceiver.PendingResult = invoke {
            constructor.newInstance(0, null, null, 2, false, false, null, Process.myUid() / 100000, flags)
        }
        private inline fun <T> invoke(block: () -> T): T = try { block() }
        catch (t: InvocationTargetException) { throw t.targetException }
    }

    fun size() = synchronized(lock) { owners.values.sumOf { receivers -> receivers.values.sumOf { it.filters.size } } }
    private inline fun diagnostic(block: () -> Unit) { try { block() } catch (_: Throwable) {} }
    private const val TAG = "kuangjia.GuestBroadcasts"
}
