package id.vern.antigravity.install

import android.content.Context
import android.system.Os
import android.util.Log
import id.vern.antigravity.util.AppLogger
import id.vern.antigravity.util.NetworkDownloader
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import org.json.JSONObject

// Installs and maintains the Claude Code core: the stock Anthropic
// linux-arm64 glibc binary, the official ACP adapter, and the
// app's own launcher + LD_PRELOAD shims.
//
// The binary (~240 MB) comes from Anthropic's release channel
// (downloads.claude.ai/claude-code-releases), version-pinned
// (PINNED_VERSION, bumped deliberately), SHA-256 verified against
// the checksum in Anthropic's manifest.json before install. The
// adapter (agentclientprotocol/claude-agent-acp, a standalone
// executable that needs no Node.js — verified 8 Dec 2026) comes
// from its GitHub Releases, version-pinned, SHA-256 verified
// against the asset digest from the Releases API; only the
// adapter member is extracted, not the Claude CLI bundled beside
// it, so the two stay independently pinned and verified. Both
// downloads fail closed when the metadata carries no hash —
// mirroring CodexInstaller and CoreUpdateManager. No binary bytes
// are ever committed to the repo: everything downloads at
// install/first-run, except the launcher and shims, which are
// compiled from app/src/main/cpp into the APK and copied out of
// the native library directory here.
//
// The stock binary is never patched (no patchelf): the launcher
// execs it through the app's own glibc loader with the shims
// armed, the same loader that runs agy. Mechanism adapted from
// the MIT-licensed gtbuchanan/claude-code-termux (Vern's pick,
// 8 Dec 2026).
//
// Layout under filesDir/claude:
//   bin/claude                 stock binary (BINARY_DIR for the
//                              execpath shim: spawns of it redirect
//                              to the launcher)
//   adapter/claude-agent-acp   ACP adapter (outside bin/, so the
//                              shim never redirects it)
//   launcher/claude            app launcher ELF (outside bin/ for
//                              the same reason; basename "claude"
//                              so argv[0] looks native)
//   shims/lib*.so              LD_PRELOAD shims
//
// An adapter download failure is not fatal: the driver falls back
// to `claude -p` turns, and the next install retries the adapter.
// A Claude binary or launcher failure is fatal and rolls any
// previous binary back in.
object ClaudeInstaller {
    private const val TAG = "ClaudeInstaller"

    // Pinned Claude Code release, verified 8 Dec 2026 (latest at
    // the time; the adapter needs >= 2.1.328). Bump deliberately
    // after checking the new release's manifest.
    const val PINNED_VERSION = "2.1.339"
    private const val DOWNLOAD_BASE = "https://downloads.claude.ai/claude-code-releases"
    private const val PLATFORM = "linux-arm64"
    private const val MIN_BINARY_BYTES = 100_000_000L

    // Pinned ACP adapter release, verified 8 Dec 2026. The glibc
    // arm64 archive: the adapter runs through the app's glibc
    // loader like the Claude binary itself.
    const val ADAPTER_PINNED_VERSION = "v0.115.1"
    private const val ADAPTER_RELEASES_API =
        "https://api.github.com/repos/agentclientprotocol/claude-agent-acp/releases/tags/"
    private const val ADAPTER_ASSET_NAME = "claude-agent-acp-linux-arm64.tar.gz"
    private const val ADAPTER_MEMBER_NAME = "claude-agent-acp"
    private const val MIN_ADAPTER_BYTES = 50_000_000L

    private const val SMOKE_TEST_TIMEOUT_SECONDS = 60L

    sealed interface InstallState {
        data class Installing(val progress: Float) : InstallState
        data class Installed(val version: String) : InstallState
        data class Failed(val reason: String) : InstallState
    }

    fun claudeDir(context: Context): File = File(context.filesDir, "claude")

    fun claudeBinary(context: Context): File = File(claudeDir(context), "bin/claude")

    fun adapterBinary(context: Context): File =
        File(claudeDir(context), "adapter/claude-agent-acp")

    fun launcherBinary(context: Context): File =
        File(claudeDir(context), "launcher/claude")

    fun shimsDir(context: Context): File = File(claudeDir(context), "shims")

    fun claudeHome(context: Context): File = File(context.filesDir, "home/.claude")

    // A turn can run when the stock binary and the launcher are in
    // place (the ACP adapter is an enhancement with a `claude -p`
    // fallback, not a requirement).
    fun isInstalled(context: Context): Boolean =
        claudeBinary(context).isFile && launcherBinary(context).isFile

    fun isAdapterInstalled(context: Context): Boolean = adapterBinary(context).isFile

    fun getInstalledVersion(context: Context): String {
        val verFile = File(claudeDir(context), ".claude_version")
        return if (verFile.isFile) verFile.readText().trim() else ""
    }

    private fun getInstalledAdapterVersion(context: Context): String {
        val verFile = File(claudeDir(context), ".adapter_version")
        return if (verFile.isFile) verFile.readText().trim() else ""
    }

    // The app's glibc loader, resolved with the same candidates
    // EngineExecutor probes for agy, in the same order. Null when
    // the bootstrap runtime is not installed yet.
    fun loaderFile(context: Context): File? {
        val filesDir = context.filesDir
        val engineDir = File(filesDir, "engine")
        return listOf(
            File(engineDir, "glibc/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "runtime/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "tmp/engine/glibc/lib/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() && it.isFile }
    }

    // The loader's --library-path value: the glibc lib dir plus
    // the app prefix lib dir, mirroring the agy spawn.
    fun libraryPaths(context: Context): String {
        val filesDir = context.filesDir
        val engineDir = File(filesDir, "engine")
        val libDir = listOf(
            File(engineDir, "glibc/lib"),
            File(filesDir, "runtime/lib"),
            File(filesDir, "tmp/engine/glibc/lib")
        ).firstOrNull { it.exists() && it.isDirectory } ?: File(engineDir, "glibc/lib")
        val prefixLib = File(filesDir, "usr/lib")
        return listOf(libDir.absolutePath, prefixLib.absolutePath)
            .filter { File(it).exists() }
            .joinToString(":")
    }

    // Colon-joined LD_PRELOAD value: the installed shims that
    // exist, execpath first (it must interpose before anything
    // else can spawn the bare binary).
    fun shimPaths(context: Context): String {
        val dir = shimsDir(context)
        return listOf("libexecpath_shim.so", "libresolv_shim.so", "libuname_shim.so")
            .map { File(dir, it) }
            .filter { it.isFile }
            .joinToString(":") { it.absolutePath }
    }

    // Base environment for every Claude-path spawn (launcher,
    // adapter, smoke test). The driver layers the key and model
    // variables on top. LD_PRELOAD is deliberately NOT set here:
    // the launcher is a bionic ELF and must start without the
    // glibc shims preloaded — it arms them itself before exec'ing
    // the loader. The adapter spawn sets LD_PRELOAD explicitly,
    // because the adapter starts through the glibc loader.
    fun spawnEnv(context: Context): Map<String, String> {
        val filesDir = context.filesDir
        val prefixDir = File(filesDir, "usr")
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val env = mutableMapOf<String, String>()
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = homeDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["CLAUDE_CODE_TMPDIR"] = tmpDir.absolutePath
        env["DISABLE_AUTOUPDATER"] = "1"
        env["TZ"] = TimeZone.getDefault().id
        env["TERM"] = "xterm-256color"
        env["LANG"] = "en_US.UTF-8"
        loaderFile(context)?.let { env["ANTIGRAVITON_CLAUDE_LOADER"] = it.absolutePath }
        env["ANTIGRAVITON_CLAUDE_LIBRARY_PATH"] = libraryPaths(context)
        env["ANTIGRAVITON_CLAUDE_BINARY"] = claudeBinary(context).absolutePath
        env["ANTIGRAVITON_CLAUDE_SHIMS"] = shimPaths(context)
        env["ANTIGRAVITON_CLAUDE_LAUNCHER"] = launcherBinary(context).absolutePath
        env["ANTIGRAVITON_CLAUDE_BIN_DIR"] =
            File(claudeDir(context), "bin").absolutePath + "/"
        env["ANTIGRAVITON_CLAUDE_RESOLV_CONF"] =
            File(prefixDir, "etc/resolv.conf").absolutePath
        // Claude re-execs itself through this variable; point it
        // at the launcher from the start (the execpath shim keeps
        // it pointed there in children Claude spawns).
        env["CLAUDE_CODE_EXECPATH"] = launcherBinary(context).absolutePath
        val certFile = File(prefixDir, "etc/tls/cert.pem")
        if (certFile.exists()) {
            env["SSL_CERT_FILE"] = certFile.absolutePath
            env["CURL_CA_BUNDLE"] = certFile.absolutePath
        }
        val opensslConf = File(prefixDir, "etc/tls/openssl.cnf")
        if (opensslConf.exists()) {
            env["OPENSSL_CONF"] = opensslConf.absolutePath
        }
        return env
    }

    // Installs the pinned Claude core, or reports success at once
    // when it is already installed. Progress is a 0..1 fraction;
    // labels shown in the UI come from string resources, never
    // from here. Every failure path logs the reason (never a key
    // value) and leaves any previously installed binary in place.
    suspend fun install(
        context: Context,
        onProgress: (Float) -> Unit = {}
    ): Result<String> {
        val binaryCurrent = claudeBinary(context).isFile &&
            getInstalledVersion(context) == PINNED_VERSION
        val adapterCurrent = adapterBinary(context).isFile &&
            getInstalledAdapterVersion(context) == ADAPTER_PINNED_VERSION
        if (binaryCurrent && adapterCurrent && launcherBinary(context).isFile) {
            // Still refresh the launcher/shims from the APK: they
            // are compiled in and must match this build.
            deployNativeHelpers(context)
            val line = "Claude $PINNED_VERSION already installed"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            return Result.success(PINNED_VERSION)
        }
        val claudeBin = claudeBinary(context)
        val backupFile = File(claudeDir(context), "bin/claude.bak")
        try {
            onProgress(0.05f)
            if (!deployNativeHelpers(context)) {
                val line = "Claude install failed: launcher/shims missing from the APK native libraries"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return Result.failure(Exception("Claude launcher is missing from this build"))
            }
            if (!binaryCurrent) {
                installClaudeBinary(context, onProgress)?.let { failure ->
                    return Result.failure(failure)
                }
            } else {
                onProgress(0.60f)
            }
            if (!adapterCurrent) {
                // Non-fatal: the driver falls back to `claude -p`
                // turns and the next install retries the adapter.
                installAdapter(context, onProgress)
            } else {
                onProgress(0.85f)
            }
            onProgress(0.90f)
            mergeClaudeSettings(context)
            linkNativeLauncher(context)
            onProgress(0.95f)
            // Smoke test through the launcher: proves the loader,
            // the shims, and the stock binary work together on
            // this device before the first real turn. A failure
            // rolls the previous binary back in.
            val (exitCode, verifyOut) = smokeTest(context)
            if (exitCode != 0) {
                Log.e(TAG, "Claude smoke test failed with code $exitCode ($verifyOut), rolling back...")
                AppLogger.e(TAG, "Claude smoke test failed (exit $exitCode): $verifyOut")
                if (backupFile.exists()) {
                    backupFile.copyTo(claudeBin, overwrite = true)
                    makeExecutable(claudeBin)
                }
                return Result.failure(Exception("Claude smoke test failed: $verifyOut"))
            }
            if (backupFile.exists()) backupFile.delete()
            File(claudeDir(context), ".claude_version").writeText(PINNED_VERSION)
            val line = "Claude installed: $PINNED_VERSION ($verifyOut)" +
                if (isAdapterInstalled(context)) ", ACP adapter $ADAPTER_PINNED_VERSION"
                else ", ACP adapter missing (claude -p fallback)"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
            onProgress(1.0f)
            return Result.success(PINNED_VERSION)
        } catch (e: Exception) {
            Log.e(TAG, "Error installing Claude: ${e.message}", e)
            AppLogger.e(TAG, "Claude install failed: ${e.message}")
            if (backupFile.exists() && !claudeBin.exists()) {
                backupFile.copyTo(claudeBin, overwrite = true)
                makeExecutable(claudeBin)
            }
            return Result.failure(e)
        }
    }

    // Copies the launcher and shims compiled into the APK out of
    // the native library directory. The launcher ships as
    // libclaude_launcher.so (AGP only packages *.so files); the
    // copy is renamed to launcher/claude and chmodded +x. Returns
    // false when the APK carries no native helpers.
    private fun deployNativeHelpers(context: Context): Boolean {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val launcherSrc = File(nativeDir, "libclaude_launcher.so")
        if (!launcherSrc.isFile) return false
        val launcherDest = launcherBinary(context)
        launcherDest.parentFile?.mkdirs()
        launcherSrc.copyTo(launcherDest, overwrite = true)
        makeExecutable(launcherDest)
        val shims = shimsDir(context).apply { mkdirs() }
        for (name in listOf("libexecpath_shim.so", "libresolv_shim.so", "libuname_shim.so")) {
            val src = File(nativeDir, name)
            if (src.isFile) {
                src.copyTo(File(shims, name), overwrite = true)
            } else {
                val line = "Claude shim $name missing from the APK native libraries"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
            }
        }
        return true
    }

    // Downloads and installs the stock Claude binary. Returns the
    // failure to report, or null on success.
    private fun installClaudeBinary(
        context: Context,
        onProgress: (Float) -> Unit
    ): Exception? {
        val cacheDir = context.cacheDir
        val stagingFile = File(cacheDir, "claude.staging")
        val claudeBin = claudeBinary(context)
        val backupFile = File(claudeDir(context), "bin/claude.bak")
        onProgress(0.10f)
        val manifestUrl = "$DOWNLOAD_BASE/$PINNED_VERSION/manifest.json"
        val (code, jsonStr) = NetworkDownloader.httpGetString(manifestUrl)
        if (code !in 200..299 || jsonStr.isNullOrBlank()) {
            val line = "Claude install failed: could not read manifest for $PINNED_VERSION (HTTP $code)"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return Exception("Could not read the Claude release manifest")
        }
        val expectedSha256 = try {
            JSONObject(jsonStr)
                .optJSONObject("platforms")
                ?.optJSONObject(PLATFORM)
                ?.optString("checksum")
                ?.trim()?.lowercase()?.ifBlank { null }
        } catch (e: Exception) {
            null
        }
        // Fail closed when the manifest carries no checksum: an
        // unverified binary is never installed.
        if (expectedSha256.isNullOrBlank()) {
            val line = "Claude install failed: manifest for $PINNED_VERSION carries no $PLATFORM checksum; refusing to install unverified binary"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return Exception("Claude release manifest carries no SHA-256 checksum; refusing to install unverified binary")
        }
        val binaryUrl = "$DOWNLOAD_BASE/$PINNED_VERSION/$PLATFORM/claude"
        val downloaded = NetworkDownloader.downloadWithResume(
            url = binaryUrl,
            dest = stagingFile,
            maxAttempts = 3,
            onProgress = { totalRead, totalBytes ->
                if (totalBytes > 0) {
                    onProgress(0.10f + 0.45f * (totalRead.toFloat() / totalBytes))
                }
            }
        )
        if (!downloaded || !stagingFile.isFile || stagingFile.length() < MIN_BINARY_BYTES) {
            val line = "Claude install failed: download of the $PLATFORM binary did not complete"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
            return Exception("Claude download did not complete")
        }
        onProgress(0.55f)
        val actualSha256 = try {
            sha256Hex(stagingFile)
        } catch (e: Exception) {
            stagingFile.delete()
            return Exception("Could not hash downloaded Claude binary: ${e.message}")
        }
        if (actualSha256 != expectedSha256) {
            stagingFile.delete()
            val line = "Claude install failed: SHA-256 mismatch for the $PLATFORM binary"
            Log.e(TAG, line)
            AppLogger.e(TAG, line)
            return Exception("Downloaded Claude binary failed SHA-256 verification")
        }
        if (!isElf(stagingFile)) {
            stagingFile.delete()
            return Exception("Downloaded file is not a valid ELF binary")
        }
        onProgress(0.60f)
        if (claudeBin.exists()) {
            if (backupFile.exists()) backupFile.delete()
            claudeBin.copyTo(backupFile, overwrite = true)
            claudeBin.delete()
        } else {
            claudeBin.parentFile?.mkdirs()
        }
        stagingFile.copyTo(claudeBin, overwrite = true)
        makeExecutable(claudeBin)
        stagingFile.delete()
        return null
    }

    // Downloads and installs the ACP adapter. Best-effort: every
    // failure logs its reason and returns, leaving the driver on
    // the `claude -p` fallback until a later install succeeds.
    private fun installAdapter(
        context: Context,
        onProgress: (Float) -> Unit
    ) {
        val cacheDir = context.cacheDir
        val tarGzFile = File(cacheDir, "claude_adapter_arm64.tar.gz")
        val stagingFile = File(cacheDir, "claude-agent-acp.staging")
        try {
            onProgress(0.65f)
            val (code, jsonStr) = NetworkDownloader.httpGetString(
                ADAPTER_RELEASES_API + ADAPTER_PINNED_VERSION
            )
            if (code !in 200..299 || jsonStr.isNullOrBlank()) {
                val line = "Claude ACP adapter install skipped: could not read release $ADAPTER_PINNED_VERSION (HTTP $code); claude -p fallback stays active"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return
            }
            val assets = JSONObject(jsonStr).optJSONArray("assets")
            var downloadUrl: String? = null
            var expectedSha256: String? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optString("name") != ADAPTER_ASSET_NAME) continue
                    downloadUrl = asset.optString("browser_download_url").ifBlank { null }
                    expectedSha256 = asset.optString("digest")
                        .removePrefix("sha256:").trim().lowercase().ifBlank { null }
                    break
                }
            }
            if (downloadUrl.isNullOrBlank()) {
                val line = "Claude ACP adapter install skipped: release $ADAPTER_PINNED_VERSION has no $ADAPTER_ASSET_NAME asset; claude -p fallback stays active"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return
            }
            // Fail closed when the release API carries no digest:
            // an unverified adapter is never installed.
            if (expectedSha256.isNullOrBlank()) {
                val line = "Claude ACP adapter install skipped: release $ADAPTER_PINNED_VERSION carries no SHA-256 digest; refusing to install unverified adapter"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return
            }
            val downloaded = NetworkDownloader.downloadWithResume(
                url = downloadUrl,
                dest = tarGzFile,
                maxAttempts = 3,
                onProgress = { totalRead, totalBytes ->
                    if (totalBytes > 0) {
                        onProgress(0.65f + 0.20f * (totalRead.toFloat() / totalBytes))
                    }
                }
            )
            if (!downloaded || !tarGzFile.isFile) {
                val line = "Claude ACP adapter install skipped: download of $ADAPTER_ASSET_NAME did not complete; claude -p fallback stays active"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return
            }
            val actualSha256 = try {
                sha256Hex(tarGzFile)
            } catch (e: Exception) {
                tarGzFile.delete()
                val line = "Claude ACP adapter install skipped: could not hash archive: ${e.message}"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return
            }
            if (actualSha256 != expectedSha256) {
                tarGzFile.delete()
                val line = "Claude ACP adapter install skipped: SHA-256 mismatch for $ADAPTER_ASSET_NAME"
                Log.e(TAG, line)
                AppLogger.e(TAG, line)
                return
            }
            var extracted = extractTarGzMember(tarGzFile, ADAPTER_MEMBER_NAME, stagingFile)
            if (!extracted) {
                val tarBin = File(BootstrapInstaller.prefixDir(context), "bin/tar")
                if (tarBin.isFile) {
                    val pb = ProcessBuilder(
                        tarBin.absolutePath,
                        "-xzf",
                        tarGzFile.absolutePath,
                        "-C",
                        cacheDir.absolutePath,
                        ADAPTER_MEMBER_NAME
                    )
                    val (tarExit, _) = runProcess(pb, timeoutSeconds = 120L)
                    if (tarExit != 0) {
                        Log.w(TAG, "tar fallback extraction failed with exit $tarExit")
                    }
                    val fallbackFile = File(cacheDir, ADAPTER_MEMBER_NAME)
                    if (fallbackFile.isFile) {
                        fallbackFile.copyTo(stagingFile, overwrite = true)
                        fallbackFile.delete()
                        extracted = true
                    }
                }
            }
            if (!extracted || !stagingFile.isFile ||
                stagingFile.length() < MIN_ADAPTER_BYTES || !isElf(stagingFile)
            ) {
                val line = "Claude ACP adapter install skipped: archive did not yield a valid adapter binary; claude -p fallback stays active"
                Log.w(TAG, line)
                AppLogger.e(TAG, line)
                return
            }
            val adapterBin = adapterBinary(context)
            adapterBin.parentFile?.mkdirs()
            stagingFile.copyTo(adapterBin, overwrite = true)
            makeExecutable(adapterBin)
            File(claudeDir(context), ".adapter_version").writeText(ADAPTER_PINNED_VERSION)
            val line = "Claude ACP adapter installed: $ADAPTER_PINNED_VERSION"
            Log.d(TAG, line)
            AppLogger.d(TAG, line)
        } catch (e: Exception) {
            val line = "Claude ACP adapter install skipped: ${e.message}; claude -p fallback stays active"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
        } finally {
            if (stagingFile.exists()) stagingFile.delete()
            if (tarGzFile.exists()) tarGzFile.delete()
        }
    }

    // Merges the two settings.json keys Claude needs in the app's
    // private home: autoUpdates=false (the pinned binary must
    // never be replaced by the in-session updater) and
    // env.LD_PRELOAD (re-arms the shims for subprocesses Claude
    // spawns through /usr/bin/env shebangs). Other keys the user
    // or Claude wrote are preserved. A settings file that does
    // not parse is left unchanged — DISABLE_AUTOUPDATER and the
    // launcher already cover both keys at spawn time.
    private fun mergeClaudeSettings(context: Context) {
        try {
            val home = claudeHome(context).apply { mkdirs() }
            val settingsFile = File(home, "settings.json")
            val root = if (settingsFile.isFile && settingsFile.length() > 0) {
                try {
                    JSONObject(settingsFile.readText())
                } catch (e: Exception) {
                    val line = "Claude settings.json does not parse; leaving it unchanged"
                    Log.w(TAG, line)
                    AppLogger.e(TAG, line)
                    return
                }
            } else {
                JSONObject()
            }
            root.put("autoUpdates", false)
            val shims = shimPaths(context)
            if (shims.isNotBlank()) {
                val env = root.optJSONObject("env") ?: JSONObject()
                env.put("LD_PRELOAD", shims)
                root.put("env", env)
            }
            settingsFile.writeText(root.toString(2), Charsets.UTF_8)
        } catch (e: Exception) {
            val line = "Could not merge Claude settings.json: ${e.message}"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
        }
    }

    // Symlinks the launcher onto ~/.local/bin/claude in the app's
    // private home, so Claude's installMethod: native health
    // check passes and the shell snapshot's fallback path reaches
    // the launcher.
    private fun linkNativeLauncher(context: Context) {
        try {
            val localBin = File(context.filesDir, "home/.local/bin").apply { mkdirs() }
            val link = File(localBin, "claude")
            if (link.exists() || isSymlink(link)) {
                link.delete()
            }
            Os.symlink(launcherBinary(context).absolutePath, link.absolutePath)
        } catch (e: Exception) {
            val line = "Could not link ~/.local/bin/claude to the launcher: ${e.message}"
            Log.w(TAG, line)
            AppLogger.e(TAG, line)
        }
    }

    private fun isSymlink(file: File): Boolean {
        return try {
            file.canonicalFile != file.absoluteFile
        } catch (e: Exception) {
            false
        }
    }

    // Runs `claude --version` through the launcher with the base
    // spawn environment (no key needed for --version). Returns
    // (exitCode, stdout).
    private fun smokeTest(context: Context): Pair<Int, String> {
        val pb = ProcessBuilder(launcherBinary(context).absolutePath, "--version")
        pb.directory(File(context.filesDir, "home").apply { mkdirs() })
        val env = pb.environment()
        env.remove("LD_PRELOAD")
        for ((key, value) in spawnEnv(context)) {
            env[key] = value
        }
        return runProcess(pb, SMOKE_TEST_TIMEOUT_SECONDS)
    }

    private fun makeExecutable(file: File) {
        file.setReadable(true, false)
        file.setExecutable(true, false)
        try { Os.chmod(file.absolutePath, 493) } catch (e: Exception) {}
    }

    private fun isElf(file: File): Boolean {
        val header = ByteArray(4)
        return try {
            FileInputStream(file).use { it.read(header) }
            header[0] == 0x7F.toByte() && header[1] == 'E'.code.toByte() &&
                header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()
        } catch (e: Exception) {
            false
        }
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

    // Runs [pb] with stderr drained and dropped and a hard
    // timeout. Returns (exitCode, stdout). -1 on timeout. Same
    // shape as CodexInstaller.runProcess (kept local so this
    // installer does not reach into another core's internals).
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
        // Android's ProcessBuilder.Redirect has no DISCARD (Java 9
        // API), so stderr is drained on a daemon thread instead: a
        // chatty child can never block on a full stderr pipe.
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

    // Extracts one member from a .tar.gz into [destFile]. Same
    // shape as CodexInstaller.extractTarGzMember (kept local so
    // this installer does not reach into another core's
    // internals). The adapter archive also carries a bundled
    // Claude CLI beside the adapter; only the adapter member is
    // extracted, so the CLI stays independently pinned.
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
