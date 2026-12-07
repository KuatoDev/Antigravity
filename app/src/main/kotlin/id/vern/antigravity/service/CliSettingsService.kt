package id.vern.antigravity.service

import android.content.Context
import android.content.SharedPreferences
import id.vern.antigravity.oauth.AuthModeStore
import id.vern.antigravity.util.AppLogger
import id.vern.antigravity.viewmodel.AntigravityViewModel
import org.json.JSONObject
import java.io.File

object CliSettingsService {

    private const val TAG = "CliSettings"
    private const val GEMINI_API_MODELS_BASE = "gemini-api://generativelanguage.googleapis.com/v1beta/models/"
    private const val SYNC_PREFS_NAME = "cli_settings_sync_prefs"
    private const val KEY_SYNCED_MODEL = "synced_settings_model"

    private fun syncPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)

    private fun settingsFile(context: Context): File =
        File(context.filesDir, "home/.gemini/antigravity-cli/settings.json")

    private fun readSettings(file: File): JSONObject {
        return try {
            if (file.isFile) {
                val text = file.readText(Charsets.UTF_8).trim()
                if (text.startsWith("{")) JSONObject(text) else JSONObject()
            } else {
                JSONObject()
            }
        } catch (e: Exception) {
            JSONObject()
        }
    }

    private fun writeSettings(file: File, root: JSONObject) {
        file.parentFile?.mkdirs()
        file.writeText(root.toString(), Charsets.UTF_8)
    }

    fun applyAuthMode(context: Context) {
        try {
            val file = settingsFile(context)
            val root = readSettings(file)
            if (AuthModeStore.isGeminiKeyReady(context)) {
                root.put("modelProvider", "gemini")
            } else {
                root.put("modelProvider", "")
            }
            val pinnedModel = root.optString("model").trim()
            if (pinnedModel.isNotEmpty() && !AgyModelsService.isUsableStoredModelId(pinnedModel)) {
                root.remove("model")
                syncPrefs(context).edit().remove(KEY_SYNCED_MODEL).apply()
            }
            if (!AuthModeStore.isGeminiKeyMode(context)) {
                val syncedModel = syncPrefs(context).getString(KEY_SYNCED_MODEL, null)
                if (!syncedModel.isNullOrEmpty() && root.optString("model") == syncedModel) {
                    root.remove("model")
                    syncPrefs(context).edit().remove(KEY_SYNCED_MODEL).apply()
                }
            }
            writeSettings(file, root)
            AppLogger.d(TAG, "Applied auth mode to CLI settings (modelProvider=${root.optString("modelProvider")})")
        } catch (e: Exception) {
            AppLogger.log(TAG, "Failed to apply auth mode to CLI settings: ${e.message}", true)
        }
    }

    fun syncSelectedModel(context: Context) {
        try {
            if (!AuthModeStore.isGeminiKeyMode(context)) return
            val appPrefs = context.applicationContext.getSharedPreferences(
                AntigravityViewModel.PREFS_NAME,
                Context.MODE_PRIVATE
            )
            val selectedCliId = appPrefs.getString(AntigravityViewModel.KEY_SELECTED_MODEL_CLI_ID, null)
                ?.trim().orEmpty()
                .takeIf { it.isNotEmpty() && AgyModelsService.isUsableStoredModelId(it) }.orEmpty()
            if (selectedCliId.isEmpty()) {
                val file = settingsFile(context)
                val root = readSettings(file)
                if (root.has("model")) {
                    root.remove("model")
                    writeSettings(file, root)
                }
                syncPrefs(context).edit().remove(KEY_SYNCED_MODEL).apply()
                return
            }
            val file = settingsFile(context)
            val root = readSettings(file)
            root.put("model", selectedCliId)
            writeSettings(file, root)
            syncPrefs(context).edit().putString(KEY_SYNCED_MODEL, selectedCliId).apply()
            AppLogger.d(TAG, "Synced selected model to CLI settings (model=$selectedCliId)")
        } catch (e: Exception) {
            AppLogger.log(TAG, "Failed to sync selected model to CLI settings: ${e.message}", true)
        }
    }

    fun writeCustomModels(context: Context, models: List<CliModel>) {
        try {
            val file = settingsFile(context)
            val root = readSettings(file)
            val customModels = JSONObject()
            for (model in models) {
                if (model.cliId.isBlank()) continue
                val entry = JSONObject()
                entry.put("modelName", GEMINI_API_MODELS_BASE + model.cliId)
                entry.put("label", model.displayName.ifBlank { model.cliId })
                customModels.put(model.cliId, entry)
            }
            val config = JSONObject()
            config.put("customModels", customModels)
            root.put("customModelsConfig", config)
            writeSettings(file, root)
            AppLogger.d(TAG, "Wrote ${models.size} custom models to CLI settings")
        } catch (e: Exception) {
            AppLogger.log(TAG, "Failed to write custom models to CLI settings: ${e.message}", true)
        }
    }
}
