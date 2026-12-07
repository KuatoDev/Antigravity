package id.vern.antigravity.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class RuleItem(
    val id: String,
    val name: String,
    val filePath: String,
    val content: String,
    val source: String,
    val isReadOnly: Boolean = false,
    val lineCount: Int = 0,
    val byteSize: Long = 0L
)

object RuleConfigService {
    private const val TAG = "RuleConfigService"

    // Writes via a temp file in the same directory + rename, so a crash can never
    // leave a half-written config behind. Owner-only permissions (no world-rw).
    private fun writeTextAtomic(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp-${System.nanoTime()}")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            tmp.setReadable(true, true)
            tmp.setWritable(true, true)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    // UI-T5: a rule file must live inside a "rules" directory (global .gemini config)
    // or under a workspace ".agents/rules" directory, and must be a .md file.
    // Canonicalisation resolves any ".." before the check, so traversal is rejected.
    private fun isAllowedRuleFile(file: File): Boolean {
        return try {
            val canonical = file.canonicalFile
            if (!canonical.name.endsWith(".md")) return false
            var dir: File? = canonical.parentFile
            while (dir != null) {
                if (dir.name == "rules") return true
                if (dir.name == ".agents") return true
                dir = dir.parentFile
            }
            false
        } catch (e: Exception) {
            false
        }
    }

    private fun isValidRuleName(ruleName: String): Boolean {
        if (ruleName.isBlank()) return false
        if (ruleName.contains('/') || ruleName.contains('\\') || ruleName.contains("..")) return false
        val base = ruleName.removeSuffix(".md")
        if (base.isBlank() || base == "." || base == "..") return false
        return true
    }

    private fun getCandidateBaseDirs(context: Context): List<File> {
        val list = mutableListOf<File>()
        list.add(File(context.filesDir, ".gemini/config"))
        list.add(File(context.filesDir, "home/.gemini/config"))
        return list
    }

    private fun getPrimaryConfigDir(context: Context): File {
        for (d in getCandidateBaseDirs(context)) {
            if (d.exists() && d.canWrite()) return d
        }
        val def = getCandidateBaseDirs(context).first()
        def.mkdirs()
        return def
    }

    suspend fun loadAllRules(context: Context, workspacePath: String?): List<RuleItem> = withContext(Dispatchers.IO) {
        val rules = mutableListOf<RuleItem>()
        val configDir = getPrimaryConfigDir(context)

        val globalAgents = File(configDir, "AGENTS.md")
        if (globalAgents.exists() && globalAgents.canRead()) {
            val content = try { globalAgents.readText(Charsets.UTF_8) } catch (e: Exception) { "" }
            rules.add(
                RuleItem(
                    id = "global_agents",
                    name = "Global AGENTS.md",
                    filePath = globalAgents.absolutePath,
                    content = content,
                    source = "Global",
                    isReadOnly = false,
                    lineCount = content.lines().size,
                    byteSize = globalAgents.length()
                )
            )
        }

        val globalGemini = File(configDir, "GEMINI.md")
        if (globalGemini.exists() && globalGemini.canRead()) {
            val content = try { globalGemini.readText(Charsets.UTF_8) } catch (e: Exception) { "" }
            rules.add(
                RuleItem(
                    id = "global_gemini",
                    name = "Global GEMINI.md",
                    filePath = globalGemini.absolutePath,
                    content = content,
                    source = "Global",
                    isReadOnly = false,
                    lineCount = content.lines().size,
                    byteSize = globalGemini.length()
                )
            )
        }

        val rulesDir = File(configDir, "rules")
        if (rulesDir.exists() && rulesDir.isDirectory) {
            rulesDir.listFiles { f -> f.isFile && (f.name.endsWith(".md") || f.name.endsWith(".markdown")) }?.forEach { f ->
                val content = try { f.readText(Charsets.UTF_8) } catch (e: Exception) { "" }
                rules.add(
                    RuleItem(
                        id = "rule_${f.name}",
                        name = f.name,
                        filePath = f.absolutePath,
                        content = content,
                        source = "Global Rules",
                        isReadOnly = false,
                        lineCount = content.lines().size,
                        byteSize = f.length()
                    )
                )
            }
        }

        val candidatePluginDirs = listOf(
            File(configDir, "plugins"),
            File(context.filesDir, ".gemini/config/plugins"),
            File(context.filesDir, "home/.gemini/config/plugins")
        )
        val seenPluginRules = mutableSetOf<String>()
        for (pluginsDir in candidatePluginDirs) {
            if (pluginsDir.exists() && pluginsDir.isDirectory) {
                pluginsDir.listFiles { f -> f.isDirectory }?.forEach { pDir ->
                    val pNameLower = pDir.name.lowercase()
                    if (!seenPluginRules.contains(pNameLower)) {
                        val pRule = File(pDir, "rules/AGENTS.md")
                        if (pRule.exists() && pRule.canRead()) {
                            seenPluginRules.add(pNameLower)
                            val content = try { pRule.readText(Charsets.UTF_8) } catch (e: Exception) { "" }
                            rules.add(
                                RuleItem(
                                    id = "plugin_${pDir.name}",
                                    name = "Plugin: ${pDir.name}",
                                    filePath = pRule.absolutePath,
                                    content = content,
                                    source = "Plugin (${pDir.name})",
                                    isReadOnly = false,
                                    lineCount = content.lines().size,
                                    byteSize = pRule.length()
                                )
                            )
                        }
                    }
                }
            }
        }

        if (!workspacePath.isNullOrBlank()) {
            val ws = File(workspacePath)
            if (ws.exists() && ws.isDirectory) {

                val wsAgents = File(ws, "AGENTS.md")
                if (wsAgents.exists() && wsAgents.canRead()) {
                    val content = try { wsAgents.readText(Charsets.UTF_8) } catch (e: Exception) { "" }
                    rules.add(
                        RuleItem(
                            id = "ws_agents",
                            name = "Workspace AGENTS.md",
                            filePath = wsAgents.absolutePath,
                            content = content,
                            source = "Workspace",
                            isReadOnly = false,
                            lineCount = content.lines().size,
                            byteSize = wsAgents.length()
                        )
                    )
                }

                val wsRulesDir = File(ws, ".agents/rules")
                if (wsRulesDir.exists() && wsRulesDir.isDirectory) {
                    wsRulesDir.listFiles { f -> f.isFile && f.name.endsWith(".md") }?.forEach { f ->
                        val content = try { f.readText(Charsets.UTF_8) } catch (e: Exception) { "" }
                        rules.add(
                            RuleItem(
                                id = "ws_${f.name}",
                                name = "Workspace: ${f.name}",
                                filePath = f.absolutePath,
                                content = content,
                                source = "Workspace",
                                isReadOnly = false,
                                lineCount = content.lines().size,
                                byteSize = f.length()
                            )
                        )
                    }
                }
            }
        }

        rules
    }

    suspend fun saveRule(filePath: String, newContent: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val file = File(filePath)
            if (!isAllowedRuleFile(file)) {
                Log.w(TAG, "Refused to save rule outside a rules directory: $filePath")
                return@withContext false
            }
            writeTextAtomic(file, newContent)
            Log.i(TAG, "Saved rule to $filePath (${newContent.length} chars)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save rule $filePath: ${e.message}", e)
            false
        }
    }

    suspend fun createNewRule(context: Context, ruleName: String, content: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val configDir = getPrimaryConfigDir(context)
            val rulesDir = File(configDir, "rules")
            rulesDir.mkdirs()
            if (!isValidRuleName(ruleName)) {
                Log.w(TAG, "Refused to create rule with invalid name: $ruleName")
                return@withContext false
            }
            val cleanName = if (ruleName.endsWith(".md")) ruleName else "$ruleName.md"
            val target = File(rulesDir, cleanName)
            writeTextAtomic(target, content)
            Log.i(TAG, "Created new rule at ${target.absolutePath}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create rule: ${e.message}", e)
            false
        }
    }

    suspend fun deleteRule(filePath: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val file = File(filePath)
            if (!isAllowedRuleFile(file)) {
                Log.w(TAG, "Refused to delete file outside a rules directory: $filePath")
                return@withContext false
            }
            if (file.exists()) {
                val ok = file.delete()
                Log.i(TAG, "Deleted rule file $filePath: $ok")
                ok
            } else {
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete rule $filePath: ${e.message}", e)
            false
        }
    }
}

