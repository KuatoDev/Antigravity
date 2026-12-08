package id.vern.antigravity.service

import android.content.Context
import android.util.Log
import id.vern.antigravity.oauth.AuthModeStore
import id.vern.antigravity.oauth.ProviderRegistry
import id.vern.antigravity.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

// One message in a Muse Responses API turn. Roles follow the
// Responses API typed items: a user turn is sent as input_text, a
// replayed assistant turn as output_text (Meta docs, verified
// 8 Dec 2026: plain {role, content} arrays cannot carry the chain
// of thought; typed items can).
data class MuseInputMessage(
    val role: String,
    val text: String
)

sealed interface MuseChatResult {
    data class Success(val text: String) : MuseChatResult
    data class HttpError(val code: Int, val message: String, val retrySeconds: Long? = null) : MuseChatResult
    data class NetworkError(val message: String) : MuseChatResult
}

// Direct-API driver for the Muse provider (Meta Model API,
// https://api.meta.ai/v1). Muse is a model, not an agent: no
// binary, no adapter, no ACP, no file tools, no edits — chat only.
// The catalog comes from GET /v1/models at runtime, never from a
// hardcoded list; availability is probed by MuseModelProbeService
// with the same verdict taxonomy as the Gemini probe.
object MuseApiService {
    private const val TAG = "MuseApi"
    private const val RESPONSES_PATH = "/responses"
    private const val MODELS_PATH = "/models"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000

    // In-flight streamed turns, by conversation id, so a stop, a
    // stall watchdog, or a turn cancel can disconnect the HTTP
    // connection instead of waiting out the read timeout. The
    // cancelled set marks connections whose disconnect was a
    // deliberate cancel, so the read failure surfaces as a
    // CancellationException (the ViewModel's turn job handles that
    // exactly like an ACP turn stop) instead of a network error.
    private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()
    private val cancelledConvs = ConcurrentHashMap.newKeySet<String>()

    // The active Muse key plus its endpoint: the key's own baseUrl
    // override wins, otherwise the registry default
    // (https://api.meta.ai/v1). Null when no Muse key is active.
    fun resolveEndpoint(context: Context): Pair<String, String>? {
        val entry = AuthModeStore.getActiveMuseKeyEntry(context) ?: return null
        val key = entry.key.trim()
        if (key.isEmpty()) return null
        val baseUrl = entry.baseUrl?.trim()?.ifBlank { null }
            ?: ProviderRegistry.MUSE.baseUrl
            ?: return null
        return baseUrl to key
    }

    // Live catalog from GET /v1/models (OpenAI-compatible list):
    // bare model IDs, no names, no modalities — the display name is
    // derived from the ID itself (AgyModelsService.displayNameForId),
    // never from a curated list. Non-chat entries (image, voice,
    // segmentation) are left in the list here; the probe classifies
    // them NOT_CHAT and the picker hides them.
    suspend fun fetchModels(context: Context): CliModelsResult = withContext(Dispatchers.IO) {
        val endpoint = resolveEndpoint(context)
            ?: return@withContext CliModelsResult(error = "Muse API key is not set")
        val (baseUrl, apiKey) = endpoint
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
                val line = "Muse model fetch failed: HTTP $code [key $keyTag]"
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
                            provider = "Muse",
                            effort = ""
                        )
                    )
                }
            }
            val distinct = models.distinctBy { it.cliId }
            val line = "Muse model fetch: ${distinct.size} models [key $keyTag]"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            CliModelsResult(models = distinct)
        } catch (e: Exception) {
            val line = "Muse model fetch failed: ${exceptionReason(e)} [key $keyTag]"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            CliModelsResult(error = exceptionReason(e))
        }
    }

    // Effort variants for a Muse base model, synthesized from the
    // app's shared effort vocabulary (EFFORT_LEVELS) — the same
    // levels the picker already offers for Gemini families, so a
    // Muse family gets reasoning chips with no dialog change. The
    // MODELS come from the live catalog; only the effort levels come
    // from the protocol enum (Responses reasoning.effort:
    // minimal/low/medium/high/xhigh/max). A catalog ID that already
    // carries an effort suffix is a variant by itself and gets no
    // stacked suffix. The probe keeps the base IDs: variant IDs are
    // not real model IDs on the API.
    fun deriveEffortVariants(baseModels: List<CliModel>): List<CliModel> {
        if (baseModels.isEmpty()) return emptyList()
        val out = mutableListOf<CliModel>()
        for (base in baseModels) {
            if (AgyModelsService.effortSuffixOf(base.cliId) != null) continue
            for (effort in AgyModelsService.EFFORT_LEVELS) {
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

    // One streamed chat turn over POST /v1/responses (the Responses
    // API is Meta's recommended endpoint: it carries reasoning, and
    // the full history is re-sent each turn as typed input items, so
    // no server-side session state is needed). Deltas arrive through
    // onDelta as the SSE stream yields response.output_text.delta
    // events. A 400 that names reasoning means this model rejects
    // the requested effort value (e.g. max on a model that does not
    // offer it): the turn is retried once without reasoning, i.e.
    // with the API default effort, before the error is reported.
    suspend fun streamChat(
        context: Context,
        modelId: String,
        effort: String?,
        input: List<MuseInputMessage>,
        convId: String,
        onDelta: (String) -> Unit
    ): MuseChatResult = withContext(Dispatchers.IO) {
        val endpoint = resolveEndpoint(context)
            ?: return@withContext MuseChatResult.NetworkError("no Muse API key")
        val (baseUrl, apiKey) = endpoint
        val keyTag = keyFingerprintShort(apiKey)
        var useReasoning = mapEffort(effort) != null
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val result = streamChatAttempt(
                baseUrl = baseUrl,
                apiKey = apiKey,
                modelId = modelId,
                effort = if (useReasoning) mapEffort(effort) else null,
                input = input,
                convId = convId,
                keyTag = keyTag,
                onDelta = onDelta
            )
            if (result is MuseChatResult.HttpError && result.code == 400 && useReasoning &&
                result.message.contains("reasoning", ignoreCase = true)
            ) {
                val line = "Muse turn retrying without reasoning.effort: model rejected effort [key $keyTag]"
                Log.d(TAG, line)
                AppLogger.d(TAG, line)
                useReasoning = false
                continue
            }
            return@withContext result
        }
        MuseChatResult.NetworkError("request failed")
    }

    // Disconnects an in-flight streamed turn. Only marks the turn
    // cancelled when a connection is actually running for it, so a
    // stale call can never cancel a later turn on the same
    // conversation.
    fun cancelStream(convId: String) {
        val conn = activeConnections[convId] ?: return
        cancelledConvs.add(convId)
        try {
            conn.disconnect()
        } catch (e: Exception) {
        }
    }

    private fun streamChatAttempt(
        baseUrl: String,
        apiKey: String,
        modelId: String,
        effort: String?,
        input: List<MuseInputMessage>,
        convId: String,
        keyTag: String,
        onDelta: (String) -> Unit
    ): MuseChatResult {
        var conn: HttpURLConnection? = null
        try {
            conn = URL("${baseUrl.trimEnd('/')}$RESPONSES_PATH").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "text/event-stream")
            activeConnections[convId] = conn
            val body = buildRequestBody(modelId, effort, input)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = readErrorBody(conn)
                val retrySeconds = parseRetryAfter(conn)
                conn.disconnect()
                return MuseChatResult.HttpError(code, errorMessage(errBody, code), retrySeconds)
            }
            val textSb = StringBuilder()
            try {
                conn.inputStream.bufferedReader().useLines { lines ->
                    for (raw in lines) {
                        if (cancelledConvs.contains(convId)) throw CancellationException("Muse stream cancelled")
                        val line = raw.trim()
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue
                        val event = try {
                            JSONObject(data)
                        } catch (e: Exception) {
                            continue
                        }
                        when (event.optString("type")) {
                            "response.output_text.delta" -> {
                                val delta = event.optString("delta")
                                if (delta.isNotEmpty()) {
                                    textSb.append(delta)
                                    onDelta(delta)
                                }
                            }
                            "response.failed", "response.incomplete" -> {
                                val errorObj = event.optJSONObject("response")?.optJSONObject("error")
                                    ?: event.optJSONObject("error")
                                val message = errorObj?.optString("message", "")?.takeIf { it.isNotBlank() }
                                val errorType = errorObj?.optString("type", "") ?: ""
                                val mappedCode = when {
                                    errorType.contains("rate_limit", ignoreCase = true) -> 429
                                    errorType.contains("overloaded", ignoreCase = true) -> 503
                                    else -> 500
                                }
                                return MuseChatResult.HttpError(mappedCode, message ?: "response failed")
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (cancelledConvs.contains(convId)) throw CancellationException("Muse stream cancelled")
                return MuseChatResult.NetworkError(exceptionReason(e))
            } finally {
                try {
                    conn.disconnect()
                } catch (e: Exception) {
                }
            }
            return MuseChatResult.Success(textSb.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (cancelledConvs.contains(convId)) throw CancellationException("Muse stream cancelled")
            return MuseChatResult.NetworkError(exceptionReason(e))
        } finally {
            activeConnections.remove(convId)
            cancelledConvs.remove(convId)
            try {
                conn?.disconnect()
            } catch (e: Exception) {
            }
        }
    }

    private fun buildRequestBody(modelId: String, effort: String?, input: List<MuseInputMessage>): String {
        val root = JSONObject()
        root.put("model", modelId)
        val items = JSONArray()
        for (msg in input) {
            val item = JSONObject()
            item.put("role", msg.role)
            val parts = JSONArray()
            val part = JSONObject()
            part.put("type", if (msg.role == "assistant") "output_text" else "input_text")
            part.put("text", msg.text)
            parts.put(part)
            item.put("content", parts)
            items.put(item)
        }
        root.put("input", items)
        if (effort != null) {
            val reasoning = JSONObject()
            reasoning.put("effort", effort)
            root.put("reasoning", reasoning)
        }
        root.put("stream", true)
        return root.toString()
    }

    // The Responses reasoning.effort values (Meta docs): minimal,
    // low, medium, high, xhigh, max. The app's stored effort uses
    // the shared EFFORT_LEVELS vocabulary (Low/Medium/High/XHigh/
    // Max); minimal is accepted too if a stored value ever carries
    // it. Anything else means "API default": omit reasoning.
    private fun mapEffort(effort: String?): String? {
        val lower = effort?.trim()?.lowercase() ?: return null
        return when (lower) {
            "minimal", "low", "medium", "high", "xhigh", "max" -> lower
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

    // Retry-After is the OpenAI-style rate-limit signal: seconds
    // until the model may be tried again.
    private fun parseRetryAfter(conn: HttpURLConnection): Long? {
        return try {
            conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it > 0 }
        } catch (e: Exception) {
            null
        }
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
}
