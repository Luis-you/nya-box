package dev.kuangjia.container.runtime

import java.io.File

/** Select an existing filesystem alias, never a synthetic installation path. */
object RuntimeApkPath {
    @JvmStatic
    fun resolve(apk: File, hostData: File, hostPackage: String, uid: Int): File =
        select(apk, hostData, File("/data/data", hostPackage), uid / 100000 == 0) { RuntimeLog.line(it) }

    internal fun select(apk: File, hostData: File, aliasRoot: File, userZero: Boolean,
                        report: (String) -> Unit): File {
        val original = apk.absoluteFile
        check(original.isFile && original.canRead()) { "APK is missing or unreadable: $original" }
        var reason = "not-user-zero"
        var selected = original
        if (userZero) {
            try {
                val root = hostData.canonicalFile.toPath()
                val source = original.canonicalFile.toPath()
                val packages = root.resolve("files/packages")
                reason = "outside-imported-packages"
                if (source.startsWith(packages) && source != packages) {
                    val candidate = aliasRoot.toPath().resolve(root.relativize(source)).toFile()
                    reason = "alias-unavailable-or-different-file"
                    if (aliasRoot.canonicalFile.toPath() == root && candidate.isFile && candidate.canRead()
                        && candidate.canonicalFile == original.canonicalFile) {
                        selected = candidate.absoluteFile
                        reason = "same-canonical-file"
                    }
                }
            } catch (_: Exception) { reason = "alias-check-failed" }
        }
        runCatching { report("APK_RUNTIME_PATH source=$original selected=$selected reason=$reason") }
        return selected
    }
}
