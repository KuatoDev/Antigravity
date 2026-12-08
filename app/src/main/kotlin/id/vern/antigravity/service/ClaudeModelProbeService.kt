package id.vern.antigravity.service

import android.content.Context
import android.util.Log
import id.vern.antigravity.oauth.AuthModeStore
import id.vern.antigravity.oauth.KeyKind
import id.vern.antigravity.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest

// Availability probe for the Claude provider (Claude Code CLI).
// Same verdict taxonomy as the Gemini/Muse/Codex probes
// (ModelChatVerdict CHAT / NOT_CHAT / UNKNOWN, 429 and 503
// handling, ProbeEntry shape), same per-key-fingerprint verdict
// store, same sweep shape — only the endpoint, auth, and error
// shapes differ. A minimal call decides whether a model can do
// chat for this key:
// 200 = chat-capable; 404 = no such model for this key; 400 = the
// model cannot take a text chat call, unless the key itself is
// invalid; 429/503 = the server answered, so the model stays
// visible with its limit or overload label; timeout/DNS/network =
// no server answer, hidden.
// The probe call itself is HTTP, not a Claude run: an Anthropic
// or Muse key probes POST /v1/messages (max_tokens 1; Meta's
// Messages endpoint is Anthropic-compatible), an OpenRouter key
// probes POST /v1/chat/completions (max_tokens 1, the universal
// OpenAI-compatible shape every OpenRouter model speaks). The
// verdict store is this service's own prefs file, separate from
// the Muse direct provider's, so the same Muse key's verdicts
// never collide between the two paths.
object ClaudeModelProbeService {
    private const val TAG = "ClaudeModelProbe"
    private const val PREFS_NAME = "claude_model_probe_prefs"
    // One verdict map keyed by key fingerprint, so switching keys
    // keeps each key's own verdicts — same shape as the other
    // probe stores, in its own prefs file.
    private const val KEY_VERDICTS_BY_KEY_JSON = "probe_verdicts_by_key_json"
    private const val PROBE_DELAY_MS = 1200L
    private const val UNKNOWN_RETRY_AFTER_MS = 60L * 60L * 1000L
    // Backoff pause after a burst of rate limiting, before the
    // sweep resumes the remaining due models on its own. The
    // server's Retry-After may stretch a pause up to 5 minutes.
    private const val PROBE_BACKOFF_PAUSE_MS = 60_000L
    private const val PROBE_BACKOFF_MAX_MS = 300_000L
    private const val MAX_BACKOFF_ROUNDS = 5

    private fun keyFingerprint(apiKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(apiKey.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun readEntries(context: Context): MutableMap<String, ProbeEntry> {
        val apiKey = AuthModeStore.getClaudeApiKey(context).trim()
        val entries = mutableMapOf<String, ProbeEntry>()
        if (apiKey.isEmpty()) return entries
        val fingerprint = keyFingerprint(apiKey)
        val verdictMap = readVerdictMap(context)
        val root = verdictMap.optJSONObject(fingerprint) ?: return entries
        parseEntriesObject(root, entries)
        return entries
    }

    private fun parseEntriesObject(root: JSONObject, entries: MutableMap<String, ProbeEntry>) {
        val keys = root.keys()
        while (keys.hasNext()) {
            val modelId = keys.next()
            val entry = root.optJSONObject(modelId) ?: continue
            val verdict = try {
                ModelChatVerdict.valueOf(entry.optString("v", "UNKNOWN"))
            } catch (e: IllegalArgumentException) {
                ModelChatVerdict.UNKNOWN
            }
            entries[modelId] = ProbeEntry(
                verdict = verdict,
                probedAt = entry.optLong("t", 0L),
                httpCode = if (entry.has("c")) entry.optInt("c") else null,
                retrySeconds = if (entry.has("r")) entry.optLong("r") else null,
                quotaKind = entry.optString("k").ifBlank { null },
                quotaWindow = entry.optString("w").ifBlank { null },
                quotaLimit = if (entry.has("l")) entry.optLong("l") else null,
                quotaMetric = entry.optString("m").ifBlank { null }
            )
        }
    }

    private fun readVerdictMap(context: Context): JSONObject {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_VERDICTS_BY_KEY_JSON, null)
        return try {
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        } catch (e: Exception) {
            JSONObject()
        }
    }

    private fun writeEntries(context: Context, entries: Map<String, ProbeEntry>) {
        val apiKey = AuthModeStore.getClaudeApiKey(context).trim()
        if (apiKey.isEmpty()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val root = JSONObject()
        for ((modelId, probeEntry) in entries) {
            val entry = JSONObject()
            entry.put("v", probeEntry.verdict.name)
            entry.put("t", probeEntry.probedAt)
            probeEntry.httpCode?.let { entry.put("c", it) }
            probeEntry.retrySeconds?.let { entry.put("r", it) }
            probeEntry.quotaKind?.let { entry.put("k", it) }
            probeEntry.quotaWindow?.let { entry.put("w", it) }
            probeEntry.quotaLimit?.let { entry.put("l", it) }
            probeEntry.quotaMetric?.let { entry.put("m", it) }
            root.put(modelId, entry)
        }
        val map = readVerdictMap(context)
        map.put(keyFingerprint(apiKey), root)
        prefs.edit().putString(KEY_VERDICTS_BY_KEY_JSON, map.toString()).apply()
    }

    fun getEntries(context: Context): Map<String, ProbeEntry> {
        return readEntries(context)
    }

    fun getEntry(context: Context, modelId: String): ProbeEntry? {
        return readEntries(context)[modelId]
    }

    // Clears only the active key's verdicts; other keys keep theirs.
    fun clearVerdicts(context: Context) {
        val apiKey = AuthModeStore.getClaudeApiKey(context).trim()
        if (apiKey.isEmpty()) return
        clearVerdictsForFingerprint(context, keyFingerprint(apiKey))
    }

    // Drops the verdicts of one key value, e.g. when that key is
    // deleted from the vault. The value itself is never logged.
    fun clearVerdictsForKey(context: Context, apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) return
        clearVerdictsForFingerprint(context, keyFingerprint(trimmed))
    }

    private fun clearVerdictsForFingerprint(context: Context, fingerprint: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val map = readVerdictMap(context)
        if (!map.has(fingerprint)) return
        map.remove(fingerprint)
        prefs.edit().putString(KEY_VERDICTS_BY_KEY_JSON, map.toString()).apply()
    }

    suspend fun probeModel(context: Context, modelId: String): ProbeEntry = withContext(Dispatchers.IO) {
        val outcome = probeModelWithCode(context, modelId)
        val entries = readEntries(context)
        val entry = entryFromOutcome(outcome, System.currentTimeMillis())
        entries[modelId] = entry
        writeEntries(context, entries)
        logProbeOutcome(context, modelId, outcome)
        entry
    }

    // Records a 429 the driver returned at send time: the model is
    // rate-limited, not unusable — UNKNOWN with httpCode 429, so
    // the picker and Usage show it disabled with its recovery time
    // until the retry delay passes. Anthropic/OpenRouter/Meta 429s
    // carry no quota limit in the turn output, so no quota details
    // are stored.
    suspend fun recordLiveRateLimit(context: Context, modelId: String, retrySeconds: Long?, errBody: String): ProbeEntry = withContext(Dispatchers.IO) {
        val outcome = ProbeOutcome(
            verdict = ModelChatVerdict.UNKNOWN,
            httpCode = 429,
            retrySeconds = retrySeconds,
            reason = httpErrorReason(errBody, 429)
        )
        val entries = readEntries(context)
        val entry = entryFromOutcome(outcome, System.currentTimeMillis())
        entries[modelId] = entry
        writeEntries(context, entries)
        logProbeOutcome(context, modelId, outcome)
        entry
    }

    // Records a 503 the driver returned at send time, using the
    // same shape as the 429 recording: the server answered
    // "overloaded", a definitive state (unlike a timeout, where
    // the server never answered). The entry is UNKNOWN with
    // httpCode 503, so Usage and the picker show the overload
    // label until the model recovers, and the 60-minute re-probe
    // rule still applies.
    suspend fun recordLiveUnavailable(context: Context, modelId: String, errBody: String): ProbeEntry = withContext(Dispatchers.IO) {
        val outcome = ProbeOutcome(
            verdict = ModelChatVerdict.UNKNOWN,
            httpCode = 503,
            retrySeconds = parseRetryDelaySeconds(errBody),
            reason = httpErrorReason(errBody, 503)
        )
        val entries = readEntries(context)
        val entry = entryFromOutcome(outcome, System.currentTimeMillis())
        entries[modelId] = entry
        writeEntries(context, entries)
        logProbeOutcome(context, modelId, outcome)
        entry
    }

    private data class ProbeOutcome(
        val verdict: ModelChatVerdict,
        val httpCode: Int?,
        val retrySeconds: Long? = null,
        val quotaKind: String? = null,
        val quotaWindow: String? = null,
        val quotaLimit: Long? = null,
        val quotaMetric: String? = null,
        val throttled: Boolean = false,
        // Short, safe reason for a failed probe, for Terminal
        // Logs: "HTTP 503: ...", "timeout: Read timed out",
        // "network error: ...". Never includes the request URL or
        // the API key.
        val reason: String? = null
    )

    private fun entryFromOutcome(outcome: ProbeOutcome, probedAt: Long): ProbeEntry {
        return ProbeEntry(
            verdict = outcome.verdict,
            probedAt = probedAt,
            httpCode = outcome.httpCode,
            retrySeconds = outcome.retrySeconds,
            quotaKind = outcome.quotaKind,
            quotaWindow = outcome.quotaWindow,
            quotaLimit = outcome.quotaLimit,
            quotaMetric = outcome.quotaMetric
        )
    }

    // True when an error body says the key itself is rejected,
    // not the model: a bad key must never mark a model NOT_CHAT.
    // Anthropic's 401 says "invalid x-api-key" with type
    // authentication_error; OpenRouter's says "invalid api key".
    private fun isKeyInvalid(errBody: String): Boolean {
        val lower = errBody.lowercase()
        return lower.contains("invalid api key") ||
            lower.contains("invalid_api_key") ||
            lower.contains("invalid x-api-key") ||
            lower.contains("authentication_error") ||
            lower.contains("incorrect api key") ||
            lower.contains("authentication failed") ||
            lower.contains("invalid key")
    }

    // Retry delay for a 429/503: the Retry-After header first,
    // then a "retry in ..." phrase in the error message.
    private fun parseRetryDelaySeconds(conn: HttpURLConnection?, errBody: String): Long? {
        try {
            conn?.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
        } catch (e: Exception) {
        }
        return parseRetryDelayFromText(errBody)
    }

    private fun parseRetryDelaySeconds(errBody: String): Long? {
        return parseRetryDelayFromText(errBody)
    }

    private fun parseRetryDelayFromText(text: String): Long? {
        val retryMatch = Regex(
            "Please retry in (?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+(?:\\.\\d+)?)s)?",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (retryMatch != null) {
            val hours = retryMatch.groupValues[1].toLongOrNull() ?: 0L
            val minutes = retryMatch.groupValues[2].toLongOrNull() ?: 0L
            val seconds = retryMatch.groupValues[3].toDoubleOrNull()?.toLong() ?: 0L
            val total = hours * 3600L + minutes * 60L + seconds
            if (total > 0L) return total
        }
        val plainMatch = Regex(
            "retry in (\\d+)\\s*(?:seconds?|s)\\b",
            RegexOption.IGNORE_CASE
        ).find(text)
        return plainMatch?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }
    }

    // Short reason for an HTTP error response, for Terminal Logs:
    // the API error message's first line, truncated to one line.
    // Falls back to the bare code when the body carries no
    // message.
    private fun httpErrorReason(errBody: String, code: Int): String {
        try {
            val message = JSONObject(errBody).optJSONObject("error")?.optString("message", "") ?: ""
            val firstLine = message.lineSequence().firstOrNull()?.trim().orEmpty()
            if (firstLine.isNotBlank()) return "HTTP $code: ${firstLine.take(120)}"
        } catch (e: Exception) {
        }
        return "HTTP $code"
    }

    // Short reason for a probe that threw instead of answering:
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

    // One line per probe outcome, to Terminal Logs via AppLogger
    // as well as logcat: model ID, verdict, HTTP code, and the
    // failure reason. Failures go to AppLogger.e so they stand
    // out; every other outcome is AppLogger.d.
    private fun logProbeOutcome(context: Context, modelId: String, outcome: ProbeOutcome) {
        val failed = outcome.verdict == ModelChatVerdict.UNKNOWN && outcome.httpCode != 429
        val keyTag = AuthModeStore.getClaudeApiKey(context).trim().let {
            if (it.isEmpty()) "no-key" else keyFingerprint(it).take(8)
        }
        val line = buildString {
            append("Probe $modelId [key $keyTag]: ${outcome.verdict} (HTTP ${outcome.httpCode ?: "?"})")
            outcome.reason?.let { append(" - $it") }
            outcome.retrySeconds?.let { append(", retry in ${it}s") }
        }
        Log.d(TAG, line)
        if (failed) AppLogger.e(TAG, line) else AppLogger.d(TAG, line)
    }

    private suspend fun probeModelWithCode(context: Context, modelId: String): ProbeOutcome = withContext(Dispatchers.IO) {
        val endpoint = ClaudeApiService.resolveEndpoint(context)
            ?: return@withContext ProbeOutcome(ModelChatVerdict.UNKNOWN, null, reason = "no API key")
        try {
            val path = if (endpoint.kind == KeyKind.OPENROUTER_API_KEY) {
                "/v1/chat/completions"
            } else {
                "/v1/messages"
            }
            val conn = URL("${endpoint.baseUrl.trimEnd('/')}$path").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.doOutput = true
            ClaudeApiService.applyAuthHeaders(conn, endpoint)
            conn.setRequestProperty("Content-Type", "application/json")
            val root = JSONObject()
            root.put("model", modelId)
            val messages = JSONArray()
            val userMsg = JSONObject()
            userMsg.put("role", "user")
            userMsg.put("content", "OK")
            messages.put(userMsg)
            root.put("messages", messages)
            root.put("max_tokens", 1)
            conn.outputStream.use { it.write(root.toString().toByteArray(Charsets.UTF_8)) }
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
            val retrySeconds = if (code == 429 || code == 503) parseRetryDelaySeconds(conn, errBody) else null
            conn.disconnect()
            val verdict = when {
                code == 404 -> ModelChatVerdict.NOT_CHAT
                (code == 400 || code == 401 || code == 403) && isKeyInvalid(errBody) -> ModelChatVerdict.UNKNOWN
                code == 400 -> ModelChatVerdict.NOT_CHAT
                else -> ModelChatVerdict.UNKNOWN
            }
            ProbeOutcome(verdict, code, retrySeconds, throttled = code == 429, reason = httpErrorReason(errBody, code))
        } catch (e: Exception) {
            ProbeOutcome(ModelChatVerdict.UNKNOWN, null, reason = exceptionReason(e))
        }
    }

    suspend fun probeUncachedModels(
        context: Context,
        models: List<CliModel>,
        prioritizeId: String? = null,
        // A manual refresh re-probes models whose last check
        // failed, ignoring the 60-minute lockout: a failed check
        // must not leave a model looking unprobed for an hour. The
        // automatic sweep keeps the lockout. Fresh CHAT, NOT_CHAT,
        // and 429-not-due entries are still skipped.
        forceReprobeUnknown: Boolean = false,
        onProgress: (checked: Int, total: Int, currentModelId: String?, backoff: Boolean) -> Unit = { _, _, _, _ -> },
        onVerdict: (String, ModelChatVerdict) -> Unit
    ) = withContext(Dispatchers.IO) {
        // Which models still need a verdict right now: never
        // probed, a stale UNKNOWN, a 429 whose retry time passed,
        // or the selected model due its hourly re-check.
        fun computePending(now: Long): List<CliModel> {
            val cached = readEntries(context)
            return models.filter { model ->
                val entry = cached[model.cliId]
                entry == null || (entry.verdict == ModelChatVerdict.UNKNOWN &&
                    (now - entry.probedAt >= UNKNOWN_RETRY_AFTER_MS || entry.isRetryDue(now) ||
                        (forceReprobeUnknown && entry.httpCode != 429))) ||
                    // Re-check the selected model once an hour: a
                    // CHAT verdict from when its quota still worked
                    // must not keep it selectable forever after the
                    // quota is exhausted.
                    (model.cliId == prioritizeId && entry != null &&
                        now - entry.probedAt >= UNKNOWN_RETRY_AFTER_MS)
            }.sortedByDescending { it.cliId == prioritizeId }
        }
        // No per-cycle cap: the sweep covers every due model. A
        // per-model 429 is that model's verdict — recorded, then
        // the sweep moves on. A burst of rate limiting only pauses
        // this sweep: after a backoff pause it resumes the
        // remaining due models in the same sweep, so no model is
        // left unprobed with the UI pretending the sweep finished.
        var total = 0
        var checked = 0
        var backoffRounds = 0
        var pending = computePending(System.currentTimeMillis())
        total = pending.size
        val sweepKey = AuthModeStore.getClaudeApiKey(context).trim().let { if (it.isEmpty()) "no-key" else keyFingerprint(it).take(8) }
        AppLogger.d(TAG, "Probe sweep started [key $sweepKey]: $total models due${if (forceReprobeUnknown) " (forced re-probe of failed checks)" else ""}")
        onProgress(0, total, null, false)
        while (pending.isNotEmpty()) {
            var backedOff = false
            var backoffDelayMs = PROBE_BACKOFF_PAUSE_MS
            var consecutive429 = 0
            for ((index, model) in pending.withIndex()) {
                if (index > 0) delay(PROBE_DELAY_MS)
                onProgress(checked, total, model.cliId, false)
                val outcome = probeModelWithCode(context, model.cliId)
                val entries = readEntries(context)
                entries[model.cliId] = entryFromOutcome(outcome, System.currentTimeMillis())
                writeEntries(context, entries)
                onVerdict(model.cliId, outcome.verdict)
                logProbeOutcome(context, model.cliId, outcome)
                checked++
                if (outcome.httpCode == 429) {
                    consecutive429++
                    // Honor the server's retry delay when it asks
                    // for longer than the floor pause, capped at 5
                    // minutes.
                    outcome.retrySeconds?.let { retry ->
                        backoffDelayMs = maxOf(
                            backoffDelayMs,
                            minOf(retry * 1000L, PROBE_BACKOFF_MAX_MS)
                        )
                    }
                    if (consecutive429 >= 2) {
                        Log.d(TAG, "Probe backing off ${backoffDelayMs}ms: rate limited; ${total - checked} due models resume after the pause")
                        AppLogger.d(TAG, "Probe backing off ${backoffDelayMs}ms: rate limited; ${total - checked} due models resume after the pause")
                        backedOff = true
                        break
                    }
                } else {
                    consecutive429 = 0
                }
            }
            if (!backedOff) break
            pending = computePending(System.currentTimeMillis())
            if (pending.isEmpty()) break
            backoffRounds++
            if (backoffRounds > MAX_BACKOFF_ROUNDS) {
                Log.d(TAG, "Probe stopping after $MAX_BACKOFF_ROUNDS backoff rounds; ${pending.size} models stay due for the next trigger")
                AppLogger.d(TAG, "Probe stopping after $MAX_BACKOFF_ROUNDS backoff rounds; ${pending.size} models stay due for the next trigger")
                break
            }
            total = maxOf(total, checked + pending.size)
            onProgress(checked, total, null, true)
            delay(backoffDelayMs)
            pending = computePending(System.currentTimeMillis())
        }
        AppLogger.d(TAG, "Probe sweep finished [key $sweepKey]: $checked of $total checked")
        onProgress(checked, total, null, false)
    }
}
