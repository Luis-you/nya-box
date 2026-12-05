package dev.kuangjia.container.runtime

import android.content.Context
import dalvik.system.DexClassLoader
import java.io.File
import java.security.MessageDigest

class Api100ClassLoader private constructor(path: String, parent: ClassLoader) : DexClassLoader(path, null, null, parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (!name.startsWith("io.github.libxposed.api.")) return super.loadClass(name, resolve)
        synchronized(this) {
            val result = findLoadedClass(name) ?: findClass(name)
            if (resolve) resolveClass(result)
            return result
        }
    }
    companion object {
        fun create(context: Context, parent: ClassLoader): Api100ClassLoader {
            val bytes = context.assets.open("api100-runtime.apk").use { it.readBytes() }
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val file = File(context.codeCacheDir, "api100-$hash.apk")
            if (!file.exists()) {
                file.outputStream().use { out -> check(file.setReadOnly()); out.write(bytes) }
            }
            check(MessageDigest.getInstance("SHA-256").digest(file.readBytes()).contentEquals(MessageDigest.getInstance("SHA-256").digest(bytes))) { "API100 runtime digest mismatch" }
            return Api100ClassLoader(file.path, parent)
        }
    }
}
