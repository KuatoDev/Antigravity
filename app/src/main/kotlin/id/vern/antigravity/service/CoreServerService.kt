package id.vern.antigravity.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import id.vern.antigravity.R
import id.vern.antigravity.gateway.GatewayTokenStore
import id.vern.antigravity.gateway.SystemGatewayServer
import id.vern.antigravity.oauth.AuthModeStore
import id.vern.antigravity.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

class CoreServerService : Service() {

    companion object {
        private const val TAG = "CoreServerService"
        const val ACTION_START = "id.vern.antigravity.action.START"
        const val ACTION_STOP = "id.vern.antigravity.action.STOP"
        const val ACTION_RESTART = "id.vern.antigravity.action.RESTART"

        fun startService(context: Context) {
            val intent = Intent(context, CoreServerService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, CoreServerService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val wakeLockHolder = WakeLockHolder()
    private var gatewayServer: SystemGatewayServer? = null
    // ENG-S-10: reference to the daemon process, so it can be destroyed
    // if the `agy-daemon stop` command fails.
    private var daemonProcess: Process? = null

    inner class LocalBinder : Binder() {
        fun getService(): CoreServerService = this@CoreServerService
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Creating CoreServerService...")
        ForegroundNotification.start(this, getString(R.string.notification_engine_active))
        serviceScope.launch(Dispatchers.Main.immediate) {
            ForegroundNotification.observeExecution(this@CoreServerService)
        }
        wakeLockHolder.acquire(this, 15_000L)

        // SEC-R-2: fresh gateway token per service start, before the
        // gateway starts and before any CLI process is spawned.
        GatewayTokenStore.rotateToken(this)

        gatewayServer = SystemGatewayServer(this, 45161, wakeLockHolder)
        gatewayServer?.start()

        startBackgroundDaemon()
        AppLogger.d("Engine", "CoreServerService running on ports 45158 & 45161")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "Stop action requested")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                Log.i(TAG, "Restart action requested")
                // ENG-R-11: stopBackgroundDaemon blocks up to 1.5 s; never
                // run it on the main thread.
                serviceScope.launch {
                    stopBackgroundDaemon()
                    startBackgroundDaemon()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        Log.i(TAG, "Destroying CoreServerService...")
        dismissNotification()
        gatewayServer?.stop()
        wakeLockHolder.release()
        // ENG-R-11: the daemon stop blocks up to 1.5 s, so it runs off the
        // main thread; the scope is cancelled once it finishes.
        serviceScope.launch {
            try {
                stopBackgroundDaemon()
            } finally {
                destroyDaemonProcess()
                serviceScope.cancel()
            }
        }
        AppLogger.d("Engine", "CoreServerService stopped")
        super.onDestroy()
    }

    private fun dismissNotification() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.cancel(ForegroundNotification.NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.w(TAG, "Error dismissing notification: ${e.message}")
        }
    }

    private fun startBackgroundDaemon() {
        serviceScope.launch {
            try {
                delay(1500)
                val daemonBin = File(filesDir, "usr/bin/agy-daemon")
                if (daemonBin.canExecute()) {
                    Log.i(TAG, "Starting autonomous background daemon...")
                    val homeDir = File(filesDir, "home").apply { mkdirs() }
                    val pb = ProcessBuilder(daemonBin.absolutePath, "start")
                    pb.directory(homeDir)
                    pb.environment()["PATH"] = "${filesDir.absolutePath}/usr/bin:${filesDir.absolutePath}/engine/bin:/system/bin"
                    pb.environment()["HOME"] = homeDir.absolutePath
                    pb.environment()["PREFIX"] = "${filesDir.absolutePath}/usr"
                    pb.environment()["AGY_APPLICATION_ID"] = packageName
                    pb.environment()["APPLICATION_ID"] = packageName
                    if (AuthModeStore.isGeminiKeyMode(this@CoreServerService)) {
                        val geminiApiKey = AuthModeStore.getGeminiApiKey(this@CoreServerService)
                        if (geminiApiKey.isNotBlank()) pb.environment()["GEMINI_API_KEY"] = geminiApiKey
                    }
                    // ENG-S-10: the daemon's pipes used to be unread (a
                    // daemon writing >64 KB would block forever) and its
                    // Process object was thrown away. Redirect to an
                    // app-private log file and keep the reference.
                    val logDir = File(filesDir, "logs").apply { mkdirs() }
                    val logFile = File(logDir, "agy-daemon.log")
                    pb.redirectErrorStream(true)
                    pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
                    daemonProcess = pb.start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to launch agy-daemon: ${e.message}")
            }
        }
    }

    // ENG-S-10: fallback when the `agy-daemon stop` command fails to stop
    // the daemon (or was never run for this instance).
    private fun destroyDaemonProcess() {
        val p = daemonProcess
        daemonProcess = null
        if (p != null && p.isAlive) {
            try {
                p.destroy()
                if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error destroying agy-daemon process: ${e.message}")
            }
        }
    }

    private fun stopBackgroundDaemon() {
        try {
            val daemonBin = File(filesDir, "usr/bin/agy-daemon")
            if (daemonBin.canExecute()) {
                Log.i(TAG, "Stopping background daemon...")
                val homeDir = File(filesDir, "home").apply { mkdirs() }
                val pb = ProcessBuilder(daemonBin.absolutePath, "stop")
                pb.directory(homeDir)
                pb.environment()["PATH"] = "${filesDir.absolutePath}/usr/bin:${filesDir.absolutePath}/engine/bin:/system/bin"
                pb.environment()["HOME"] = homeDir.absolutePath
                val p = pb.start()
                if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping daemon: ${e.message}")
        }
    }
}

