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

// The Claude core's active key plus its endpoint, resolved per key
// kind: an Anthropic key talks to api.anthropic.com with
// ANTHROPIC_API_KEY, an OpenRouter key to openrouter.ai/api with
// ANTHROPIC_AUTH_TOKEN (and ANTHROPIC_API_KEY explicitly empty, or
// the CLI falls back to Anthropic — OpenRouter Claude Code guide,
// verified 8 Dec 2026), and a Muse key to api.meta.ai with
// ANTHROPIC_AUTH_TOKEN as a bearer token (Meta Model API docs,
// verified 8 Dec 2026: the Messages endpoint is Anthropic-
// compatible, so Muse drives the full Claude Code agent). A key's
// own baseUrl override wins over the kind default; the override is
// the API root WITHOUT /v1, because the CLI appends /v1/messages
// itself. modelOverride is the key's pinned model, used only when
// the picker has no selection. Null when no Claude-compatible key
// is active.
data class ClaudeEndpoint(
    val baseUrl: String,
    val apiKey: String,
    val kind: KeyKind,
    val keyEnvVar: String,
    val providerLabel: String,
    val modelOverride: String?
)

// Catalog and endpoint resolution for the Claude provider (Claude
// Code CLI). The model list comes from GET /v1/models on the
// active key's endpoint at runtime, never from a hardcoded list:
// Anthropic returns its own models for an Anthropic key,
// OpenRouter returns its catalog (slugs like google/gemini-...)
// for an OpenRouter key, and Meta returns the Muse models for a
// Muse key. Claude has no effort knob, so unlike the
// Muse and Codex catalogs there are no effort variants to derive:
// the catalog is the base IDs as-is, and the probe
// (ClaudeModelProbeService) classifies them with the same verdict
// taxonomy as the other providers.
object ClaudeApiService {
    private const val TAG = "ClaudeApi"
    private const val MODELS_PATH = "/v1/models"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_MODEL_PAGES = 5

    const val ANTHROPIC_BASE_URL = "https://api.anthropic.com"
    const val OPENROUTER_BASE_URL = "https://openrouter.ai/api"
    // Meta Model API host for a Muse key in the Claude core: the
    // CLI appends /v1/messages, so no /v1 suffix here (the Muse
    // direct provider's base carries /v1 instead, because it calls
    // /responses and /models under it).
    const val MUSE_BASE_URL = "https://api.meta.ai"

    // Anthropic API version header value (required on every
    // Anthropic API call alongside x-api-key). A protocol
    // constant, not a model ID.
    const val ANTHROPIC_VERSION = "2023-06-01"

    fun resolveEndpoint(context: Context): ClaudeEndpoint? {
        val entry = AuthModeStore.getActiveClaudeKeyEntry(context) ?: return null
        val key = entry.key.trim()
        if (key.isEmpty()) return null
        val override = entry.baseUrl?.trim()?.ifBlank { null }
        val modelOverride = entry.modelOverride?.trim()?.ifBlank { null }
        return when (entry.kind) {
            KeyKind.OPENROUTER_API_KEY -> ClaudeEndpoint(
                baseUrl = override ?: OPENROUTER_BASE_URL,
                apiKey = key,
                kind = entry.kind,
                keyEnvVar = "ANTHROPIC_AUTH_TOKEN",
                providerLabel = "OpenRouter",
                modelOverride = modelOverride
            )
            KeyKind.ANTHROPIC_API_KEY -> ClaudeEndpoint(
                baseUrl = override ?: ANTHROPIC_BASE_URL,
                apiKey = key,
                kind = entry.kind,
                keyEnvVar = "ANTHROPIC_API_KEY",
                providerLabel = "Anthropic",
                modelOverride = modelOverride
            )
            KeyKind.MODEL_API_KEY -> ClaudeEndpoint(
                // The same vault entry may carry a baseUrl override
                // written for the Muse direct provider, whose base
                // ends in /v1; the Claude CLI appends /v1/messages
                // itself, so strip a trailing /v1 or the request
                // would land on /v1/v1/messages.
                baseUrl = override?.trimEnd('/')?.removeSuffix("/v1") ?: MUSE_BASE_URL,
                apiKey = key,
                kind = entry.kind,
                keyEnvVar = "ANTHROPIC_AUTH_TOKEN",
                providerLabel = "Muse",
                modelOverride = modelOverride
            )
            else -> null
        }
    }

    // Live catalog from GET /v1/models: bare model IDs; the
    // display name comes from the API's own display_name when it
    // sends one (Anthropic does), else derived from the ID itself
    // (AgyModelsService.displayNameForId) — never from a curated
    // list. Non-chat entries stay in the list here; the probe
    // classifies them NOT_CHAT and the picker hides them.
    // OpenRouter slugs contain "/" and may end in ":free" —
    // AgyModelsService.isRealAiModel accepts those shapes, so the
    // whole catalog survives the filter. Anthropic paginates with
    // has_more/after_id; follow it (bounded) so a long catalog is
    // not silently truncated.
    suspend fun fetchModels(context: Context): CliModelsResult = withContext(Dispatchers.IO) {
        val endpoint = resolveEndpoint(context)
            ?: return@withContext CliModelsResult(error = "Claude API key is not set")
        val keyTag = keyFingerprintShort(endpoint.apiKey)
        try {
            val models = mutableListOf<CliModel>()
            var afterId: String? = null
            var pages = 0
            while (pages < MAX_MODEL_PAGES) {
                pages++
                // Anthropic paginates with limit/after_id; Meta's
                // OpenAI-compatible list takes no query (same call
                // the Muse direct provider makes).
                val query = if (endpoint.kind == KeyKind.MODEL_API_KEY) {
                    ""
                } else {
                    buildString {
                        append("?limit=1000")
                        if (!afterId.isNullOrBlank()) append("&after_id=").append(afterId)
                    }
                }
                val conn = URL("${endpoint.baseUrl.trimEnd('/')}$MODELS_PATH$query")
                    .openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                applyAuthHeaders(conn, endpoint)
                val code = conn.responseCode
                if (code !in 200..299) {
                    val errBody = readErrorBody(conn)
                    conn.disconnect()
                    val line = "Claude model fetch failed: HTTP $code [key $keyTag]"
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
                var lastId: String? = null
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val entry = arr.optJSONObject(i) ?: continue
                        val id = entry.optString("id").trim()
                        if (id.isBlank()) continue
                        lastId = id
                        if (!AgyModelsService.isRealAiModel(id)) continue
                        val displayName = entry.optString("display_name").trim()
                            .ifBlank { AgyModelsService.displayNameForId(id) }
                            .ifBlank { id }
                        models.add(
                            CliModel(
                                cliId = id,
                                displayName = displayName,
                                label = displayName,
                                provider = endpoint.providerLabel,
                                effort = ""
                            )
                        )
                    }
                }
                val hasMore = root.optBoolean("has_more", false)
                if (!hasMore || lastId.isNullOrBlank()) break
                afterId = lastId
            }
            val distinct = models.distinctBy { it.cliId }
            val line = "Claude model fetch: ${distinct.size} models (${endpoint.providerLabel}) [key $keyTag]"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            CliModelsResult(models = distinct)
        } catch (e: Exception) {
            val line = "Claude model fetch failed: ${exceptionReason(e)} [key $keyTag]"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            CliModelsResult(error = exceptionReason(e))
        }
    }

    // Auth headers per key kind, shared with the probe service:
    // Anthropic wants x-api-key plus the API version header,
    // OpenRouter and Meta want a Bearer token.
    fun applyAuthHeaders(conn: HttpURLConnection, endpoint: ClaudeEndpoint) {
        if (endpoint.kind == KeyKind.ANTHROPIC_API_KEY) {
            conn.setRequestProperty("x-api-key", endpoint.apiKey)
            conn.setRequestProperty("anthropic-version", ANTHROPIC_VERSION)
        } else {
            conn.setRequestProperty("Authorization", "Bearer ${endpoint.apiKey}")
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
    // message's first line, truncated. Falls back to the bare
    // code when the body carries no message. Never includes the
    // key.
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
    // the exception kind and its first-line message, truncated.
    // The message never carries the request URL or the API key.
    private fun exceptionReason(e: Exception): String {
        val detail = e.message?.lineSequence()?.firstOrNull()?.trim().orEmpty().take(120)
        return when (e) {
            is SocketTimeoutException -> if (detail.isBlank()) "timeout" else "timeout: $detail"
            is UnknownHostException -> if (detail.isBlank()) "DNS error" else "DNS error: $detail"
            is IOException -> if (detail.isBlank()) "network error" else "network error: $detail"
            else -> if (detail.isBlank()) e.javaClass.simpleName else "${e.javaClass.simpleName}: $detail"
        }
    }

    // First 8 hex chars of the key's SHA-256, for logs only. The
    // key value itself is never logged.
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
