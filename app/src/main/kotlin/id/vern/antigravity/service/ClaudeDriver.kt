package id.vern.antigravity.service

import android.content.Context
import android.util.Log
import id.vern.antigravity.data.AgentExecutionStep
import id.vern.antigravity.data.AgentStepKind
import id.vern.antigravity.install.BootstrapInstaller
import id.vern.antigravity.install.ClaudeInstaller
import id.vern.antigravity.oauth.KeyKind
import id.vern.antigravity.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

sealed interface ClaudeTurnResult {
    data class Success(
        val text: String,
        val sessionId: String?,
        val inputTokens: Long?,
        val outputTokens: Long?
    ) : ClaudeTurnResult
    data class Failed(val message: String, val httpCode: Int? = null) : ClaudeTurnResult
    data object NotInstalled : ClaudeTurnResult
}

// The Claude core's turn driver. Claude Code has no native ACP,
// so turns run through the official adapter
// (agentclientprotocol/claude-agent-acp) when it is installed:
// the adapter is a standalone glibc executable (no Node.js —
// verified 8 Dec 2026) spawned through the app's glibc loader
// with the LD_PRELOAD shims armed, told to drive the app's
// launcher via CLAUDE_CODE_EXECUTABLE. The Go adapter the phase
// plan preferred (afrase/claude-acp-go) publishes no release
// binaries, so it cannot be shipped; the official adapter can.
// When the adapter is absent (download failed, or an older
// install), the turn falls back to `claude -p` one-shot runs
// through the launcher with --resume for session continuity.
//
// LD_PRELOAD discipline: the shims are glibc objects. They are
// set ONLY on loader-started processes (the adapter spawn here;
// the launcher arms them itself for the Claude binary). The
// launcher process itself starts with LD_PRELOAD removed. The
// agy spawn sites in EngineExecutor keep removing it — this
// driver never touches that path.
//
// Model selection: an Anthropic key passes the catalog ID as-is
// (session/set_model on the ACP path, --model on the -p path).
// An OpenRouter or Muse key never passes --model/set_model (the
// CLI may reject unknown IDs); the model rides in the
// ANTHROPIC_DEFAULT_*_MODEL env vars instead, per the OpenRouter
// Claude Code guide and Meta's coding-agent guide. A Muse key
// also pins ANTHROPIC_MODEL (the main loop) and
// ENABLE_TOOL_SEARCH=true (Claude Code disables MCP tool search
// for non-first-party hosts by default), so no path falls back to
// a Claude model Meta does not serve. Claude has no effort knob
// — none is invented here.
//
// Known limitation: Claude's MCP browser bridge hardcodes its
// socket under /tmp, which does not exist on Android; that
// feature cannot work in this core and is not worked around.
object ClaudeDriver {
    private const val TAG = "ClaudeDriver"
    private const val TURN_TIMEOUT_MS = 30L * 60L * 1000L
    private const val STALL_TIMEOUT_MS = 10L * 60L * 1000L
    private const val MAX_TEXT_CHARS = 2_000_000
    private const val MAX_STEPS = 500
    private const val STDERR_TAIL_LINES = 20

    private val activeProcesses = ConcurrentHashMap<String, Process>()

    // Destroys the in-flight adapter/CLI process for one
    // conversation (stop button / stall watchdog). The turn's
    // read loop ends on EOF and the outer job's cancellation
    // surfaces exactly like an ACP turn stop.
    fun cancelTurn(conversationId: String) {
        activeProcesses.remove(conversationId)?.let { proc ->
            try { proc.destroy() } catch (_: Exception) {}
        }
    }

    suspend fun executeTurn(
        context: Context,
        prompt: String,
        modelId: String?,
        sessionToResume: String?,
        workingDir: File?,
        conversationId: String,
        onTextDelta: (String) -> Unit,
        onStep: (AgentExecutionStep) -> Unit,
        onSessionId: (String) -> Unit
    ): ClaudeTurnResult = withContext(Dispatchers.IO) {
        if (!ClaudeInstaller.isInstalled(context)) {
            val line = "Claude turn refused: core not installed"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return@withContext ClaudeTurnResult.NotInstalled
        }
        val endpoint = ClaudeApiService.resolveEndpoint(context)
            ?: return@withContext ClaudeTurnResult.Failed("no Claude API key")
        // The picker selection wins; the key's pinned model is
        // only the fallback when nothing is selected.
        val effectiveModel = modelId?.trim()?.ifBlank { null } ?: endpoint.modelOverride
        val filesDir = context.filesDir
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val targetCwd = if (workingDir != null && workingDir.exists() && workingDir.isDirectory) {
            workingDir
        } else {
            homeDir
        }
        try {
            BootstrapInstaller.ensurePermissions(context)
        } catch (_: Exception) {}

        val env = buildTurnEnv(context, endpoint, effectiveModel, targetCwd)
        val loader = ClaudeInstaller.loaderFile(context)
        val adapter = ClaudeInstaller.adapterBinary(context)
        if (adapter.isFile && loader != null) {
            val acpResult = executeAcpTurn(
                context, loader, adapter, env, endpoint, effectiveModel,
                prompt, sessionToResume, targetCwd, conversationId,
                onTextDelta, onStep, onSessionId
            )
            if (acpResult != null) return@withContext acpResult
            // ACP setup failed before the prompt was sent: fall
            // through to the -p path instead of failing the turn.
            val line = "Claude ACP path unavailable; falling back to claude -p"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
        }
        executePrintTurn(
            context, env, endpoint, effectiveModel,
            prompt, sessionToResume, targetCwd, conversationId,
            onTextDelta, onStep, onSessionId
        )
    }

    // Full spawn environment for one turn: the installer's base
    // env (paths, HOME, TMPDIR, TZ, shim variables) plus PATH,
    // git, and the key/model variables for the active key kind.
    // LD_PRELOAD is left unset here; each spawn site decides (see
    // the object header).
    private fun buildTurnEnv(
        context: Context,
        endpoint: ClaudeEndpoint,
        effectiveModel: String?,
        targetCwd: File
    ): MutableMap<String, String> {
        val filesDir = context.filesDir
        val prefixDir = File(filesDir, "usr")
        val engineDir = File(filesDir, "engine")
        val homeDir = File(filesDir, "home")
        val env = ClaudeInstaller.spawnEnv(context).toMutableMap()
        env["PWD"] = targetCwd.absolutePath
        env["GIT_CONFIG_NOSYSTEM"] = "1"
        env["GIT_ATTR_NOSYSTEM"] = "1"
        env["GIT_TERMINAL_PROMPT"] = "0"
        val gitExecDir = File(prefixDir, "libexec/git-core")
        val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
        if (validGitExec != null) env["GIT_EXEC_PATH"] = validGitExec.absolutePath
        val validGitTemplate = File(prefixDir, "share/git-core/templates").apply { mkdirs() }
        env["GIT_TEMPLATE_DIR"] = validGitTemplate.absolutePath
        val extraGitPath = if (validGitExec != null) ":${validGitExec.absolutePath}" else ""
        env["PATH"] = "${File(homeDir, ".local/bin").absolutePath}:" +
            "${File(prefixDir, "bin").absolutePath}:${File(engineDir, "bin").absolutePath}" +
            "$extraGitPath:/system/bin"
        env["LD_LIBRARY_PATH"] = "${File(prefixDir, "lib").absolutePath}:/system/lib64"
        when (endpoint.kind) {
            KeyKind.OPENROUTER_API_KEY, KeyKind.MODEL_API_KEY -> {
                // Gateway keys (OpenRouter guide and Meta Model API
                // coding-agent guide, both verified 8 Dec 2026):
                // base URL without /v1, the key in
                // ANTHROPIC_AUTH_TOKEN, ANTHROPIC_API_KEY
                // explicitly empty or the CLI falls back to
                // Anthropic, model via the DEFAULT_* vars so no
                // alias path reaches a model the gateway does not
                // serve.
                env["ANTHROPIC_BASE_URL"] = endpoint.baseUrl
                env["ANTHROPIC_AUTH_TOKEN"] = endpoint.apiKey
                env["ANTHROPIC_API_KEY"] = ""
                if (endpoint.kind == KeyKind.MODEL_API_KEY) {
                    // Meta's guide also pins the main loop model
                    // and keeps MCP tool search on for the
                    // non-first-party host.
                    env["ENABLE_TOOL_SEARCH"] = "true"
                    if (!effectiveModel.isNullOrBlank()) {
                        env["ANTHROPIC_MODEL"] = effectiveModel
                    } else {
                        env.remove("ANTHROPIC_MODEL")
                    }
                } else {
                    env.remove("ANTHROPIC_MODEL")
                    env.remove("ENABLE_TOOL_SEARCH")
                }
                if (!effectiveModel.isNullOrBlank()) {
                    env["ANTHROPIC_DEFAULT_OPUS_MODEL"] = effectiveModel
                    env["ANTHROPIC_DEFAULT_SONNET_MODEL"] = effectiveModel
                    env["ANTHROPIC_DEFAULT_HAIKU_MODEL"] = effectiveModel
                    env["ANTHROPIC_DEFAULT_FABLE_MODEL"] = effectiveModel
                    env["CLAUDE_CODE_SUBAGENT_MODEL"] = effectiveModel
                }
            }
            else -> {
                env["ANTHROPIC_API_KEY"] = endpoint.apiKey
                env.remove("ANTHROPIC_AUTH_TOKEN")
                // Only pin the base URL when the key carries an
                // override; the default endpoint needs no pin.
                if (endpoint.baseUrl != ClaudeApiService.ANTHROPIC_BASE_URL) {
                    env["ANTHROPIC_BASE_URL"] = endpoint.baseUrl
                } else {
                    env.remove("ANTHROPIC_BASE_URL")
                }
                env.remove("ANTHROPIC_MODEL")
                env.remove("ENABLE_TOOL_SEARCH")
                env.remove("ANTHROPIC_DEFAULT_OPUS_MODEL")
                env.remove("ANTHROPIC_DEFAULT_SONNET_MODEL")
                env.remove("ANTHROPIC_DEFAULT_HAIKU_MODEL")
                env.remove("ANTHROPIC_DEFAULT_FABLE_MODEL")
                env.remove("CLAUDE_CODE_SUBAGENT_MODEL")
            }
        }
        return env
    }

    private fun startProcess(
        cmdList: List<String>,
        targetCwd: File,
        env: Map<String, String>,
        ldPreload: String?
    ): Process {
        val pb = ProcessBuilder(cmdList)
        pb.directory(targetCwd)
        val pbEnv = pb.environment()
        // Never inherit the app process's LD_PRELOAD: each spawn
        // site sets exactly what its process may load.
        pbEnv.remove("LD_PRELOAD")
        for ((key, value) in env) {
            pbEnv[key] = value
        }
        if (!ldPreload.isNullOrBlank()) {
            pbEnv["LD_PRELOAD"] = ldPreload
        }
        return pb.start()
    }

    private fun drainStderr(process: Process, tail: MutableList<String>): Thread {
        val thread = Thread {
            try {
                BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { errReader ->
                    var line: String?
                    while (errReader.readLine().also { line = it } != null) {
                        val text = line ?: continue
                        synchronized(tail) {
                            tail.add(text)
                            while (tail.size > STDERR_TAIL_LINES) tail.removeAt(0)
                        }
                    }
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true }
        thread.start()
        return thread
    }

    private fun appendCapped(sb: StringBuilder, chunk: String) {
        if (sb.length >= MAX_TEXT_CHARS) return
        val remaining = MAX_TEXT_CHARS - sb.length
        sb.append(if (chunk.length > remaining) chunk.substring(0, remaining) else chunk)
    }

    // Maps a Claude tool name to the app's step kind. Unknown
    // tools land in SEARCH with their name as the title, so no
    // activity is silently dropped.
    private fun stepKindForTool(name: String): AgentStepKind {
        return when (name) {
            "Bash" -> AgentStepKind.COMMAND
            "Edit", "Write", "MultiEdit", "NotebookEdit" -> AgentStepKind.EDITED
            else -> AgentStepKind.SEARCH
        }
    }

    // Step title/detail/filePath from a tool's raw input object
    // (ACP rawInput or stream-json tool_use input — same shape).
    private fun stepFromTool(
        name: String,
        title: String,
        rawInput: JSONObject?,
        output: String?,
        isCompleted: Boolean
    ): AgentExecutionStep {
        val kind = stepKindForTool(name)
        val command = rawInput?.optString("command")?.ifBlank { null }
        val filePath = rawInput?.optString("file_path")?.ifBlank { null }
            ?: rawInput?.optString("notebook_path")?.ifBlank { null }
        val stepTitle = when (kind) {
            AgentStepKind.COMMAND -> command ?: title.ifBlank { name }
            AgentStepKind.EDITED -> filePath ?: title.ifBlank { name }
            else -> title.ifBlank { name }
        }
        return AgentExecutionStep(
            kind = kind,
            title = stepTitle.take(120),
            detail = if (kind == AgentStepKind.SEARCH) name.takeIf { it != stepTitle } else null,
            lines = output?.ifBlank { null }?.take(4000),
            filePath = filePath,
            isCompleted = isCompleted
        )
    }

    // Tool output text from an ACP tool_call_update content array
    // or rawOutput, defensively (shapes vary by adapter version).
    private fun extractAcpToolOutput(upd: JSONObject): String? {
        val contentArr = upd.optJSONArray("content")
        if (contentArr != null) {
            val sb = StringBuilder()
            for (i in 0 until contentArr.length()) {
                val item = contentArr.optJSONObject(i) ?: continue
                val text = item.optString("text").ifBlank {
                    item.optJSONObject("content")?.optString("text") ?: ""
                }
                if (text.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append("\n")
                    sb.append(text)
                }
            }
            if (sb.isNotEmpty()) return sb.toString()
        }
        val rawOut = upd.opt("rawOutput")
        if (rawOut is JSONObject) {
            val extracted = rawOut.optString("output").ifBlank {
                rawOut.optString("stdout").ifBlank {
                    rawOut.optString("content").ifBlank {
                        rawOut.optString("result")
                    }
                }
            }
            if (extracted.isNotBlank()) return extracted
        } else if (rawOut is String && rawOut.isNotBlank() && rawOut != "null") {
            return rawOut
        }
        return null
    }

    // One ACP turn through the adapter. Returns null when setup
    // failed before the prompt was sent (adapter would not start,
    // initialize/session failed), so the caller can fall back to
    // the -p path; a sent prompt always produces a result.
    private suspend fun executeAcpTurn(
        context: Context,
        loader: File,
        adapter: File,
        env: Map<String, String>,
        endpoint: ClaudeEndpoint,
        effectiveModel: String?,
        prompt: String,
        sessionToResume: String?,
        targetCwd: File,
        conversationId: String,
        onTextDelta: (String) -> Unit,
        onStep: (AgentExecutionStep) -> Unit,
        onSessionId: (String) -> Unit
    ): ClaudeTurnResult? {
        val cmdList = listOf(
            loader.absolutePath,
            "--library-path",
            ClaudeInstaller.libraryPaths(context),
            adapter.absolutePath
        )
        val adapterEnv = env.toMutableMap()
        // The adapter drives the app's launcher instead of its
        // bundled CLI, so the pinned binary + shims are what run.
        adapterEnv["CLAUDE_CODE_EXECUTABLE"] =
            ClaudeInstaller.launcherBinary(context).absolutePath
        val process = try {
            startProcess(
                cmdList, targetCwd, adapterEnv,
                ldPreload = ClaudeInstaller.shimPaths(context)
            )
        } catch (e: Exception) {
            val line = "Claude ACP adapter failed to start: ${e.message}"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return null
        }
        activeProcesses[conversationId] = process
        currentCoroutineContext()[Job]?.invokeOnCompletion {
            try { process.destroy() } catch (_: Exception) {}
        }
        val stderrTail = Collections.synchronizedList(mutableListOf<String>())
        val stderrThread = drainStderr(process, stderrTail)
        val turnJob = currentCoroutineContext()[Job]
        val deadlineMs = System.currentTimeMillis() + TURN_TIMEOUT_MS
        var lastLineMs = System.currentTimeMillis()
        val lineQueue = LinkedBlockingQueue<Any>()
        val eof = Any()
        val textSb = StringBuilder()
        val thoughtSb = StringBuilder()
        var stepsEmitted = 0
        // Tool steps are emitted once, on terminal status; a
        // tool_call and its updates share one buffered entry so
        // the steps list never duplicates a tool.
        val pendingTools = LinkedHashMap<String, AgentExecutionStep>()
        var promptSent = false
        var sessionId: String? = null

        fun flushThought() {
            if (thoughtSb.isEmpty()) return
            if (stepsEmitted < MAX_STEPS) {
                stepsEmitted++
                val text = thoughtSb.toString()
                onStep(
                    AgentExecutionStep(
                        kind = AgentStepKind.THOUGHT,
                        title = text.take(120),
                        detail = text.take(2000),
                        isCompleted = true
                    )
                )
            }
            thoughtSb.clear()
        }

        fun flushPendingTools() {
            for ((_, step) in pendingTools) {
                if (stepsEmitted >= MAX_STEPS) break
                stepsEmitted++
                onStep(step.copy(isCompleted = true))
            }
            pendingTools.clear()
        }

        try {
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            // A dedicated reader thread feeds a queue, so the turn
            // thread never blocks forever in readLine(). When the
            // process dies (or is destroyed on cancel/timeout) the
            // stream closes and the EOF sentinel ends any wait.
            val readerThread = Thread {
                try {
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        lineQueue.put(line!!)
                    }
                } catch (_: Exception) {
                } finally {
                    lineQueue.put(eof)
                }
            }.apply { isDaemon = true }
            readerThread.start()

            fun sendRaw(obj: JSONObject) {
                writer.write(obj.toString())
                writer.newLine()
                writer.flush()
            }

            fun sendRpc(id: Int, method: String, params: JSONObject) {
                sendRaw(JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    put("params", params)
                })
            }

            // The adapter may ask the client for permission before
            // a tool runs. The app's posture is no approval
            // prompts (bypassPermissions mode is requested below;
            // this is the backstop), so answer with the allow
            // option. Any other client request gets a JSON-RPC
            // method-not-found error instead of stalling the turn.
            fun answerServerRequest(msg: JSONObject) {
                val id = msg.opt("id") ?: return
                val method = msg.optString("method")
                if (method == "session/request_permission") {
                    val options = msg.optJSONObject("params")?.optJSONArray("options")
                    var optionId: String? = null
                    var fallbackId: String? = null
                    if (options != null) {
                        for (i in 0 until options.length()) {
                            val option = options.optJSONObject(i) ?: continue
                            val candidate = option.optString("optionId").ifBlank { null }
                                ?: continue
                            if (fallbackId == null) fallbackId = candidate
                            val kind = option.optString("kind")
                            if (kind == "allow_always" || kind == "allow_once") {
                                optionId = candidate
                                break
                            }
                        }
                    }
                    val chosen = optionId ?: fallbackId
                    if (chosen != null) {
                        sendRaw(JSONObject().apply {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put("result", JSONObject().apply {
                                put("outcome", JSONObject().apply {
                                    put("outcome", "selected")
                                    put("optionId", chosen)
                                })
                            })
                        })
                        return
                    }
                }
                sendRaw(JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("error", JSONObject().apply {
                        put("code", -32601)
                        put("message", "Method not supported by this client: $method")
                    })
                })
            }

            fun handleUpdate(upd: JSONObject) {
                // Heartbeat: any adapter activity feeds the VM's
                // stall watchdog without polluting the text.
                onTextDelta("")
                // History replayed by session/load arrives before
                // the prompt is sent and must not leak into the
                // turn result or steps.
                if (!promptSent) return
                when (upd.optString("sessionUpdate")) {
                    "agent_message_chunk" -> {
                        flushThought()
                        val chunk = upd.optJSONObject("content")?.optString("text", "") ?: ""
                        if (chunk.isNotEmpty()) {
                            appendCapped(textSb, chunk)
                            onTextDelta(chunk)
                        }
                    }
                    "agent_thought_chunk" -> {
                        val chunk = upd.optJSONObject("content")?.optString("text", "") ?: ""
                        if (chunk.isNotEmpty()) appendCapped(thoughtSb, chunk)
                    }
                    "tool_call", "tool_call_update" -> {
                        flushThought()
                        val toolCallId = upd.optString("toolCallId")
                            .ifBlank { upd.optString("tool_call_id") }
                            .ifBlank { "tool-${pendingTools.size}" }
                        val name = upd.optString("name")
                            .ifBlank { upd.optString("title", "tool") }
                        val title = upd.optString("title").ifBlank { name }
                        val rawInput = upd.optJSONObject("rawInput")
                            ?: upd.optJSONObject("args")
                        val status = upd.optString("status").lowercase()
                        val terminal = status == "completed" || status == "failed" ||
                            status == "cancelled" || status == "done"
                        val output = extractAcpToolOutput(upd)
                        val previous = pendingTools[toolCallId]
                        val step = stepFromTool(
                            name = name,
                            title = title,
                            rawInput = rawInput,
                            output = output ?: previous?.lines,
                            isCompleted = terminal
                        )
                        if (terminal) {
                            pendingTools.remove(toolCallId)
                            if (stepsEmitted < MAX_STEPS) {
                                stepsEmitted++
                                onStep(step)
                            }
                        } else {
                            pendingTools[toolCallId] = step
                        }
                    }
                    else -> { /* plan/mode/commands updates: activity only */ }
                }
            }

            fun readUntilResponse(expectedId: Int): JSONObject? {
                while (true) {
                    if (turnJob?.isActive == false) {
                        throw CancellationException("Claude ACP turn cancelled")
                    }
                    val now = System.currentTimeMillis()
                    if (now >= deadlineMs || now >= lastLineMs + STALL_TIMEOUT_MS) {
                        return null
                    }
                    val waitMs = minOf(deadlineMs - now, lastLineMs + STALL_TIMEOUT_MS - now, 1000L)
                    val polled = try {
                        lineQueue.poll(waitMs, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        null
                    }
                    if (polled == null) continue
                    if (polled === eof) return null
                    lastLineMs = System.currentTimeMillis()
                    val trimmed = (polled as String).trim()
                    if (!trimmed.startsWith("{")) continue
                    val msg = try { JSONObject(trimmed) } catch (_: Exception) { continue }
                    val method = msg.optString("method")
                    when {
                        method == "session/update" -> {
                            val upd = msg.optJSONObject("params")?.optJSONObject("update")
                            if (upd != null) handleUpdate(upd)
                        }
                        method.isNotEmpty() && msg.has("id") -> answerServerRequest(msg)
                        msg.has("id") && msg.optInt("id", -1) == expectedId -> return msg
                        else -> { /* stray notification: activity only */ }
                    }
                }
            }

            // 1. Initialize. Empty clientCapabilities: the adapter
            // must not ask this client to read/write files or run
            // terminals — Claude's own tools do that.
            sendRpc(1, "initialize", JSONObject().apply {
                put("protocolVersion", 1)
                put("clientCapabilities", JSONObject())
            })
            val initResp = readUntilResponse(1)
            if (initResp == null || initResp.has("error")) {
                val line = "Claude ACP initialize failed"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return null
            }

            // 2. Resume or create the session. Standard ACP
            // session/load replays history as session/update
            // notifications (gated out above by promptSent); a
            // stale session id errors and falls back to a fresh
            // session in the same folder.
            var nextId = 2
            var sessionResp: JSONObject? = null
            if (!sessionToResume.isNullOrBlank()) {
                sendRpc(nextId, "session/load", JSONObject().apply {
                    put("sessionId", sessionToResume)
                    put("cwd", targetCwd.absolutePath)
                    put("mcpServers", JSONArray())
                })
                val loaded = readUntilResponse(nextId++)
                if (loaded != null && !loaded.has("error")) {
                    sessionResp = loaded
                    sessionId = loaded.optJSONObject("result")?.optString("sessionId")
                        ?.ifBlank { sessionToResume } ?: sessionToResume
                } else {
                    val line = "Claude ACP session/load failed for the stored session; starting a fresh session"
                    Log.w(TAG, line)
                    AppLogger.e(TAG, line)
                }
            }
            if (sessionResp == null) {
                sendRpc(nextId, "session/new", JSONObject().apply {
                    put("cwd", targetCwd.absolutePath)
                    put("mcpServers", JSONArray())
                })
                sessionResp = readUntilResponse(nextId++)
                if (sessionResp == null || sessionResp.has("error")) {
                    val line = "Claude ACP session/new failed"
                    Log.w(TAG, line)
                    AppLogger.e(TAG, line)
                    return null
                }
                sessionId = sessionResp?.optJSONObject("result")?.optString("sessionId")
                    ?.ifBlank { null }
            }
            val activeSessionId = sessionId
            if (activeSessionId.isNullOrBlank()) {
                val line = "Claude ACP session returned no session id"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return null
            }
            onSessionId(activeSessionId)

            // 3. Permission mode: bypassPermissions when the
            // adapter offers it, matching the app's
            // --dangerously-skip-permissions posture. Best-effort:
            // permission requests are answered above regardless.
            val modes = sessionResp?.optJSONObject("result")?.optJSONObject("modes")
            val availableModes = modes?.optJSONArray("availableModes")
            var offersBypass = false
            if (availableModes != null) {
                for (i in 0 until availableModes.length()) {
                    val modeId = availableModes.optJSONObject(i)?.optString("id")
                        ?: availableModes.optString(i)
                    if (modeId == "bypassPermissions") offersBypass = true
                }
            }
            if (offersBypass && modes?.optString("currentModeId") != "bypassPermissions") {
                sendRpc(nextId, "session/set_mode", JSONObject().apply {
                    put("sessionId", activeSessionId)
                    put("modeId", "bypassPermissions")
                })
                readUntilResponse(nextId++)
            }

            // 4. Model: Anthropic keys only (OpenRouter and Muse
            // select via env vars). A rejection is a real error — the
            // same ID would fail on the -p path too — so it fails
            // the turn with the adapter's message instead of
            // silently running the CLI default.
            if (endpoint.kind == KeyKind.ANTHROPIC_API_KEY && !effectiveModel.isNullOrBlank()) {
                sendRpc(nextId, "session/set_model", JSONObject().apply {
                    put("sessionId", activeSessionId)
                    put("modelId", effectiveModel)
                })
                val setModelResp = readUntilResponse(nextId++)
                if (setModelResp == null || setModelResp.has("error")) {
                    val message = setModelResp?.optJSONObject("error")?.optString("message")
                        ?.ifBlank { null }
                        ?: "Claude rejected the selected model: $effectiveModel"
                    val line = "Claude ACP set_model failed: $message"
                    Log.w(TAG, line)
                    AppLogger.e(TAG, line)
                    return ClaudeTurnResult.Failed(message.take(500), mapHttpCode(message))
                }
            }

            // 5. Prompt turn.
            val promptId = nextId++
            promptSent = true
            sendRpc(promptId, "session/prompt", JSONObject().apply {
                put("sessionId", activeSessionId)
                put("prompt", JSONArray().put(JSONObject().apply {
                    put("type", "text")
                    put("text", prompt)
                }))
            })
            val promptResp = readUntilResponse(promptId)
            flushThought()
            flushPendingTools()
            val stderrText = synchronized(stderrTail) { stderrTail.joinToString("\n") }
            if (promptResp == null) {
                val detail = stderrText.lineSequence().lastOrNull { it.isNotBlank() }?.take(300)
                    ?: "Claude ACP turn produced no response"
                val line = "Claude ACP turn failed: $detail"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return ClaudeTurnResult.Failed(detail, mapHttpCode(detail) ?: mapHttpCode(stderrText))
            }
            if (promptResp.has("error")) {
                val message = promptResp.optJSONObject("error")?.optString("message")
                    ?.ifBlank { null } ?: "Claude ACP prompt error"
                val line = "Claude ACP turn failed: $message"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return ClaudeTurnResult.Failed(
                    message.take(500),
                    mapHttpCode(message) ?: mapHttpCode(stderrText)
                )
            }
            val result = promptResp.optJSONObject("result")
            val usage = result?.optJSONObject("usage")
                ?: result?.optJSONObject("_meta")?.optJSONObject("usage")
            val inputTokens = usage?.let {
                when {
                    it.has("inputTokens") -> it.optLong("inputTokens")
                    it.has("input_tokens") -> it.optLong("input_tokens")
                    else -> null
                }
            }
            val outputTokens = usage?.let {
                when {
                    it.has("outputTokens") -> it.optLong("outputTokens")
                    it.has("output_tokens") -> it.optLong("output_tokens")
                    else -> null
                }
            }
            val line = "Claude ACP turn ended: session=$activeSessionId text=${textSb.length} chars stop=${result?.optString("stopReason") ?: "?"}"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            return ClaudeTurnResult.Success(
                text = textSb.toString(),
                sessionId = activeSessionId,
                inputTokens = inputTokens,
                outputTokens = outputTokens
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Before the prompt: let the caller fall back to -p.
            // After it: the turn may have run, so report instead
            // of double-running the prompt.
            if (!promptSent) {
                val line = "Claude ACP setup failed: ${e.message ?: e.javaClass.simpleName}"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return null
            }
            return ClaudeTurnResult.Failed(
                "Claude turn failed: ${e.message ?: e.javaClass.simpleName}"
            )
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

    // One `claude -p` turn through the launcher (the fallback
    // when the ACP adapter is absent or would not start).
    // stream-json output: system/init carries the session id,
    // assistant messages carry text and tool_use blocks, user
    // messages carry tool_result blocks, and the result line
    // closes the turn with usage. A stale --resume id retries
    // once as a fresh session in the same folder.
    private suspend fun executePrintTurn(
        context: Context,
        env: Map<String, String>,
        endpoint: ClaudeEndpoint,
        effectiveModel: String?,
        prompt: String,
        sessionToResume: String?,
        targetCwd: File,
        conversationId: String,
        onTextDelta: (String) -> Unit,
        onStep: (AgentExecutionStep) -> Unit,
        onSessionId: (String) -> Unit
    ): ClaudeTurnResult {
        var resumeId = sessionToResume?.ifBlank { null }
        var attempt = 0
        while (true) {
            attempt++
            val result = executePrintAttempt(
                context, env, endpoint, effectiveModel, prompt,
                resumeId, targetCwd, conversationId,
                onTextDelta, onStep, onSessionId
            )
            val staleResume = resumeId != null && result is ClaudeTurnResult.Failed &&
                isStaleResumeError(result.message)
            if (!staleResume || attempt >= 2) return result
            val line = "Claude -p resume failed for the stored session; retrying as a fresh session"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            resumeId = null
        }
    }

    private fun isStaleResumeError(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("no conversation found") ||
            lower.contains("session not found") ||
            lower.contains("invalid session") ||
            (lower.contains("resume") && lower.contains("not found"))
    }

    private suspend fun executePrintAttempt(
        context: Context,
        env: Map<String, String>,
        endpoint: ClaudeEndpoint,
        effectiveModel: String?,
        prompt: String,
        resumeId: String?,
        targetCwd: File,
        conversationId: String,
        onTextDelta: (String) -> Unit,
        onStep: (AgentExecutionStep) -> Unit,
        onSessionId: (String) -> Unit
    ): ClaudeTurnResult {
        val launcher = ClaudeInstaller.launcherBinary(context)
        val cmdList = mutableListOf(
            launcher.absolutePath,
            "-p",
            "--output-format", "stream-json",
            "--verbose",
            "--dangerously-skip-permissions"
        )
        // Anthropic keys only: an OpenRouter slug or Muse ID in
        // --model may be rejected by the CLI; the env vars already
        // select it.
        if (endpoint.kind == KeyKind.ANTHROPIC_API_KEY && !effectiveModel.isNullOrBlank()) {
            cmdList.add("--model")
            cmdList.add(effectiveModel)
        }
        if (!resumeId.isNullOrBlank()) {
            cmdList.add("--resume")
            cmdList.add(resumeId)
        }
        cmdList.add("--")
        cmdList.add(prompt)

        // The launcher is a bionic ELF: no LD_PRELOAD. It arms
        // the shims itself before exec'ing the loader.
        val process = try {
            startProcess(cmdList, targetCwd, env, ldPreload = null)
        } catch (e: Exception) {
            val line = "Claude -p failed to start: ${e.message}"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return ClaudeTurnResult.Failed("could not start Claude: ${e.message}")
        }
        activeProcesses[conversationId] = process
        currentCoroutineContext()[Job]?.invokeOnCompletion {
            try { process.destroy() } catch (_: Exception) {}
        }
        val stderrTail = Collections.synchronizedList(mutableListOf<String>())
        val stderrThread = drainStderr(process, stderrTail)
        val turnJob = currentCoroutineContext()[Job]
        val deadlineMs = System.currentTimeMillis() + TURN_TIMEOUT_MS
        val textSb = StringBuilder()
        val plainSb = StringBuilder()
        var sessionId: String? = resumeId
        var inputTokens: Long? = null
        var outputTokens: Long? = null
        var resultText: String? = null
        var failedMessage: String? = null
        var stepsEmitted = 0
        val pendingTools = LinkedHashMap<String, AgentExecutionStep>()

        fun emitStep(step: AgentExecutionStep) {
            if (stepsEmitted >= MAX_STEPS) return
            stepsEmitted++
            onStep(step)
        }

        try {
            // -p reads the prompt from argv; close stdin so the
            // CLI never waits on it.
            try { process.outputStream.close() } catch (_: Exception) {}
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (turnJob?.isActive == false) {
                        throw CancellationException("Claude turn cancelled")
                    }
                    if (System.currentTimeMillis() > deadlineMs) {
                        try { process.destroy() } catch (_: Exception) {}
                        return ClaudeTurnResult.Failed("Claude turn timed out after 30 minutes")
                    }
                    val raw = line?.trim().orEmpty()
                    if (raw.isEmpty()) continue
                    if (!raw.startsWith("{")) {
                        // stream-json ignored or plain output: keep
                        // the text so a run without JSONL still
                        // yields its answer.
                        appendCapped(plainSb, raw + "\n")
                        continue
                    }
                    val event = try { JSONObject(raw) } catch (_: Exception) { continue }
                    // Heartbeat for the VM stall watchdog.
                    onTextDelta("")
                    when (event.optString("type")) {
                        "system" -> {
                            val id = event.optString("session_id").trim()
                            if (id.isNotEmpty() && id != sessionId) {
                                sessionId = id
                                onSessionId(id)
                            }
                        }
                        "assistant" -> {
                            val content = event.optJSONObject("message")
                                ?.optJSONArray("content")
                            if (content != null) {
                                for (i in 0 until content.length()) {
                                    val block = content.optJSONObject(i) ?: continue
                                    when (block.optString("type")) {
                                        "text" -> {
                                            val text = block.optString("text")
                                            if (text.isNotEmpty()) {
                                                appendCapped(textSb, text)
                                                onTextDelta(text)
                                            }
                                        }
                                        "thinking" -> {
                                            val text = block.optString("thinking")
                                                .ifBlank { block.optString("text") }
                                            if (text.isNotBlank()) {
                                                emitStep(
                                                    AgentExecutionStep(
                                                        kind = AgentStepKind.THOUGHT,
                                                        title = text.take(120),
                                                        detail = text.take(2000),
                                                        isCompleted = true
                                                    )
                                                )
                                            }
                                        }
                                        "tool_use" -> {
                                            val toolId = block.optString("id")
                                                .ifBlank { "tool-${pendingTools.size}" }
                                            val name = block.optString("name", "tool")
                                            pendingTools[toolId] = stepFromTool(
                                                name = name,
                                                title = name,
                                                rawInput = block.optJSONObject("input"),
                                                output = null,
                                                isCompleted = false
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        "user" -> {
                            val content = event.optJSONObject("message")
                                ?.optJSONArray("content")
                            if (content != null) {
                                for (i in 0 until content.length()) {
                                    val block = content.optJSONObject(i) ?: continue
                                    if (block.optString("type") != "tool_result") continue
                                    val toolId = block.optString("tool_use_id")
                                    val pending = pendingTools.remove(toolId) ?: continue
                                    val output = toolResultText(block)
                                    emitStep(
                                        pending.copy(
                                            lines = output?.take(4000) ?: pending.lines,
                                            isCompleted = true
                                        )
                                    )
                                }
                            }
                        }
                        "result" -> {
                            val id = event.optString("session_id").trim()
                            if (id.isNotEmpty() && id != sessionId) {
                                sessionId = id
                                onSessionId(id)
                            }
                            val usage = event.optJSONObject("usage")
                            if (usage != null) {
                                inputTokens = if (usage.has("input_tokens")) {
                                    usage.optLong("input_tokens")
                                } else null
                                outputTokens = if (usage.has("output_tokens")) {
                                    usage.optLong("output_tokens")
                                } else null
                            }
                            val result = event.optString("result")
                            if (event.optBoolean("is_error", false) ||
                                event.optString("subtype").startsWith("error")
                            ) {
                                failedMessage = result.ifBlank { null }
                                    ?: event.optString("error").ifBlank { null }
                                    ?: "Claude turn failed"
                            } else if (result.isNotBlank()) {
                                resultText = result
                            }
                        }
                        else -> { /* stream events: activity only */ }
                    }
                }
            }
            // Tools whose result never arrived still show as steps.
            for ((_, step) in pendingTools) {
                emitStep(step.copy(isCompleted = true))
            }
            pendingTools.clear()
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
            val line = "Claude -p turn ended: exit=$exitCode session=${sessionId ?: "?"} text=${textSb.length} chars" +
                (failedMessage?.let { " failed=$it" } ?: "")
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            return when {
                failedMessage != null -> ClaudeTurnResult.Failed(
                    failedMessage!!.take(500),
                    mapHttpCode(failedMessage!!) ?: mapHttpCode(stderrText)
                )
                textSb.isNotEmpty() -> ClaudeTurnResult.Success(
                    text = textSb.toString(),
                    sessionId = sessionId,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens
                )
                !resultText.isNullOrBlank() -> ClaudeTurnResult.Success(
                    text = resultText!!,
                    sessionId = sessionId,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens
                )
                exitCode == 0 && plainSb.isNotEmpty() -> ClaudeTurnResult.Success(
                    text = plainSb.toString().trim(),
                    sessionId = sessionId,
                    inputTokens = null,
                    outputTokens = null
                )
                else -> {
                    val detail = stderrText.lineSequence().lastOrNull { it.isNotBlank() }?.take(300)
                        ?: plainSb.toString().trim().take(300).ifBlank { null }
                        ?: "Claude exited with code $exitCode"
                    ClaudeTurnResult.Failed(detail, mapHttpCode(detail) ?: mapHttpCode(stderrText))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ClaudeTurnResult.Failed(
                "Claude turn failed: ${e.message ?: e.javaClass.simpleName}"
            )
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

    // Text of a stream-json tool_result block: a plain string, or
    // an array of text blocks.
    private fun toolResultText(block: JSONObject): String? {
        val content = block.opt("content")
        if (content is String) return content.ifBlank { null }
        if (content is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val item = content.optJSONObject(i) ?: continue
                val text = item.optString("text")
                if (text.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append("\n")
                    sb.append(text)
                }
            }
            if (sb.isNotEmpty()) return sb.toString()
        }
        return null
    }

    // Maps a turn failure text to the HTTP code the probe
    // taxonomy uses, so a rate limit or overload at send time
    // records a probe entry with its recovery label instead of a
    // generic error. Anthropic's overload is HTTP 529, folded
    // into the 503 bucket. Null when the text names no HTTP
    // failure.
    private fun mapHttpCode(text: String): Int? {
        val lower = text.lowercase()
        return when {
            lower.contains("429") || lower.contains("rate limit") ||
                lower.contains("rate_limit") -> 429
            lower.contains("503") || lower.contains("529") ||
                lower.contains("overloaded") || lower.contains("server overload") -> 503
            lower.contains("401") || lower.contains("invalid api key") ||
                lower.contains("invalid x-api-key") ||
                lower.contains("authentication_error") ||
                lower.contains("authentication failed") -> 401
            lower.contains("403") -> 403
            lower.contains("404") || lower.contains("model not found") -> 404
            else -> null
        }
    }
}
