package dev.kuangjia.container.runtime

import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/** Private control endpoint. Guest providers use their in-process IContentProvider transports. */
class ProxyProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        require(method == "status") { "Unsupported provider control operation" }
        return Bundle().apply { putString("runtime", "experimental"); putInt("sdk", android.os.Build.VERSION.SDK_INT) }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = throw UnsupportedOperationException("Control provider has no tables")
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = throw UnsupportedOperationException()
}
