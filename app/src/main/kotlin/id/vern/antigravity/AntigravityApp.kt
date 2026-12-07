package id.vern.antigravity

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Process
import android.util.Log
import id.vern.antigravity.ui.CrashHandlerActivity
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

class AntigravityApp : Application() {

    companion object {
        private const val TAG = "AntigravityApp"
        private const val MAX_CRASH_LOGS = 5
        lateinit var instance: AntigravityApp
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        setupCrashHandler()
        Log.i(TAG, "Antigravity App initialized with crash handler.")
    }

    private fun isCrashHandlerProcess(): Boolean {
        return try {
            val pid = Process.myPid()
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val processName = am.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName ?: ""
            processName.endsWith(":crash_handler")
        } catch (e: Exception) {
            false
        }
    }

    private fun setupCrashHandler() {
        if (isCrashHandlerProcess()) return

        Thread.setDefaultUncaughtExceptionHandler { thread, exception ->
            val sw = StringWriter()
            exception.printStackTrace(PrintWriter(sw))
            val rawTrace = sw.toString().trim()
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

            val crashDetails = buildString {
                appendLine("[Aplikasi Terhenti (Force Close)]")
                appendLine("Timestamp: $time")
                appendLine("Thread: ${thread.name}")
                appendLine("Exception: ${exception.javaClass.name}")
                appendLine("Message: ${exception.localizedMessage ?: "No message"}")
                appendLine()
                appendLine("Stack Trace:")
                appendLine(rawTrace)
            }.trim()

            Log.e(TAG, "Antigravity force closed on thread: ${thread.name}", exception)

            try {
                // Rotate: keep a timestamped copy of every crash (capped), so
                // a crash burst no longer erases the previous crash's trace.
                // crash.log is still written as the latest crash for any
                // existing reader of that path.
                val timestamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.getDefault()).format(Date())
                File(filesDir, "crash-$timestamp.log").writeText(crashDetails)
                File(filesDir, "crash.log").writeText(crashDetails)
                val oldCrashes = filesDir.listFiles { file ->
                    file.isFile && file.name.startsWith("crash-") && file.name.endsWith(".log")
                }?.sortedByDescending { it.name }?.drop(MAX_CRASH_LOGS)
                oldCrashes?.forEach { old -> runCatching { old.delete() } }
            } catch (e: Exception) {}

            try {
                val prefs = getSharedPreferences("crash_recovery", Context.MODE_PRIVATE)
                prefs.edit().putString("pending_crash_log", crashDetails).commit()
            } catch (e: Exception) {}

            try {
                CrashHandlerActivity.start(applicationContext, crashDetails)
                Thread.sleep(1200)
            } catch (e: Exception) {
                Log.e(TAG, "Failed launching CrashHandlerActivity", e)
            }

            Process.killProcess(Process.myPid())
            exitProcess(1)
        }
    }
}

