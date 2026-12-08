package id.vern.antigravity.service

import android.content.Context
import android.util.Log
import id.vern.antigravity.oauth.AuthModeStore
import id.vern.antigravity.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest

enum class ModelChatVerdict {
    CHAT,
    NOT_CHAT,
    UNKNOWN
}

data class ProbeEntry(
    val verdict: ModelChatVerdict,
    val probedAt: Long,
    val httpCode: Int? = null,
    val retrySeconds: Long? = null,
    val quotaKind: String? = null,
    val quotaWindow: String? = null,
    val quotaLimit: Long? = null,
    val quotaMetric: String? = null
) {
    fun isRetryDue(nowMs: Long): Boolean {
        return retrySeconds != null && nowMs >= probedAt + retrySeconds * 1000L
    }

    // Seconds until the stored retry delay elapses, or null when the
    // entry carries no retry delay. Zero or negative when the retry
    // time already passed and the entry is due for re-probe.
    fun remainingRetrySeconds(nowMs: Long): Long? {
        val retry = retrySeconds ?: return null
        return (probedAt + retry * 1000L - nowMs) / 1000L
    }

    // A probe that failed without a verdict: timeout or a network
    // error, where the server never answered. A 429 is NOT a failure
    // — the model is quota-limited, and its own row shows the
    // recovery time. A 503 is NOT a failure either — the server
    // answered "overloaded", a definitive state with its own label.
    fun isCheckFailed(): Boolean {
        return verdict == ModelChatVerdict.UNKNOWN && httpCode != 429 && httpCode != 503
    }

    // True when the probe reached the server and it answered that it
    // is overloaded (HTTP 503). Unlike a timeout or network error,
    // the server did answer, so the model is shown with an overload
    // label instead of hidden.
    fun isServerOverloaded(): Boolean {
        return httpCode == 503
    }
}

// Progress of a probe sweep, exposed to the UI so the picker and
// Usage can show what is being checked right now.
data class ModelProbeSweepState(
    val sweeping: Boolean = false,
    val checked: Int = 0,
    val total: Int = 0,
    val currentModelId: String? = null,
    // True while the sweep is paused between backoff rounds: the
    // progress line stays visible with a resuming state instead of
    // vanishing as if the sweep finished.
    val backoff: Boolean = false
)

object GeminiModelProbeService {
    private const val TAG = "GeminiModelProbe"
    private const val PREFS_NAME = "gemini_model_probe_prefs"
    // Verdicts used to live under one fingerprint; they now live in a
    // map keyed by key fingerprint, so switching keys keeps each key's
    // own verdicts. The old keys are read once for migration.
    private const val KEY_FINGERPRINT_LEGACY = "probe_key_fingerprint"
    private const val KEY_VERDICTS_JSON_LEGACY = "probe_verdicts_json"
    private const val KEY_VERDICTS_BY_KEY_JSON = "probe_verdicts_by_key_json"
    private const val GENERATE_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val PROBE_DELAY_MS = 1200L
    private const val UNKNOWN_RETRY_AFTER_MS = 60L * 60L * 1000L
    // Backoff pause after a burst of project-level throttling, before
    // the sweep resumes the remaining due models on its own. The
    // server's RetryInfo may stretch a pause up to 5 minutes.
    private const val PROBE_BACKOFF_PAUSE_MS = 60_000L
    private const val PROBE_BACKOFF_MAX_MS = 300_000L
    private const val MAX_BACKOFF_ROUNDS = 5

    private fun keyFingerprint(apiKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(apiKey.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun readEntries(context: Context): MutableMap<String, ProbeEntry> {
        val apiKey = AuthModeStore.getGeminiApiKey(context).trim()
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

    // The verdict map: one JSON object keyed by key fingerprint, each
    // value the model verdicts for that key. Switching keys never
    // wipes another key's verdicts.
    private fun readVerdictMap(context: Context): JSONObject {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_VERDICTS_BY_KEY_JSON, null)
        val map = try {
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        } catch (e: Exception) {
            JSONObject()
        }
        val legacyFingerprint = prefs.getString(KEY_FINGERPRINT_LEGACY, null)
        val legacyVerdicts = prefs.getString(KEY_VERDICTS_JSON_LEGACY, null)
        if (!legacyFingerprint.isNullOrBlank() && !legacyVerdicts.isNullOrBlank() && !map.has(legacyFingerprint)) {
            try {
                map.put(legacyFingerprint, JSONObject(legacyVerdicts))
            } catch (e: Exception) {
            }
            prefs.edit()
                .remove(KEY_FINGERPRINT_LEGACY)
                .remove(KEY_VERDICTS_JSON_LEGACY)
                .putString(KEY_VERDICTS_BY_KEY_JSON, map.toString())
                .apply()
        }
        return map
    }

    private fun writeEntries(context: Context, entries: Map<String, ProbeEntry>) {
        val apiKey = AuthModeStore.getGeminiApiKey(context).trim()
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
        val apiKey = AuthModeStore.getGeminiApiKey(context).trim()
        if (apiKey.isEmpty()) return
        clearVerdictsForFingerprint(context, keyFingerprint(apiKey))
    }

    // Drops the verdicts of one key value, e.g. when that key is
    // deleted from the ring. The value itself is never logged.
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

    // Records a 429 the executor returned at send time, using the same
    // verdict mapping as the probe: a 429 whose body states limit 0 is
    // NOT_CHAT, any other 429 is UNKNOWN with httpCode 429. The picker
    // and Usage hide the model from this entry, and the send guard
    // blocks it until the retry time passes.
    suspend fun recordLiveQuotaFailure(context: Context, modelId: String, errBody: String): ProbeEntry = withContext(Dispatchers.IO) {
        val quotaDetails = parseQuotaDetails(errBody)
        val outcome = ProbeOutcome(
            verdict = if (hasZeroQuotaLimit(errBody)) ModelChatVerdict.NOT_CHAT else ModelChatVerdict.UNKNOWN,
            httpCode = 429,
            retrySeconds = parseRetryDelaySeconds(errBody),
            quotaKind = quotaDetails?.kind,
            quotaWindow = quotaDetails?.window,
            quotaLimit = quotaDetails?.limit,
            quotaMetric = quotaDetails?.metric
        )
        val entries = readEntries(context)
        val entry = entryFromOutcome(outcome, System.currentTimeMillis())
        entries[modelId] = entry
        writeEntries(context, entries)
        logProbeOutcome(context, modelId, outcome)
        entry
    }

    // Records a 503 the executor returned at send time, using the same
    // shape as the 429 recording above: the server answered
    // "overloaded", a definitive state (unlike a timeout, where the
    // server never answered). The entry is UNKNOWN with httpCode 503,
    // so Usage and the picker show the overload label until the model
    // recovers, and the 60-minute re-probe rule still applies.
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
        val projectLevelThrottled: Boolean = false,
        // Short, safe reason for a failed probe, for Terminal Logs:
        // "HTTP 503: The model is overloaded...", "timeout: Read timed
        // out", "network error: ...". Never includes the request URL
        // or the API key.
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

    // A 429 whose quota limit is 0 means the model has no free allowance
    // at all for this key, so it fails on every attempt: it is unusable
    // for chat, not merely busy. Any other 429 stays UNKNOWN.
    private fun hasZeroQuotaLimit(errBody: String): Boolean {
        return Regex("limit:\\s*0([,}\\s])", RegexOption.IGNORE_CASE).containsMatchIn(errBody)
    }

    // True when a 429 body names a quota that is project-wide, not
    // model specific: the sweep itself is being throttled at the
    // project level, not one model hitting its own limit. Only a
    // quotaId that names the project WITHOUT naming a model counts:
    // a body with no quota info, or a quotaId with neither marker
    // (unknown naming scheme, e.g. newer model families), is treated
    // as model specific, so two per-model 429s can never be misread
    // as a project throttle that kills the sweep.
    private fun isProjectLevelQuotaFailure(errBody: String): Boolean {
        try {
            val error = JSONObject(errBody).optJSONObject("error")
            val details = error?.optJSONArray("details") ?: return false
            for (i in 0 until details.length()) {
                val detail = details.optJSONObject(i) ?: continue
                if (!detail.optString("@type").contains("QuotaFailure", ignoreCase = true)) continue
                val violations = detail.optJSONArray("violations") ?: continue
                for (j in 0 until violations.length()) {
                    val quotaId = violations.optJSONObject(j)?.optString("quotaId", "") ?: ""
                    if (quotaId.isNotBlank() &&
                        quotaId.contains("PerProject", ignoreCase = true) &&
                        !quotaId.contains("PerModel", ignoreCase = true)
                    ) return true
                }
            }
        } catch (e: Exception) {
        }
        return false
    }

    private data class QuotaDetails(
        val kind: String?,
        val window: String?,
        val limit: Long?,
        val metric: String?
    )

    private fun windowFromText(text: String): String {
        val lower = text.lowercase()
        return when {
            lower.contains("perday") || lower.contains("per day") -> "day"
            lower.contains("perminute") || lower.contains("per minute") -> "minute"
            lower.contains("perhour") || lower.contains("per hour") -> "hour"
            else -> ""
        }
    }

    private fun kindFromMetric(metric: String?): String? {
        if (metric == null) return null
        val lower = metric.lowercase()
        return when {
            lower.contains("input_token") -> "input_tokens"
            lower.contains("requests") -> "requests"
            else -> null
        }
    }

    private fun kindFromText(text: String): String? {
        val lower = text.lowercase()
        return when {
            lower.contains("input token") -> "input_tokens"
            lower.contains("requests") -> "requests"
            else -> null
        }
    }

    private fun parseRetryDelaySeconds(errBody: String): Long? {
        try {
            val error = JSONObject(errBody).optJSONObject("error")
            val details = error?.optJSONArray("details")
            if (details != null) {
                for (i in 0 until details.length()) {
                    val detail = details.optJSONObject(i) ?: continue
                    if (!detail.optString("@type").contains("RetryInfo", ignoreCase = true)) continue
                    val rawDelay = detail.optString("retryDelay", "").trim()
                    val seconds = rawDelay.removeSuffix("s").toDoubleOrNull()?.toLong()
                    if (seconds != null) return seconds
                }
            }
        } catch (e: Exception) {
        }
        val retryMatch = Regex(
            "Please retry in (?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+(?:\\.\\d+)?)s)?",
            RegexOption.IGNORE_CASE
        ).find(errBody) ?: return null
        val hours = retryMatch.groupValues[1].toLongOrNull() ?: 0L
        val minutes = retryMatch.groupValues[2].toLongOrNull() ?: 0L
        val seconds = retryMatch.groupValues[3].toDoubleOrNull()?.toLong() ?: 0L
        val total = hours * 3600L + minutes * 60L + seconds
        return if (total > 0L) total else null
    }

    private fun parseQuotaDetails(errBody: String): QuotaDetails? {
        var kind: String? = null
        var window: String? = null
        var limit: Long? = null
        var metric: String? = null
        try {
            val error = JSONObject(errBody).optJSONObject("error")
            val details = error?.optJSONArray("details")
            if (details != null) {
                for (i in 0 until details.length()) {
                    val detail = details.optJSONObject(i) ?: continue
                    if (!detail.optString("@type").contains("QuotaFailure", ignoreCase = true)) continue
                    val violations = detail.optJSONArray("violations") ?: continue
                    val violation = violations.optJSONObject(0) ?: continue
                    metric = violation.optString("quotaMetric").ifBlank { null }
                    val quotaId = violation.optString("quotaId", "")
                    val description = violation.optString("description", "")
                    kind = kindFromMetric(metric) ?: kindFromText(description)
                    window = windowFromText(quotaId).ifBlank { null } ?: windowFromText(description).ifBlank { null }
                    break
                }
            }
            val message = error?.optString("message", "") ?: ""
            limit = Regex("limit:\\s*(\\d+)").find(message)?.groupValues?.getOrNull(1)?.toLongOrNull()
        } catch (e: Exception) {
        }
        if (kind == null && window == null && limit == null && metric == null) {
            val textMatch = Regex(
                "(input tokens|requests) per (day|minute|hour)",
                RegexOption.IGNORE_CASE
            ).find(errBody)
            if (textMatch != null) {
                kind = if (textMatch.groupValues[1].equals("input tokens", ignoreCase = true)) "input_tokens" else "requests"
                window = textMatch.groupValues[2].lowercase()
                limit = Regex("limit:\\s*(\\d+)").find(errBody)?.groupValues?.getOrNull(1)?.toLongOrNull()
            }
        }
        if (kind == null && window == null && limit == null && metric == null) return null
        return QuotaDetails(kind, window, limit, metric)
    }

    // Short reason for an HTTP error response, for Terminal Logs: the
    // Google error message's first line, truncated to one line. Falls
    // back to the bare code when the body carries no message.
    private fun httpErrorReason(errBody: String, code: Int): String {
        try {
            val message = JSONObject(errBody).optJSONObject("error")?.optString("message", "") ?: ""
            val firstLine = message.lineSequence().firstOrNull()?.trim().orEmpty()
            if (firstLine.isNotBlank()) return "HTTP $code: ${firstLine.take(120)}"
        } catch (e: Exception) {
        }
        return "HTTP $code"
    }

    // Short reason for a probe that threw instead of answering: the
    // exception kind and its first-line message, truncated. The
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

    // One line per probe outcome, to Terminal Logs via AppLogger as
    // well as logcat: model ID, verdict, HTTP code, and the failure
    // reason. Failures go to AppLogger.e so they stand out; every
    // other outcome is AppLogger.d.
    private fun logProbeOutcome(context: Context, modelId: String, outcome: ProbeOutcome) {
        val failed = outcome.verdict == ModelChatVerdict.UNKNOWN && outcome.httpCode != 429
        val keyTag = AuthModeStore.getGeminiApiKey(context).trim().let {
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
        val apiKey = AuthModeStore.getGeminiApiKey(context).trim()
        if (apiKey.isEmpty()) return@withContext ProbeOutcome(ModelChatVerdict.UNKNOWN, null, reason = "no API key")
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
            // A 503 may carry a RetryInfo delay too; parse it so the
            // overload label can show when the model is back. Quota
            // details stay 429-only: a 503 has no quota limit.
            val retrySeconds = if (code == 429 || code == 503) parseRetryDelaySeconds(errBody) else null
            val quotaDetails = if (code == 429) parseQuotaDetails(errBody) else null
            val projectThrottled = if (code == 429) isProjectLevelQuotaFailure(errBody) else false
            val verdict = when {
                code == 404 -> ModelChatVerdict.NOT_CHAT
                code == 400 && (errBody.contains("API_KEY_INVALID", ignoreCase = true) || errBody.contains("API key not valid", ignoreCase = true)) -> ModelChatVerdict.UNKNOWN
                code == 400 -> ModelChatVerdict.NOT_CHAT
                code == 429 && hasZeroQuotaLimit(errBody) -> ModelChatVerdict.NOT_CHAT
                else -> ModelChatVerdict.UNKNOWN
            }
            ProbeOutcome(verdict, code, retrySeconds, quotaDetails?.kind, quotaDetails?.window, quotaDetails?.limit, quotaDetails?.metric, projectLevelThrottled = projectThrottled, reason = httpErrorReason(errBody, code))
        } catch (e: Exception) {
            ProbeOutcome(ModelChatVerdict.UNKNOWN, null, reason = exceptionReason(e))
        }
    }

    suspend fun probeUncachedModels(
        context: Context,
        models: List<CliModel>,
        prioritizeId: String? = null,
        // A manual refresh re-probes models whose last check failed,
        // ignoring the 60-minute lockout: a failed check must not
        // leave a model looking unprobed for an hour. The automatic
        // sweep keeps the lockout. Fresh CHAT, NOT_CHAT, and
        // 429-not-due entries are still skipped.
        forceReprobeUnknown: Boolean = false,
        onProgress: (checked: Int, total: Int, currentModelId: String?, backoff: Boolean) -> Unit = { _, _, _, _ -> },
        onVerdict: (String, ModelChatVerdict) -> Unit
    ) = withContext(Dispatchers.IO) {
        // Which models still need a verdict right now: never probed,
        // a stale UNKNOWN, a 429 whose retry time passed, or the
        // selected model due its hourly re-check.
        fun computePending(now: Long): List<CliModel> {
            val cached = readEntries(context)
            return models.filter { model ->
                val entry = cached[model.cliId]
                entry == null || (entry.verdict == ModelChatVerdict.UNKNOWN &&
                    (now - entry.probedAt >= UNKNOWN_RETRY_AFTER_MS || entry.isRetryDue(now) ||
                        (forceReprobeUnknown && entry.httpCode != 429))) ||
                    // Re-check the selected model once an hour: a CHAT verdict
                    // from when its quota still worked must not keep it
                    // selectable forever after the quota is exhausted.
                    (model.cliId == prioritizeId && entry != null &&
                        now - entry.probedAt >= UNKNOWN_RETRY_AFTER_MS)
            }.sortedByDescending { it.cliId == prioritizeId }
        }
        // No per-cycle cap: the sweep covers every due model. A
        // per-model 429 is that model's verdict — recorded, then the
        // sweep moves on. A burst of project-level throttling only
        // pauses this sweep: after a backoff pause it resumes the
        // remaining due models in the same sweep, so no model is left
        // unprobed with the UI pretending the sweep finished.
        var total = 0
        var checked = 0
        var backoffRounds = 0
        var pending = computePending(System.currentTimeMillis())
        total = pending.size
        val sweepKey = AuthModeStore.getGeminiApiKey(context).trim().let { if (it.isEmpty()) "no-key" else keyFingerprint(it).take(8) }
        AppLogger.d(TAG, "Probe sweep started [key $sweepKey]: $total models due${if (forceReprobeUnknown) " (forced re-probe of failed checks)" else ""}")
        onProgress(0, total, null, false)
        while (pending.isNotEmpty()) {
            var backedOff = false
            var backoffDelayMs = PROBE_BACKOFF_PAUSE_MS
            var consecutiveProject429 = 0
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
                if (outcome.httpCode == 429 && outcome.projectLevelThrottled) {
                    consecutiveProject429++
                    // Honor the server's retry delay when it asks for
                    // longer than the floor pause, capped at 5 minutes.
                    outcome.retrySeconds?.let { retry ->
                        backoffDelayMs = maxOf(
                            backoffDelayMs,
                            minOf(retry * 1000L, PROBE_BACKOFF_MAX_MS)
                        )
                    }
                    if (consecutiveProject429 >= 2) {
                        Log.d(TAG, "Probe backing off ${backoffDelayMs}ms: project-level quota throttle; ${total - checked} due models resume after the pause")
                        AppLogger.d(TAG, "Probe backing off ${backoffDelayMs}ms: project-level quota throttle; ${total - checked} due models resume after the pause")
                        backedOff = true
                        break
                    }
                } else {
                    consecutiveProject429 = 0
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
