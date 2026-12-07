package id.vern.antigravity.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import id.vern.antigravity.AntigravityApp
import id.vern.antigravity.R
import id.vern.antigravity.executor.EngineExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class TerminalLine(
    val id: Long = System.nanoTime(),
    val text: String,
    val isError: Boolean = false,
    val isCommand: Boolean = false
)

object TerminalSessionManager {
    const val AGY_SESSION_NAME = "AGY Live"
    val lines = mutableStateListOf<TerminalLine>()
    val history = mutableStateListOf<String>()
    val historyIndex = mutableIntStateOf(-1)
    val commandInput = mutableStateOf("")
    val isRunning = mutableStateOf(false)
    val sessionNames = mutableStateListOf("Session 1 (Bionic Shell)")
    val currentSessionName = mutableStateOf("Session 1 (Bionic Shell)")
    var currentWorkingDir: File? = null
    // ENG-S-05: a concurrent map; the buffers themselves are still guarded
    // by synchronizing on this map (see appendAgyLine / appendLine).
    val sessionBuffers = ConcurrentHashMap<String, MutableList<TerminalLine>>()
    private var initialized = false
    private var activeJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun appString(resId: Int, vararg args: Any): String {
        val ctx = try { AntigravityApp.instance } catch (_: Exception) { null }
        return if (ctx != null) ctx.getString(resId, *args) else ""
    }

    fun initIfNeeded() {
        if (!initialized) {
            initialized = true
            sessionBuffers.getOrPut(currentSessionName.value) { mutableListOf() }
        }
    }

    fun clear() {
        lines.clear()
        synchronized(sessionBuffers) {
            sessionBuffers[currentSessionName.value]?.clear()
        }
    }

    fun newSession() {
        saveCurrentSessionBuffer()
        val nextNum = sessionNames.count { it.startsWith("Session ") } + 1
        val name = "Session $nextNum (Bionic Shell)"
        sessionNames.add(name)
        currentSessionName.value = name
        val newBuf = mutableListOf<TerminalLine>()
        val startLine = TerminalLine(text = appString(R.string.terminal_session_banner, nextNum), isCommand = true)
        newBuf.add(startLine)
        synchronized(sessionBuffers) {
            sessionBuffers[name] = newBuf
        }
        lines.clear()
        lines.add(startLine)
    }

    fun ensureAgyLiveSession(autoSwitch: Boolean = false) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!sessionNames.contains(AGY_SESSION_NAME)) {
                sessionNames.add(0, AGY_SESSION_NAME)
                sessionBuffers.getOrPut(AGY_SESSION_NAME) { mutableListOf() }
            }
            if (autoSwitch && currentSessionName.value != AGY_SESSION_NAME) {
                switchSession(AGY_SESSION_NAME)
            }
        } else {
            mainHandler.post {
                if (!sessionNames.contains(AGY_SESSION_NAME)) {
                    sessionNames.add(0, AGY_SESSION_NAME)
                    sessionBuffers.getOrPut(AGY_SESSION_NAME) { mutableListOf() }
                }
                if (autoSwitch && currentSessionName.value != AGY_SESSION_NAME) {
                    switchSession(AGY_SESSION_NAME)
                }
            }
        }
    }

    fun ensureBionicSession(autoSwitch: Boolean = true) {
        val bionicName = sessionNames.firstOrNull { it != AGY_SESSION_NAME } ?: "Session 1 (Bionic Shell)"
        if (autoSwitch && currentSessionName.value != bionicName) {
            switchSession(bionicName)
        }
    }

    fun saveCurrentSessionBuffer() {
        synchronized(sessionBuffers) {
            val currentBuf = sessionBuffers.getOrPut(currentSessionName.value) { mutableListOf() }
            currentBuf.clear()
            currentBuf.addAll(lines)
        }
    }

    fun switchSession(name: String) {
        if (sessionNames.contains(name) && currentSessionName.value != name) {
            saveCurrentSessionBuffer()
            currentSessionName.value = name
            lines.clear()
            val targetBuf = synchronized(sessionBuffers) {
                sessionBuffers.getOrPut(name) { mutableListOf() }.toList()
            }
            lines.addAll(targetBuf)
        }
    }

    private val ANSI_REGEX = Regex("(?:\u001B\\[[0-?]*[ -/]*[@-~]|\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)|\u001B[@-Z\\\\-_]|\r)")
    fun cleanAnsi(text: String): String = text.replace(ANSI_REGEX, "").trimEnd('\r')

    fun appendLine(text: String, isError: Boolean, isUpdate: Boolean) {
        val clean = cleanAnsi(text)
        if (clean.isEmpty() && isUpdate) return

        mainHandler.post {
            try {
                val currentName = currentSessionName.value
                // ENG-S-05: buffer mutations share the sessionBuffers lock
                // with appendAgyLine (any thread) and the session functions.
                synchronized(sessionBuffers) {
                    val buf = sessionBuffers.getOrPut(currentName) { mutableListOf() }
                    if (isUpdate) {
                        if (buf.isNotEmpty() && !buf.last().isCommand) {
                            buf[buf.size - 1] = buf.last().copy(text = clean, isError = isError)
                        } else {
                            buf.add(TerminalLine(text = clean, isError = isError))
                        }
                    } else {
                        buf.add(TerminalLine(text = clean, isError = isError))
                    }
                    if (buf.size > 2000) {
                        buf.subList(0, buf.size - 2000).clear()
                    }
                }

                if (isUpdate) {
                    if (lines.isNotEmpty() && !lines.last().isCommand) {
                        lines[lines.size - 1] = lines.last().copy(text = clean, isError = isError)
                    } else {
                        lines.add(TerminalLine(text = clean, isError = isError))
                    }
                } else {
                    lines.add(TerminalLine(text = clean, isError = isError))
                }
                if (lines.size > 50000) {
                    lines.removeRange(0, lines.size - 50000)
                }
            } catch (_: Exception) {}
        }
    }

    // ENG-R-15: atomic flag; a plain check-then-set let two threads
    // schedule duplicate flushes.
    private val agyFlushScheduled = AtomicBoolean(false)
    private val pendingAgyLines = java.util.concurrent.ConcurrentLinkedQueue<TerminalLine>()

    // ENG-T-05: the flush itself, as its own function. It used to be
    // re-scheduled by calling appendAgyLine(""), which returns immediately
    // on empty input, so after one burst over 200 lines the queue was
    // never drained again and the AGY terminal froze. The flag is cleared
    // first so any line appended during the drain schedules its own flush.
    private fun flushAgyLines() {
        agyFlushScheduled.set(false)
        try {
            if (currentSessionName.value == AGY_SESSION_NAME) {
                var count = 0
                while (!pendingAgyLines.isEmpty() && count < 200) {
                    val l = pendingAgyLines.poll() ?: break
                    lines.add(l)
                    count++
                }
                if (lines.size > 50000) {
                    lines.removeRange(0, lines.size - 50000)
                }
                if (!pendingAgyLines.isEmpty()) {
                    agyFlushScheduled.set(true)
                    mainHandler.postDelayed({ flushAgyLines() }, 30L)
                }
            } else {
                pendingAgyLines.clear()
            }
        } catch (_: Exception) {}
    }

    fun appendAgyLine(text: String, isError: Boolean = false, isCommand: Boolean = false) {
        val clean = cleanAnsi(text)
        if (clean.isEmpty()) return
        val splitLines = clean.lines()

        for (lineStr in splitLines) {
            val item = TerminalLine(text = lineStr, isError = isError, isCommand = isCommand)
            synchronized(sessionBuffers) {
                val buf = sessionBuffers.getOrPut(AGY_SESSION_NAME) { mutableListOf() }
                buf.add(item)
                if (buf.size > 50000) {
                    buf.subList(0, buf.size - 50000).clear()
                }
            }
            if (currentSessionName.value == AGY_SESSION_NAME) {
                pendingAgyLines.add(item)
            }
        }

        if (currentSessionName.value == AGY_SESSION_NAME && agyFlushScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed({ flushAgyLines() }, 30L)
        }
    }

    fun runCommand(context: Context, cmd: String, workingDir: File? = null, onFinished: ((Int) -> Unit)? = null): Job {
        initIfNeeded()
        val trimmed = cmd.trim()
        if (trimmed.isEmpty()) {
            onFinished?.invoke(0)
            return Job()
        }

        if (currentSessionName.value == AGY_SESSION_NAME) {
            // ENG-S-03: never fall back to an arbitrary process (e.g. a
            // chat turn). writeToAgyStdin reports false when there is no
            // default process to send to.
            appendAgyLine("> $trimmed", isCommand = true)
            val sent = EngineExecutor.writeToAgyStdin(trimmed, allowFallbackToSingleProcess = false)
            if (!sent) {
                appendAgyLine(context.getString(R.string.terminal_agy_idle_hint), isError = true)
            }
            commandInput.value = ""
            onFinished?.invoke(0)
            return Job()
        }

        val effectiveCwd = workingDir ?: currentWorkingDir
        // ENG-R-16: SnapshotStateList must be mutated on the main thread.
        // (Posted, like appendLine, so the echo still precedes the output.)
        val echoLine = TerminalLine(text = "$ $trimmed", isCommand = true)
        mainHandler.post {
            lines.add(echoLine)
            synchronized(sessionBuffers) {
                sessionBuffers[currentSessionName.value]?.add(echoLine)
            }
        }
        history.add(trimmed)
        historyIndex.intValue = history.size
        commandInput.value = ""
        isRunning.value = true

        activeJob?.cancel()
        val job = scope.launch {
            val exitCode = ForegroundNotification.trackCommand(context, trimmed) {
                EngineExecutor.executeCommandWithUpdates(context, trimmed, effectiveCwd) { line, isErr, isUpdate ->
                    appendLine(line, isErr, isUpdate)
                }
            }
            // ENG-T-03: an older cancelled job must not clear the flag of
            // a newer command that started after it.
            if (activeJob === coroutineContext[Job]) {
                isRunning.value = false
            }
            onFinished?.invoke(exitCode)
        }
        activeJob = job
        return job
    }

    fun killCurrentProcess() {
        if (currentSessionName.value == AGY_SESSION_NAME && EngineExecutor.isAgyRunning(EngineExecutor.DEFAULT_PROCESS_KEY)) {
            // Only the AGY terminal's own default process: stopAgyProcess()
            // with no key used to kill every agy process, including a chat
            // turn that happened to be running.
            EngineExecutor.stopAgyProcess(EngineExecutor.DEFAULT_PROCESS_KEY)
            appendAgyLine(appString(R.string.terminal_agy_process_stopped_by_user), isError = true)
            return
        }
        if (isRunning.value) {
            // ENG-T-03: cancelling the job now destroys the shell process
            // (EngineExecutor registers a destroy-on-cancel hook), instead
            // of leaving it running behind a "terminated" UI.
            activeJob?.cancel()
            lines.add(TerminalLine(text = appString(R.string.terminal_process_terminated_by_user), isError = true))
            synchronized(sessionBuffers) {
                sessionBuffers[currentSessionName.value]?.add(TerminalLine(text = appString(R.string.terminal_process_terminated_by_user), isError = true))
            }
            isRunning.value = false
        }
    }

    fun isAgyActive(): Boolean = EngineExecutor.isAgyRunning()

    fun restartShell() {
        killCurrentProcess()
        clear()
    }
}
