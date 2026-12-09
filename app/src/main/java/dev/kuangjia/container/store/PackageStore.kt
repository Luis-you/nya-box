package dev.kuangjia.container.store

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import java.util.zip.ZipFile

enum class InterfaceFamily { LEGACY, MODERN }
enum class LaunchPurpose { APPLICATION, MODULE_SETTINGS }
data class ModuleSpec @JvmOverloads constructor(val entries: List<String>, val minApi: Int, val targetApi: Int,
                      val staticScope: Boolean, val declared: Set<String>,
                      val family: InterfaceFamily = if (targetApi == 82) InterfaceFamily.LEGACY else InterfaceFamily.MODERN)
data class PackageRecord(val name: String, val label: String, val version: String, val code: Long,
                         val sha256: String, val signers: List<String>, val abis: List<String>,
                         val apk: String, val module: ModuleSpec?, val enabled: Boolean = false,
                         val selected: Set<String> = emptySet(), val previousSha256: String? = null) {
    /** Keeps one earlier APK across unconfirmed updates; this never rolls back guest data. */
    internal fun previousForImport(incomingSha256: String): String? = when (incomingSha256) {
        sha256 -> previousSha256 // Importing identical bytes must not discard the retained version.
        previousSha256 -> sha256 // An explicit reimport of that version retains the outgoing APK.
        else -> previousSha256 ?: sha256
    }
    fun json() = JSONObject().apply {
        put("name", name); put("label", label); put("version", version); put("code", code)
        put("sha256", sha256); put("signers", JSONArray(signers)); put("abis", JSONArray(abis))
        put("apk", apk); put("enabled", enabled); put("selected", JSONArray(selected.toList()))
        previousSha256?.let { put("previousSha256", it) }
        module?.let { put("module", JSONObject().apply {
            put("entries", JSONArray(it.entries)); put("minApi", it.minApi); put("targetApi", it.targetApi)
            put("family", it.family.name)
            put("staticScope", it.staticScope); put("declared", JSONArray(it.declared.toList()))
        }) }
    }
    companion object {
        private fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }
        fun from(j: JSONObject): PackageRecord {
            val m = j.optJSONObject("module")
            return PackageRecord(j.getString("name"), j.getString("label"), j.getString("version"),
                j.getLong("code"), j.getString("sha256"), strings(j.getJSONArray("signers")),
                strings(j.getJSONArray("abis")), j.getString("apk"), m?.let {
                    ModuleSpec(strings(it.getJSONArray("entries")), it.getInt("minApi"), it.getInt("targetApi"),
                        it.getBoolean("staticScope"), strings(it.getJSONArray("declared")).toSet(),
                        if (it.has("family")) InterfaceFamily.valueOf(it.getString("family")) else if (it.getInt("targetApi") == 82) InterfaceFamily.LEGACY else InterfaceFamily.MODERN)
                }, j.getBoolean("enabled"), strings(j.getJSONArray("selected")).toSet(),
                if (j.has("previousSha256")) j.getString("previousSha256") else null)
        }
    }
}

/** Only the control process mutates records; the guest reads a snapshot after Binder PREPARE. */
class PackageStore(private val context: Context) {
    private val root = File(context.filesDir, "packages").apply { mkdirs() }
    private val records = AtomicFile(File(root, "index.json"))
    internal var lastImportCleanup = ArtifactCleanup(); private set
    fun list(): List<PackageRecord> = synchronized(storeLock) { readRecords() }
    private fun readRecords(): List<PackageRecord> {
        if (!records.baseFile.exists() && !File(root, "index.json.bak").exists()) return emptyList()
        val array = JSONArray(records.openRead().bufferedReader().use { it.readText() })
        return (0 until array.length()).map { PackageRecord.from(array.getJSONObject(it)) }
    }
    fun find(name: String) = list().firstOrNull { it.name == name } ?: error("应用未导入：$name")
    private val entryPreferences get() = context.getSharedPreferences("launch-entries", Context.MODE_PRIVATE)
    @JvmOverloads fun launchers(name: String, purpose: LaunchPurpose = LaunchPurpose.APPLICATION): List<LaunchEntry> {
        val record=find(name)
        cachedLaunchers(record,purpose)?.let {
            dev.kuangjia.container.runtime.RuntimeLog.line("LAUNCHER_CACHE_HIT package=$name purpose=$purpose entries=${it.size}")
            return it
        }
        val apk=File(record.apk)
        val header="version=${dev.kuangjia.container.BuildConfig.VERSION_NAME} package=$name apkSha256=${record.sha256} time=${System.currentTimeMillis()}"
        try {
            val info=parse(apk)
            val resources=runCatching { context.packageManager.getResourcesForApplication(info.applicationInfo!!) }.getOrNull()
            require(purpose != LaunchPurpose.MODULE_SETTINGS || record.module != null) { "不是模块" }
            val settings = if (purpose == LaunchPurpose.MODULE_SETTINGS) LauncherCatalog.inspect(apk,info.activities.orEmpty(),resources,LauncherCatalog.MODULE_SETTINGS) else null
            val result=if (settings != null && settings.entries.isNotEmpty()) settings else LauncherCatalog.inspect(apk,info.activities.orEmpty(),resources)
            saveInspection(name,"$header\n${result.details}")
            saveLauncherCache(record,purpose,result.entries)
            return result.entries
        } catch(e: Exception) {
            saveInspection(name,"$header\nresult=PARSE_FAILED ${e.javaClass.name}: ${e.message}")
            throw e
        }
    }
    // Entry inspection parses the whole APK; the result only depends on the recorded digest, so
    // cache it beside the package instead of re-parsing gigabytes in control and guest processes.
    private fun launcherCache(record: PackageRecord, purpose: LaunchPurpose) =
        File(root,"${record.name}/launchers-${purpose.name.lowercase(java.util.Locale.ROOT)}.json")
    private fun cachedLaunchers(record: PackageRecord, purpose: LaunchPurpose): List<LaunchEntry>? = try {
        val file=launcherCache(record,purpose)
        if(!file.isFile) null else {
            val json=JSONObject(file.readText())
            if(json.optString("sha256")!=record.sha256) null else {
                val entries=json.getJSONArray("entries")
                (0 until entries.length()).map { index ->
                    val entry=entries.getJSONObject(index)
                    LaunchEntry(entry.getString("name"),entry.getString("target"),entry.getString("label"))
                }
            }
        }
    } catch(_: Exception) { null }
    private fun saveLauncherCache(record: PackageRecord, purpose: LaunchPurpose, entries: List<LaunchEntry>) {
        runCatching {
            val file=launcherCache(record,purpose)
            val temp=File(file.parentFile,"${file.name}.tmp")
            temp.writeText(JSONObject().put("sha256",record.sha256).put("purpose",purpose.name)
                .put("entries",JSONArray(entries.map {
                    JSONObject().put("name",it.name).put("target",it.target).put("label",it.label)
                })).toString())
            check(temp.renameTo(file)) { "无法写入启动入口缓存" }
        }
    }
    private fun saveInspection(name: String, text: String) {
        // Diagnostic I/O must never determine whether an application can launch.
        runCatching {
            require(ModulePolicy.safePackage(name))
            val file=AtomicFile(File(context.filesDir,"launcher-diagnostics/$name.txt").apply { parentFile!!.mkdirs() })
            val stream=file.startWrite()
            try { stream.write(text.toByteArray()); file.finishWrite(stream) } catch(e: Exception) { file.failWrite(stream); throw e }
        }
    }
    fun launcherReport(): String = list().filter { it.module==null }.joinToString("\n\n") { record ->
        runCatching { File(context.filesDir,"launcher-diagnostics/${record.name}.txt").readText() }
            .getOrElse { "package=${record.name} 尚未检查启动入口" }
    }
    private fun entryKey(name: String, purpose: LaunchPurpose) = if(purpose == LaunchPurpose.APPLICATION) name else "$name:settings"
    @JvmOverloads fun selectedEntry(name: String, entries: List<LaunchEntry> = launchers(name), purpose: LaunchPurpose = LaunchPurpose.APPLICATION): String? {
        val key=entryKey(name,purpose)
        val previous=entryPreferences.getString(key,null)
        val valid=LauncherCatalog.retain(previous,entries.map { it.name })
        if(previous != valid) entryPreferences.edit().remove(key).commit()
        return valid
    }
    @JvmOverloads fun selectEntry(name: String, entry: String, purpose: LaunchPurpose = LaunchPurpose.APPLICATION) {
        require(launchers(name,purpose).any { it.name==entry }) { "启动入口已失效" }
        check(entryPreferences.edit().putString(entryKey(name,purpose),entry).commit())
    }
    private fun save(items: List<PackageRecord>) {
        val stream = records.startWrite()
        try {
            stream.write(JSONArray(items.map { it.json() }).toString(2).toByteArray())
            records.finishWrite(stream)
            check(readRecords() == items) { "安装包索引提交未完成" }
        }
        catch (t: Throwable) { records.failWrite(stream); throw t }
    }
    fun configure(name: String, enabled: Boolean, selected: Set<String>) = synchronized(storeLock) {
        val items = list(); val record = items.single { it.name == name }
        val spec = record.module ?: error("不是模块")
        require(!spec.staticScope || spec.declared.containsAll(selected)) { "选择超出模块静态作用域" }
        require(selected.all { pkg -> items.any { it.name == pkg && it.module == null } }) { "作用域应用未导入" }
        save(items.map { if (it.name == name) it.copy(enabled = enabled, selected = selected) else it })
    }
    fun remove(name: String) = synchronized(storeLock) {
        PackageArtifactUse.acquire(context).use {
            require(ModulePolicy.safePackage(name))
            entryPreferences.edit().remove(name).remove(entryKey(name,LaunchPurpose.MODULE_SETTINGS)).commit()
            save(list().filterNot { it.name == name }.map { it.copy(selected = it.selected - name) })
            File(root, name).deleteRecursively()
            File(context.filesDir, "guests/$name").deleteRecursively()
        }
    }
    fun importApk(input: InputStream): PackageRecord = synchronized(storeLock) {
        val use = try { PackageArtifactUse.acquire(context) } catch (failure: Throwable) {
            try { input.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        use.use { importLocked(input) }
    }
    private fun importLocked(input: InputStream): PackageRecord {
        lastImportCleanup = ArtifactCleanup()
        val staged = File(root, "${UUID.randomUUID()}.apk")
        var created: File? = null
        var failure: Throwable? = null
        val record = try {
            input.use { source ->
                staged.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024); var total = 0L
                    while (true) { val count = source.read(buffer); if (count < 0) break
                        total += count; require(total <= 4L * 1024 * 1024 * 1024) { "APK 超过 4 GiB" }; out.write(buffer, 0, count) }
                }
            }
            val info = parse(staged)
            require(ModulePolicy.safePackage(info.packageName)) { "非法包名" }
            require(info.splitNames.isNullOrEmpty()) { "首版不支持拆分 APK" }
            require(info.applicationInfo?.metaData?.getBoolean("com.android.vending.splits.required", false) != true) { "该安装包需要 split APK" }
            val signers = info.signingInfo?.apkContentsSigners?.map { digest(it.toByteArray()) } ?: emptyList()
            require(signers.isNotEmpty()) { "无法读取 APK 签名" }
            var module: ModuleSpec? = null
            val abis: List<String>
            ZipFile(staged).use { zip ->
                fun text(name: String): String = zip.getEntry(name)?.let { entry ->
                    require(entry.size in 0..65536) { "模块元数据过大" }
                    zip.getInputStream(entry).bufferedReader().use { it.readText() }
                } ?: ""
                fun lines(name: String) = text(name).lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
                val entries = lines("META-INF/xposed/java_init.list")
                if (entries.isNotEmpty()) {
                    val p = Properties().apply { load(text("META-INF/xposed/module.prop").reader()) }
                    val min = p.getProperty("minApiVersion")?.toIntOrNull() ?: error("缺少 minApiVersion")
                    val target = p.getProperty("targetApiVersion")?.toIntOrNull() ?: error("缺少 targetApiVersion")
                    require(target in 100..102 && ModulePolicy.supported(min, target)) { "现代模块当前接受 API 100（2024注解接口）/101/102" }
                    require(entries.all { ModulePolicy.safePackage(it) }) { "非法模块入口" }
                    module = ModuleSpec(entries, min, target, p.getProperty("staticScope", "false").toBoolean(), lines("META-INF/xposed/scope.list").toSet())
                } else if (zip.getEntry("assets/xposed_init") != null) {
                    val legacyEntries = lines("assets/xposed_init")
                    require(legacyEntries.isNotEmpty() && legacyEntries.all { ModulePolicy.safePackage(it) }) { "非法 legacy 模块入口" }
                    val declaredMin = LegacyMetadata.minimum(info.packageName, context.packageManager.getResourcesForApplication(info.applicationInfo!!))
                    module = ModuleSpec(legacyEntries, declaredMin, LegacyMetadata.LEVEL, false, emptySet(), InterfaceFamily.LEGACY)
                }
                abis = zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }.map { it.split('/')[1] }.distinct().sorted().toList()
            }
            require(abis.isEmpty() || abis.any { it in Build.SUPPORTED_64_BIT_ABIS }) { "APK 不包含当前设备支持的 64 位 ABI" }
            val items = list()
            val previous = items.firstOrNull { it.name == info.packageName }
            require(previous == null || previous.signers.toSet() == signers.toSet()) { "更新签名与已导入版本不一致" }
            // Validate this package's references. Unrelated damage is handled by global cleanup.
            previous?.let { PackageArtifacts.validate(root, listOf(it)) }
            val hash = staged.inputStream().use { stream ->
                val md = MessageDigest.getInstance("SHA-256"); val bytes = ByteArray(65536)
                while (true) { val n = stream.read(bytes); if (n < 0) break; md.update(bytes, 0, n) }; hex(md.digest())
            }
            val destination = File(root, "${info.packageName}/$hash/base.apk").apply { parentFile!!.mkdirs() }
            if (!destination.exists()) {
                require(staged.renameTo(destination)) { "无法提交 APK" }
                created = destination
            }
            // A file already present at this digest may have been replaced by hand, which drops
            // the read-only bit; DexClassLoader rejects writable APKs on Android 14+.
            require(destination.setReadOnly() || !destination.canWrite()) { "无法将 APK 设为只读" }
            val record = PackageRecord(info.packageName, info.applicationInfo?.loadLabel(context.packageManager)?.toString() ?: info.packageName,
                info.versionName ?: "", info.longVersionCode, hash, signers, abis, destination.absolutePath, module,
                previous?.enabled ?: false, previous?.selected?.filter { module != null && (!module!!.staticScope || it in module!!.declared) }?.toSet() ?: emptySet(),
                previous?.previousForImport(hash))
            val updated = items.filterNot { it.name == record.name } + record
            PackageArtifacts.validate(root, listOf(record))
            save(updated)
            // A valid import is still usable for inspection when its launcher cannot be decoded.
            val purpose=if(module == null) LaunchPurpose.APPLICATION else LaunchPurpose.MODULE_SETTINGS
            runCatching { selectedEntry(record.name,launchers(record.name,purpose),purpose) }
            record
        } catch (original: Throwable) {
            failure = original
            created?.let { file ->
                try {
                    check(records.baseFile.exists() || File(root, "index.json.bak").exists()) { "索引状态不确定，保留未提交 APK" }
                    val protected = PackageArtifacts.validate(root, readRecords())
                    val cleanup = PackageArtifacts.discard(root, file, protected)
                    if (cleanup.failures.isNotEmpty()) original.addSuppressed(IllegalStateException(cleanup.summary()))
                } catch (cleanup: Exception) { original.addSuppressed(cleanup) }
            }
            throw original
        } finally {
            lastImportCleanup = PackageArtifacts.discard(root, staged)
            if (lastImportCleanup.failures.isNotEmpty()) {
                val cleanup = IllegalStateException(lastImportCleanup.summary())
                failure?.addSuppressed(cleanup)
                dev.kuangjia.container.runtime.RuntimeLog.line("APK_TEMP_CLEANUP_FAILED ${lastImportCleanup.summary()}")
            }
        }
        return record
    }
    internal fun cleanupArtifacts(): ArtifactCleanup = synchronized(storeLock) {
        PackageArtifactUse.acquire(context).use {
            // A missing index is not proof that every artifact is unreferenced.
            check(records.baseFile.exists() || File(root, "index.json.bak").exists()) { "安装包索引缺失，未清理" }
            PackageArtifacts.clean(root, readRecords(), File(context.filesDir, "guests"))
        }
    }
    // Preserve both platform-selected certificate views. Legacy callers still request
    // GET_SIGNATURES; reconstructing it from current signers would break key rotation.
    @Suppress("DEPRECATION")
    fun parse(file: File): PackageInfo = context.packageManager.getPackageArchiveInfo(file.path,
        PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_PROVIDERS or
            PackageManager.GET_RECEIVERS or PackageManager.GET_META_DATA or PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES or
            PackageManager.GET_PERMISSIONS or PackageManager.MATCH_DISABLED_COMPONENTS)
        ?.also { it.applicationInfo?.apply { sourceDir = file.path; publicSourceDir = file.path } }
        ?: error("无法解析 APK")
    companion object {
        private val storeLock = Any()
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
