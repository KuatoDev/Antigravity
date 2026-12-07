package id.vern.antigravity.viewmodel

import android.content.Context
import id.vern.antigravity.R
import id.vern.antigravity.data.ChangedFileItem
import id.vern.antigravity.executor.EngineExecutor
import id.vern.antigravity.util.NetworkDownloader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File

class GitStatusDelegate {
    private val mutableChangedFiles = MutableStateFlow<List<ChangedFileItem>>(emptyList())
    val changedFiles: StateFlow<List<ChangedFileItem>> = mutableChangedFiles.asStateFlow()

    private val mutableDiffCache = MutableStateFlow<Map<String, String>>(emptyMap())
    val diffCache: StateFlow<Map<String, String>> = mutableDiffCache.asStateFlow()

    private val mutableLoadingDiffs = MutableStateFlow<Set<String>>(emptySet())
    val loadingDiffs: StateFlow<Set<String>> = mutableLoadingDiffs.asStateFlow()

    suspend fun fetchGitChangedFiles(context: Context, workspacePath: String?): List<ChangedFileItem> = withContext(Dispatchers.IO) {
        val list = mutableListOf<ChangedFileItem>()
        val rootDir = workspacePath?.let { File(it) }
        if (rootDir != null && rootDir.exists() && rootDir.isDirectory && File(rootDir, ".git").exists()) {
            try {
                val porcelainRegex = Regex("""^([ MADRCU?!]{1,2})\s+(.+)$""")
                EngineExecutor.executeCommand(context, "cd '${rootDir.absolutePath}' && git status --porcelain 2>/dev/null") { line, _ ->
                    val trimmed = line.trim()
                    val match = porcelainRegex.find(trimmed)
                    if (match != null) {
                        val status = match.groupValues[1]
                        var pathPart = match.groupValues[2]
                        // Rename entries look like "old -> new": the new path is the file.
                        if (status.contains("R") || status.contains("C")) {
                            val arrowIdx = pathPart.indexOf(" -> ")
                            if (arrowIdx >= 0) pathPart = pathPart.substring(arrowIdx + 4)
                        }
                        val rawPath = unquoteGitPath(NetworkDownloader.cleanPath(pathPart))
                        if (rawPath.isNotEmpty()) {
                            val name = File(rawPath).name
                            list.add(ChangedFileItem(name = name, relativePath = rawPath, isKotlin = name.endsWith(".kt") || name.endsWith(".kts")))
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        mutableChangedFiles.value = list
        list
    }

    /**
     * Undo git's C-style quoting of porcelain paths: "..." with octal \NNN
     * escapes for non-ASCII bytes, plus \n/\t/\"/\\ escapes.
     */
    private fun unquoteGitPath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.length < 2 || !trimmed.startsWith("\"") || !trimmed.endsWith("\"")) return trimmed
        val inner = trimmed.substring(1, trimmed.length - 1)
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c == '\\' && i + 1 < inner.length) {
                val next = inner[i + 1]
                if (next in '0'..'7' && i + 3 < inner.length && inner[i + 2] in '0'..'7' && inner[i + 3] in '0'..'7') {
                    val byte = ((next - '0') shl 6) or ((inner[i + 2] - '0') shl 3) or (inner[i + 3] - '0')
                    out.write(byte)
                    i += 4
                    continue
                }
                val decoded = when (next) {
                    'n' -> '\n'
                    't' -> '\t'
                    '"' -> '"'
                    '\\' -> '\\'
                    else -> next
                }
                out.write(decoded.toString().toByteArray(Charsets.UTF_8))
                i += 2
                continue
            }
            out.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    suspend fun fetchGitDiff(context: Context, workspacePath: String?, relativePath: String): String = withContext(Dispatchers.IO) {
        val cached = mutableDiffCache.value[relativePath]
        if (cached != null) return@withContext cached

        mutableLoadingDiffs.update { it + relativePath }
        val root = workspacePath?.let { File(it) }
        if (root == null || !root.exists()) {
            mutableLoadingDiffs.update { it - relativePath }
            return@withContext ""
        }
        val diffBuilder = StringBuilder()
        try {
            EngineExecutor.executeCommand(context, "cd '${root.absolutePath}' && git diff HEAD -- '$relativePath' 2>/dev/null") { line, _ ->
                diffBuilder.append(line).append("\n")
            }
        } catch (_: Exception) {}
        val diff = diffBuilder.toString()
        val result = if (diff.isNotBlank()) {
            diff
        } else {
            val targetF = File(root, relativePath)
            if (targetF.exists() && targetF.isFile) {
                targetF.readLines().take(40).joinToString("\n")
            } else {
                context.getString(R.string.git_diff_placeholder_file_changed)
            }
        }
        mutableDiffCache.update { it + (relativePath to result) }
        mutableLoadingDiffs.update { it - relativePath }
        result
    }

    fun clearDiffCache() {
        mutableDiffCache.value = emptyMap()
        mutableLoadingDiffs.value = emptySet()
    }
}
