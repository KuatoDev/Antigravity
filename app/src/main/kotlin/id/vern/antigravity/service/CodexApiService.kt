package id.vern.antigravity.service

import android.content.Context
import android.util.Log
import id.vern.antigravity.oauth.AuthModeStore
import id.vern.antigravity.oauth.KeyKind
import id.vern.antigravity.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest

// The Codex core's active key plus its endpoint, resolved per key
// kind: an OpenAI key talks to api.openai.com, an OpenRouter key to
// openrouter.ai/api/v1 (both OpenAI-compatible /v1 APIs). A key's
// own baseUrl override wins over the kind default. Null when no
// Codex-compatible key is active.
data class CodexEndpoint(
    val baseUrl: String,
    val apiKey: String,
    val kind: KeyKind,
    val keyEnvVar: String,
    val providerLabel: String
)

// Catalog and endpoint resolution for the Codex provider (OpenAI
// Codex CLI). The model list comes from GET /v1/models on the
// active key's endpoint at runtime, never from a hardcoded list:
// OpenAI returns its own models for an OpenAI key, OpenRouter
// returns its catalog (slugs like openai/gpt-5.6-sol) for an
// OpenRouter key. Availability is probed by
// CodexModelProbeService with the same verdict taxonomy as the
// Gemini/Muse probes.
object CodexApiService {
    private const val TAG = "CodexApi"
    private const val MODELS_PATH = "/models"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 15_000

    const val OPENAI_BASE_URL = "https://api.openai.com/v1"
    const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"

    // Codex reasoning effort levels (config key
    // model_reasoning_effort, verified from OpenAI/Codex docs and
    // the OpenRouter Codex guide, 8 Dec 2026): minimal, low,
    // medium, high, xhigh. Codex has no "max": the app's Max maps
    // to xhigh in mapEffort, its highest level.
    val CODEX_EFFORT_LEVELS = listOf("Low", "Medium", "High", "XHigh")

    fun resolveEndpoint(context: Context): CodexEndpoint? {
        val entry = AuthModeStore.getActiveCodexKeyEntry(context) ?: return null
        val key = entry.key.trim()
        if (key.isEmpty()) return null
        val override = entry.baseUrl?.trim()?.ifBlank { null }
        return when (entry.kind) {
            KeyKind.OPENROUTER_API_KEY -> CodexEndpoint(
                baseUrl = override ?: OPENROUTER_BASE_URL,
                apiKey = key,
                kind = entry.kind,
                keyEnvVar = "OPENROUTER_API_KEY",
                providerLabel = "OpenRouter"
            )
            KeyKind.OPENAI_API_KEY -> CodexEndpoint(
                baseUrl = override ?: OPENAI_BASE_URL,
                apiKey = key,
                kind = entry.kind,
                keyEnvVar = "OPENAI_API_KEY",
                providerLabel = "OpenAI"
            )
            else -> null
        }
    }

    // Live catalog from GET /v1/models (OpenAI-compatible list):
    // bare model IDs; the display name is derived from the ID
    // itself (AgyModelsService.displayNameForId), never from a
    // curated list. Non-chat entries (embeddings, TTS, image)
    // stay in the list here; the probe classifies them NOT_CHAT
    // and the picker hides them. OpenRouter slugs contain "/" and
    // may end in ":free" — AgyModelsService.isRealAiModel accepts
    // those shapes, so the whole catalog survives the filter.
    suspend fun fetchModels(context: Context): CliModelsResult = withContext(Dispatchers.IO) {
        val endpoint = resolveEndpoint(context)
            ?: return@withContext CliModelsResult(error = "Codex API key is not set")
        val (baseUrl, apiKey, _, _, providerLabel) = endpoint
        val keyTag = keyFingerprintShort(apiKey)
        try {
            val conn = URL("${baseUrl.trimEnd('/')}$MODELS_PATH").openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = CONNECT_TIMEOUT_MS
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = readErrorBody(conn)
                conn.disconnect()
                val line = "Codex model fetch failed: HTTP $code [key $keyTag]"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return@withContext CliModelsResult(
                    error = "HTTP $code",
                    detail = errorMessage(errBody, code).take(200).ifBlank { null }
                )
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val root = JSONObject(body)
            val arr = root.optJSONArray("data")
            val models = mutableListOf<CliModel>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val entry = arr.optJSONObject(i) ?: continue
                    val id = entry.optString("id").trim()
                    if (id.isBlank()) continue
                    if (!AgyModelsService.isRealAiModel(id)) continue
                    val displayName = AgyModelsService.displayNameForId(id).ifBlank { id }
                    models.add(
                        CliModel(
                            cliId = id,
                            displayName = displayName,
                            label = displayName,
                            provider = providerLabel,
                            effort = ""
                        )
                    )
                }
            }
            val distinct = models.distinctBy { it.cliId }
            val line = "Codex model fetch: ${distinct.size} models ($providerLabel) [key $keyTag]"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            CliModelsResult(models = distinct)
        } catch (e: Exception) {
            val line = "Codex model fetch failed: ${exceptionReason(e)} [key $keyTag]"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            CliModelsResult(error = exceptionReason(e))
        }
    }

    // Effort variants for a Codex base model, from the app's shared
    // effort vocabulary restricted to the levels Codex actually
    // accepts (CODEX_EFFORT_LEVELS — no Max). The MODELS come from
    // the live catalog; only the effort levels come from the
    // protocol vocabulary. A catalog ID that already carries an
    // effort suffix is a variant by itself and gets no stacked
    // suffix. The probe keeps the base IDs: variant IDs are not
    // real model IDs on the API.
    fun deriveEffortVariants(baseModels: List<CliModel>): List<CliModel> {
        if (baseModels.isEmpty()) return emptyList()
        val out = mutableListOf<CliModel>()
        for (base in baseModels) {
            if (AgyModelsService.effortSuffixOf(base.cliId) != null) continue
            for (effort in CODEX_EFFORT_LEVELS) {
                out.add(
                    CliModel(
                        cliId = "${base.cliId}-${effort.lowercase()}",
                        displayName = base.displayName,
                        label = base.displayName,
                        provider = base.provider,
                        effort = effort
                    )
                )
            }
        }
        return out
    }

    // Maps the app's stored effort to a Codex
    // model_reasoning_effort value. Codex accepts minimal, low,
    // medium, high, xhigh; the app's Max has no Codex equivalent,
    // so it maps to xhigh, the highest Codex level. Anything else
    // means "API default": omit the effort.
    fun mapEffort(effort: String?): String? {
        val lower = effort?.trim()?.lowercase() ?: return null
        return when (lower) {
            "minimal", "low", "medium", "high", "xhigh" -> lower
            "max" -> "xhigh"
            else -> null
        }
    }

    private fun readErrorBody(conn: HttpURLConnection): String {
        return try {
            conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    // Short reason for an HTTP error response: the API error
    // message's first line, truncated. Falls back to the bare code
    // when the body carries no message. Never includes the key.
    private fun errorMessage(errBody: String, code: Int): String {
        try {
            val message = JSONObject(errBody).optJSONObject("error")?.optString("message", "") ?: ""
            val firstLine = message.lineSequence().firstOrNull()?.trim().orEmpty()
            if (firstLine.isNotBlank()) return firstLine.take(200)
        } catch (e: Exception) {
        }
        return "HTTP $code"
    }

    // Short reason for a request that threw instead of answering:
    // the exception kind and its first-line message, truncated. The
    // message never carries the request URL or the API key.
    private fun exceptionReason(e: Exception): String {
        val detail = e.message?.lineSequence()?.firstOrNull()?.trim().orEmpty().take(120)
        return when (e) {
            is SocketTimeoutException -> if (detail.isBlank()) "timeout" else "timeout: $detail"
            is UnknownHostException -> if (detail.isBlank()) "DNS error" else "DNS error: $detail"
            is IOException -> if (detail.isBlank()) "network error" else "network error: $detail"
            else -> if (detail.isBlank()) e.javaClass.simpleName else "${e.javaClass.simpleName}: $detail"
        }
    }

    // First 8 hex chars of the key's SHA-256, for logs only. The key
    // value itself is never logged.
    fun keyFingerprintShort(key: String): String {
        return try {
            MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(8)
        } catch (e: Exception) {
            "?"
        }
    }
}
