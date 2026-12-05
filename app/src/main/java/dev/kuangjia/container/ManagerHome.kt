package dev.kuangjia.container

import dev.kuangjia.container.runtime.LaunchSessions
import dev.kuangjia.container.store.LaunchPurpose
import dev.kuangjia.container.store.PackageRecord

enum class ManagerPage(val menuId: Int) {
    HOME(1), APPS(2), MODULES(3), SETTINGS(4);

    val position: Int get() = ordinal
    companion object {
        @JvmStatic fun fromPosition(position: Int) = entries.getOrNull(position) ?: HOME
        @JvmStatic fun fromMenu(id: Int) = entries.firstOrNull { it.menuId == id } ?: HOME
        @JvmStatic fun restore(name: String?, legacy: Int?): ManagerPage =
            if (name != null) entries.firstOrNull { it.name == name } ?: HOME
            else when (legacy) { 0 -> APPS; 1 -> MODULES; 2 -> SETTINGS; else -> HOME }
        @JvmStatic fun imported(module: Boolean) = if (module) MODULES else APPS
    }
}

internal data class HomeInventory(val applications: Int?, val enabledModules: Int?, val cached: Boolean, val failed: Boolean) {
    companion object {
        fun from(records: List<PackageRecord>, loaded: Boolean, failed: Boolean) = HomeInventory(
            if (loaded) records.count { it.module == null } else null,
            if (loaded) records.count { it.module != null && it.enabled } else null,
            loaded && failed, failed)
    }
}

internal data class HomeProcess(val pid: Int, val uid: Int, val name: String)
internal enum class GuestPresence { UNKNOWN, NONE, RUNNING }
internal data class ManagerRunState(val presence: GuestPresence = GuestPresence.UNKNOWN,
                                    val packageName: String? = null, val purpose: LaunchPurpose? = null) {
    companion object {
        fun observe(processes: List<HomeProcess>?, uid: Int, physicalName: String,
                    session: LaunchSessions.Snapshot?): ManagerRunState {
            if (processes == null) return ManagerRunState()
            val guests = processes.filter { it.uid == uid && it.name == physicalName }
            if (guests.isEmpty()) return ManagerRunState(GuestPresence.NONE)
            val guest = guests.singleOrNull()
            return if (guest != null && session?.pid == guest.pid)
                ManagerRunState(GuestPresence.RUNNING, session.packageName, session.purpose)
            else ManagerRunState(GuestPresence.RUNNING)
        }
    }
}
