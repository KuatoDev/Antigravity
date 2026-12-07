package id.vern.antigravity.gateway

import android.content.Context
import java.security.SecureRandom

object GatewayTokenStore {

    private const val PREFS_NAME = "gateway_auth"
    private const val KEY_TOKEN = "gateway_token"
    private const val TOKEN_BYTES = 32

    // ENG-R-07: in-memory cache so getToken() never does synchronous disk
    // I/O (commit()) on the calling thread; the persisted write uses
    // apply() and the cache serves readers immediately.
    @Volatile
    private var cachedToken: String? = null

    @Synchronized
    fun getToken(context: Context): String {
        cachedToken?.let { if (it.isNotBlank()) return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_TOKEN, null)
        if (!existing.isNullOrBlank()) {
            cachedToken = existing
            return existing
        }
        val token = generateToken()
        cachedToken = token
        prefs.edit().putString(KEY_TOKEN, token).apply()
        return token
    }

    // SEC-R-2: rotate the gateway token. Called once per CoreServerService
    // start (i.e. per app start), before the gateway starts listening and
    // before any CLI process is spawned, so the gateway and every new CLI
    // process agree on the new value via getToken()/env. A CLI process
    // spawned before the rotation keeps the old token and its gateway
    // calls fail until it ends; turns are short-lived and the gateway is
    // loopback-only, so that is an acceptable trade for a token that no
    // longer lives unchanged for the whole installation.
    @Synchronized
    fun rotateToken(context: Context): String {
        val token = generateToken()
        cachedToken = token
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_TOKEN, token).apply()
        return token
    }

    private fun generateToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
