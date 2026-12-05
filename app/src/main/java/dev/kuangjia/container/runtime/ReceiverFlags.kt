package dev.kuangjia.container.runtime

import android.content.Context

internal object ReceiverFlags {
    fun normalize(flags: Int, sdk: Int): Int {
        if (sdk < 33 || flags and (Context.RECEIVER_EXPORTED or Context.RECEIVER_NOT_EXPORTED) != 0) return flags
        // Explicit instant-app visibility requires exported semantics; otherwise keep
        // legacy guest registrations private to the shared host UID by default.
        return flags or if (flags and Context.RECEIVER_VISIBLE_TO_INSTANT_APPS != 0) Context.RECEIVER_EXPORTED else Context.RECEIVER_NOT_EXPORTED
    }
}
