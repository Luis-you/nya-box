package dev.kuangjia.container.runtime

/** APK dependencies keep their own ABI, including Kotlin's obfuscated nested types. */
class HostBridgeClassLoader @JvmOverloads constructor(parent: ClassLoader, private val denyLegacy: Boolean = false) : ClassLoader(parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (denyLegacy && (name.startsWith("de.robv.android.xposed.") || name.startsWith("android.content.res.XResources") || name.startsWith("android.content.res.XModuleResources") || name.startsWith("android.content.res.XResForwarder") || name == "android.app.AndroidAppHelper")) throw ClassNotFoundException("API102 does not export legacy APIs: $name")
        if (apkOwnedPrefixes.any { name.startsWith(it) }) {
            throw ClassNotFoundException("Host dependency is not exported; APK must supply: $name")
        }
        return super.loadClass(name, resolve)
    }
    override fun getResource(name: String): java.net.URL? =
        if (ownsService(name)) null else super.getResource(name)

    override fun getResources(name: String): java.util.Enumeration<java.net.URL> =
        if (ownsService(name)) java.util.Collections.emptyEnumeration() else super.getResources(name)

    override fun getResourceAsStream(name: String): java.io.InputStream? =
        if (ownsService(name)) null else super.getResourceAsStream(name)

    private fun ownsService(name: String): Boolean = name.startsWith("META-INF/services/") &&
        apkOwnedPrefixes.any { name.removePrefix("META-INF/services/").startsWith(it) }

    companion object {
        private val apkOwnedPrefixes = arrayOf("androidx.", "com.google.android.material.",
            "kotlin.", "kotlinx.", "org.apache.commons.lang3.")

        // Called once per APK at the existing load boundary, never for each class lookup.
        internal fun logPolicy(packageName: String, role: String, api: Int? = null) {
            runCatching {
                RuntimeLog.line("CLASS_LOADER_POLICY package=$packageName role=$role api=$api " +
                    "apkOwned=${apkOwnedPrefixes.joinToString()} missingDependency=error")
            }
        }
    }
}
