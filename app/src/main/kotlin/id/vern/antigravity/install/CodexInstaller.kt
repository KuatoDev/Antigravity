package id.vern.antigravity.install

import android.content.Context
import android.system.Os
import android.util.Log
import id.vern.antigravity.oauth.KeyKind
import id.vern.antigravity.util.AppLogger
import id.vern.antigravity.util.NetworkDownloader
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import org.json.JSONObject

// Installs and maintains the OpenAI Codex CLI binary for the Codex
// core. The binary is the upstream static musl build
// (codex-aarch64-unknown-linux-musl.tar.gz, ~113 MB) from the
// openai/codex GitHub Releases — a static binary needs no glibc
// loader, so the driver execs it directly. PINNED_VERSION is the
// minimum/default for first install; the top-bar update flow may
// move beyond it, but only to a release whose asset digest the
// GitHub Releases API carries and whose SHA-256 verifies before
// extraction. Every install and update fails closed when the API
// carries no digest or the hash does not match — mirroring
// CoreUpdateManager's fail-closed SHA-512 rule for the agy core.
// No binary bytes are ever committed to the repo: the binary
// downloads at install/update time only.
//
// The ACP adapter path is intentionally NOT installed here: the Go
// adapter (afrase/codex-acp-go) publishes no release binaries
// (GitHub API /releases/latest 404s, verified 8 Dec 2026) and the
// npm adapter (@agentclientprotocol/codex-acp) needs Node.js,
// which the app's userspace does not have. The driver therefore
// runs `codex exec --json` as its turn path. isAdapterInstalled()
// reports whether a codex-acp binary was placed beside the CLI,
// so a future phase can light up the ACP path without touching
// this installer.
object CodexInstaller {
    private const val TAG = "CodexInstaller"

    // Minimum/default Codex release for first install, verified
    // 8 Dec 2026 (latest at the time). The update flow may install
    // a newer hash-verified release; install() never downgrades
    // below what is already on the device.
    const val PINNED_VERSION = "rust-v0.174.0"
    private const val RELEASES_API_BASE = "https://api.github.com/repos/openai/codex/releases/tags/"
    private const val RELEASES_LATEST_API = "https://api.github.com/repos/openai/codex/releases/latest"
    private const val ASSET_NAME = "codex-aarch64-unknown-linux-musl.tar.gz"
    private const val MEMBER_NAME = "codex-aarch64-unknown-linux-musl"
    private const val MIN_BINARY_BYTES = 50_000_000L
    private const val SMOKE_TEST_TIMEOUT_SECONDS = 60L

    sealed interface InstallState {
        data class Installing(val progress: Float) : InstallState
        data class Installed(val version: String) : InstallState
        data class Failed(val reason: String) : InstallState
    }

    fun codexDir(context: Context): File = File(context.filesDir, "codex")

    fun codexBinary(context: Context): File = File(codexDir(context), "bin/codex")

    fun codexHome(context: Context): File = File(context.filesDir, "home/.codex")

    fun isInstalled(context: Context): Boolean = codexBinary(context).isFile

    fun isAdapterInstalled(context: Context): Boolean =
        File(codexDir(context), "bin/codex-acp").isFile

    fun getInstalledVersion(context: Context): String {
        val verFile = File(codexDir(context), ".codex_version")
        return if (verFile.isFile) verFile.readText().trim() else ""
    }

    // One upstream Codex release the app may install: the tag,
    // the ARM64 asset URL, and the SHA-256 digest the Releases
    // API carries for that asset. A release without a digest
    // never reaches this shape — fetchRelease fails closed.
    data class ReleaseInfo(
        val version: String,
        val downloadUrl: String,
        val sha256: String
    )

    // True when [candidate] is a strictly newer Codex release
    // than [installed]. Tags look like "rust-v0.174.0"; the
    // prefix is stripped and dotted numbers compared. Anything
    // unparseable compares as not newer, so a malformed tag can
    // never offer a false update.
    fun isNewerVersion(candidate: String, installed: String): Boolean {
        fun parts(version: String): List<Int> =
            version.trim().removePrefix("rust-v").removePrefix("v")
                .split(".").mapNotNull { it.takeWhile { ch -> ch.isDigit() }.toIntOrNull() }
        val candidateParts = parts(candidate)
        val installedParts = parts(installed)
        if (candidateParts.isEmpty() || installedParts.isEmpty()) return false
        val maxLen = maxOf(candidateParts.size, installedParts.size)
        for (i in 0 until maxLen) {
            val c = candidateParts.getOrElse(i) { 0 }
            val v = installedParts.getOrElse(i) { 0 }
            if (c > v) return true
            if (c < v) return false
        }
        return false
    }

    // Reads one release's metadata from the GitHub Releases API.
    // Null on any failure (network, missing asset, missing
    // digest): callers fail quiet on a check and fail closed on
    // an install. Every outcome is logged; no key value is ever
    // involved here.
    private fun fetchRelease(url: String, label: String): ReleaseInfo? {
        val (code, jsonStr) = NetworkDownloader.httpGetString(url)
        if (code !in 200..299 || jsonStr.isNullOrBlank()) {
            val line = "Codex update check failed: could not read $label (HTTP $code)"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return null
        }
        val release = try {
            JSONObject(jsonStr)
        } catch (e: Exception) {
            val line = "Codex update check failed: $label metadata does not parse: ${e.message}"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return null
        }
        val version = release.optString("tag_name").trim()
        val assets = release.optJSONArray("assets")
        var downloadUrl: String? = null
        var expectedSha256: String? = null
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name") != ASSET_NAME) continue
                downloadUrl = asset.optString("browser_download_url").ifBlank { null }
                expectedSha256 = asset.optString("digest")
                    .removePrefix("sha256:").trim().lowercase().ifBlank { null }
                break
            }
        }
        if (version.isBlank() || downloadUrl.isNullOrBlank()) {
            val line = "Codex update check failed: $label has no $ASSET_NAME asset"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return null
        }
        // Fail closed when the release API carries no digest:
        // an unverified binary is never installed or offered.
        if (expectedSha256.isNullOrBlank()) {
            val line = "Codex update check failed: $label carries no SHA-256 digest; refusing to offer unverified binary"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return null
        }
        return ReleaseInfo(version, downloadUrl, expectedSha256)
    }

    // The newest upstream Codex release, or null when the check
    // fails. The caller compares it with the installed version;
    // a null here must show no update button, never a false one.
    fun fetchLatestRelease(): ReleaseInfo? {
        val latest = fetchRelease(RELEASES_LATEST_API, "latest Codex release")
        if (latest != null) {
            val line = "Codex update check: latest release is ${latest.version}"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
        }
        return latest
    }

    // Installs the pinned Codex release, or reports success at
    // once when the pin (or anything newer, installed through
    // the update flow) is already on the device — install never
    // downgrades. Progress is a 0..1 fraction; labels shown in
    // the UI come from string resources, never from here. Every
    // failure path logs the reason (never a key value) and
    // leaves any previously installed binary in place.
    suspend fun install(
        context: Context,
        onProgress: (Float) -> Unit = {}
    ): Result<String> {
        val installed = getInstalledVersion(context)
        if (isInstalled(context) && installed.isNotBlank() &&
            !isNewerVersion(PINNED_VERSION, installed)
        ) {
            val line = "Codex $installed already installed"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            return Result.success(installed)
        }
        onProgress(0.05f)
        val release = fetchRelease(RELEASES_API_BASE + PINNED_VERSION, "release $PINNED_VERSION")
            ?: return Result.failure(Exception("Could not read the Codex release metadata"))
        return installRelease(context, release, onProgress)
    }

    // Updates the installed Codex binary to [release] (from
    // fetchLatestRelease). A release that is not newer than the
    // installed version is a no-op success. Download, hash
    // verification, extraction, smoke test, and rollback are
    // the same path install uses.
    suspend fun update(
        context: Context,
        release: ReleaseInfo,
        onProgress: (Float) -> Unit = {}
    ): Result<String> {
        val installed = getInstalledVersion(context)
        if (isInstalled(context) && installed.isNotBlank() &&
            !isNewerVersion(release.version, installed)
        ) {
            val line = "Codex update skipped: $installed is not older than ${release.version}"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            return Result.success(installed)
        }
        val line = "Codex update started: $installed -> ${release.version}"
        Log.d(TAG, line)
        AppLogger.d(TAG, line)
        return installRelease(context, release, onProgress)
    }

    // Downloads, verifies, extracts, smoke-tests, and installs
    // one Codex release, rolling the previous binary back in
    // when the smoke test fails.
    private suspend fun installRelease(
        context: Context,
        release: ReleaseInfo,
        onProgress: (Float) -> Unit
    ): Result<String> {
        val cacheDir = context.cacheDir
        val tarGzFile = File(cacheDir, "codex_install_arm64.tar.gz")
        val stagingFile = File(cacheDir, "codex.staging")
        val codexBin = codexBinary(context)
        val backupFile = File(codexDir(context), "bin/codex.bak")
        try {
            onProgress(0.10f)
            val downloaded = NetworkDownloader.downloadWithResume(
                url = release.downloadUrl,
                dest = tarGzFile,
                maxAttempts = 3,
                onProgress = { totalRead, totalBytes ->
                    if (totalBytes > 0) {
                        onProgress(0.10f + 0.55f * (totalRead.toFloat() / totalBytes))
                    }
                }
            )
            if (!downloaded || !tarGzFile.isFile) {
                val line = "Codex install failed: download of $ASSET_NAME did not complete"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return Result.failure(Exception("Codex download did not complete"))
            }
            onProgress(0.65f)
            val actualSha256 = try {
                sha256Hex(tarGzFile)
            } catch (e: Exception) {
                tarGzFile.delete()
                return Result.failure(Exception("Could not hash downloaded Codex archive: ${e.message}"))
            }
            if (actualSha256 != release.sha256) {
                tarGzFile.delete()
                val line = "Codex install failed: SHA-256 mismatch for $ASSET_NAME"
                Log.e(TAG, line)
                AppLogger.e(TAG, line)
                return Result.failure(Exception("Downloaded Codex archive failed SHA-256 verification"))
            }
            onProgress(0.70f)
            var extracted = extractTarGzMember(tarGzFile, MEMBER_NAME, stagingFile)
            if (!extracted) {
                val tarBin = File(BootstrapInstaller.prefixDir(context), "bin/tar")
                if (tarBin.isFile) {
                    val pb = ProcessBuilder(
                        tarBin.absolutePath,
                        "-xzf",
                        tarGzFile.absolutePath,
                        "-C",
                        cacheDir.absolutePath,
                        MEMBER_NAME
                    )
                    val (tarExit, _) = runProcess(pb, timeoutSeconds = 120L)
                    if (tarExit != 0) {
                        Log.w(TAG, "tar fallback extraction failed with exit $tarExit")
                    }
                    val fallbackFile = File(cacheDir, MEMBER_NAME)
                    if (fallbackFile.isFile) {
                        fallbackFile.copyTo(stagingFile, overwrite = true)
                        fallbackFile.delete()
                        extracted = true
                    }
                }
            }
            if (!extracted || !stagingFile.isFile || stagingFile.length() < MIN_BINARY_BYTES) {
                return Result.failure(Exception("Failed to extract valid Codex binary from archive"))
            }
            onProgress(0.85f)
            val header = ByteArray(4)
            FileInputStream(stagingFile).use { it.read(header) }
            if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() || header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()) {
                return Result.failure(Exception("Downloaded file is not a valid ELF binary"))
            }
            stagingFile.setReadable(true, false)
            stagingFile.setExecutable(true, false)
            try { Os.chmod(stagingFile.absolutePath, 493) } catch (e: Exception) {}

            onProgress(0.90f)
            if (codexBin.exists()) {
                if (backupFile.exists()) backupFile.delete()
                codexBin.copyTo(backupFile, overwrite = true)
                codexBin.delete()
            } else {
                codexBin.parentFile?.mkdirs()
            }
            stagingFile.copyTo(codexBin, overwrite = true)
            codexBin.setReadable(true, false)
            codexBin.setExecutable(true, false)
            try { Os.chmod(codexBin.absolutePath, 493) } catch (e: Exception) {}

            onProgress(0.95f)
            // Smoke test: a static musl binary runs directly, with no
            // glibc loader in front of it. A non-zero exit rolls the
            // previous binary back in.
            val (exitCode, verifyOut) = runProcess(
                ProcessBuilder(codexBin.absolutePath, "--version"),
                SMOKE_TEST_TIMEOUT_SECONDS
            )
            if (exitCode != 0) {
                Log.e(TAG, "Codex smoke test failed with code $exitCode ($verifyOut), rolling back...")
                if (backupFile.exists()) {
                    backupFile.copyTo(codexBin, overwrite = true)
                    codexBin.setReadable(true, false)
                    codexBin.setExecutable(true, false)
                    try { Os.chmod(codexBin.absolutePath, 493) } catch (e: Exception) {}
                }
                if (stagingFile.exists()) stagingFile.delete()
                if (tarGzFile.exists()) tarGzFile.delete()
                return Result.failure(Exception("Codex smoke test failed: $verifyOut"))
            }
            if (backupFile.exists()) backupFile.delete()
            if (stagingFile.exists()) stagingFile.delete()
            if (tarGzFile.exists()) tarGzFile.delete()
            File(codexDir(context), ".codex_version").writeText(release.version)
            val line = "Codex installed: ${release.version} ($verifyOut)"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            onProgress(1.0f)
            return Result.success(release.version)
        } catch (e: Exception) {
            Log.e(TAG, "Error installing Codex: ${e.message}", e)
            AppLogger.e(TAG, "Codex install failed: ${e.message}")
            if (backupFile.exists() && !codexBin.exists()) {
                backupFile.copyTo(codexBin, overwrite = true)
            }
            return Result.failure(e)
        }
    }

    // Writes the app-managed Codex config (~/.codex/config.toml in
    // the app's private home — never the user's Termux home) before
    // every turn, so the binary always runs with the currently
    // active key, model, and effort. Values come from the live
    // selection and the active vault entry, never from hardcoded
    // model IDs. sandbox_mode danger-full-access plus
    // approval_policy never matches the agy core's
    // --dangerously-skip-permissions posture: bubblewrap is absent
    // on Android, so no OS sandbox can be enforced here. An
    // OpenRouter key also gets the custom-provider block from the
    // verified OpenRouter guide (wire_api responses; command-based
    // auth so Codex refreshes its model catalog for that key).
    // Returns false when the file cannot be written, in which case
    // the driver refuses the turn instead of running with a stale
    // config.
    fun writeConfig(
        context: Context,
        modelId: String?,
        effort: String?,
        keyKind: KeyKind?,
        baseUrl: String?
    ): Boolean {
        return try {
            val home = codexHome(context)
            home.mkdirs()
            val sb = StringBuilder()
            sb.append("# Managed by Antigraviton: rewritten before every Codex turn. Do not edit by hand.\n")
            val cleanModel = modelId?.trim().orEmpty()
            if (cleanModel.isNotBlank()) {
                sb.append("model = ${tomlString(cleanModel)}\n")
            }
            when (keyKind) {
                KeyKind.OPENROUTER_API_KEY -> sb.append("model_provider = \"openrouter\"\n")
                KeyKind.OPENAI_API_KEY -> sb.append("model_provider = \"openai\"\n")
                else -> { /* no provider override without a key */ }
            }
            val mappedEffort = effort?.trim()?.lowercase()?.let {
                when (it) {
                    "minimal", "low", "medium", "high", "xhigh" -> it
                    "max" -> "xhigh"
                    else -> null
                }
            }
            if (mappedEffort != null) {
                sb.append("model_reasoning_effort = ${tomlString(mappedEffort)}\n")
            }
            sb.append("sandbox_mode = \"danger-full-access\"\n")
            sb.append("approval_policy = \"never\"\n")
            if (keyKind == KeyKind.OPENROUTER_API_KEY) {
                val openRouterBase = baseUrl?.trim()?.ifBlank { null }
                    ?: id.vern.antigravity.service.CodexApiService.OPENROUTER_BASE_URL
                sb.append("\n[model_providers.openrouter]\n")
                sb.append("name = \"OpenRouter\"\n")
                sb.append("base_url = ${tomlString(openRouterBase)}\n")
                sb.append("wire_api = \"responses\"\n")
                sb.append("[model_providers.openrouter.auth]\n")
                sb.append("command = \"sh\"\n")
                sb.append("args = [\"-c\", \"echo \$OPENROUTER_API_KEY\"]\n")
            }
            File(home, "config.toml").writeText(sb.toString(), Charsets.UTF_8)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not write Codex config: ${e.message}")
            AppLogger.e(TAG, "Could not write Codex config: ${e.message}")
            false
        }
    }

    private fun tomlString(value: String): String {
        val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // Runs [pb] with stderr drained and dropped and a hard timeout.
    // Returns (exitCode, stdout). -1 on timeout. Same shape as
    // CoreUpdateManager.runProcess (kept local so this installer
    // does not reach into the agy core's internals).
    private fun runProcess(pb: ProcessBuilder, timeoutSeconds: Long): Pair<Int, String> {
        val proc = pb.start()
        val outSb = StringBuilder()
        val readerThread = Thread {
            try {
                proc.inputStream.bufferedReader().use { r ->
                    var line: String?
                    while (r.readLine().also { line = it } != null) {
                        outSb.append(line).append('\n')
                    }
                }
            } catch (_: Exception) {
            }
        }
        readerThread.isDaemon = true
        readerThread.start()
        // Android's ProcessBuilder.Redirect has no DISCARD (Java 9 API), so
        // stderr is drained on a daemon thread instead: a chatty child can
        // never block on a full stderr pipe.
        val errThread = Thread {
            try {
                proc.errorStream.bufferedReader().use { r ->
                    while (r.readLine() != null) {
                    }
                }
            } catch (_: Exception) {
            }
        }
        errThread.isDaemon = true
        errThread.start()
        val finished = try {
            proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: Exception) {
            false
        }
        if (!finished) {
            try { proc.destroyForcibly() } catch (_: Exception) {}
            readerThread.join(2000)
            errThread.join(2000)
            return Pair(-1, outSb.toString().trim())
        }
        readerThread.join(5000)
        errThread.join(5000)
        return Pair(proc.exitValue(), outSb.toString().trim())
    }

    // Extracts one member from a .tar.gz into [destFile]. Same shape
    // as CoreUpdateManager.extractTarGzMember (kept local so this
    // installer does not reach into the agy core's internals).
    private fun extractTarGzMember(tarGzFile: File, memberName: String, destFile: File): Boolean {
        try {
            GZIPInputStream(BufferedInputStream(FileInputStream(tarGzFile), 65536)).use { tarIn ->
                val header = ByteArray(512)
                while (true) {
                    var bytesRead = 0
                    while (bytesRead < 512) {
                        val r = tarIn.read(header, bytesRead, 512 - bytesRead)
                        if (r == -1) return false
                        bytesRead += r
                    }
                    if (header.all { it == 0.toByte() }) break
                    val nameBytes = header.copyOfRange(0, 100)
                    val zeroIdx = nameBytes.indexOf(0.toByte())
                    val entryName = String(nameBytes, 0, if (zeroIdx >= 0) zeroIdx else nameBytes.size).trim()
                    val sizeBytes = header.copyOfRange(124, 136)
                    val sizeZeroIdx = sizeBytes.indexOf(0.toByte())
                    val sizeStr = String(sizeBytes, 0, if (sizeZeroIdx >= 0) sizeZeroIdx else sizeBytes.size).trim()
                    val entrySize = sizeStr.toLongOrNull(8) ?: 0L
                    if (entryName == memberName || entryName.endsWith("/$memberName")) {
                        destFile.parentFile?.mkdirs()
                        FileOutputStream(destFile).use { out ->
                            var remaining = entrySize
                            val buf = ByteArray(65536)
                            while (remaining > 0) {
                                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                                val r = tarIn.read(buf, 0, toRead)
                                if (r == -1) break
                                out.write(buf, 0, r)
                                remaining -= r
                            }
                        }
                        return true
                    } else {
                        val pad = ((entrySize + 511) / 512) * 512
                        var remainingToSkip = pad
                        val skipBuf = ByteArray(65536)
                        while (remainingToSkip > 0) {
                            val toRead = minOf(remainingToSkip, skipBuf.size.toLong()).toInt()
                            val r = tarIn.read(skipBuf, 0, toRead)
                            if (r == -1) break
                            remainingToSkip -= r
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "extractTarGzMember failed: ${e.message}")
        }
        return false
    }
}
