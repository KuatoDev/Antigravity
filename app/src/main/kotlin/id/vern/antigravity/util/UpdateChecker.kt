package id.vern.antigravity.util

import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import id.vern.antigravity.R
import id.vern.antigravity.ui.MainActivity
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class UpdateChecker(private val context: Context) {
    private val TAG = "UpdateChecker"

    companion object {
        const val OTA_NOTIFICATION_CHANNEL_ID = "ota_updates_channel"
        const val OTA_NOTIFICATION_ID = 1009
        const val GITHUB_OWNER = "KuatoDev"
        const val GITHUB_REPO = "Antigravity"
    }

    private fun fetchGitHubApi(apiUrl: String): Pair<Int, String?> {
        return NetworkDownloader.httpGetString(
            url = apiUrl,
            headers = mapOf("Accept" to "application/vnd.github.v3+json"),
            userAgent = "Antigravity-OTA-Checker",
            connectTimeout = 15000,
            readTimeout = 15000
        )
    }

    suspend fun checkForUpdates(
        currentVersion: String,
        isManualCheck: Boolean = false
    ): UpdateInfo? = withContext(Dispatchers.IO) {
        val owner = GITHUB_OWNER
        val repo = GITHUB_REPO

        var foundReleaseObj: JSONObject? = null

        val latestUrl = "https://api.github.com/repos/$owner/$repo/releases/latest"
        val (codeLatest, bodyLatest) = fetchGitHubApi(latestUrl)

        if (codeLatest == HttpURLConnection.HTTP_OK && !bodyLatest.isNullOrBlank()) {
            try {
                foundReleaseObj = JSONObject(bodyLatest)
            } catch (e: Exception) {
                Log.w(TAG, "Parse error for latest release: ${e.localizedMessage}")
            }
        }

        if (foundReleaseObj == null) {
            val listUrl = "https://api.github.com/repos/$owner/$repo/releases?per_page=5"
            val (codeList, bodyList) = fetchGitHubApi(listUrl)
            if (codeList == HttpURLConnection.HTTP_OK && !bodyList.isNullOrBlank()) {
                try {
                    val array = JSONArray(bodyList)
                    for (i in 0 until array.length()) {
                        val r = array.getJSONObject(i)
                        if (!r.optBoolean("draft", false)) {
                            foundReleaseObj = r
                            break
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Parse error for releases list: ${e.localizedMessage}")
                }
            }
        }

        if (foundReleaseObj == null) {
            return@withContext null
        }

        try {
            val tagName = foundReleaseObj.getString("tag_name")
            val body = foundReleaseObj.optString("body", "")
            val assets = foundReleaseObj.optJSONArray("assets") ?: JSONArray()

            var downloadUrl = ""
            var originalFileName = ""

            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val name = asset.optString("name", "")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    val assetApiUrl = asset.optString("url")
                    val browserDownloadUrl = asset.optString("browser_download_url")
                    downloadUrl = if (browserDownloadUrl.isNotBlank()) browserDownloadUrl else assetApiUrl
                    originalFileName = name
                    break
                }
            }

            if (downloadUrl.isBlank()) {
                return@withContext null
            }

            if (!isNewerVersion(currentVersion, tagName)) {
                return@withContext null
            }

            val finalFileName = if (originalFileName.isNotBlank()) {
                originalFileName
            } else {
                downloadUrl.substringAfterLast("/").substringBefore("?").ifBlank { "antigravity-update-$tagName.apk" }
            }

            val updateInfo = UpdateInfo(
                version = tagName,
                changelog = body,
                downloadUrl = downloadUrl,
                fileName = finalFileName
            )
            showUpdateNotification(updateInfo)
            return@withContext updateInfo
        } catch (e: Exception) {
            Log.e(TAG, "OTA check parse error", e)
            return@withContext null
        }
    }

    fun showUpdateNotification(updateInfo: UpdateInfo, force: Boolean = false) {
        try {
            val prefs = context.getSharedPreferences("antigravity_ota_prefs", Context.MODE_PRIVATE)
            val lastNotifiedVersion = prefs.getString("last_notified_ota_version", "") ?: ""
            if (!force && lastNotifiedVersion == updateInfo.version) {
                return
            }

            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channelName = context.getString(R.string.ota_notification_channel_name)
                val channelDesc = context.getString(R.string.ota_notification_channel_desc)
                val channel = NotificationChannel(OTA_NOTIFICATION_CHANNEL_ID, channelName, NotificationManager.IMPORTANCE_HIGH).apply {
                    description = channelDesc
                    enableLights(true)
                    enableVibration(true)
                }
                notificationManager.createNotificationChannel(channel)
            }

            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }

            val pendingIntent = PendingIntent.getActivity(
                context,
                OTA_NOTIFICATION_ID,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            )

            val title = context.getString(R.string.ota_notification_title, updateInfo.version)
            val content = context.getString(R.string.ota_notification_desc, updateInfo.version)

            val bigText = buildString {
                append(content)
                if (updateInfo.changelog.isNotBlank()) {
                    append("\n\n")
                    append(updateInfo.changelog.take(300))
                }
            }

            val notification = NotificationCompat.Builder(context, OTA_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            notificationManager.notify(OTA_NOTIFICATION_ID, notification)
            prefs.edit().putString("last_notified_ota_version", updateInfo.version).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to post OTA update notification", e)
        }
    }

    fun startDownload(info: UpdateInfo): Long {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val effectiveUrl = info.downloadUrl
        val rawFileName = if (info.fileName.isNotBlank()) {
            info.fileName
        } else {
            effectiveUrl.substringAfterLast("/").substringBefore("?").ifBlank { "antigravity-update-${info.version}.apk" }
        }
        val targetFileName = if (rawFileName.endsWith(".apk", ignoreCase = true)) rawFileName else "$rawFileName.apk"

        val downloadDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (downloadDir != null) {
            val existingFile = File(downloadDir, targetFileName)
            if (existingFile.exists()) {
                try { existingFile.delete() } catch (e: Exception) {}
            }
        }

        val request = DownloadManager.Request(Uri.parse(effectiveUrl)).apply {
            setTitle(context.getString(R.string.ota_download_title, targetFileName))
            setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, targetFileName)
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setMimeType("application/vnd.android.package-archive")
        }
        return dm.enqueue(request)
    }

    // UI-T3: no checksum file ships with releases today, so the APK is verified by
    // comparing its signing certificates with the running app's own signer. An APK
    // signed by anyone else (or one whose signer cannot be read) is refused.
    private fun isApkSignedByUs(apkFile: File): Boolean {
        return try {
            val pm = context.packageManager
            val useSigningInfo = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
            val archiveInfo = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else if (useSigningInfo) {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                // API 26/27: PackageInfo.signingInfo does not exist yet; use the legacy field.
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            }
            @Suppress("DEPRECATION")
            val apkSigners = if (useSigningInfo) archiveInfo?.signingInfo?.apkContentsSigners else archiveInfo?.signatures
            if (apkSigners.isNullOrEmpty()) {
                Log.e(TAG, "OTA APK has no signing certificates; refusing install")
                return false
            }
            val ownInfo = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
            } else if (useSigningInfo) {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }
            @Suppress("DEPRECATION")
            val ownSigners = if (useSigningInfo) ownInfo?.signingInfo?.apkContentsSigners else ownInfo?.signatures
            if (ownSigners.isNullOrEmpty()) {
                Log.e(TAG, "Cannot read own signing certificates; refusing OTA install")
                return false
            }
            val apkDigests = apkSigners.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toList() }.toSet()
            val ownDigests = ownSigners.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toList() }.toSet()
            val match = apkDigests == ownDigests
            if (!match) Log.e(TAG, "OTA APK signer does not match the installed app; refusing install")
            match
        } catch (e: Exception) {
            Log.e(TAG, "OTA APK signer verification failed: ${e.message}")
            false
        }
    }

    fun installApk(downloadId: Long) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!context.packageManager.canRequestPackageInstalls()) {
                    val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    return
                }
            }

            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            var contentUri: Uri? = null

            try {
                val query = DownloadManager.Query().setFilterById(downloadId)
                val cursor = dm.query(query)
                var localUriString: String? = null
                if (cursor != null && cursor.moveToFirst()) {
                    val localUriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                    if (localUriIdx >= 0) {
                        localUriString = cursor.getString(localUriIdx)
                    }
                    cursor.close()
                }

                if (!localUriString.isNullOrBlank()) {
                    val file = if (localUriString.startsWith("file://")) {
                        File(Uri.parse(localUriString).path ?: "")
                    } else {
                        File(localUriString)
                    }
                    if (file.exists() && file.length() > 0) {
                        if (!isApkSignedByUs(file)) {
                            Log.e(TAG, "OTA APK failed signer verification; install aborted")
                            return
                        }
                        contentUri = FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.fileprovider",
                            file
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed resolving FileProvider URI: ${e.message}")
            }

            if (contentUri == null) {
                // The downloaded file could not be resolved to a local path, so its
                // signer cannot be verified — fail closed rather than installing blind.
                Log.e(TAG, "OTA APK file could not be resolved for signer verification; install aborted")
                return
            }

            if (contentUri == null) {
                return
            }

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
        } catch (e: Exception) {
            Log.e(TAG, "OTA install error: ${e.localizedMessage}", e)
        }
    }

    // UI-T5: compare versions numerically, segment by segment. Only a leading "v"
    // is stripped; a "v" anywhere else, or a lexical string comparison, can order
    // versions wrongly (e.g. "1.0.10" vs "1.0.9").
    private fun versionSegments(version: String): List<Int> {
        val clean = version.trim().removePrefix("v").removePrefix("V")
        return clean.split(".", "-", "_").map { segment ->
            segment.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    private fun isNewerVersion(currentVersion: String, remoteVersion: String): Boolean {
        val currentParts = versionSegments(currentVersion)
        val remoteParts = versionSegments(remoteVersion)
        val maxLength = maxOf(currentParts.size, remoteParts.size)
        for (i in 0 until maxLength) {
            val currentPart = if (i < currentParts.size) currentParts[i] else 0
            val remotePart = if (i < remoteParts.size) remoteParts[i] else 0
            if (remotePart > currentPart) return true
            else if (remotePart < currentPart) return false
        }
        return false
    }

    suspend fun trackDownloadProgress(downloadId: Long, onState: (AppUpdateState) -> Unit) {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        // UI-T4: absolute deadline so a vanished download entry can never poll forever.
        val deadlineMs = System.currentTimeMillis() + 15 * 60 * 1000L
        var downloading = true
        while (downloading) {
            if (System.currentTimeMillis() > deadlineMs) {
                Log.w(TAG, "OTA download tracking timed out for $downloadId")
                onState(AppUpdateState.Idle)
                return
            }
            val cursor = try {
                dm.query(DownloadManager.Query().setFilterById(downloadId))
            } catch (e: Exception) {
                Log.w(TAG, "OTA download query failed: ${e.message}")
                onState(AppUpdateState.Idle)
                return
            }
            try {
                if (cursor != null && cursor.moveToFirst()) {
                    val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            onState(AppUpdateState.ReadyToInstall(downloadId))
                            downloading = false
                        }
                        DownloadManager.STATUS_FAILED -> {
                            onState(AppUpdateState.Idle)
                            downloading = false
                        }
                        else -> {
                            val downloaded = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                            val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                            if (total > 0) {
                                val progress = ((downloaded * 100L) / total).toInt()
                                onState(AppUpdateState.Downloading(progress))
                            }
                        }
                    }
                } else {
                    // Download entry is gone (e.g. the user deleted it): stop polling
                    // and report failure instead of looping forever.
                    Log.w(TAG, "OTA download entry $downloadId no longer exists")
                    onState(AppUpdateState.Idle)
                    downloading = false
                }
            } finally {
                try { cursor?.close() } catch (e: Exception) {}
            }
            if (downloading) delay(300)
        }
    }

    data class UpdateInfo(
        val version: String,
        val changelog: String,
        val downloadUrl: String,
        val fileName: String = ""
    )
}

sealed class AppUpdateState {
    object Idle : AppUpdateState()
    data class Available(val info: UpdateChecker.UpdateInfo) : AppUpdateState()
    data class Downloading(val progress: Int) : AppUpdateState()
    data class ReadyToInstall(val downloadId: Long) : AppUpdateState()
}

typealias OtaState = AppUpdateState
