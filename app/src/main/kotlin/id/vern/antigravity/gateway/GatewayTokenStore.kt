package id.vern.antigravity.gateway

import android.content.Context
import java.security.SecureRandom

object GatewayTokenStore {

    private const val PREFS_NAME = "gateway_auth"
    private const val KEY_TOKEN = "gateway_token"
    private const val TOKEN_BYTES = 32

    @Synchronized
    fun getToken(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_TOKEN, null)
        if (!existing.isNullOrBlank()) {
            return existing
        }
        val bytes = ByteArray(TOKEN_BYTES)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        prefs.edit().putString(KEY_TOKEN, token).commit()
        return token
    }
}
