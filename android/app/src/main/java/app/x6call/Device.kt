package app.x6call

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * This phone's own secret, made once. It goes with every chat message the phone posts; the
 * server marks the message with [by], worked out from the secret, and lets only the same secret
 * edit or delete it. So a message is "one's own" by the phone it came from, not by a name
 * anybody could type. (See madeBy in server/serve-viewer.js.)
 */
object Device {
    private var saved: String? = null

    fun key(context: Context): String {
        saved?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences("call", Context.MODE_PRIVATE)
        val key = prefs.getString("device_key", null) ?: ByteArray(24).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
            .also { prefs.edit().putString("device_key", it).apply() }
        saved = key
        return key
    }

    /** The mark the server puts on this phone's messages. */
    fun by(context: Context): String =
        MessageDigest.getInstance("SHA-256").digest(key(context).toByteArray())
            .joinToString("") { "%02x".format(it) }.take(16)
}
