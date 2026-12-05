package dev.kuangjia.container.store

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import java.io.File
import java.io.InputStream

internal data class InstalledApk(val name: String, val label: String, val version: String,
                                 val code: Long, val updated: Long, val path: String,
                                 val icon: Drawable?, val system: Boolean, val split: Boolean)

/** Installed packages are sources only; PackageStore still owns APK validation and classification. */
internal object InstalledApks {
    fun list(context: Context): List<InstalledApk> {
        val pm = context.packageManager
        return pm.getInstalledPackages(PackageManager.GET_META_DATA).mapNotNull { info ->
            val ai = info.applicationInfo ?: return@mapNotNull null
            if (info.packageName == context.packageName) return@mapNotNull null
            val label = runCatching { ai.loadLabel(pm).toString() }.getOrNull()?.takeIf { it.isNotBlank() } ?: info.packageName
            val icon = runCatching { ai.loadIcon(pm) }.getOrNull()
            InstalledApk(info.packageName, label, info.versionName.orEmpty(), info.longVersionCode,
                info.lastUpdateTime, ai.sourceDir.orEmpty(), icon,
                ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                hasSplits(info))
        }.sortedWith(compareBy<InstalledApk, String>(String.CASE_INSENSITIVE_ORDER) { it.label }.thenBy { it.name })
    }

    fun hasSplits(info: PackageInfo): Boolean = !info.splitNames.isNullOrEmpty() ||
        !info.applicationInfo?.splitSourceDirs.isNullOrEmpty() ||
        info.applicationInfo?.metaData?.getBoolean("com.android.vending.splits.required", false) == true

    fun requireSource(info: PackageInfo, selected: InstalledApk, hostPackage: String): File {
        require(info.packageName == selected.name && info.packageName != hostPackage) { "应用来源已失效，请刷新列表" }
        require(!hasSplits(info)) { "不支持拆分 APK，不能仅导入 base.apk" }
        val ai = checkNotNull(info.applicationInfo) { "无法读取已安装应用信息，请刷新列表" }
        check(info.longVersionCode == selected.code && info.lastUpdateTime == selected.updated && ai.sourceDir == selected.path) {
            "应用已更新，请刷新列表后重新选择"
        }
        require(!ai.sourceDir.isNullOrBlank()) { "已安装应用没有可读取的 APK" }
        require(File(ai.sourceDir).isAbsolute) { "已安装应用的 APK 路径无效，请刷新列表" }
        return File(ai.sourceDir)
    }

    fun open(context: Context, selected: InstalledApk): InputStream {
        val info = try { context.packageManager.getPackageInfo(selected.name, PackageManager.GET_META_DATA) }
        catch (failure: PackageManager.NameNotFoundException) { throw IllegalStateException("应用已卸载或不可见，请刷新列表", failure) }
        val source = requireSource(info, selected, context.packageName)
        check(source.isFile && source.canRead()) { "无法读取已安装应用的 APK，请刷新列表或使用文件管理器" }
        return source.inputStream()
    }

    fun filter(items: List<InstalledApk>, query: String, showSystem: Boolean): List<InstalledApk> {
        val text = query.trim()
        return items.filter { (showSystem || !it.system) &&
            (text.isEmpty() || it.label.contains(text, true) || it.name.contains(text, true)) }
    }
}

/** Late results cannot reopen a cancelled picker or replace a newer refresh. */
internal class InstalledAppSelection {
    var isOpen = false; private set
    var loading = false; private set
    var items = emptyList<InstalledApk>(); private set
    var error: String? = null; private set
    var query = ""
    var showSystem = false
    private var request = 0L

    fun open(): Long {
        isOpen = true; query = ""; showSystem = false; items = emptyList()
        return refresh()
    }
    fun refresh(): Long {
        check(isOpen)
        loading = true; error = null
        return ++request
    }
    fun finish(token: Long, result: Result<List<InstalledApk>>) {
        if (!isOpen || request != token) return
        loading = false
        result.onSuccess { items = it }.onFailure { items = emptyList(); error = "读取已安装应用失败：${it.message ?: it.javaClass.simpleName}" }
    }
    fun importFailed(failure: Throwable) {
        if (isOpen) error = "导入失败：${failure.message ?: failure.javaClass.simpleName}"
    }
    fun close() { isOpen = false; loading = false; request++ }
    fun visible() = InstalledApks.filter(items, query, showSystem)
}
