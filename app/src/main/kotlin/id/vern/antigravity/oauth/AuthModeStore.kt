package id.vern.antigravity.oauth

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

enum class AuthMode { ANTIGRAVITY, GEMINI_KEY }

object AuthModeStore {

    private const val MODE_PREFS_NAME = "auth_mode_prefs"
    private const val KEY_MODE = "auth_mode"
    private const val GEMINI_KEY_PREFS_NAME = "gemini_api_key_prefs"
    private const val ENCRYPTED_GEMINI_KEY_PREFS_NAME = "gemini_api_key_prefs_encrypted"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_OAUTH_RISK_ACK = "oauth_risk_acknowledged"

    fun getMode(context: Context): AuthMode {
        val prefs = context.applicationContext.getSharedPreferences(MODE_PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_MODE, null)
        return AuthMode.entries.firstOrNull { it.name == stored } ?: AuthMode.GEMINI_KEY
    }

    fun setMode(context: Context, mode: AuthMode) {
        val prefs = context.applicationContext.getSharedPreferences(MODE_PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit().putString(KEY_MODE, mode.name)
        if (mode == AuthMode.GEMINI_KEY) {
            editor.remove(KEY_OAUTH_RISK_ACK)
        }
        editor.apply()
    }

    fun isOAuthRiskAcknowledged(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(MODE_PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_OAUTH_RISK_ACK, false)
    }

    fun setOAuthRiskAcknowledged(context: Context, acknowledged: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(MODE_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_OAUTH_RISK_ACK, acknowledged).apply()
    }

    fun isGeminiKeyMode(context: Context): Boolean {
        return getMode(context) == AuthMode.GEMINI_KEY
    }

    fun getGeminiApiKey(context: Context): String {
        val appContext = context.applicationContext
        // Encrypted store first (SEC-S-3): the key is only used by this app,
        // unlike the OAuth tokens the CLI must read as plaintext.
        getEncryptedPrefs(appContext)?.let { encrypted ->
            val value = encrypted.getString(KEY_GEMINI_API_KEY, null)
            if (!value.isNullOrBlank()) return value
        }
        // Legacy plaintext value: migrate it into the encrypted store once
        // and drop the plaintext copy, then return it.
        val legacyPrefs = appContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
        val legacy = legacyPrefs.getString(KEY_GEMINI_API_KEY, null) ?: ""
        if (legacy.isNotBlank()) {
            saveGeminiApiKey(appContext, legacy)
        }
        return legacy
    }

    fun saveGeminiApiKey(context: Context, key: String) {
        val appContext = context.applicationContext
        val encrypted = getEncryptedPrefs(appContext)
        if (encrypted != null) {
            encrypted.edit().putString(KEY_GEMINI_API_KEY, key).apply()
            // Drop the old plaintext copy after a successful encrypted write.
            appContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_GEMINI_API_KEY).apply()
        } else {
            // Last-resort fallback for devices whose Keystore is unusable:
            // the key must still be stored or API-key mode stops working
            // entirely. Plaintext here is no worse than before this fix.
            appContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_GEMINI_API_KEY, key).apply()
        }
    }

    fun clearGeminiApiKey(context: Context) {
        val appContext = context.applicationContext
        getEncryptedPrefs(appContext)?.edit()?.remove(KEY_GEMINI_API_KEY)?.apply()
        appContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_GEMINI_API_KEY).apply()
    }

    /**
     * EncryptedSharedPreferences backed by a MasterKey in the Android
     * Keystore (AES256-GCM). Cached per process; null when the Keystore
     * cannot be used on this device (callers fall back to the legacy
     * plaintext prefs). The encrypted file deliberately uses a different
     * name from the legacy prefs: the two formats are incompatible.
     */
    @Volatile
    private var encryptedPrefs: SharedPreferences? = null
    @Volatile
    private var encryptedPrefsFailed = false

    private fun getEncryptedPrefs(context: Context): SharedPreferences? {
        encryptedPrefs?.let { return it }
        if (encryptedPrefsFailed) return null
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                ENCRYPTED_GEMINI_KEY_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            ).also { encryptedPrefs = it }
        } catch (e: Exception) {
            Log.w("AuthModeStore", "EncryptedSharedPreferences unavailable, using plaintext fallback: ${e.message}")
            encryptedPrefsFailed = true
            null
        }
    }

    fun hasGeminiApiKey(context: Context): Boolean {
        return getGeminiApiKey(context).isNotBlank()
    }

    fun isGeminiKeyReady(context: Context): Boolean {
        return isGeminiKeyMode(context) && hasGeminiApiKey(context)
    }
}
