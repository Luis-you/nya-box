package dev.kuangjia.container

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import dev.kuangjia.container.store.LauncherCatalog
import dev.kuangjia.container.store.PackageRecord
import java.io.File

/** Display metadata only. Import and launch validation remain owned by PackageStore. */
internal class ManagerItemDetails(private val context: Context) {
    data class Value(val title: String, val icon: Drawable?, val entry: String?)
    private data class Key(val sha256: String, val path: String, val size: Long, val modified: Long,
                           val module: Boolean, val configuration: Configuration)
    private data class Cached(val key: Key, val value: Value)
    // Accessed only by ManagerModel's single detail worker; no Activity or View is retained.
    private val cache = mutableMapOf<String, Cached>()

    fun retain(records: List<PackageRecord>) { cache.keys.retainAll(records.map { it.name }.toSet()) }

    private fun key(record: PackageRecord): Key {
        val file = File(record.apk)
        check(file.isFile && file.length() > 0) { "安装包文件不可用" }
        return Key(record.sha256, record.apk, file.length(), file.lastModified(), record.module != null,
            Configuration(context.resources.configuration))
    }

    fun read(record: PackageRecord): Value {
        val stamp = key(record)
        cache[record.name]?.takeIf { it.key == stamp }?.let { return it.value }
        val pm = context.packageManager
        // GET_SIGNING_CERTIFICATES causes certificate collection. A label/icon/list count needs
        // neither that nor services/providers/permissions; share this one parse with the catalog.
        val info = pm.getPackageArchiveInfo(record.apk,
            PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS)
            ?: error("无法读取安装包展示信息")
        check(info.packageName == record.name) { "安装包名称与索引不一致" }
        val application = checkNotNull(info.applicationInfo).apply {
            sourceDir = record.apk; publicSourceDir = record.apk
        }
        val title = application.loadLabel(pm).toString().takeIf { it.isNotBlank() } ?: record.label
        val icon = application.loadIcon(pm)
        val entry = if (record.module != null) null else {
            val resources = pm.getResourcesForApplication(application)
            val entries = LauncherCatalog.list(File(record.apk), info.activities.orEmpty(), resources)
            if (entries.isEmpty()) "没有可用的桌面入口" else "${entries.size} 个启动入口"
        }
        check(stamp == key(record)) { "安装包或显示配置已变化" }
        return Value(title, icon, entry).also { cache[record.name] = Cached(stamp, it) }
    }
}
