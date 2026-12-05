package dev.kuangjia.container.runtime

import java.io.File

/**
 * The single path rule for every guest-owned file or directory.
 *
 * [android.content.Context.getExternalFilesDir], `getDir` and `getFileStreamPath` used to reject any
 * name containing '/'. Android does not: it evaluates `new File(parent, name)`, so
 * `getExternalFilesDir("download/voice")` is legal and the platform creates the nested directory.
 * A game or SDK asking for a nested directory therefore received `IllegalArgumentException` from the
 * container where a device returns a usable path — and because that happens before any I/O, nothing
 * was logged and no download ever started.
 *
 * The rule below mirrors the platform: any relative name `File` accepts is accepted, and the only
 * added guarantee is containment — the canonical target has to stay inside the supplied root, so a
 * guest still cannot address a tree that is not its own. Absolute names, backslashes and NUL stay
 * rejected; `File` separators are '/' on Android and a '\\' would silently become a file name byte.
 */
object GuestStorage {
    /** Validates [name] below [root] and returns the target without touching the filesystem. */
    fun resolve(root: File, name: String?): File {
        if (name.isNullOrEmpty()) return root
        require(name.indexOf('\u0000') < 0) { "Invalid path: NUL" }
        require('\\' !in name) { "Invalid path: backslash separator is not a guest path" }
        require(!name.startsWith("/")) { "Invalid path: absolute name is not a guest path" }
        val candidate = File(root, name)
        require(candidate.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) {
            "Path outside the guest data directory: $name"
        }
        return candidate
    }

    /**
     * Creates [name] below [root]. Returns null when the platform would also report "external storage
     * unavailable": Android's `getExternalFilesDir` returns null instead of throwing, so a directory
     * that cannot be created must not turn into an exception for the guest either.
     */
    fun ensureDirectory(root: File, name: String?): File? {
        val directory = resolve(root, name)
        return if (directory.isDirectory || directory.mkdirs() || directory.isDirectory) directory else null
    }
}
