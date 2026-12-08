package id.vern.antigravity.service

import android.content.Context
import android.system.Os
import android.util.Log
import id.vern.antigravity.data.AgentExecutionStep
import id.vern.antigravity.data.AgentStepKind
import id.vern.antigravity.install.BootstrapInstaller
import id.vern.antigravity.install.CodexInstaller
import id.vern.antigravity.oauth.AuthModeStore
import id.vern.antigravity.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.json.JSONObject

sealed interface CodexTurnResult {
    data class Success(
        val text: String,
        val threadId: String?,
        val inputTokens: Long?,
        val outputTokens: Long?
    ) : CodexTurnResult
    data class Failed(val message: String, val httpCode: Int? = null) : CodexTurnResult
    data object NotInstalled : CodexTurnResult
}

// The Codex core's turn driver: one `codex exec` run per turn.
// The binary is the upstream static musl build, so it is exec'd
// directly — no glibc loader in front of it (a static binary has
// no dynamic interpreter for the loader to run).
//
// Turn shape (verified against Codex 0.163–0.174 docs, 8 Dec 2026):
// `codex exec --json` streams JSON Lines on stdout — thread.started
// (carries thread_id), turn.started, item.started / item.completed
// (agent_message, reasoning, command_execution, file_change, ...),
// turn.completed (carries usage) or turn.failed — while progress
// goes to stderr. A follow-up turn resumes with
// `codex exec resume <thread_id> --json`. The sandbox is
// danger-full-access with approvals never (the app's posture,
// matching agy's --dangerously-skip-permissions: bubblewrap is
// absent on Android, so no OS sandbox can be enforced here);
// -s is passed on fresh runs only — `resume` does not take it and
// inherits the sandbox from config.toml, which the driver rewrites
// before every turn. --no-daemon is NOT passed: it is a TUI-only
// flag (Codex 0.174 help), and exec runs standalone; whether a
// background daemon lingers after an exec turn is an on-device
// verification item. --skip-git-repo-check is passed only when the
// working directory has no .git: Codex refuses to run outside a
// git repository (and outside a trusted directory) without it.
//
// Deliberately NOT the ACP path: the Go ACP adapter
// (afrase/codex-acp-go) publishes no release binaries and the npm
// adapter needs Node.js, which the app's userspace does not have.
// When an adapter binary exists (see CodexInstaller
// .isAdapterInstalled), the same turn can be driven through the
// ACP loop instead; until then exec is the whole Codex path.
object CodexDriver {
    private const val TAG = "CodexDriver"
    private const val TURN_TIMEOUT_MS = 30L * 60L * 1000L
    private const val MAX_TEXT_CHARS = 2_000_000
    private const val MAX_STEPS = 500
    private const val STDERR_TAIL_LINES = 20

    private val activeProcesses = ConcurrentHashMap<String, Process>()

    // Destroys the in-flight exec process for one conversation (stop
    // button / stall watchdog). The turn's read loop ends on EOF and
    // the outer job's cancellation surfaces exactly like an ACP turn
    // stop.
    fun cancelExecTurn(conversationId: String) {
        activeProcesses.remove(conversationId)?.let { proc ->
            try { proc.destroy() } catch (_: Exception) {}
        }
    }

    suspend fun executeExecTurn(
        context: Context,
        prompt: String,
        modelId: String?,
        effort: String?,
        threadToResume: String?,
        workingDir: File?,
        conversationId: String,
        onTextDelta: (String) -> Unit,
        onStep: (AgentExecutionStep) -> Unit,
        onThreadId: (String) -> Unit
    ): CodexTurnResult = withContext(Dispatchers.IO) {
        val codexBin = CodexInstaller.codexBinary(context)
        if (!codexBin.isFile) {
            val line = "Codex turn refused: binary not installed"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return@withContext CodexTurnResult.NotInstalled
        }
        val endpoint = CodexApiService.resolveEndpoint(context)
            ?: return@withContext CodexTurnResult.Failed("no Codex API key")
        val mappedEffort = CodexApiService.mapEffort(effort)
        if (!CodexInstaller.writeConfig(context, modelId, mappedEffort, endpoint.kind, endpoint.baseUrl)) {
            return@withContext CodexTurnResult.Failed("could not write Codex config")
        }
        val filesDir = context.filesDir
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val targetCwd = if (workingDir != null && workingDir.exists() && workingDir.isDirectory) workingDir else homeDir
        val skipGitCheck = !File(targetCwd, ".git").exists()

        try {
            BootstrapInstaller.ensurePermissions(context)
        } catch (_: Exception) {}

        val cmdList = mutableListOf(codexBin.absolutePath, "exec")
        if (!threadToResume.isNullOrBlank()) {
            cmdList.add("resume")
            cmdList.add(threadToResume)
        }
        cmdList.add("--json")
        if (threadToResume.isNullOrBlank()) {
            if (!modelId.isNullOrBlank()) {
                cmdList.add("-m")
                cmdList.add(modelId)
            }
            cmdList.add("-s")
            cmdList.add("danger-full-access")
            if (mappedEffort != null) {
                cmdList.add("-c")
                cmdList.add("model_reasoning_effort=\"$mappedEffort\"")
            }
        }
        if (skipGitCheck) cmdList.add("--skip-git-repo-check")
        cmdList.add("--")
        cmdList.add(prompt)

        val prefixDir = File(filesDir, "usr")
        val engineDir = File(filesDir, "engine")
        val prefixLib = File(prefixDir, "lib")
        val certFile = File(prefixDir, "etc/tls/cert.pem")
        val opensslConf = File(prefixDir, "etc/tls/openssl.cnf")
        val pb = ProcessBuilder(cmdList)
        pb.directory(targetCwd)
        val gitExecDir = File(prefixDir, "libexec/git-core")
        val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
        val validGitTemplate = File(prefixDir, "share/git-core/templates").apply { mkdirs() }
        val env = pb.environment()
        env.remove("LD_PRELOAD")
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = homeDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["PWD"] = targetCwd.absolutePath
        env["GIT_CONFIG_NOSYSTEM"] = "1"
        env["GIT_ATTR_NOSYSTEM"] = "1"
        env["GIT_TERMINAL_PROMPT"] = "0"
        if (validGitExec != null) env["GIT_EXEC_PATH"] = validGitExec.absolutePath
        env["GIT_TEMPLATE_DIR"] = validGitTemplate.absolutePath
        env["TERM"] = "xterm-256color"
        env["LANG"] = "en_US.UTF-8"
        val extraGitPath = if (validGitExec != null) ":${validGitExec.absolutePath}" else ""
        env["PATH"] = "${File(prefixDir, "bin").absolutePath}:${File(engineDir, "bin").absolutePath}$extraGitPath:/system/bin"
        env["LD_LIBRARY_PATH"] = "${prefixLib.absolutePath}:/system/lib64"
        if (certFile.exists()) {
            env["SSL_CERT_FILE"] = certFile.absolutePath
            env["CURL_CA_BUNDLE"] = certFile.absolutePath
        }
        if (opensslConf.exists()) {
            env["OPENSSL_CONF"] = opensslConf.absolutePath
        }
        env["CODEX_HOME"] = CodexInstaller.codexHome(context).absolutePath
        env[endpoint.keyEnvVar] = endpoint.apiKey

        val process = try {
            pb.start()
        } catch (e: Exception) {
            val line = "Codex turn failed to start: ${e.message}"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return@withContext CodexTurnResult.Failed("could not start Codex: ${e.message}")
        }
        activeProcesses[conversationId] = process
        // Cancelling the turn (stop button / watchdog) must kill the
        // CLI process; the read loop below ends on EOF instead of
        // hanging.
        currentCoroutineContext()[Job]?.invokeOnCompletion {
            try { process.destroy() } catch (_: Exception) {}
        }
        val stderrTail = Collections.synchronizedList(mutableListOf<String>())
        val stderrThread = Thread {
            try {
                BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { errReader ->
                    var line: String?
                    while (errReader.readLine().also { line = it } != null) {
                        val text = line ?: continue
                        synchronized(stderrTail) {
                            stderrTail.add(text)
                            while (stderrTail.size > STDERR_TAIL_LINES) stderrTail.removeAt(0)
                        }
                    }
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true }
        stderrThread.start()

        val turnJob = currentCoroutineContext()[Job]
        val deadlineMs = System.currentTimeMillis() + TURN_TIMEOUT_MS
        val textSb = StringBuilder()
        val plainSb = StringBuilder()
        var threadId: String? = null
        var inputTokens: Long? = null
        var outputTokens: Long? = null
        var turnCompleted = false
        var failedMessage: String? = null
        var stepsEmitted = 0

        fun appendCapped(sb: StringBuilder, chunk: String) {
            if (sb.length >= MAX_TEXT_CHARS) return
            val remaining = MAX_TEXT_CHARS - sb.length
            sb.append(if (chunk.length > remaining) chunk.substring(0, remaining) else chunk)
        }

        return@withContext try {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (turnJob?.isActive == false) {
                        throw CancellationException("Codex turn cancelled")
                    }
                    if (System.currentTimeMillis() > deadlineMs) {
                        try { process.destroy() } catch (_: Exception) {}
                        return@withContext CodexTurnResult.Failed("Codex turn timed out after 30 minutes")
                    }
                    val raw = line?.trim().orEmpty()
                    if (raw.isEmpty()) continue
                    if (!raw.startsWith("{")) {
                        // --json ignored or plain output: keep the text
                        // so a run without JSONL still yields its answer.
                        appendCapped(plainSb, raw + "\n")
                        continue
                    }
                    val event = try { JSONObject(raw) } catch (_: Exception) { continue }
                    when (event.optString("type")) {
                        "thread.started" -> {
                            val id = event.optString("thread_id").trim()
                            if (id.isNotEmpty()) {
                                threadId = id
                                onThreadId(id)
                            }
                        }
                        "turn.started" -> { /* activity only */ }
                        "item.started" -> { /* activity only */ }
                        "item.completed" -> {
                            val item = event.optJSONObject("item") ?: continue
                            when (item.optString("type")) {
                                "agent_message" -> {
                                    val text = item.optString("text")
                                    if (text.isNotEmpty()) {
                                        appendCapped(textSb, text)
                                        onTextDelta(text)
                                    }
                                }
                                "reasoning" -> {
                                    val text = item.optString("text").ifBlank {
                                        val summary = item.optJSONArray("summary")
                                        if (summary != null) {
                                            buildString {
                                                for (i in 0 until summary.length()) {
                                                    val part = summary.optJSONObject(i)?.optString("text").orEmpty()
                                                    if (part.isNotBlank()) {
                                                        if (isNotEmpty()) append("\n")
                                                        append(part)
                                                    }
                                                }
                                            }
                                        } else ""
                                    }
                                    if (text.isNotBlank() && stepsEmitted < MAX_STEPS) {
                                        stepsEmitted++
                                        onStep(
                                            AgentExecutionStep(
                                                kind = AgentStepKind.THOUGHT,
                                                title = text.take(120),
                                                detail = text.take(2000),
                                                isCompleted = true
                                            )
                                        )
                                    }
                                }
                                "command_execution" -> {
                                    if (stepsEmitted < MAX_STEPS) {
                                        stepsEmitted++
                                        val command = item.optString("command")
                                        val exitCode = if (item.has("exit_code")) item.optInt("exit_code") else null
                                        val status = item.optString("status")
                                        val output = item.optString("aggregated_output")
                                        onStep(
                                            AgentExecutionStep(
                                                kind = AgentStepKind.COMMAND,
                                                title = command.ifBlank { "command" }.take(120),
                                                detail = listOfNotNull(
                                                    exitCode?.let { "exit $it" },
                                                    status.ifBlank { null }
                                                ).joinToString(" ").ifBlank { null },
                                                lines = output.ifBlank { null }?.take(4000),
                                                isCompleted = true
                                            )
                                        )
                                    }
                                }
                                "file_change" -> {
                                    val changes = item.optJSONArray("changes")
                                    if (changes != null) {
                                        for (i in 0 until changes.length()) {
                                            if (stepsEmitted >= MAX_STEPS) break
                                            val change = changes.optJSONObject(i) ?: continue
                                            stepsEmitted++
                                            onStep(
                                                AgentExecutionStep(
                                                    kind = AgentStepKind.EDITED,
                                                    title = change.optString("path").ifBlank { "file" }.take(120),
                                                    detail = change.optString("kind").ifBlank { null },
                                                    diff = change.optString("diff").ifBlank { null }?.take(4000),
                                                    filePath = change.optString("path").ifBlank { null },
                                                    isCompleted = true
                                                )
                                            )
                                        }
                                    } else if (stepsEmitted < MAX_STEPS) {
                                        stepsEmitted++
                                        onStep(
                                            AgentExecutionStep(
                                                kind = AgentStepKind.EDITED,
                                                title = item.optString("path").ifBlank { "file" }.take(120),
                                                detail = item.optString("kind").ifBlank { null },
                                                diff = item.optString("diff").ifBlank { null }?.take(4000),
                                                isCompleted = true
                                            )
                                        )
                                    }
                                }
                                "web_search" -> {
                                    if (stepsEmitted < MAX_STEPS) {
                                        stepsEmitted++
                                        onStep(
                                            AgentExecutionStep(
                                                kind = AgentStepKind.SEARCH,
                                                title = item.optString("query").ifBlank { "web search" }.take(120),
                                                isCompleted = true
                                            )
                                        )
                                    }
                                }
                                "mcp_tool_call" -> {
                                    if (stepsEmitted < MAX_STEPS) {
                                        stepsEmitted++
                                        onStep(
                                            AgentExecutionStep(
                                                kind = AgentStepKind.SEARCH,
                                                title = item.optString("name").ifBlank { "tool" }.take(120),
                                                detail = item.optString("server").ifBlank { null },
                                                isCompleted = true
                                            )
                                        )
                                    }
                                }
                                else -> { /* unknown item: text already handled, activity only */ }
                            }
                        }
                        "turn.completed" -> {
                            turnCompleted = true
                            val usage = event.optJSONObject("usage")
                            if (usage != null) {
                                inputTokens = if (usage.has("input_tokens")) usage.optLong("input_tokens") else null
                                outputTokens = if (usage.has("output_tokens")) usage.optLong("output_tokens") else null
                            }
                        }
                        "turn.failed", "error" -> {
                            val errObj = event.optJSONObject("error")
                            failedMessage = errObj?.optString("message")?.ifBlank { null }
                                ?: event.optString("message").ifBlank { null }
                                ?: event.optString("error").ifBlank { null }
                                ?: "Codex turn failed"
                        }
                    }
                }
            }
            val exited = try {
                process.waitFor(10, TimeUnit.SECONDS)
            } catch (_: Exception) {
                false
            }
            val exitCode = if (exited) {
                try { process.exitValue() } catch (_: Exception) { -1 }
            } else {
                try { process.destroyForcibly() } catch (_: Exception) {}
                -1
            }
            val stderrText = synchronized(stderrTail) { stderrTail.joinToString("\n") }
            val line = "Codex turn ended: exit=$exitCode thread=${threadId ?: "?"} text=${textSb.length} chars" +
                (failedMessage?.let { " failed=$it" } ?: "")
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            when {
                failedMessage != null -> CodexTurnResult.Failed(
                    failedMessage!!.take(500),
                    mapHttpCode(failedMessage!!)
                        ?: mapHttpCode(stderrText)
                )
                turnCompleted -> CodexTurnResult.Success(
                    text = textSb.toString(),
                    threadId = threadId,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens
                )
                exitCode == 0 && textSb.isNotEmpty() -> CodexTurnResult.Success(
                    text = textSb.toString(),
                    threadId = threadId,
                    inputTokens = null,
                    outputTokens = null
                )
                exitCode == 0 && plainSb.isNotEmpty() -> CodexTurnResult.Success(
                    text = plainSb.toString().trim(),
                    threadId = threadId,
                    inputTokens = null,
                    outputTokens = null
                )
                else -> {
                    val detail = stderrText.lineSequence().lastOrNull { it.isNotBlank() }?.take(300)
                        ?: plainSb.toString().trim().take(300).ifBlank { null }
                        ?: "Codex exited with code $exitCode"
                    CodexTurnResult.Failed(detail, mapHttpCode(detail))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CodexTurnResult.Failed("Codex turn failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { process.outputStream.close() } catch (_: Exception) {}
            try {
                process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    try { process.destroyForcibly() } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
            try { stderrThread.join(2000) } catch (_: Exception) {}
            activeProcesses.remove(conversationId, process)
        }
    }

    // Maps an exec failure text to the HTTP code the probe taxonomy
    // uses, so a rate limit or overload at send time records a
    // probe entry with its recovery label instead of a generic
    // error. Null when the text names no HTTP failure.
    private fun mapHttpCode(text: String): Int? {
        val lower = text.lowercase()
        return when {
            lower.contains("429") || lower.contains("rate limit") || lower.contains("rate_limit") -> 429
            lower.contains("503") || lower.contains("overloaded") || lower.contains("server overload") -> 503
            lower.contains("401") || lower.contains("invalid api key") ||
                lower.contains("incorrect api key") || lower.contains("authentication failed") -> 401
            lower.contains("403") -> 403
            lower.contains("404") || lower.contains("model not found") -> 404
            else -> null
        }
    }
}
