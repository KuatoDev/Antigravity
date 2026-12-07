package id.vern.antigravity.util

import id.vern.antigravity.AntigravityApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

object AppLogger {
    private var logHandler: ((String, String, Boolean) -> Unit)? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lock = Any()
    // DateTimeFormatter is thread-safe (unlike the SimpleDateFormat it replaces).
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.getDefault())
    private const val MAX_LOG_BYTES = 1_048_576L // 1 MiB, then rotate to logs.1.txt

    fun setHandler(handler: (String, String, Boolean) -> Unit) {
        logHandler = handler
    }

    fun d(tag: String, message: String) {
        log(tag, message, false)
    }

    fun e(tag: String, message: String) {
        log(tag, message, true)
    }

    fun log(tag: String, message: String, isError: Boolean = false) {

        try {
            logHandler?.invoke(tag, message, isError)
        } catch (e: Throwable) {}

        scope.launch {
            try {
                // APPLOG: the sink is the app-private filesDir, not shared storage —
                // no other app can read these logs. (No in-app reader of the old
                // shared-storage logs.txt was found; the handler above is the live path.)
                val appContext = try { AntigravityApp.instance } catch (e: Exception) { null }
                    ?: return@launch
                val logDir = File(appContext.filesDir, "logs")
                if (!logDir.exists()) {
                    logDir.mkdirs()
                }
                val logFile = File(logDir, "logs.txt")
                val timeStr = timeFormatter.format(LocalDateTime.now())
                val line = "[$timeStr] [$tag] $message\n"
                synchronized(lock) {
                    if (logFile.exists() && logFile.length() > MAX_LOG_BYTES) {
                        val rotated = File(logDir, "logs.1.txt")
                        if (rotated.exists()) rotated.delete()
                        logFile.renameTo(rotated)
                    }
                    logFile.appendText(line, Charsets.UTF_8)
                }
            } catch (e: Throwable) {

            }
        }
    }
}
