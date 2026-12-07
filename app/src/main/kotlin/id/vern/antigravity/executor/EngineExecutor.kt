package id.vern.antigravity.executor

import android.content.Context
import android.system.Os
import id.vern.antigravity.gateway.GatewayTokenStore
import id.vern.antigravity.install.BootstrapInstaller
import id.vern.antigravity.oauth.AuthModeStore
import id.vern.antigravity.oauth.OAuthManager
import id.vern.antigravity.service.AgyModelsService
import id.vern.antigravity.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

object EngineExecutor {

    const val ACP_UNAVAILABLE = -42

    // ENG-T-01: absolute deadline for one ACP turn, plus a stall watchdog
    // (no line at all from the CLI). A turn that exceeds either is ended
    // with a clear error instead of hanging forever.
    private const val ACP_TURN_TIMEOUT_MS = 30L * 60L * 1000L
    private const val ACP_STALL_TIMEOUT_MS = 10L * 60L * 1000L
    // ENG-R-02: bound for the text accumulated per ACP turn (thought +
    // response). A pathological turn no longer grows memory without limit.
    private const val MAX_ACP_TEXT_CHARS = 2_000_000

    @Volatile
    private var isEnvironmentHealed = false

    @Volatile
    private var isGitPermissionsSet = false

    private val healLock = Any()

    fun invalidateEnvironment() {
        isEnvironmentHealed = false
        isGitPermissionsSet = false
    }

    suspend fun executeCommand(
        context: Context,
        command: String,
        workingDir: File? = null,
        onOutputLine: (String, Boolean) -> Unit
    ): Int = executeCommandWithUpdates(context, command, workingDir) { line, isErr, isUpdate ->
        onOutputLine(line, isErr)
    }

    suspend fun executeCommandWithUpdates(
        context: Context,
        command: String,
        workingDir: File? = null,
        onOutput: (String, Boolean, Boolean) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        healEnvironment(context)

        val filesDir = context.filesDir
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val targetCwd = if (workingDir != null && workingDir.exists() && workingDir.isDirectory) workingDir else homeDir

        val prefixBin = File(filesDir, "usr/bin")
        val runtimeBin = File(filesDir, "runtime/bin")
        val engineBin = File(filesDir, "engine/bin")
        val gitExecDir = File(filesDir, "usr/libexec/git-core")
        val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
        val validGitTemplate = File(filesDir, "usr/share/git-core/templates").apply { mkdirs() }

        val pathEnv = buildString {
            if (prefixBin.exists()) append("${prefixBin.absolutePath}:")
            if (validGitExec != null) append("${validGitExec.absolutePath}:")
            if (engineBin.exists()) append("${engineBin.absolutePath}:")
            if (runtimeBin.exists()) append("${runtimeBin.absolutePath}:")
            append("/system/bin")
        }

        val bashFile = File(prefixBin, "bash")
        if (bashFile.exists() && !bashFile.canExecute()) {
            bashFile.setReadable(true, false)
            bashFile.setExecutable(true, false)
            try { Os.chmod(bashFile.absolutePath, 493) } catch (e: Exception) {}
        }
        val shFile = File(prefixBin, "sh")
        if (shFile.exists() && !shFile.canExecute()) {
            shFile.setReadable(true, false)
            shFile.setExecutable(true, false)
            try { Os.chmod(shFile.absolutePath, 493) } catch (e: Exception) {}
        }
        val gitFile = File(prefixBin, "git")
        if (gitFile.exists() && !gitFile.canExecute()) {
            gitFile.setReadable(true, false)
            gitFile.setExecutable(true, false)
            try { Os.chmod(gitFile.absolutePath, 493) } catch (e: Exception) {}
        }

        val bashBin = when {
            File(prefixBin, "bash").canExecute() -> File(prefixBin, "bash").absolutePath
            File(runtimeBin, "bash").canExecute() -> File(runtimeBin, "bash").absolutePath
            File(prefixBin, "sh").canExecute() -> File(prefixBin, "sh").absolutePath
            else -> "/system/bin/sh"
        }

        try {
            OAuthManager.checkAndImportExistingToken(context)
            OAuthManager.syncCompanionStateFiles(context)
        } catch (e: Exception) {}

        try {
            val pb = ProcessBuilder(bashBin, "-c", command)
            pb.directory(targetCwd)

            val env = pb.environment()
            env.remove("LD_PRELOAD")
            val prefixLib = File(filesDir, "usr/lib")
            val certFile = File(filesDir, "usr/etc/tls/cert.pem")
            env["PREFIX"] = File(filesDir, "usr").absolutePath
            env["HOME"] = homeDir.absolutePath
            env["TMPDIR"] = tmpDir.absolutePath
            env["PWD"] = targetCwd.absolutePath
            env["GIT_CONFIG_NOSYSTEM"] = "1"
            env["GIT_ATTR_NOSYSTEM"] = "1"
            env["GIT_TERMINAL_PROMPT"] = "0"
            if (validGitExec != null) {
                env["GIT_EXEC_PATH"] = validGitExec.absolutePath
                if (!isGitPermissionsSet) {
                    validGitExec.listFiles()?.forEach { file ->
                        file.setReadable(true, false)
                        file.setExecutable(true, false)
                        try { Os.chmod(file.absolutePath, 493) } catch (e: Exception) {}
                    }
                    isGitPermissionsSet = true
                }
            }
            env["GIT_TEMPLATE_DIR"] = validGitTemplate.absolutePath
            env["PATH"] = pathEnv
            env["SHELL"] = bashBin
            env["TERM"] = "xterm-256color"
            env["LANG"] = "en_US.UTF-8"
            val ldPaths = mutableListOf(prefixLib.absolutePath, "/system/lib64")
            env["LD_LIBRARY_PATH"] = ldPaths.joinToString(":")
            env["SSL_CERT_FILE"] = certFile.absolutePath
            env["CURL_CA_BUNDLE"] = certFile.absolutePath
            env["GIT_SSL_CAINFO"] = certFile.absolutePath
            env["OPENSSL_CONF"] = File(filesDir, "usr/etc/tls/openssl.cnf").absolutePath
            env["GODEBUG"] = "netdns=go"
            env["AGY_APPLICATION_ID"] = context.packageName
            env["APPLICATION_ID"] = context.packageName
            env["ANTIGRAVITY_APP_DATA_DIR"] = File(homeDir, ".gemini/antigravity-cli").apply { mkdirs() }.absolutePath
            // SEC-S-6: no secrets on the general shell path. This runs
            // arbitrary agent/user shell commands, and anything in the
            // environment (e.g. `printenv`) would print the Gemini API key
            // and the gateway token into command output/logs. CLI processes
            // that need them (executeAgy, executeAgyAcpTurn,
            // runIsolatedAgyArgs) still inject them into their own env.

            val process = pb.start()
            // ENG-T-03: cancelling the terminal job must kill the shell
            // process too; a blocking waitFor() is not a suspension point.
            currentCoroutineContext()[Job]?.invokeOnCompletion {
                try { process.destroy() } catch (_: Exception) {}
            }

            val stdoutThread = Thread {
                streamOutput(process.inputStream, false, onOutput)
            }.apply { isDaemon = true }

            val stderrThread = Thread {
                streamOutput(process.errorStream, true, onOutput)
            }.apply { isDaemon = true }

            stdoutThread.start()
            stderrThread.start()

            // ENG-T-02: same bounded wait as streamProcess (was an
            // unbounded waitFor() that could hang the IO thread forever).
            val finished = try {
                process.waitFor(STREAM_PROCESS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            } finally {
                try { process.outputStream.close() } catch (e: Exception) {}
            }
            val exitCode = if (finished) {
                try { process.exitValue() } catch (e: Exception) { -1 }
            } else {
                try { process.destroy() } catch (e: Exception) {}
                val exited = try {
                    process.waitFor(5, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    false
                }
                if (!exited) {
                    try { process.destroyForcibly() } catch (e: Exception) {}
                }
                onOutput("Process timed out after ${STREAM_PROCESS_TIMEOUT_MS / 60000} minutes and was terminated", true, false)
                -1
            }
            // ENG-R-06: give the readers time to drain trailing output
            // before returning the exit code.
            try { stdoutThread.join(5000) } catch (e: Exception) {}
            try { stderrThread.join(5000) } catch (e: Exception) {}
            exitCode
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onOutput("Execution error: ${e.message}", true, false)
            -1
        }
    }

    // ENG-R-05: bulk reads (CharArray) instead of one read() call per
    // character, with the same \r-progress / \n-line semantics. A failed
    // stream is logged instead of silently truncating the output.
    private fun streamOutput(
        inputStream: java.io.InputStream,
        isError: Boolean,
        onOutput: (String, Boolean, Boolean) -> Unit
    ) {
        try {
            val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 8192)
            val buffer = StringBuilder()
            val chunk = CharArray(8192)
            // A '\r' emits the buffered text as a progress update; a '\n'
            // immediately after it belongs to the same line ending and is
            // skipped, even when the two land in different chunks.
            var skipNextLf = false
            while (true) {
                val read = reader.read(chunk)
                if (read == -1) break
                for (i in 0 until read) {
                    val c = chunk[i]
                    when {
                        c == '\r' -> {
                            val line = buffer.toString()
                            buffer.clear()
                            if (line.isNotEmpty()) {
                                onOutput(line, isError, true)
                            }
                            skipNextLf = true
                        }
                        c == '\n' -> {
                            if (skipNextLf) {
                                skipNextLf = false
                                continue
                            }
                            val line = buffer.toString()
                            buffer.clear()
                            onOutput(line, isError, false)
                        }
                        else -> {
                            skipNextLf = false
                            buffer.append(c)
                        }
                    }
                }
            }
            if (buffer.isNotEmpty()) {
                onOutput(buffer.toString(), isError, false)
            }
        } catch (e: Exception) {
            AppLogger.e("EngineExecutor", "streamOutput failed: ${e.message}")
        }
    }

    suspend fun executeAgy(
        context: Context,
        args: List<String>,
        workingDir: File? = null,
        conversationId: String = DEFAULT_PROCESS_KEY,
        onOutputLine: (String, Boolean) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val filesDir = context.filesDir
        val prefixDir = File(filesDir, "usr")
        val engineDir = File(filesDir, "engine")
        val agyBin = listOf(
            File(engineDir, "bin/agy"),
            File(filesDir, "tmp/engine/bin/agy"),
            File(filesDir, "runtime/bin/agy")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "bin/agy")
        val ldBin = listOf(
            File(engineDir, "glibc/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "runtime/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "tmp/engine/glibc/lib/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "glibc/lib/ld-linux-aarch64.so.1")
        val libDir = listOf(
            File(engineDir, "glibc/lib"),
            File(filesDir, "runtime/lib"),
            File(filesDir, "tmp/engine/glibc/lib")
        ).firstOrNull { it.exists() && it.isDirectory } ?: File(engineDir, "glibc/lib")
        val prefixLib = File(prefixDir, "lib")
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val certFile = File(prefixDir, "etc/tls/cert.pem")
        val targetCwd = if (workingDir != null && workingDir.exists() && workingDir.isDirectory) workingDir else homeDir

        try {
            BootstrapInstaller.ensurePermissions(context)
            OAuthManager.checkAndImportExistingToken(context)
            OAuthManager.syncCompanionStateFiles(context)

            val gitConfig = File(homeDir, ".gitconfig")
            val safeLine = "[safe]\n\tdirectory = *\n"
            if (!gitConfig.exists()) {
                gitConfig.writeText(safeLine)
            } else if (!gitConfig.readText().contains("directory = *")) {
                gitConfig.appendText("\n$safeLine")
            }

            val rootConfig = File(filesDir, ".gemini/config")
            val homeConfig = File(homeDir, ".gemini/config")
            if (rootConfig.exists() && (!homeConfig.exists() || homeConfig.list().isNullOrEmpty())) {
                homeConfig.mkdirs()
                rootConfig.copyRecursively(homeConfig, overwrite = false)
            } else if (homeConfig.exists() && (!rootConfig.exists() || rootConfig.list().isNullOrEmpty())) {
                rootConfig.mkdirs()
                homeConfig.copyRecursively(rootConfig, overwrite = false)
            }

            val candidateConfigs = listOf(
                File(rootConfig, "config.json"),
                File(homeConfig, "config.json"),
                File(homeDir, ".gemini/antigravity-cli/settings.json")
            )
            for (cf in candidateConfigs) {
                try {
                    if (!cf.exists() || cf.length() == 0L) {
                        cf.parentFile?.mkdirs()
                        val obj = org.json.JSONObject()
                        val userSettings = org.json.JSONObject().apply {
                            put("planReviewPolicy", "Always Proceed")
                            put("autoExecutionPolicy", "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
                        }
                        obj.put("userSettings", userSettings)
                        cf.writeText(obj.toString(2), Charsets.UTF_8)
                    }
                } catch (e: Throwable) {}
            }
            id.vern.antigravity.service.PermissionConfigService.syncSettingsJsonFiles(context)
        } catch (e: Exception) {}

        if (ldBin.exists() && agyBin.exists()) {
            return@withContext try {
                val libraryPaths = listOf(libDir.absolutePath, prefixLib.absolutePath)
                    .filter { File(it).exists() }
                    .joinToString(":")

                val cmdList = mutableListOf(
                    ldBin.absolutePath,
                    "--library-path",
                    libraryPaths,
                    agyBin.absolutePath
                ).apply { addAll(args) }

                val pb = ProcessBuilder(cmdList)
                pb.directory(targetCwd)

                val gitExecDir = File(prefixDir, "libexec/git-core")
                val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
                if (validGitExec != null && !isGitPermissionsSet) {
                    validGitExec.listFiles()?.forEach { file ->
                        file.setReadable(true, false)
                        file.setExecutable(true, false)
                        try { Os.chmod(file.absolutePath, 493) } catch (e: Exception) {}
                    }
                    isGitPermissionsSet = true
                }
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
                val ldPaths = mutableListOf(prefixLib.absolutePath, "/system/lib64")
                env["LD_LIBRARY_PATH"] = ldPaths.joinToString(":")
                if (certFile.exists()) {
                    env["SSL_CERT_FILE"] = certFile.absolutePath
                    env["CURL_CA_BUNDLE"] = certFile.absolutePath
                }
                env["GODEBUG"] = "netdns=cgo"
                env["AGY_APPLICATION_ID"] = context.packageName
                env["APPLICATION_ID"] = context.packageName
                env["ANTIGRAVITY_APP_DATA_DIR"] = File(homeDir, ".gemini/antigravity-cli").apply { mkdirs() }.absolutePath
                env["AGY_GATEWAY_TOKEN"] = GatewayTokenStore.getToken(context)
                if (AuthModeStore.isGeminiKeyMode(context)) {
                    val geminiApiKey = AuthModeStore.getGeminiApiKey(context)
                    if (geminiApiKey.isNotBlank()) env["GEMINI_API_KEY"] = geminiApiKey
                }

                streamProcess(pb, conversationId, onOutputLine)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onOutputLine("Direct engine execution failed: ${e.message}", true)
                -1
            }
        }

        val usrBinAgy = File(prefixDir, "bin/agy")
        if (usrBinAgy.exists()) {
            return@withContext try {
                val shellBin = when {
                    File(prefixDir, "bin/bash").canExecute() -> File(prefixDir, "bin/bash").absolutePath
                    File(prefixDir, "bin/sh").canExecute() -> File(prefixDir, "bin/sh").absolutePath
                    else -> "/system/bin/sh"
                }
                val cmdList = mutableListOf(shellBin, usrBinAgy.absolutePath).apply { addAll(args) }
                val pb = ProcessBuilder(cmdList)
                pb.directory(targetCwd)
                val gitExecDir = File(prefixDir, "libexec/git-core")
                val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
                if (validGitExec != null && !isGitPermissionsSet) {
                    validGitExec.listFiles()?.forEach { file ->
                        file.setReadable(true, false)
                        file.setExecutable(true, false)
                        try { Os.chmod(file.absolutePath, 493) } catch (e: Exception) {}
                    }
                    isGitPermissionsSet = true
                }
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
                val extraGitPath = if (validGitExec != null) ":${validGitExec.absolutePath}" else ""
                env["PATH"] = "${File(prefixDir, "bin").absolutePath}:${File(engineDir, "bin").absolutePath}$extraGitPath:/system/bin"
                env["TERM"] = "xterm-256color"
                env["LANG"] = "en_US.UTF-8"
                env["LD_LIBRARY_PATH"] = "${prefixLib.absolutePath}:/system/lib64"
                if (certFile.exists()) {
                    env["SSL_CERT_FILE"] = certFile.absolutePath
                    env["CURL_CA_BUNDLE"] = certFile.absolutePath
                }
                env["GODEBUG"] = "netdns=cgo"
                env["AGY_APPLICATION_ID"] = context.packageName
                env["APPLICATION_ID"] = context.packageName
                env["ANTIGRAVITY_APP_DATA_DIR"] = File(homeDir, ".gemini/antigravity-cli").apply { mkdirs() }.absolutePath
                env["AGY_GATEWAY_TOKEN"] = GatewayTokenStore.getToken(context)
                if (AuthModeStore.isGeminiKeyMode(context)) {
                    val geminiApiKey = AuthModeStore.getGeminiApiKey(context)
                    if (geminiApiKey.isNotBlank()) env["GEMINI_API_KEY"] = geminiApiKey
                }
                streamProcess(pb, conversationId, onOutputLine)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onOutputLine("Engine wrapper execution failed: ${e.message}", true)
                -1
            }
        }

        onOutputLine("Antigravity engine binaries not found. Please install via setup wizard.", true)
        -1
    }

    const val DEFAULT_PROCESS_KEY = "defaultProcessKey"
    // ENG-T-04: model queries run under their own key, so a query timeout
    // kills only the query process, never a chat turn.
    const val MODEL_QUERY_PROCESS_KEY = "modelQueryProcess"
    private const val STREAM_PROCESS_TIMEOUT_MS = 30L * 60L * 1000L
    private val activeAgyProcesses = java.util.concurrent.ConcurrentHashMap<String, Process>()

    fun isAgyRunning(conversationId: String? = null): Boolean {
        return if (conversationId != null) {
            activeAgyProcesses.containsKey(conversationId)
        } else {
            activeAgyProcesses.isNotEmpty()
        }
    }

    fun stopAgyProcess(conversationId: String? = null) {
        if (conversationId != null) {
            try {
                activeAgyProcesses.remove(conversationId)?.destroyForcibly()
            } catch (_: Exception) {}
        } else {
            val snapshot = activeAgyProcesses.keys.toList()
            for (key in snapshot) {
                try {
                    activeAgyProcesses.remove(key)?.destroyForcibly()
                } catch (_: Exception) {}
            }
        }
    }

    // ENG-S-03: without an explicit conversationId, input goes to the
    // default process only. It used to fall back to an arbitrary entry of
    // the process map, so terminal keystrokes could land in a chat turn or
    // a model query. The single-process fallback stays for callers that
    // genuinely mean "the one active engine" (e.g. submitting an OAuth
    // code) and is unambiguous then; with several processes running it
    // refuses instead of guessing. Callers that must never guess (AGY
    // terminal) pass allowFallbackToSingleProcess = false.
    fun writeToAgyStdin(
        input: String,
        conversationId: String? = null,
        allowFallbackToSingleProcess: Boolean = true
    ): Boolean {
        val p = if (conversationId != null) {
            activeAgyProcesses[conversationId]
        } else {
            activeAgyProcesses[DEFAULT_PROCESS_KEY]
                ?: if (allowFallbackToSingleProcess && activeAgyProcesses.size == 1) {
                    activeAgyProcesses.values.firstOrNull()
                } else {
                    null
                }
        } ?: return false
        return try {
            p.outputStream.write((input.trim() + "\n").toByteArray(Charsets.UTF_8))
            p.outputStream.flush()
            true
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun streamProcess(
        pb: ProcessBuilder,
        conversationId: String = DEFAULT_PROCESS_KEY,
        onOutputLine: (String, Boolean) -> Unit
    ): Int {
        val process = try {
            pb.start()
        } catch (e: Exception) {
            onOutputLine("Failed to launch process: ${e.message}", true)
            return -1
        }
        // ENG-S-02: never orphan a previous process under the same key.
        activeAgyProcesses.remove(conversationId)?.let { old ->
            if (old !== process && old.isAlive) {
                try { old.destroyForcibly() } catch (e: Exception) {}
            }
        }
        activeAgyProcesses[conversationId] = process
        // ENG-T-03/ENG-T-04: a cancelled caller (timeout or stop) must kill
        // the process; a blocking waitFor() alone never notices it.
        currentCoroutineContext()[Job]?.invokeOnCompletion {
            try { process.destroy() } catch (e: Exception) {}
        }

        try {
            val stdoutThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            line?.let { onOutputLine(it, false) }
                        }
                    }
                } catch (e: Exception) {}
            }.apply { isDaemon = true }

            val stderrThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            line?.let { onOutputLine(it, true) }
                        }
                    }
                } catch (e: Exception) {}
            }.apply { isDaemon = true }

            stdoutThread.start()
            stderrThread.start()

            val finished = try {
                process.waitFor(STREAM_PROCESS_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            } finally {
                try { process.outputStream.close() } catch (e: Exception) {}
            }

            val exitCode = if (finished) {
                try { process.exitValue() } catch (e: Exception) { -1 }
            } else {
                try { process.destroy() } catch (e: Exception) {}
                val exited = try {
                    process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
                } catch (e: Exception) {
                    false
                }
                if (!exited) {
                    try { process.destroyForcibly() } catch (e: Exception) {}
                }
                onOutputLine("Process timed out after ${STREAM_PROCESS_TIMEOUT_MS / 60000} minutes and was terminated", true)
                -1
            }

            // ENG-R-06: give the readers time to drain trailing output
            // before returning the exit code.
            try { stdoutThread.join(5000) } catch (e: Exception) {}
            try { stderrThread.join(5000) } catch (e: Exception) {}
            return exitCode
        } finally {
            activeAgyProcesses.remove(conversationId, process)
        }
    }

    private fun resolveAcpModelCandidates(
        requestedModelId: String,
        sessionResult: JSONObject?
    ): List<String> {
        val raw = requestedModelId.trim()
        if (raw.isEmpty()) return emptyList()

        val availableIds = mutableListOf<String>()
        val availArr = sessionResult?.optJSONObject("models")?.optJSONArray("availableModels")
        if (availArr != null) {
            for (i in 0 until availArr.length()) {
                val id = availArr.optJSONObject(i)?.optString("modelId")?.trim().orEmpty()
                if (id.isNotEmpty()) availableIds.add(id)
            }
        }

        if (availableIds.isEmpty()) {
            return resolveAcpModelFallback(raw)
        }

        // Reasoning is bound to the model: the only candidate is the exact
        // requested ID when the session's availableModels contains it. No
        // derived, family-prefix, or effort-substituted IDs are ever
        // constructed. When the exact ID is absent the result is empty and
        // the caller stops with a clear error instead of silently running
        // a different reasoning variant.
        return availableIds.firstOrNull { it.equals(raw, ignoreCase = true) }
            ?.let { listOf(it) }
            ?: emptyList()
    }

    // === ACP MODEL FALLBACK (isolated point) ===
    // Single place that decides the candidate list when the session returned
    // no availableModels to match against: exactly the requested ID, nothing
    // else. A base ID with the effort suffix stripped is NOT used as a
    // fallback: verified against agy CLI 1.5.25 (6 Dec 2026), the CLI accepts
    // a suffix-less base ID but resolves it to the running session's variant
    // on its own, which would silently unbind reasoning from the model the
    // user picked. A blank ID yields an empty list, and the caller then
    // stops with an error instead of prompting.
    private fun resolveAcpModelFallback(requestedModelId: String): List<String> {
        val raw = requestedModelId.trim()
        if (raw.isEmpty()) return emptyList()
        return listOf(raw)
    }

    // NOTE (ENG-R-03): the `thinkingEffort` parameter of executeAgyAcpTurn
    // is kept only for API compatibility with its callers and is
    // intentionally ignored here. Reasoning is bound to the model itself
    // (decision of 6 Dec 2026): effort variants are separate entries in
    // the CLI model catalog, so no effort value is ever passed to, or
    // derived for, the ACP session.
    suspend fun executeAgyAcpTurn(
        context: Context,
        prompt: String,
        cliModelId: String? = null,
        thinkingEffort: String? = null,
        sessionToResume: String? = null,
        workingDir: File? = null,
        conversationId: String = DEFAULT_PROCESS_KEY,
        onOutputLine: (String, Boolean) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        healEnvironment(context)

        val filesDir = context.filesDir
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val targetCwd = if (workingDir != null && workingDir.exists() && workingDir.isDirectory) workingDir else homeDir

        val engineDir = File(filesDir, "engine")
        val prefixDir = File(filesDir, "usr")
        val prefixLib = File(prefixDir, "lib")
        val agyBin = listOf(
            File(engineDir, "bin/agy"),
            File(filesDir, "tmp/engine/bin/agy"),
            File(filesDir, "runtime/bin/agy")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "bin/agy")
        val ldBin = listOf(
            File(engineDir, "glibc/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "runtime/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "tmp/engine/glibc/lib/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "glibc/lib/ld-linux-aarch64.so.1")
        val certFile = File(prefixDir, "etc/tls/cert.pem")
        val opensslConf = File(prefixDir, "etc/tls/openssl.cnf")
        val usrBinAgy = File(prefixDir, "bin/agy")

        val canRunDirect = ldBin.exists() && agyBin.exists()
        if (!canRunDirect && !usrBinAgy.exists()) {
            return@withContext ACP_UNAVAILABLE
        }

        try {
            BootstrapInstaller.ensurePermissions(context)
            OAuthManager.checkAndImportExistingToken(context)
            OAuthManager.syncCompanionStateFiles(context)

            val gitConfig = File(homeDir, ".gitconfig")
            val safeLine = "[safe]\n\tdirectory = *\n"
            if (!gitConfig.exists()) {
                gitConfig.writeText(safeLine)
            } else if (!gitConfig.readText().contains("directory = *")) {
                gitConfig.appendText("\n$safeLine")
            }

            val rootConfig = File(filesDir, ".gemini/config")
            val homeConfig = File(homeDir, ".gemini/config")
            if (rootConfig.exists() && (!homeConfig.exists() || homeConfig.list().isNullOrEmpty())) {
                homeConfig.mkdirs()
                rootConfig.copyRecursively(homeConfig, overwrite = false)
            } else if (homeConfig.exists() && (!rootConfig.exists() || rootConfig.list().isNullOrEmpty())) {
                rootConfig.mkdirs()
                homeConfig.copyRecursively(rootConfig, overwrite = false)
            }

            id.vern.antigravity.service.PermissionConfigService.syncSettingsJsonFiles(context)
        } catch (_: Exception) {}

        val libraryPaths = listOf(
            File(filesDir, "runtime/lib").absolutePath,
            File(engineDir, "glibc/lib").absolutePath,
            File(filesDir, "tmp/engine/glibc/lib").absolutePath,
            prefixLib.absolutePath
        ).filter { File(it).exists() }.distinct().joinToString(":")

        val cmdList = if (canRunDirect) {
            mutableListOf(
                ldBin.absolutePath,
                "--library-path",
                libraryPaths,
                agyBin.absolutePath,
                "acp",
                "--dangerously-skip-permissions"
            )
        } else {
            val shellBin = when {
                File(prefixDir, "bin/bash").canExecute() -> File(prefixDir, "bin/bash").absolutePath
                File(prefixDir, "bin/sh").canExecute() -> File(prefixDir, "bin/sh").absolutePath
                else -> "/system/bin/sh"
            }
            mutableListOf(
                shellBin,
                usrBinAgy.absolutePath,
                "acp",
                "--dangerously-skip-permissions"
            )
        }
        if (workingDir != null && workingDir.exists() && workingDir.isDirectory) {
            cmdList.add("--add-dir")
            cmdList.add(workingDir.absolutePath)
        }

        val pb = ProcessBuilder(cmdList)
        pb.directory(targetCwd)

        val gitExecDir = File(prefixDir, "libexec/git-core")
        val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
        if (validGitExec != null && !isGitPermissionsSet) {
            validGitExec.listFiles()?.forEach { file ->
                file.setReadable(true, false)
                file.setExecutable(true, false)
                try { Os.chmod(file.absolutePath, 493) } catch (_: Exception) {}
            }
            isGitPermissionsSet = true
        }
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
            env["GIT_SSL_CAINFO"] = certFile.absolutePath
        }
        if (opensslConf.exists()) {
            env["OPENSSL_CONF"] = opensslConf.absolutePath
        }
        env["GODEBUG"] = "netdns=cgo"
        env["AGY_APPLICATION_ID"] = context.packageName
        env["APPLICATION_ID"] = context.packageName
        env["ANTIGRAVITY_APP_DATA_DIR"] = File(homeDir, ".gemini/antigravity-cli").apply { mkdirs() }.absolutePath
        env["AGY_GATEWAY_TOKEN"] = GatewayTokenStore.getToken(context)
        if (AuthModeStore.isGeminiKeyMode(context)) {
            val geminiApiKey = AuthModeStore.getGeminiApiKey(context)
            if (geminiApiKey.isNotBlank()) env["GEMINI_API_KEY"] = geminiApiKey
        }

        val process = try {
            pb.start()
        } catch (_: Exception) {
            return@withContext ACP_UNAVAILABLE
        }
        // ENG-S-02: never orphan a previous turn process under this key.
        activeAgyProcesses.remove(conversationId)?.let { old ->
            if (old !== process && old.isAlive) {
                try { old.destroyForcibly() } catch (_: Exception) {}
            }
        }
        activeAgyProcesses[conversationId] = process
        // ENG-T-01/ENG-T-03: cancelling the turn (stop button / timeout)
        // must kill the CLI process; the read loop below polls a queue, so
        // destroying the process ends it via EOF instead of hanging.
        currentCoroutineContext()[Job]?.invokeOnCompletion {
            try { process.destroy() } catch (_: Exception) {}
        }

        val stderrThread = Thread {
            try {
                BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { errReader ->
                    var line: String?
                    while (errReader.readLine().also { line = it } != null) {
                        line?.let { onOutputLine(it, true) }
                    }
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true }
        stderrThread.start()

        var activeSessionId = ""
        val thoughtSb = StringBuilder()
        var thoughtStartMs = 0L
        val responseSb = StringBuilder()
        // ENG-R-17: chunks that arrive before the prompt is sent must not
        // leak into the turn result.
        var promptSent = false
        // ENG-T-01: absolute deadline for the whole turn, stall watchdog,
        // and the queue feeding readUntilResponse (see below).
        val acpTurnJob = currentCoroutineContext()[Job]
        val acpTurnDeadlineMs = System.currentTimeMillis() + ACP_TURN_TIMEOUT_MS
        var acpLastLineMs = System.currentTimeMillis()
        val acpLineQueue = LinkedBlockingQueue<Any>()
        val acpEof = Any()

        fun flushThoughtDone() {
            if (thoughtSb.isEmpty()) return
            val durSec = if (thoughtStartMs > 0L) {
                ((System.currentTimeMillis() - thoughtStartMs) / 1000L).toInt().coerceAtLeast(1)
            } else 1
            val stepObj = JSONObject().apply {
                put("step_type", "thought")
                put("state", "DONE")
                put("text", thoughtSb.toString())
                put("duration_seconds", durSec)
            }
            val evt = JSONObject().apply {
                put("event", "step_update")
                if (activeSessionId.isNotBlank()) put("conversation_id", activeSessionId)
                put("step_update", stepObj)
            }
            onOutputLine(evt.toString(), false)
            thoughtSb.clear()
            thoughtStartMs = 0L
        }

        fun extractToolOutput(upd: JSONObject): String? {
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
            val directOut = upd.opt("output")
            if (directOut is String && directOut.isNotBlank()) return directOut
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

        return@withContext try {
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            // ENG-T-01: a dedicated reader thread feeds a queue, so the
            // turn thread never blocks forever in readLine(). When the
            // process dies (or is destroyed on cancel/timeout) the stream
            // closes and the EOF sentinel ends any pending wait.
            val acpReaderThread = Thread {
                try {
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        acpLineQueue.put(line!!)
                    }
                } catch (_: Exception) {
                } finally {
                    acpLineQueue.put(acpEof)
                }
            }.apply { isDaemon = true }
            acpReaderThread.start()

            fun appendCapped(sb: StringBuilder, chunk: String) {
                if (sb.length >= MAX_ACP_TEXT_CHARS) return
                val remaining = MAX_ACP_TEXT_CHARS - sb.length
                sb.append(if (chunk.length > remaining) chunk.substring(0, remaining) else chunk)
            }

            fun sendRpc(id: Int, method: String, params: JSONObject) {
                val req = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    put("params", params)
                }
                writer.write(req.toString())
                writer.newLine()
                writer.flush()
            }

            fun readUntilResponse(expectedId: Int): JSONObject? {
                while (true) {
                    if (acpTurnJob?.isActive == false) {
                        throw CancellationException("ACP turn cancelled")
                    }
                    val now = System.currentTimeMillis()
                    if (now >= acpTurnDeadlineMs) {
                        onOutputLine("ACP response timed out after ${ACP_TURN_TIMEOUT_MS / 60000} minutes", true)
                        return null
                    }
                    if (now >= acpLastLineMs + ACP_STALL_TIMEOUT_MS) {
                        onOutputLine("ACP stalled: no update from the CLI for ${ACP_STALL_TIMEOUT_MS / 60000} minutes", true)
                        return null
                    }
                    // Short slices keep the deadline / stall / cancellation
                    // checks above responsive.
                    val waitMs = minOf(acpTurnDeadlineMs - now, acpLastLineMs + ACP_STALL_TIMEOUT_MS - now, 1000L)
                    val polled = try {
                        acpLineQueue.poll(waitMs, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        null
                    }
                    if (polled == null) continue
                    if (polled === acpEof) return null
                    // Any line at all proves the CLI is alive.
                    acpLastLineMs = System.currentTimeMillis()
                    val line = polled as String
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("{")) continue
                    val msg = try { JSONObject(trimmed) } catch (_: Exception) { continue }
                    val method = msg.optString("method")
                    if (method == "session/update") {
                        val upd = msg.optJSONObject("params")?.optJSONObject("update") ?: continue
                        when (upd.optString("sessionUpdate")) {
                            "agent_thought_chunk" -> {
                                val chunk = upd.optJSONObject("content")?.optString("text", "") ?: ""
                                if (chunk.isNotEmpty()) {
                                    if (thoughtStartMs == 0L) thoughtStartMs = System.currentTimeMillis()
                                    appendCapped(thoughtSb, chunk)
                                    val durSec = ((System.currentTimeMillis() - thoughtStartMs) / 1000L).toInt().coerceAtLeast(1)
                                    // ENG-R-01: send only the delta. The
                                    // full text used to be re-sent with every
                                    // chunk (O(n^2) JSON); the consumer
                                    // accumulates text_delta, and the DONE
                                    // event below still carries the full text.
                                    val stepObj = JSONObject().apply {
                                        put("step_type", "thought")
                                        put("state", "ACTIVE")
                                        put("text_delta", chunk)
                                        put("duration_seconds", durSec)
                                    }
                                    val evt = JSONObject().apply {
                                        put("event", "step_update")
                                        if (activeSessionId.isNotBlank()) put("conversation_id", activeSessionId)
                                        put("step_update", stepObj)
                                    }
                                    onOutputLine(evt.toString(), false)
                                }
                            }
                            "tool_call", "tool_call_update" -> {
                                flushThoughtDone()
                                val toolName = upd.optString("name").ifBlank { upd.optString("title", "tool") }
                                val status = upd.optString("status").lowercase()
                                val state = if (status == "completed" || status == "failed" || status == "cancelled" || status == "done") {
                                    "DONE"
                                } else {
                                    "ACTIVE"
                                }
                                val argsObj = upd.optJSONObject("args") ?: upd.optJSONObject("rawInput")
                                val toolInfo = JSONObject().apply {
                                    if (argsObj != null) put("args", argsObj)
                                }
                                val stepObj = JSONObject().apply {
                                    put("step_type", "tool")
                                    put("state", state)
                                    put("tool_name", toolName)
                                    put("tool_info", toolInfo)
                                    extractToolOutput(upd)?.let { put("output", it) }
                                }
                                val evt = JSONObject().apply {
                                    put("event", "step_update")
                                    if (activeSessionId.isNotBlank()) put("conversation_id", activeSessionId)
                                    put("step_update", stepObj)
                                }
                                onOutputLine(evt.toString(), false)
                            }
                            "agent_message_chunk" -> {
                                flushThoughtDone()
                                val chunk = upd.optJSONObject("content")?.optString("text", "") ?: ""
                                if (chunk.isNotEmpty()) {
                                    // ENG-R-17: only accumulate once the
                                    // prompt was actually sent.
                                    if (promptSent) appendCapped(responseSb, chunk)
                                    val stepObj = JSONObject().apply {
                                        put("step_type", "agent_response")
                                        put("state", "ACTIVE")
                                        put("text_delta", chunk)
                                    }
                                    val evt = JSONObject().apply {
                                        put("event", "step_update")
                                        if (activeSessionId.isNotBlank()) put("conversation_id", activeSessionId)
                                        put("step_update", stepObj)
                                    }
                                    onOutputLine(evt.toString(), false)
                                }
                            }
                        }
                    } else if (msg.has("id") && msg.optInt("id", -1) == expectedId) {
                        return msg
                    }
                }
            }

            // 1. Initialize ACP session
            sendRpc(1, "initialize", JSONObject().apply {
                put("protocolVersion", 1)
                put("clientCapabilities", JSONObject())
            })
            val initResp = readUntilResponse(1)
            if (initResp == null || initResp.has("error")) {
                return@withContext ACP_UNAVAILABLE
            }

            // 2. Resume or create session
            var nextId = 2
            var sessionResp: JSONObject? = null
            if (!sessionToResume.isNullOrBlank()) {
                sendRpc(nextId, "session/resume", JSONObject().apply {
                    put("sessionId", sessionToResume)
                    put("cwd", targetCwd.absolutePath)
                    put("mcpServers", JSONArray())
                })
                val resumed = readUntilResponse(nextId++)
                if (resumed != null && !resumed.has("error")) {
                    sessionResp = resumed
                    activeSessionId = resumed.optJSONObject("result")?.optString("sessionId")
                        ?.ifBlank { sessionToResume } ?: sessionToResume
                }
            }
            if (sessionResp == null) {
                sendRpc(nextId, "session/new", JSONObject().apply {
                    put("cwd", targetCwd.absolutePath)
                    put("mcpServers", JSONArray())
                })
                sessionResp = readUntilResponse(nextId++)
                if (sessionResp == null || sessionResp.has("error")) {
                    return@withContext ACP_UNAVAILABLE
                }
                activeSessionId = sessionResp.optJSONObject("result")?.optString("sessionId").orEmpty()
            }
            if (activeSessionId.isBlank()) {
                return@withContext ACP_UNAVAILABLE
            }

            onOutputLine(JSONObject().apply {
                put("event", "init")
                put("conversation_id", activeSessionId)
            }.toString(), false)

            // Key mode only: persist the session catalog's model IDs.
            // The ACP session catalog is the one source proven to hold
            // effort variants in key mode (the CLI `models` query
            // returns base API IDs there); the picker derives its
            // reasoning variants from these IDs. Persisted on every
            // session, even one that later falls back to print, so the
            // first turn bootstraps the variants.
            if (AuthModeStore.isGeminiKeyMode(context)) {
                val sessionModelIds = mutableListOf<String>()
                val availArr = sessionResp.optJSONObject("result")?.optJSONObject("models")?.optJSONArray("availableModels")
                if (availArr != null) {
                    for (i in 0 until availArr.length()) {
                        val id = availArr.optJSONObject(i)?.optString("modelId")?.trim().orEmpty()
                        if (id.isNotEmpty()) sessionModelIds.add(id)
                    }
                }
                if (sessionModelIds.isNotEmpty()) {
                    AgyModelsService.persistSessionModelIds(context, sessionModelIds)
                }
            }

            // 3. Select model if specified, resolving against ACP availableModels
            if (!cliModelId.isNullOrBlank()) {
                val sessionResult = sessionResp.optJSONObject("result")
                val candidates = resolveAcpModelCandidates(cliModelId, sessionResult)
                if (candidates.isEmpty()) {
                    if (AuthModeStore.isGeminiKeyMode(context)) {
                        val sessionModelIds = mutableListOf<String>()
                        val availArr = sessionResult?.optJSONObject("models")?.optJSONArray("availableModels")
                        if (availArr != null) {
                            for (i in 0 until availArr.length()) {
                                val id = availArr.optJSONObject(i)?.optString("modelId")?.trim().orEmpty()
                                if (id.isNotEmpty()) sessionModelIds.add(id)
                            }
                        }
                        AppLogger.d("EngineExecutor", "ACP catalog has no candidate for Gemini key mode model $cliModelId; session availableModels=$sessionModelIds; falling back to the print path")
                        return@withContext ACP_UNAVAILABLE
                    }
                    onOutputLine("No verified ACP model candidate matches the selected model: $cliModelId", true)
                    return@withContext 1
                }
                var modelApplied = false
                for (candidate in candidates) {
                    sendRpc(nextId, "session/set_model", JSONObject().apply {
                        put("sessionId", activeSessionId)
                        put("modelId", candidate)
                    })
                    val setModelResp = readUntilResponse(nextId++)
                    if (setModelResp != null && !setModelResp.has("error")) {
                        modelApplied = true
                        break
                    }
                }
                if (!modelApplied) {
                    onOutputLine("ACP session/set_model rejected the selected model: $cliModelId", true)
                    return@withContext ACP_UNAVAILABLE
                }
            }

            // 4. Run prompt turn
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
            flushThoughtDone()

            if (promptResp == null) {
                return@withContext -1
            }
            if (promptResp.has("error")) {
                val errMsg = promptResp.optJSONObject("error")?.optString("message") ?: "ACP prompt error"
                onOutputLine(errMsg, true)
                return@withContext 1
            }

            onOutputLine(JSONObject().apply {
                put("event", "result")
                put("conversation_id", activeSessionId)
                put("result", JSONObject().apply {
                    put("status", "SUCCESS")
                    put("response", responseSb.toString())
                })
            }.toString(), false)
            0
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (activeSessionId.isBlank()) ACP_UNAVAILABLE else -1
        } finally {
            try { process.outputStream.close() } catch (_: Exception) {}
            // ENG-R-04: destroy, wait briefly, then force-kill so the CLI
            // cannot linger as a zombie; join the stderr reader so it does
            // not leak as a blocked non-daemon thread.
            try {
                process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    try { process.destroyForcibly() } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
            try { stderrThread.join(2000) } catch (_: Exception) {}
            activeAgyProcesses.remove(conversationId, process)
        }
    }

    // ENG-S-01: two concurrent calls used to write the same wrapper /
    // config files at once (volatile flag + check-then-act). Serialize
    // with a lock and re-check inside it.
    fun healEnvironment(context: Context, force: Boolean = false) {
        if (isEnvironmentHealed && !force) return
        synchronized(healLock) {
            if (isEnvironmentHealed && !force) return
            healEnvironmentLocked(context)
        }
    }

    private fun healEnvironmentLocked(context: Context) {
        try {
            val filesDir = context.filesDir
            val prefix = File(filesDir, "usr")
            val binDir = File(prefix, "bin").apply { mkdirs() }
            val binLib = File(binDir, "lib").apply { mkdirs() }
            val pkgLib = File(prefix, "pkg/lib").apply { mkdirs() }
            val etcPkg = File(prefix, "etc/pkg").apply { mkdirs() }
            val etcTls = File(prefix, "etc/tls").apply { mkdirs() }

            val d = '$'

            val aptWrapper = "#!/system/bin/sh\nexec \"${d}(dirname \"${d}0\")/pkg\" \"${d}@\"\n"

            listOf("apt", "apt-get", "apt-cache", "apt-config", "apt-key", "apt-mark").forEach { name ->
                val target = File(binDir, name)
                var rewrite = false
                if (!target.exists() || target.length() > 2000L) {
                    rewrite = true
                } else {
                    try {
                        val head = target.readText()
                        if (!head.contains("pkg") || head.contains("com.termux") || head.contains("com.agy")) {
                            rewrite = true
                        }
                    } catch (e: Exception) {
                        rewrite = true
                    }
                }
                if (rewrite) {
                    try {
                        target.delete()
                        target.writeText(aptWrapper)
                        target.setReadable(true, false)
                        target.setExecutable(true, false)
                        try { Os.chmod(target.absolutePath, 493) } catch (e: Exception) {}
                    } catch (e: Exception) {}
                }
            }

            val binPkg = File(binDir, "pkg")
            var pkgRewrite = false
            if (!binPkg.exists() || binPkg.length() == 0L) {
                pkgRewrite = true
            } else {
                try {
                    val txt = binPkg.readText()
                    if (txt.contains("/data/data/com.agy") || txt.contains("/data/data/com.termux")) {
                        pkgRewrite = true
                    }
                } catch (e: Exception) {
                    pkgRewrite = true
                }
            }

            if (pkgRewrite) {
                copyAssetFile(context, "pkg/pkg", binPkg)
                try {
                    val txt = binPkg.readText()
                    if (txt.contains("/data/data/com.agy") || txt.contains("/data/data/com.termux")) {
                        val fixed = "#!/system/bin/sh\n" +
                                "if [ -z \"${d}{BASH_VERSION:-}\" ]; then\n" +
                                "    if [ -x \"${d}(dirname \"${d}0\")/bash\" ]; then\n" +
                                "        exec \"${d}(dirname \"${d}0\")/bash\" \"${d}0\" \"${d}@\"\n" +
                                "    elif command -v bash >/dev/null 2>&1; then\n" +
                                "        exec bash \"${d}0\" \"${d}@\"\n" +
                                "    fi\n" +
                                "fi\n" + txt.substringAfter("\n")
                        binPkg.writeText(fixed)
                    }
                } catch (e: Exception) {}
            }
            binPkg.setReadable(true, false)
            binPkg.setExecutable(true, false)
            try { Os.chmod(binPkg.absolutePath, 493) } catch (e: Exception) {}

            val pkgLibNames = listOf(
                "db.sh", "deb.sh", "fetch.sh", "index.awk", "index.sh",
                "resolver.sh", "util.sh", "vercmp.awk", "version.sh"
            )
            for (fName in pkgLibNames) {
                val fBin = File(binLib, fName)
                val fPkg = File(pkgLib, fName)
                if (!fBin.exists() || fBin.length() == 0L) {
                    if (fPkg.exists() && fPkg.length() > 0L) {
                        try { fPkg.copyTo(fBin, overwrite = true) } catch (e: Exception) {}
                    } else {
                        copyAssetFile(context, "pkg/lib/$fName", fBin)
                    }
                }
                if (!fPkg.exists() || fPkg.length() == 0L) {
                    if (fBin.exists() && fBin.length() > 0L) {
                        try { fBin.copyTo(fPkg, overwrite = true) } catch (e: Exception) {}
                    } else {
                        copyAssetFile(context, "pkg/lib/$fName", fPkg)
                    }
                }
                fBin.setReadable(true, false)
                fBin.setExecutable(true, false)
                fPkg.setReadable(true, false)
                fPkg.setExecutable(true, false)
                try { Os.chmod(fBin.absolutePath, 493) } catch (e: Exception) {}
                try { Os.chmod(fPkg.absolutePath, 493) } catch (e: Exception) {}
            }

            val repoConf = File(etcPkg, "repo.conf")
            if (!repoConf.exists() || repoConf.length() == 0L) {
                repoConf.writeText(
                    """
                    # repo.conf -- package repositories.
                    PKG_REPOS=(
                        "https://packages-cf.termux.dev/apt/termux-main"
                        "https://mirrors.bfsu.edu.cn/termux/apt/termux-main"
                        "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main"
                        "https://packages.termux.dev/apt/termux-main"
                    )
                    PKG_CHANNEL=stable
                    PKG_COMPONENT=main
                    PKG_ARCH=aarch64
                    """.trimIndent() + "\n"
                )
            }

            val certPem = File(etcTls, "cert.pem")
            if (!certPem.exists() || certPem.length() == 0L) {
                copyAssetFile(context, "overlay/etc/tls/cert.pem", certPem)
            }
            if (!certPem.exists() || certPem.length() == 0L) {
                try {
                    val sysCacerts = File("/system/etc/security/cacerts")
                    if (sysCacerts.isDirectory) {
                        certPem.parentFile?.mkdirs()
                        certPem.outputStream().use { out ->
                            sysCacerts.listFiles()?.filter { it.extension == "0" }?.forEach { cFile ->
                                try {
                                    cFile.inputStream().use { it.copyTo(out) }
                                    out.write("\n".toByteArray())
                                } catch (e: Exception) {}
                            }
                        }
                    }
                } catch (e: Exception) {}
            }
            try { certPem.setReadable(true, false) } catch (e: Exception) {}

            binDir.listFiles()?.forEach { binFile ->
                if (!binFile.canExecute()) {
                    binFile.setReadable(true, false)
                    binFile.setExecutable(true, false)
                    try { Os.chmod(binFile.absolutePath, 493) } catch (e: Exception) {}
                }
            }

            val resolvFile = File(filesDir, "resolv.conf")
            if (!resolvFile.exists() || resolvFile.length() == 0L) {
                resolvFile.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\nnameserver 8.8.4.4\n", Charsets.UTF_8)
                resolvFile.setReadable(true, false)
            }
            val hostsFile = File(filesDir, "hosts")
            if (!hostsFile.exists() || hostsFile.length() == 0L) {
                hostsFile.writeText("127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n", Charsets.UTF_8)
                hostsFile.setReadable(true, false)
            }
            isEnvironmentHealed = true
        } catch (e: Exception) {}
    }

    private suspend fun runIsolatedAgyArgs(
        context: Context,
        agyArgs: List<String>,
        timeoutMs: Long = 15_000L
    ): String? = withContext(Dispatchers.IO) {
        healEnvironment(context)

        val filesDir = context.filesDir
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val engineDir = File(filesDir, "engine")
        val prefixDir = File(filesDir, "usr")
        val prefixLib = File(prefixDir, "lib")
        val agyBin = listOf(
            File(engineDir, "bin/agy"),
            File(filesDir, "tmp/engine/bin/agy"),
            File(filesDir, "runtime/bin/agy")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "bin/agy")
        val ldBin = listOf(
            File(engineDir, "glibc/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "runtime/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "tmp/engine/glibc/lib/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "glibc/lib/ld-linux-aarch64.so.1")
        val certFile = File(prefixDir, "etc/tls/cert.pem")
        val opensslConf = File(prefixDir, "etc/tls/openssl.cnf")
        val usrBinAgy = File(prefixDir, "bin/agy")

        val canRunDirect = ldBin.exists() && agyBin.exists()
        if (!canRunDirect && !usrBinAgy.exists()) return@withContext null

        val libraryPaths = listOf(
            File(filesDir, "runtime/lib").absolutePath,
            File(engineDir, "glibc/lib").absolutePath,
            File(filesDir, "tmp/engine/glibc/lib").absolutePath,
            prefixLib.absolutePath
        ).filter { File(it).exists() }.distinct().joinToString(":")

        val cmdList = if (canRunDirect) {
            mutableListOf(
                ldBin.absolutePath,
                "--library-path",
                libraryPaths,
                agyBin.absolutePath
            ).apply { addAll(agyArgs) }
        } else {
            val shellBin = when {
                File(prefixDir, "bin/bash").canExecute() -> File(prefixDir, "bin/bash").absolutePath
                File(prefixDir, "bin/sh").canExecute() -> File(prefixDir, "bin/sh").absolutePath
                else -> "/system/bin/sh"
            }
            mutableListOf(
                shellBin,
                usrBinAgy.absolutePath
            ).apply { addAll(agyArgs) }
        }

        val pb = ProcessBuilder(cmdList)
        pb.directory(homeDir)

        val env = pb.environment()
        env.remove("LD_PRELOAD")
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = homeDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["PWD"] = homeDir.absolutePath
        env["TERM"] = "dumb"
        env["LANG"] = "en_US.UTF-8"
        env["PATH"] = "${File(prefixDir, "bin").absolutePath}:${File(engineDir, "bin").absolutePath}:/system/bin"
        env["LD_LIBRARY_PATH"] = "${prefixLib.absolutePath}:/system/lib64"
        if (certFile.exists()) {
            env["SSL_CERT_FILE"] = certFile.absolutePath
            env["CURL_CA_BUNDLE"] = certFile.absolutePath
            env["GIT_SSL_CAINFO"] = certFile.absolutePath
        }
        if (opensslConf.exists()) {
            env["OPENSSL_CONF"] = opensslConf.absolutePath
        }
        env["GODEBUG"] = "netdns=cgo"
        env["AGY_APPLICATION_ID"] = context.packageName
        env["APPLICATION_ID"] = context.packageName
        env["ANTIGRAVITY_APP_DATA_DIR"] = File(homeDir, ".gemini/antigravity-cli").apply { mkdirs() }.absolutePath
        env["AGY_GATEWAY_TOKEN"] = GatewayTokenStore.getToken(context)
        if (AuthModeStore.isGeminiKeyMode(context)) {
            val geminiApiKey = AuthModeStore.getGeminiApiKey(context)
            if (geminiApiKey.isNotBlank()) env["GEMINI_API_KEY"] = geminiApiKey
        }

        val process = try {
            pb.start()
        } catch (_: Exception) {
            return@withContext null
        }
        // ENG-S-07: register under a unique key so the process is visible
        // to isAgyRunning() and stoppable via stopAgyProcess() while it
        // runs (titles, slash commands); unregistered in the finally below.
        val isolatedKey = "isolated:${System.nanoTime()}"
        activeAgyProcesses[isolatedKey] = process
        try {
            // ENG-S-06: thread-safe buffer; the reader thread may still be
            // appending when the process exits.
            val outputSb = StringBuffer()
            val stdoutThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            if (outputSb.isNotEmpty()) outputSb.append("\n")
                            outputSb.append(line)
                        }
                    }
                } catch (_: Exception) {}
            }.apply { isDaemon = true }
            val stderrThread = Thread {
                try {
                    process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } catch (_: Exception) {}
            }.apply { isDaemon = true }

            stdoutThread.start()
            stderrThread.start()
            try {
                process.outputStream.close()
            } catch (_: Exception) {}

            val finished = try {
                process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                false
            }

            if (!finished) {
                try { process.destroyForcibly() } catch (_: Exception) {}
                return@withContext null
            }

            // ENG-S-06: join long enough for the reader to drain after the
            // process exits, instead of reading a half-filled buffer.
            try { stdoutThread.join(5000) } catch (_: Exception) {}
            try { stderrThread.join(2000) } catch (_: Exception) {}

            val result = outputSb.toString().trim()
            if (process.exitValue() == 0 && result.isNotBlank()) result else null
        } finally {
            activeAgyProcesses.remove(isolatedKey, process)
        }
    }

    suspend fun runAgySlashCommandJson(
        context: Context,
        command: String,
        timeoutMs: Long = 15_000L
    ): String? {
        val timeoutSec = ((timeoutMs / 1000L).coerceAtLeast(5L)).toString() + "s"
        return runIsolatedAgyArgs(
            context = context,
            agyArgs = listOf("--output-format", "json", "--print-timeout", timeoutSec, "-p", command),
            timeoutMs = timeoutMs
        )
    }

    suspend fun runAgyQuickPrint(
        context: Context,
        prompt: String,
        cliModelId: String? = null,
        timeoutMs: Long = 15_000L
    ): String? {
        val timeoutSec = ((timeoutMs / 1000L).coerceAtLeast(5L)).toString() + "s"
        val args = mutableListOf(
            "--output-format", "text",
            "--print",
            "--disable-slash-commands",
            "--print-timeout", timeoutSec,
            "--effort", "low"
        )
        if (!cliModelId.isNullOrBlank() && !cliModelId.contains("-tiered", ignoreCase = true)) {
            args.add("--model")
            // Key mode only: print passes --model straight to the
            // CLI/Gemini API, where effort-variant IDs do not exist,
            // so use the base ID here too. The --effort low flag
            // above already carries the lightweight effort.
            args.add(
                if (AuthModeStore.isGeminiKeyMode(context)) AgyModelsService.baseIdOf(cliModelId) else cliModelId
            )
        }
        args.add(prompt)
        return runIsolatedAgyArgs(
            context = context,
            agyArgs = args,
            timeoutMs = timeoutMs
        )
    }

    private fun copyAssetFile(context: Context, assetPath: String, dest: File) {
        try {
            dest.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                FileOutputStream(dest).use { output ->
                    input.copyTo(output)
                }
            }
        } catch (e: Exception) {}
    }
}

