package id.vern.antigravity.service

import android.content.Context
import android.util.Log
import id.vern.antigravity.oauth.AuthModeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

enum class ModelChatVerdict {
    CHAT,
    NOT_CHAT,
    UNKNOWN
}

object GeminiModelProbeService {
    private const val TAG = "GeminiModelProbe"
    private const val PREFS_NAME = "gemini_model_probe_prefs"
    private const val KEY_FINGERPRINT = "probe_key_fingerprint"
    private const val KEY_VERDICTS_JSON = "probe_verdicts_json"
    private const val GENERATE_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val PROBE_DELAY_MS = 1200L
    private const val MAX_PROBES_PER_CYCLE = 8
    private const val UNKNOWN_RETRY_AFTER_MS = 60L * 60L * 1000L

    private fun keyFingerprint(apiKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(apiKey.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun readEntries(context: Context): MutableMap<String, Pair<ModelChatVerdict, Long>> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = AuthModeStore.getGeminiApiKey(context).trim()
        val entries = mutableMapOf<String, Pair<ModelChatVerdict, Long>>()
        if (apiKey.isEmpty()) return entries
        val fingerprint = keyFingerprint(apiKey)
        val storedFingerprint = prefs.getString(KEY_FINGERPRINT, null)
        if (storedFingerprint != fingerprint) {
            prefs.edit()
                .putString(KEY_FINGERPRINT, fingerprint)
                .remove(KEY_VERDICTS_JSON)
                .apply()
            return entries
        }
        val raw = prefs.getString(KEY_VERDICTS_JSON, null) ?: return entries
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return entries
        }
        val keys = root.keys()
        while (keys.hasNext()) {
            val modelId = keys.next()
            val entry = root.optJSONObject(modelId) ?: continue
            val verdict = try {
                ModelChatVerdict.valueOf(entry.optString("v", "UNKNOWN"))
            } catch (e: IllegalArgumentException) {
                ModelChatVerdict.UNKNOWN
            }
            entries[modelId] = verdict to entry.optLong("t", 0L)
        }
        return entries
    }

    private fun writeEntries(context: Context, entries: Map<String, Pair<ModelChatVerdict, Long>>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val root = JSONObject()
        for ((modelId, verdictAndTime) in entries) {
            val entry = JSONObject()
            entry.put("v", verdictAndTime.first.name)
            entry.put("t", verdictAndTime.second)
            root.put(modelId, entry)
        }
        prefs.edit().putString(KEY_VERDICTS_JSON, root.toString()).apply()
    }

    fun getVerdicts(context: Context): Map<String, ModelChatVerdict> {
        return readEntries(context).mapValues { it.value.first }
    }

    fun clearVerdicts(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_FINGERPRINT)
            .remove(KEY_VERDICTS_JSON)
            .apply()
    }

    suspend fun probeModel(context: Context, modelId: String): ModelChatVerdict = withContext(Dispatchers.IO) {
        val outcome = probeModelWithCode(context, modelId)
        val entries = readEntries(context)
        entries[modelId] = outcome.verdict to System.currentTimeMillis()
        writeEntries(context, entries)
        outcome.verdict
    }

    private data class ProbeOutcome(
        val verdict: ModelChatVerdict,
        val httpCode: Int?
    )

    // A 429 whose quota limit is 0 means the model has no free allowance
    // at all for this key, so it fails on every attempt: it is unusable
    // for chat, not merely busy. Any other 429 stays UNKNOWN.
    private fun hasZeroQuotaLimit(errBody: String): Boolean {
        return Regex("limit:\\s*0([,}\\s])", RegexOption.IGNORE_CASE).containsMatchIn(errBody)
    }

    private suspend fun probeModelWithCode(context: Context, modelId: String): ProbeOutcome = withContext(Dispatchers.IO) {
        val apiKey = AuthModeStore.getGeminiApiKey(context).trim()
        if (apiKey.isEmpty()) return@withContext ProbeOutcome(ModelChatVerdict.UNKNOWN, null)
        val encodedId = URLEncoder.encode(modelId, "UTF-8")
        try {
            val conn = URL("$GENERATE_ENDPOINT/$encodedId:generateContent").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.setRequestProperty("Content-Type", "application/json")
            val body = "{\"contents\":[{\"parts\":[{\"text\":\"OK\"}]}],\"generationConfig\":{\"responseModalities\":[\"TEXT\"],\"maxOutputTokens\":1}}"
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                try {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } catch (e: Exception) {
                }
                conn.disconnect()
                return@withContext ProbeOutcome(ModelChatVerdict.CHAT, code)
            }
            val errBody = try {
                conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            } catch (e: Exception) {
                ""
            }
            conn.disconnect()
            val verdict = when {
                code == 404 -> ModelChatVerdict.NOT_CHAT
                code == 400 && (errBody.contains("API_KEY_INVALID", ignoreCase = true) || errBody.contains("API key not valid", ignoreCase = true)) -> ModelChatVerdict.UNKNOWN
                code == 400 -> ModelChatVerdict.NOT_CHAT
                code == 429 && hasZeroQuotaLimit(errBody) -> ModelChatVerdict.NOT_CHAT
                else -> ModelChatVerdict.UNKNOWN
            }
            ProbeOutcome(verdict, code)
        } catch (e: Exception) {
            ProbeOutcome(ModelChatVerdict.UNKNOWN, null)
        }
    }

    suspend fun probeUncachedModels(
        context: Context,
        models: List<CliModel>,
        prioritizeId: String? = null,
        onVerdict: (String, ModelChatVerdict) -> Unit
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = readEntries(context)
        val pending = models.filter { model ->
            val entry = cached[model.cliId]
            entry == null || (entry.first == ModelChatVerdict.UNKNOWN && now - entry.second >= UNKNOWN_RETRY_AFTER_MS)
        }.sortedByDescending { it.cliId == prioritizeId }
            .take(MAX_PROBES_PER_CYCLE)
        for ((index, model) in pending.withIndex()) {
            if (index > 0) delay(PROBE_DELAY_MS)
            val outcome = probeModelWithCode(context, model.cliId)
            val entries = readEntries(context)
            entries[model.cliId] = outcome.verdict to System.currentTimeMillis()
            writeEntries(context, entries)
            onVerdict(model.cliId, outcome.verdict)
            Log.d(TAG, "Probe ${model.cliId}: ${outcome.verdict} (HTTP ${outcome.httpCode ?: "?"})")
            if (outcome.httpCode == 429) {
                Log.d(TAG, "Probe stopped for this cycle: rate limited (429)")
                break
            }
        }
    }
}
