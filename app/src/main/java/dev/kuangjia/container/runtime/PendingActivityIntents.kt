package dev.kuangjia.container.runtime

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Method
import java.security.MessageDigest

/** Only explicit, immutable Activity senders. The system still owns the sender and its flags. */
internal object PendingActivityIntents {
    data class Signature(val intents: Int, val flags: Int, val user: Int, val feature: Int?)

    fun signature(method: Method): Signature {
        val feature = method.name == "getIntentSenderWithFeature"
        check(feature || method.name == "getIntentSender")
        val parameters = mutableListOf<Class<*>>(Int::class.javaPrimitiveType!!, String::class.java)
        if (feature) parameters += String::class.java
        parameters += listOf(IBinder::class.java, String::class.java, Int::class.javaPrimitiveType!!,
            Array<Intent>::class.java, Array<String>::class.java, Int::class.javaPrimitiveType!!,
            Bundle::class.java, Int::class.javaPrimitiveType!!)
        check(method.parameterTypes.contentEquals(parameters.toTypedArray())) { "Unsupported PendingIntent Binder signature: $method" }
        return Signature(if (feature) 6 else 5, if (feature) 8 else 7, if (feature) 10 else 9, if (feature) 2 else null)
    }

    fun map(arguments: List<Any?>, signature: Signature, identity: GuestProcesses.Identity,
            route: (Intent) -> Intent): Array<Any?>? {
        if (arguments[0] != 2 || arguments[1] != identity.packageName) return null // INTENT_SENDER_ACTIVITY
        val flags = arguments[signature.flags] as Int
        if (flags and PendingIntent.FLAG_IMMUTABLE == 0 || flags and (1 shl 25) != 0) return null
        if (arguments[signature.user] != identity.physical.uid / 100000) return null
        val intents = arguments[signature.intents] as? Array<*> ?: return null
        if (intents.isEmpty() || intents.any { it !is Intent || it.component?.packageName != identity.packageName }) return null
        val routed = intents.map { value ->
            val original = Intent(value as Intent)
            // Extras, flags and session IDs are deliberately not identity fields. In particular,
            // UPDATE_CURRENT can replace extras and NO_CREATE must find an earlier session's key.
            route(original).apply {
                setPackage(identity.physical.hostPackageName)
                action = "dev.kuangjia.PENDING_ACTIVITY"
                setDataAndType(Uri.parse("kuangjia-pending://activity/${key(identity.packageName, original)}"), null)
                if (Build.VERSION.SDK_INT >= 29) identifier = null
            }
        }.toTypedArray()
        return arguments.toTypedArray().also {
            it[1] = identity.physical.hostPackageName
            signature.feature?.let { index -> it[index] = null } // A guest attribution tag is not declared by the host.
            it[signature.intents] = routed
            // Copy the resolved-types array even though its values remain unchanged.
            it[signature.intents + 1] = (arguments[signature.intents + 1] as? Array<*>)?.clone()
        }
    }

    fun key(packageName: String, intent: Intent): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun field(value: String?) {
                if (value == null) out.writeInt(-1) else {
                    val encoded = value.toByteArray(Charsets.UTF_8)
                    out.writeInt(encoded.size); out.write(encoded)
                }
            }
            field(packageName); field(intent.action); field(intent.dataString); field(intent.type)
            field(intent.`package`); field(intent.component?.flattenToString())
            field(if (Build.VERSION.SDK_INT >= 29) intent.identifier else null)
            val categories = intent.categories.orEmpty().sorted()
            out.writeInt(categories.size); categories.forEach(::field)
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
