package id.vern.antigravity.oauth

import android.content.Context

enum class AuthMode { ANTIGRAVITY, GEMINI_KEY }

object AuthModeStore {

    private const val MODE_PREFS_NAME = "auth_mode_prefs"
    private const val KEY_MODE = "auth_mode"
    private const val GEMINI_KEY_PREFS_NAME = "gemini_api_key_prefs"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"

    fun getMode(context: Context): AuthMode {
        val prefs = context.applicationContext.getSharedPreferences(MODE_PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_MODE, null)
        return AuthMode.entries.firstOrNull { it.name == stored } ?: AuthMode.ANTIGRAVITY
    }

    fun setMode(context: Context, mode: AuthMode) {
        val prefs = context.applicationContext.getSharedPreferences(MODE_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_MODE, mode.name).apply()
    }

    fun isGeminiKeyMode(context: Context): Boolean {
        return getMode(context) == AuthMode.GEMINI_KEY
    }

    fun getGeminiApiKey(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_GEMINI_API_KEY, null) ?: ""
    }

    fun saveGeminiApiKey(context: Context, key: String) {
        val prefs = context.applicationContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_GEMINI_API_KEY, key).apply()
    }

    fun clearGeminiApiKey(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(GEMINI_KEY_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_GEMINI_API_KEY).apply()
    }

    fun hasGeminiApiKey(context: Context): Boolean {
        return getGeminiApiKey(context).isNotBlank()
    }

    fun isGeminiKeyReady(context: Context): Boolean {
        return isGeminiKeyMode(context) && hasGeminiApiKey(context)
    }
}
