package id.vern.antigravity.oauth

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import id.vern.antigravity.R
import id.vern.antigravity.util.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

enum class AuthMode { ANTIGRAVITY, GEMINI_KEY }

// One named Gemini API key in the key ring. The provider id comes
// from ProviderRegistry so later providers reuse the same shape.
data class GeminiApiKeyEntry(
    val id: String,
    val provider: String,
    val name: String,
    val key: String
)

object AuthModeStore {

    private const val TAG = "GeminiKeyRing"
    private const val MODE_PREFS_NAME = "auth_mode_prefs"
    private const val KEY_MODE = "auth_mode"
    private const val GEMINI_KEY_PREFS_NAME = "gemini_api_key_prefs"
    private const val ENCRYPTED_GEMINI_KEY_PREFS_NAME = "gemini_api_key_prefs_encrypted"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_GEMINI_KEYS_JSON = "gemini_api_keys_json"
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
        val line = "Provider switched to ${mode.name}"
        Log.d("ProviderRegistry", line)
        AppLogger.d("ProviderRegistry", line)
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

    fun getGeminiKeys(context: Context): List<GeminiApiKeyEntry> {
        val (entries, _) = readKeyRing(context)
        val defaultName = context.getString(R.string.gemini_key_default_name)
        return entries.map { if (it.name.isBlank()) it.copy(name = defaultName) else it }
    }

    fun getActiveGeminiKeyEntry(context: Context): GeminiApiKeyEntry? {
        val (entries, activeId) = readKeyRing(context)
        if (entries.isEmpty()) return null
        val active = entries.firstOrNull { it.id == activeId }
        if (active != null) return active
        // Stale pointer (entry deleted out of band): repair it to the
        // first key instead of reporting no key.
        val first = entries.first()
        writeKeyRing(context, entries, first.id)
        return first
    }

    fun getActiveGeminiKeyName(context: Context): String? {
        return getActiveGeminiKeyEntry(context)?.name
    }

    fun getGeminiApiKey(context: Context): String {
        return getActiveGeminiKeyEntry(context)?.key ?: ""
    }

    fun addGeminiApiKey(context: Context, name: String, key: String): GeminiApiKeyEntry {
        val (entries, _) = readKeyRing(context)
        val entry = GeminiApiKeyEntry(
            id = UUID.randomUUID().toString(),
            provider = ProviderRegistry.GEMINI.id,
            name = name.trim().ifBlank { context.getString(R.string.gemini_key_default_name) },
            key = key.trim()
        )
        writeKeyRing(context, entries + entry, entry.id)
        val line = "Key added: '${entry.name}' (id ${entry.id}, key ${keyFingerprintShort(entry.key)})"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return entry
    }

    fun renameGeminiApiKey(context: Context, id: String, newName: String): Boolean {
        val cleanName = newName.trim()
        if (cleanName.isBlank()) return false
        val (entries, activeId) = readKeyRing(context)
        val target = entries.firstOrNull { it.id == id } ?: return false
        if (target.name == cleanName) return true
        writeKeyRing(context, entries.map { if (it.id == id) it.copy(name = cleanName) else it }, activeId)
        val line = "Key renamed: '${target.name}' -> '$cleanName' (id $id)"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return true
    }

    fun deleteGeminiApiKey(context: Context, id: String): GeminiApiKeyEntry? {
        val (entries, activeId) = readKeyRing(context)
        val target = entries.firstOrNull { it.id == id } ?: return null
        val remaining = entries.filter { it.id != id }
        val newActiveId = if (activeId == id) remaining.firstOrNull()?.id else activeId
        writeKeyRing(context, remaining, newActiveId)
        val line = "Key deleted: '${target.name}' (id $id, key ${keyFingerprintShort(target.key)})"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return target
    }

    fun setActiveGeminiApiKey(context: Context, id: String): Boolean {
        val (entries, activeId) = readKeyRing(context)
        val target = entries.firstOrNull { it.id == id } ?: return false
        if (activeId == id) return true
        writeKeyRing(context, entries, id)
        val oldName = entries.firstOrNull { it.id == activeId }?.name
        val line = "Key activated: '${oldName ?: "?"}' -> '${target.name}' (id $id)"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return true
    }

    fun saveGeminiApiKey(context: Context, key: String) {
        val cleanKey = key.trim()
        val active = getActiveGeminiKeyEntry(context)
        if (active != null) {
            val (entries, activeId) = readKeyRing(context)
            writeKeyRing(context, entries.map { if (it.id == active.id) it.copy(key = cleanKey) else it }, activeId)
            val line = "Key value updated: '${active.name}' (id ${active.id}, key ${keyFingerprintShort(cleanKey)})"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
        } else {
            addGeminiApiKey(context, context.getString(R.string.gemini_key_default_name), cleanKey)
        }
    }

    fun clearGeminiApiKey(context: Context) {
        val appContext = context.applicationContext
        getEncryptedPrefs(appContext)?.edit()
            ?.remove(KEY_GEMINI_API_KEY)
            ?.remove(KEY_GEMINI_KEYS_JSON)
            ?.apply()
        appContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_GEMINI_API_KEY)
            .remove(KEY_GEMINI_KEYS_JSON)
            .apply()
        val line = "All Gemini API keys cleared"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
    }

    private fun readKeyRing(context: Context): Pair<List<GeminiApiKeyEntry>, String?> {
        val appContext = context.applicationContext
        val encryptedPrefs = getEncryptedPrefs(appContext)
        val plainPrefs = appContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
        val encryptedRaw = encryptedPrefs?.getString(KEY_GEMINI_KEYS_JSON, null)
        if (encryptedRaw != null) {
            parseKeyRingJson(encryptedRaw)?.let { return it }
        }
        val plainRaw = plainPrefs.getString(KEY_GEMINI_KEYS_JSON, null)
        if (plainRaw != null) {
            parseKeyRingJson(plainRaw)?.let { parsed ->
                if (encryptedPrefs != null) {
                    writeKeyRing(appContext, parsed.first, parsed.second)
                    plainPrefs.edit().remove(KEY_GEMINI_KEYS_JSON).apply()
                }
                return parsed
            }
        }
        return migrateLegacySingleKey(appContext)
    }

    private fun parseKeyRingJson(raw: String): Pair<List<GeminiApiKeyEntry>, String?>? {
        return try {
            val root = JSONObject(raw)
            val activeId = root.optString("activeId", "").ifBlank { null }
            val arr = root.optJSONArray("keys") ?: return null
            val entries = mutableListOf<GeminiApiKeyEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val key = obj.optString("key", "")
                if (id.isBlank() || key.isBlank()) continue
                entries.add(
                    GeminiApiKeyEntry(
                        id = id,
                        provider = obj.optString("provider", ProviderRegistry.GEMINI.id).ifBlank { ProviderRegistry.GEMINI.id },
                        name = obj.optString("name", "").trim(),
                        key = key
                    )
                )
            }
            Pair(entries, activeId)
        } catch (e: Exception) {
            null
        }
    }

    private fun writeKeyRing(context: Context, entries: List<GeminiApiKeyEntry>, activeId: String?) {
        val root = JSONObject()
        if (activeId != null) root.put("activeId", activeId)
        val arr = JSONArray()
        for (entry in entries) {
            arr.put(JSONObject().apply {
                put("id", entry.id)
                put("provider", entry.provider)
                put("name", entry.name)
                put("key", entry.key)
            })
        }
        root.put("keys", arr)
        keyRingPrefs(context).edit().putString(KEY_GEMINI_KEYS_JSON, root.toString()).apply()
    }

    private fun keyRingPrefs(context: Context): SharedPreferences {
        return getEncryptedPrefs(context.applicationContext)
            ?: context.applicationContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun readLegacySingleKey(context: Context): String {
        val appContext = context.applicationContext
        getEncryptedPrefs(appContext)?.let { encrypted ->
            val value = encrypted.getString(KEY_GEMINI_API_KEY, null)
            if (!value.isNullOrBlank()) return value
        }
        return appContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_API_KEY, null) ?: ""
    }

    private fun migrateLegacySingleKey(context: Context): Pair<List<GeminiApiKeyEntry>, String?> {
        val legacy = readLegacySingleKey(context)
        if (legacy.isBlank()) return Pair(emptyList(), null)
        val entry = GeminiApiKeyEntry(
            id = UUID.randomUUID().toString(),
            provider = ProviderRegistry.GEMINI.id,
            name = context.getString(R.string.gemini_key_default_name),
            key = legacy
        )
        writeKeyRing(context, listOf(entry), entry.id)
        getEncryptedPrefs(context.applicationContext)?.edit()?.remove(KEY_GEMINI_API_KEY)?.apply()
        context.applicationContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_GEMINI_API_KEY).apply()
        val line = "Key ring migrated: legacy key moved in as '${entry.name}' (key ${keyFingerprintShort(legacy)})"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return Pair(listOf(entry), entry.id)
    }

    private fun keyFingerprintShort(key: String): String {
        return try {
            MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(8)
        } catch (e: Exception) {
            "?"
        }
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
