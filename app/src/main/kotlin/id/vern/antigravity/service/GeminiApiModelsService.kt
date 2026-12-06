package id.vern.antigravity.service

import android.content.Context
import id.vern.antigravity.oauth.AuthModeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object GeminiApiModelsService {

    private const val MODELS_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val MAX_PAGES = 5

    suspend fun fetchModels(context: Context): CliModelsResult = withContext(Dispatchers.IO) {
        val apiKey = AuthModeStore.getGeminiApiKey(context).trim()
        if (apiKey.isEmpty()) {
            return@withContext CliModelsResult(error = "Gemini API key is not set")
        }
        try {
            val models = mutableListOf<CliModel>()
            var pageToken: String? = null
            var page = 0
            while (page < MAX_PAGES) {
                page++
                val urlBuilder = StringBuilder(MODELS_ENDPOINT)
                    .append("?pageSize=1000")
                if (!pageToken.isNullOrBlank()) {
                    urlBuilder.append("&pageToken=")
                        .append(URLEncoder.encode(pageToken, "UTF-8"))
                }
                val conn = URL(urlBuilder.toString()).openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.setRequestProperty("x-goog-api-key", apiKey)
                val code = conn.responseCode
                if (code !in 200..299) {
                    val errBody = try {
                        conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    } catch (e: Exception) {
                        ""
                    }
                    conn.disconnect()
                    return@withContext CliModelsResult(
                        error = "HTTP $code",
                        detail = errBody.take(200).ifBlank { null }
                    )
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val root = JSONObject(body)
                val arr = root.optJSONArray("models")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val entry = arr.optJSONObject(i) ?: continue
                        val methods = entry.optJSONArray("supportedGenerationMethods")
                        var supportsGenerateContent = false
                        if (methods != null) {
                            for (j in 0 until methods.length()) {
                                if (methods.optString(j) == "generateContent") {
                                    supportsGenerateContent = true
                                    break
                                }
                            }
                        }
                        if (!supportsGenerateContent) continue
                        val rawName = entry.optString("name").trim()
                        val cliId = rawName.removePrefix("models/").trim()
                        if (cliId.isBlank()) continue
                        val displayName = entry.optString("displayName").trim().ifBlank { cliId }
                        models.add(
                            CliModel(
                                cliId = cliId,
                                displayName = displayName,
                                label = displayName,
                                provider = "Gemini",
                                effort = ""
                            )
                        )
                    }
                }
                pageToken = root.optString("nextPageToken").trim().ifBlank { null }
                if (pageToken == null) break
            }
            CliModelsResult(models = models.distinctBy { it.cliId })
        } catch (e: Exception) {
            CliModelsResult(error = e.message ?: "Failed to fetch Gemini models")
        }
    }
}
