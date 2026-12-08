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

// MUSE, CODEX, and CLAUDE are registry markers for the Muse
// direct-API provider, the Codex CLI core, and the Claude Code
// core only: getMode/setMode store the agy auth mode (OAuth vs
// Gemini key) and never persist them. Which provider is active
// comes from the vault's active-core pointer, not from this enum.
enum class AuthMode { ANTIGRAVITY, GEMINI_KEY, MUSE, CODEX, CLAUDE }

// One key in the shared vault. A key is stored once and plugs into
// any core that supports its kind (see ProviderRegistry cores): the
// user enters a key once and never re-enters it for another core.
// baseUrl is a per-key endpoint override (e.g. an OpenRouter key
// points at https://openrouter.ai/api); modelOverride picks the model
// for that key (e.g. google/gemini-... on an OpenRouter key under the
// Claude core, since a raw Gemini API key cannot be injected into
// Claude Code directly). Both are null unless the kind needs them.
data class ApiKeyEntry(
    val id: String,
    val kind: KeyKind,
    val name: String,
    val key: String,
    val baseUrl: String? = null,
    val modelOverride: String? = null
)

object AuthModeStore {

    private const val TAG = "ApiKeyVault"
    private const val MODE_PREFS_NAME = "auth_mode_prefs"
    private const val KEY_MODE = "auth_mode"
    private const val GEMINI_KEY_PREFS_NAME = "gemini_api_key_prefs"
    private const val ENCRYPTED_GEMINI_KEY_PREFS_NAME = "gemini_api_key_prefs_encrypted"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_GEMINI_KEYS_JSON = "gemini_api_keys_json"
    private const val KEY_VAULT_JSON = "api_key_vault_json"
    private const val KEY_OAUTH_RISK_ACK = "oauth_risk_acknowledged"

    // The vault: every key once, plus one active-key pointer per core
    // and the global active-core pointer. Switching cores keeps the
    // current key when the new core supports its kind, otherwise the
    // new core falls back to its own last active key.
    private data class Vault(
        val keys: List<ApiKeyEntry>,
        val activeKeyByCore: Map<String, String>,
        val activeCore: String
    )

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

    // True when the Muse core is the active provider. The stored agy
    // auth mode is untouched while Muse is active.
    fun isMuseCore(context: Context): Boolean {
        return getActiveCore(context) == ProviderRegistry.CORE_MUSE
    }

    // True when the Codex core is the active provider. The stored agy
    // auth mode is untouched while Codex is active.
    fun isCodexCore(context: Context): Boolean {
        return getActiveCore(context) == ProviderRegistry.CORE_CODEX
    }

    // True when the Claude core is the active provider. The stored
    // agy auth mode is untouched while Claude is active.
    fun isClaudeCore(context: Context): Boolean {
        return getActiveCore(context) == ProviderRegistry.CORE_CLAUDE
    }

    // The default display name for a key kind, used when the user
    // adds a key without a name and when a stored entry has a blank
    // name. The string comes from resources, never hardcoded.
    private fun defaultNameForKind(context: Context, kind: KeyKind): String {
        return context.getString(
            when (kind) {
                KeyKind.MODEL_API_KEY -> R.string.muse_key_default_name
                KeyKind.OPENAI_API_KEY -> R.string.codex_openai_key_default_name
                KeyKind.OPENROUTER_API_KEY -> R.string.codex_openrouter_key_default_name
                KeyKind.ANTHROPIC_API_KEY -> R.string.claude_anthropic_key_default_name
                else -> R.string.gemini_key_default_name
            }
        )
    }

    // All keys in the shared vault, for pickers that list them.
    fun getVaultKeys(context: Context): List<ApiKeyEntry> {
        return readVault(context).keys.map { entry ->
            if (entry.name.isBlank()) {
                entry.copy(name = defaultNameForKind(context, entry.kind))
            } else entry
        }
    }

    // The keys one core can plug in: the shared pool filtered by the
    // core's supported kinds. A picker must only offer these.
    fun getCompatibleKeys(context: Context, coreId: String): List<ApiKeyEntry> {
        return ProviderRegistry.compatibleKeys(getVaultKeys(context), coreId)
    }

    fun getActiveCore(context: Context): String {
        return readVault(context).activeCore
    }

    fun setActiveCore(context: Context, coreId: String): Boolean {
        if (ProviderRegistry.coreInfo(coreId) == null) return false
        val vault = readVault(context)
        val oldCore = vault.activeCore
        if (oldCore == coreId) return true
        val currentKey = vault.keys.firstOrNull { it.id == vault.activeKeyByCore[oldCore] }
        val pointers = vault.activeKeyByCore.toMutableMap()
        val line = if (currentKey != null && ProviderRegistry.isKeyCompatible(currentKey.kind, coreId)) {
            pointers[coreId] = currentKey.id
            "Active core switched to $coreId, kept key '${currentKey.name}'"
        } else {
            val fallback = vault.keys.firstOrNull { it.id == pointers[coreId] }
            if (fallback != null) "Active core switched to $coreId, fell back to '${fallback.name}'"
            else "Active core switched to $coreId, no key for this core yet"
        }
        writeVault(context, vault.copy(activeCore = coreId, activeKeyByCore = pointers))
        Log.d("ProviderRegistry", line)
        AppLogger.d("ProviderRegistry", line)
        return true
    }

    fun getActiveKeyForCore(context: Context, coreId: String): ApiKeyEntry? {
        val vault = readVault(context)
        val activeId = vault.activeKeyByCore[coreId] ?: return null
        val active = vault.keys.firstOrNull { it.id == activeId }
        if (active != null) return active
        // Stale pointer (entry deleted out of band): repair it to the
        // first compatible key instead of reporting no key.
        val fallback = vault.keys.firstOrNull { ProviderRegistry.isKeyCompatible(it.kind, coreId) }
        val pointers = vault.activeKeyByCore.toMutableMap()
        if (fallback != null) pointers[coreId] = fallback.id else pointers.remove(coreId)
        writeVault(context, vault.copy(activeKeyByCore = pointers))
        return fallback
    }

    fun getActiveKeyEntry(context: Context): ApiKeyEntry? {
        return getActiveKeyForCore(context, getActiveCore(context))
    }

    fun setActiveKeyForCore(context: Context, coreId: String, keyId: String): Boolean {
        if (ProviderRegistry.coreInfo(coreId) == null) return false
        val vault = readVault(context)
        val target = vault.keys.firstOrNull { it.id == keyId } ?: return false
        if (!ProviderRegistry.isKeyCompatible(target.kind, coreId)) {
            val line = "Key '${target.name}' (${target.kind}) is not compatible with core $coreId"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return false
        }
        val oldId = vault.activeKeyByCore[coreId]
        if (oldId == keyId) return true
        val pointers = vault.activeKeyByCore.toMutableMap()
        pointers[coreId] = keyId
        writeVault(context, vault.copy(activeKeyByCore = pointers))
        val oldName = vault.keys.firstOrNull { it.id == oldId }?.name
        val line = "Key activated for core $coreId: '${oldName ?: "?"}' -> '${target.name}' (id $keyId)"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return true
    }

    fun addApiKey(
        context: Context,
        kind: KeyKind,
        name: String,
        key: String,
        baseUrl: String? = null,
        modelOverride: String? = null
    ): ApiKeyEntry {
        val vault = readVault(context)
        val entry = ApiKeyEntry(
            id = UUID.randomUUID().toString(),
            kind = kind,
            name = name.trim().ifBlank { defaultNameForKind(context, kind) },
            key = key.trim(),
            baseUrl = baseUrl?.trim()?.ifBlank { null },
            modelOverride = modelOverride?.trim()?.ifBlank { null }
        )
        val pointers = vault.activeKeyByCore.toMutableMap()
        for (core in ProviderRegistry.cores) {
            if (!ProviderRegistry.isKeyCompatible(kind, core.id)) continue
            if (core.id == vault.activeCore || !pointers.containsKey(core.id)) {
                pointers[core.id] = entry.id
            }
        }
        writeVault(context, vault.copy(keys = vault.keys + entry, activeKeyByCore = pointers))
        val line = "Key added: '${entry.name}' (kind $kind, id ${entry.id}, key ${keyFingerprintShort(entry.key)})"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return entry
    }

    fun renameApiKey(context: Context, id: String, newName: String): Boolean {
        val cleanName = newName.trim()
        if (cleanName.isBlank()) return false
        val vault = readVault(context)
        val target = vault.keys.firstOrNull { it.id == id } ?: return false
        if (target.name == cleanName) return true
        val updated = vault.keys.map { if (it.id == id) it.copy(name = cleanName) else it }
        writeVault(context, vault.copy(keys = updated))
        val line = "Key renamed: '${target.name}' -> '$cleanName' (id $id)"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return true
    }

    fun deleteApiKey(context: Context, id: String): ApiKeyEntry? {
        val vault = readVault(context)
        val target = vault.keys.firstOrNull { it.id == id } ?: return null
        val remaining = vault.keys.filter { it.id != id }
        val pointers = vault.activeKeyByCore.toMutableMap()
        val fallbacks = mutableListOf<Pair<String, ApiKeyEntry>>()
        for ((coreId, activeId) in vault.activeKeyByCore) {
            if (activeId != id) continue
            val fallback = remaining.firstOrNull { ProviderRegistry.isKeyCompatible(it.kind, coreId) }
            if (fallback != null) {
                pointers[coreId] = fallback.id
                fallbacks.add(coreId to fallback)
            } else {
                pointers.remove(coreId)
            }
        }
        writeVault(context, vault.copy(keys = remaining, activeKeyByCore = pointers))
        val line = "Key deleted: '${target.name}' (kind ${target.kind}, id $id, key ${keyFingerprintShort(target.key)})"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        for ((coreId, fallback) in fallbacks) {
            val fallbackLine = "Core $coreId active key fell back to '${fallback.name}'"
            Log.d(TAG, fallbackLine)
            AppLogger.d(TAG, fallbackLine)
        }
        return target
    }

    // Gemini wrappers: the agy core's view of the shared vault. The
    // six key-injection sites read the agy core's active key through
    // getGeminiApiKey; other cores never see it.
    fun getGeminiKeys(context: Context): List<ApiKeyEntry> {
        return getCompatibleKeys(context, ProviderRegistry.CORE_AGY)
    }

    fun getActiveGeminiKeyEntry(context: Context): ApiKeyEntry? {
        return getActiveKeyForCore(context, ProviderRegistry.CORE_AGY)
    }

    fun getActiveGeminiKeyName(context: Context): String? {
        return getActiveGeminiKeyEntry(context)?.name
    }

    fun getGeminiApiKey(context: Context): String {
        return getActiveGeminiKeyEntry(context)?.key ?: ""
    }

    fun addGeminiApiKey(context: Context, name: String, key: String): ApiKeyEntry {
        return addApiKey(context, KeyKind.GEMINI_API_KEY, name, key)
    }

    fun renameGeminiApiKey(context: Context, id: String, newName: String): Boolean {
        return renameApiKey(context, id, newName)
    }

    fun deleteGeminiApiKey(context: Context, id: String): ApiKeyEntry? {
        return deleteApiKey(context, id)
    }

    fun setActiveGeminiApiKey(context: Context, id: String): Boolean {
        return setActiveKeyForCore(context, ProviderRegistry.CORE_AGY, id)
    }

    // Muse wrappers: the muse core's view of the shared vault. The
    // driver reads the muse core's active key through getMuseApiKey;
    // other cores never see it.
    fun getMuseKeys(context: Context): List<ApiKeyEntry> {
        return getCompatibleKeys(context, ProviderRegistry.CORE_MUSE)
    }

    fun getActiveMuseKeyEntry(context: Context): ApiKeyEntry? {
        return getActiveKeyForCore(context, ProviderRegistry.CORE_MUSE)
    }

    fun getActiveMuseKeyName(context: Context): String? {
        return getActiveMuseKeyEntry(context)?.name
    }

    fun getMuseApiKey(context: Context): String {
        return getActiveMuseKeyEntry(context)?.key ?: ""
    }

    fun addMuseApiKey(context: Context, name: String, key: String): ApiKeyEntry {
        return addApiKey(context, KeyKind.MODEL_API_KEY, name, key)
    }

    fun renameMuseApiKey(context: Context, id: String, newName: String): Boolean {
        return renameApiKey(context, id, newName)
    }

    fun deleteMuseApiKey(context: Context, id: String): ApiKeyEntry? {
        return deleteApiKey(context, id)
    }

    fun setActiveMuseApiKey(context: Context, id: String): Boolean {
        return setActiveKeyForCore(context, ProviderRegistry.CORE_MUSE, id)
    }

    fun hasMuseApiKey(context: Context): Boolean {
        return getMuseApiKey(context).isNotBlank()
    }

    // Codex wrappers: the codex core's view of the shared vault. The
    // driver and the probe service read the codex core's active key
    // through these; other cores never see it. An OpenAI key and an
    // OpenRouter key are both Codex-compatible: the driver picks the
    // endpoint and the config provider from the active key's kind.
    fun getCodexKeys(context: Context): List<ApiKeyEntry> {
        return getCompatibleKeys(context, ProviderRegistry.CORE_CODEX)
    }

    fun getActiveCodexKeyEntry(context: Context): ApiKeyEntry? {
        return getActiveKeyForCore(context, ProviderRegistry.CORE_CODEX)
    }

    fun getActiveCodexKeyName(context: Context): String? {
        return getActiveCodexKeyEntry(context)?.name
    }

    fun getCodexApiKey(context: Context): String {
        return getActiveCodexKeyEntry(context)?.key ?: ""
    }

    fun addCodexApiKey(context: Context, kind: KeyKind, name: String, key: String): ApiKeyEntry {
        require(kind == KeyKind.OPENAI_API_KEY || kind == KeyKind.OPENROUTER_API_KEY) {
            "Codex keys are OpenAI or OpenRouter only"
        }
        return addApiKey(context, kind, name, key)
    }

    fun renameCodexApiKey(context: Context, id: String, newName: String): Boolean {
        return renameApiKey(context, id, newName)
    }

    fun deleteCodexApiKey(context: Context, id: String): ApiKeyEntry? {
        return deleteApiKey(context, id)
    }

    fun setActiveCodexApiKey(context: Context, id: String): Boolean {
        return setActiveKeyForCore(context, ProviderRegistry.CORE_CODEX, id)
    }

    fun hasCodexApiKey(context: Context): Boolean {
        return getCodexApiKey(context).isNotBlank()
    }

    // Claude wrappers: the claude core's view of the shared vault.
    // The driver and the probe service read the claude core's
    // active key through these; other cores never see it. An
    // Anthropic key, an OpenRouter key, and a Muse key are all
    // Claude-compatible: the driver picks the endpoint and the
    // env vars from the active key's kind. The Muse entry is the
    // same vault entry the Muse direct provider uses — one key,
    // plugged into two cores. A raw Gemini key never plugs in
    // here — Gemini models under Claude go through an OpenRouter
    // key with a google/gemini-... model.
    fun getClaudeKeys(context: Context): List<ApiKeyEntry> {
        return getCompatibleKeys(context, ProviderRegistry.CORE_CLAUDE)
    }

    fun getActiveClaudeKeyEntry(context: Context): ApiKeyEntry? {
        return getActiveKeyForCore(context, ProviderRegistry.CORE_CLAUDE)
    }

    fun getActiveClaudeKeyName(context: Context): String? {
        return getActiveClaudeKeyEntry(context)?.name
    }

    fun getClaudeApiKey(context: Context): String {
        return getActiveClaudeKeyEntry(context)?.key ?: ""
    }

    fun addClaudeApiKey(context: Context, kind: KeyKind, name: String, key: String): ApiKeyEntry {
        require(
            kind == KeyKind.ANTHROPIC_API_KEY ||
                kind == KeyKind.OPENROUTER_API_KEY ||
                kind == KeyKind.MODEL_API_KEY
        ) {
            "Claude keys are Anthropic, OpenRouter, or Muse only"
        }
        return addApiKey(context, kind, name, key)
    }

    fun renameClaudeApiKey(context: Context, id: String, newName: String): Boolean {
        return renameApiKey(context, id, newName)
    }

    fun deleteClaudeApiKey(context: Context, id: String): ApiKeyEntry? {
        return deleteApiKey(context, id)
    }

    fun setActiveClaudeApiKey(context: Context, id: String): Boolean {
        return setActiveKeyForCore(context, ProviderRegistry.CORE_CLAUDE, id)
    }

    fun hasClaudeApiKey(context: Context): Boolean {
        return getClaudeApiKey(context).isNotBlank()
    }

    fun saveGeminiApiKey(context: Context, key: String) {
        val cleanKey = key.trim()
        val active = getActiveGeminiKeyEntry(context)
        if (active != null) {
            val vault = readVault(context)
            val updated = vault.keys.map { if (it.id == active.id) it.copy(key = cleanKey) else it }
            writeVault(context, vault.copy(keys = updated))
            val line = "Key value updated: '${active.name}' (id ${active.id}, key ${keyFingerprintShort(cleanKey)})"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
        } else {
            addGeminiApiKey(context, context.getString(R.string.gemini_key_default_name), cleanKey)
        }
    }

    fun clearGeminiApiKey(context: Context) {
        val appContext = context.applicationContext
        val vault = readVault(context)
        val remaining = vault.keys.filter { it.kind != KeyKind.GEMINI_API_KEY }
        val pointers = vault.activeKeyByCore.toMutableMap()
        pointers.remove(ProviderRegistry.CORE_AGY)
        writeVault(context, vault.copy(keys = remaining, activeKeyByCore = pointers))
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

    private fun readVault(context: Context): Vault {
        val appContext = context.applicationContext
        val encryptedPrefs = getEncryptedPrefs(appContext)
        val plainPrefs = appContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
        val encryptedRaw = encryptedPrefs?.getString(KEY_VAULT_JSON, null)
        if (encryptedRaw != null) {
            parseVaultJson(encryptedRaw)?.let { return it }
        }
        val plainRaw = plainPrefs.getString(KEY_VAULT_JSON, null)
        if (plainRaw != null) {
            parseVaultJson(plainRaw)?.let { parsed ->
                if (encryptedPrefs != null) {
                    writeVault(appContext, parsed)
                    plainPrefs.edit().remove(KEY_VAULT_JSON).apply()
                }
                return parsed
            }
        }
        val encryptedRingRaw = encryptedPrefs?.getString(KEY_GEMINI_KEYS_JSON, null)
        if (encryptedRingRaw != null) {
            migrateKeyRingJson(appContext, encryptedRingRaw)?.let { return it }
        }
        val plainRingRaw = plainPrefs.getString(KEY_GEMINI_KEYS_JSON, null)
        if (plainRingRaw != null) {
            migrateKeyRingJson(appContext, plainRingRaw)?.let { return it }
        }
        return migrateLegacySingleKey(appContext)
    }

    private fun parseVaultJson(raw: String): Vault? {
        return try {
            val root = JSONObject(raw)
            val activeCore = root.optString("activeCore", "").ifBlank { ProviderRegistry.CORE_AGY }
            val pointersObj = root.optJSONObject("activeKeyByCore")
            val pointers = mutableMapOf<String, String>()
            if (pointersObj != null) {
                val keys = pointersObj.keys()
                while (keys.hasNext()) {
                    val coreId = keys.next()
                    val keyId = pointersObj.optString(coreId, "").trim()
                    if (keyId.isNotBlank()) pointers[coreId] = keyId
                }
            }
            val arr = root.optJSONArray("keys") ?: return null
            val entries = mutableListOf<ApiKeyEntry>()
            for (i in 0 until arr.length()) {
                parseVaultEntry(arr.optJSONObject(i))?.let { entries.add(it) }
            }
            Vault(entries, pointers, activeCore)
        } catch (e: Exception) {
            null
        }
    }

    private fun parseVaultEntry(obj: JSONObject?): ApiKeyEntry? {
        if (obj == null) return null
        val id = obj.optString("id", "").trim()
        val key = obj.optString("key", "")
        if (id.isBlank() || key.isBlank()) return null
        val kind = KeyKind.entries.firstOrNull { it.name == obj.optString("kind", "") }
            ?: return null
        return ApiKeyEntry(
            id = id,
            kind = kind,
            name = obj.optString("name", "").trim(),
            key = key,
            baseUrl = obj.optString("baseUrl", "").trim().ifBlank { null },
            modelOverride = obj.optString("modelOverride", "").trim().ifBlank { null }
        )
    }

    private fun writeVault(context: Context, vault: Vault) {
        val root = JSONObject()
        root.put("activeCore", vault.activeCore)
        val pointersObj = JSONObject()
        for ((coreId, keyId) in vault.activeKeyByCore) {
            pointersObj.put(coreId, keyId)
        }
        root.put("activeKeyByCore", pointersObj)
        val arr = JSONArray()
        for (entry in vault.keys) {
            arr.put(JSONObject().apply {
                put("id", entry.id)
                put("kind", entry.kind.name)
                put("name", entry.name)
                put("key", entry.key)
                entry.baseUrl?.let { put("baseUrl", it) }
                entry.modelOverride?.let { put("modelOverride", it) }
            })
        }
        root.put("keys", arr)
        vaultPrefs(context).edit().putString(KEY_VAULT_JSON, root.toString()).apply()
    }

    private fun vaultPrefs(context: Context): SharedPreferences {
        return getEncryptedPrefs(context.applicationContext)
            ?: context.applicationContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
    }

    // The Phase 1 key ring stored one global list; its keys become
    // vault keys of kind Gemini, active for the agy core.
    private fun migrateKeyRingJson(context: Context, raw: String): Vault? {
        val vault = try {
            val root = JSONObject(raw)
            val activeId = root.optString("activeId", "").ifBlank { null }
            val arr = root.optJSONArray("keys") ?: return null
            val entries = mutableListOf<ApiKeyEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val key = obj.optString("key", "")
                if (id.isBlank() || key.isBlank()) continue
                entries.add(
                    ApiKeyEntry(
                        id = id,
                        kind = KeyKind.GEMINI_API_KEY,
                        name = obj.optString("name", "").trim(),
                        key = key
                    )
                )
            }
            val pointers = if (activeId != null) mapOf(ProviderRegistry.CORE_AGY to activeId) else emptyMap()
            Vault(entries, pointers, ProviderRegistry.CORE_AGY)
        } catch (e: Exception) {
            return null
        }
        writeVault(context, vault)
        val appContext = context.applicationContext
        getEncryptedPrefs(appContext)?.edit()?.remove(KEY_GEMINI_KEYS_JSON)?.apply()
        appContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_GEMINI_KEYS_JSON).apply()
        val line = "Key vault migrated: ${vault.keys.size} key(s) moved from the key ring"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return vault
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

    private fun migrateLegacySingleKey(context: Context): Vault {
        val legacy = readLegacySingleKey(context)
        if (legacy.isBlank()) return Vault(emptyList(), emptyMap(), ProviderRegistry.CORE_AGY)
        val entry = ApiKeyEntry(
            id = UUID.randomUUID().toString(),
            kind = KeyKind.GEMINI_API_KEY,
            name = context.getString(R.string.gemini_key_default_name),
            key = legacy
        )
        val vault = Vault(
            listOf(entry),
            mapOf(ProviderRegistry.CORE_AGY to entry.id),
            ProviderRegistry.CORE_AGY
        )
        writeVault(context, vault)
        getEncryptedPrefs(context.applicationContext)?.edit()?.remove(KEY_GEMINI_API_KEY)?.apply()
        context.applicationContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_GEMINI_API_KEY).apply()
        val line = "Key vault migrated: legacy key moved in as '${entry.name}' (key ${keyFingerprintShort(legacy)})"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return vault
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
