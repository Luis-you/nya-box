package dev.kuangjia.container.runtime

import dev.kuangjia.container.store.PackageStore
import java.io.File

/** Only imported module roots are eligible. Never redirect to external installed packages. */
object ModulePreferences {
    @JvmStatic fun file(packageName: String, name: String): File {
        val record = PackageStore(GuestRuntime.host).find(packageName)
        require(record.module != null) { "XSharedPreferences requires an imported module" }
        return PreferenceFiles.resolve(File(GuestRuntime.host.filesDir,"guests/${record.name}"), name)
    }
    @JvmStatic fun validate(file: File): File {
        val roots = PackageStore(GuestRuntime.host).list().filter { it.module != null }
        for (record in roots) {
            val root = File(GuestRuntime.host.filesDir,"guests/${record.name}")
            if (file.absoluteFile.parentFile?.canonicalFile == File(root,"shared_prefs").canonicalFile)
                return PreferenceFiles.validate(root,file)
        }
        throw SecurityException("XSharedPreferences: path is outside imported module preferences")
    }
}
