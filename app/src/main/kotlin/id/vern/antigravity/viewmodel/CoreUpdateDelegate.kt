package id.vern.antigravity.viewmodel

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import id.vern.antigravity.R
import id.vern.antigravity.install.CoreUpdateInfo
import id.vern.antigravity.install.CoreUpdateManager
import id.vern.antigravity.service.TerminalLine
import id.vern.antigravity.util.AppLogger
import id.vern.antigravity.util.AppUpdateState
import id.vern.antigravity.util.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object CoreUpdateDelegate {

    suspend fun checkForOtaUpdates(context: Context, isManualCheck: Boolean): AppUpdateState? {
        return try {
            val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION") context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val currentVersion = pInfo.versionName ?: "1.0.0"
            val checker = UpdateChecker(context)
            val info = checker.checkForUpdates(currentVersion, isManualCheck = isManualCheck)
            if (info != null) {
                AppUpdateState.Available(info)
            } else {
                if (isManualCheck) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, context.getString(R.string.ota_check_up_to_date), Toast.LENGTH_SHORT).show()
                    }
                }
                null
            }
        } catch (e: Exception) {
            Log.w("CoreUpdateDelegate", "Failed checking OTA updates: ${e.message}")
            null
        }
    }

    suspend fun startOtaDownload(
        context: Context,
        info: UpdateChecker.UpdateInfo,
        onProgress: (AppUpdateState) -> Unit
    ) {
        try {
            val checker = UpdateChecker(context)
            val downloadId = checker.startDownload(info)
            checker.trackDownloadProgress(downloadId) { state ->
                onProgress(state)
            }
        } catch (e: Exception) {
            // Same contract as checkForOtaUpdates: never crash the app from an
            // uncaught exception in the update checker. Idle clears the
            // "Downloading" state, matching trackDownloadProgress's own
            // failure path.
            Log.w("CoreUpdateDelegate", "Failed starting OTA download: ${e.message}")
            onProgress(AppUpdateState.Idle)
        }
    }

    // The agy core's update check, throttled to one manifest
    // fetch per 15 minutes unless forced. A failed check (the
    // manifest unreachable, or reachable without a download
    // URL) clears any previously offered update: the top bar
    // must never show a button a fresh check did not confirm.
    // Every check and its result is logged to Terminal Logs.
    suspend fun checkForCoreEngineUpdate(
        context: Context,
        force: Boolean,
        currentState: CoreUpdateUiState
    ): CoreUpdateUiState? {
        val now = System.currentTimeMillis()
        val lastChecked = currentState.lastCheckedTime
        if (!force && lastChecked > 0 && now - lastChecked < 15 * 60 * 1000L) {
            return null
        }
        val current = CoreUpdateManager.getCurrentVersion(context)
        return try {
            val updateInfo = CoreUpdateManager.checkForUpdate(context)
            if (updateInfo.url.isBlank()) {
                val line = "agy update check failed: manifest unreachable"
                Log.w("CoreUpdateDelegate", line)
                AppLogger.e("CoreUpdate", line)
                currentState.copy(
                    isChecking = false,
                    installedVersion = current,
                    isUpdateAvailable = false,
                    lastCheckedTime = System.currentTimeMillis(),
                    error = context.getString(R.string.core_update_error_network)
                )
            } else {
                val line = if (updateInfo.isUpdateAvailable) {
                    "agy update check: ${updateInfo.version} available (installed $current)"
                } else {
                    "agy update check: $current is current"
                }
                Log.d("CoreUpdateDelegate", line)
                AppLogger.d("CoreUpdate", line)
                CoreUpdateUiState(
                    isChecking = false,
                    installedVersion = current,
                    latestVersion = updateInfo.version,
                    isUpdateAvailable = updateInfo.isUpdateAvailable,
                    downloadUrl = updateInfo.url,
                    sha512 = updateInfo.sha512,
                    lastCheckedTime = System.currentTimeMillis(),
                    error = null
                )
            }
        } catch (e: Exception) {
            val line = "agy update check failed: ${e.message}"
            Log.w("CoreUpdateDelegate", line)
            AppLogger.e("CoreUpdate", line)
            currentState.copy(
                isChecking = false,
                installedVersion = current,
                isUpdateAvailable = false,
                lastCheckedTime = System.currentTimeMillis(),
                error = e.message ?: context.getString(R.string.core_update_error_network)
            )
        }
    }

    suspend fun applyCoreEngineUpdate(
        context: Context,
        state: CoreUpdateUiState,
        onOutputLine: (TerminalLine) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val latestVer = state.latestVersion ?: return
        val url = state.downloadUrl ?: return
        // The manifest SHA-512 must ride along: downloadAndApply
        // fails closed without it, so dropping it here (as this
        // construction once did) made every agy update refuse
        // itself as unverified.
        val updateInfo = CoreUpdateInfo(
            version = latestVer,
            url = url,
            sha512 = state.sha512,
            currentVersion = state.installedVersion,
            isUpdateAvailable = true
        )
        AppLogger.d("CoreUpdate", "agy update started: ${state.installedVersion} -> $latestVer")

        val result = CoreUpdateManager.downloadAndApply(context, updateInfo) { progress, step ->
            onOutputLine(TerminalLine(text = step, isError = false))
        }

        if (result.isSuccess) {
            val newVer = result.getOrNull() ?: latestVer
            AppLogger.d("CoreUpdate", "agy update finished: $newVer installed")
            onOutputLine(TerminalLine(text = context.getString(R.string.core_update_success, newVer), isError = false))
            onSuccess(newVer)
        } else {
            val err = result.exceptionOrNull()?.message ?: context.getString(R.string.core_update_error_unknown)
            AppLogger.e("CoreUpdate", "agy update failed: $err")
            onOutputLine(TerminalLine(text = context.getString(R.string.core_update_failed, err), isError = true))
            onError(err)
        }
    }
}
