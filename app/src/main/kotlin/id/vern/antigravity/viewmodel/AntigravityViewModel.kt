package id.vern.antigravity.viewmodel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.isActive
import id.vern.antigravity.AntigravityApp
import id.vern.antigravity.R
import id.vern.antigravity.data.AccentColor
import id.vern.antigravity.data.AppearanceConfig
import id.vern.antigravity.data.AttachedFile
import id.vern.antigravity.data.ChatMessage
import id.vern.antigravity.data.QueuedMessage
import id.vern.antigravity.data.RunningTask
import id.vern.antigravity.data.RunningSubagent
import id.vern.antigravity.data.DaemonTask
import id.vern.antigravity.data.AgentExecutionStep
import id.vern.antigravity.data.AgentStepKind
import id.vern.antigravity.data.ChangedFileDetail
import id.vern.antigravity.data.ChangedFileItem
import id.vern.antigravity.data.OpenTab
import id.vern.antigravity.data.ArtifactFileItem
import id.vern.antigravity.data.TurnFileChanges
import id.vern.antigravity.data.EngineStatus
import id.vern.antigravity.data.ExecutionLogEntry
import id.vern.antigravity.data.MessageRole
import id.vern.antigravity.data.MessageStatus
import id.vern.antigravity.data.ProjectSortOrder
import id.vern.antigravity.data.ThemeMode
import id.vern.antigravity.data.ThemePreset
import id.vern.antigravity.data.UserQuotaSummary
import id.vern.antigravity.data.CodeAssistTier
import id.vern.antigravity.data.CliSlashCommand
import id.vern.antigravity.data.ModelAvailability
import id.vern.antigravity.data.SlashAction
import id.vern.antigravity.data.SlashCommandParser
import id.vern.antigravity.data.SYSTEM_SLASH_COMMANDS
import id.vern.antigravity.data.mergeDynamicSlashActions
import id.vern.antigravity.service.AgentCompletionNotification
import id.vern.antigravity.service.AgyModelsService
import id.vern.antigravity.service.CliModel
import id.vern.antigravity.service.CliSettingsService
import id.vern.antigravity.service.GeminiApiModelsService
import id.vern.antigravity.service.GeminiModelProbeService
import id.vern.antigravity.service.MuseApiService
import id.vern.antigravity.service.MuseChatResult
import id.vern.antigravity.service.MuseInputMessage
import id.vern.antigravity.service.MuseModelProbeService
import id.vern.antigravity.service.ModelChatVerdict
import id.vern.antigravity.service.ModelProbeSweepState
import id.vern.antigravity.service.ProbeEntry
import id.vern.antigravity.service.CloudCodeQuotaService
import id.vern.antigravity.service.ClaudeApiService
import id.vern.antigravity.service.ClaudeDriver
import id.vern.antigravity.service.ClaudeModelProbeService
import id.vern.antigravity.service.ClaudeTurnResult
import id.vern.antigravity.service.CodexApiService
import id.vern.antigravity.service.CodexDriver
import id.vern.antigravity.service.CodexModelProbeService
import id.vern.antigravity.service.CodexTurnResult
import id.vern.antigravity.service.ConversationTitleGenerator
import id.vern.antigravity.service.PermissionConfigService
import id.vern.antigravity.service.PermissionGrantsState
import id.vern.antigravity.service.PermissionRule
import id.vern.antigravity.service.RuleConfigService
import id.vern.antigravity.service.RuleItem
import id.vern.antigravity.service.McpConfigService
import id.vern.antigravity.service.McpServerItem
import id.vern.antigravity.service.WakeLockHolder
import id.vern.antigravity.service.TerminalLine
import id.vern.antigravity.service.TerminalSessionManager
import id.vern.antigravity.executor.EngineExecutor
import id.vern.antigravity.install.BootstrapInstaller
import id.vern.antigravity.install.ClaudeInstaller
import id.vern.antigravity.install.CodexInstaller
import id.vern.antigravity.install.CoreUpdateManager
import id.vern.antigravity.install.CoreUpdateInfo
import id.vern.antigravity.oauth.AuthMode
import id.vern.antigravity.oauth.AuthModeStore
import id.vern.antigravity.oauth.OAuthManager
import id.vern.antigravity.oauth.AccountManager
import id.vern.antigravity.oauth.CoreCapability
import id.vern.antigravity.oauth.ProviderRegistry
import id.vern.antigravity.oauth.StoredAccount
import id.vern.antigravity.service.CoreServerService
import id.vern.antigravity.service.ForegroundNotification
import id.vern.antigravity.util.AppLogger
import id.vern.antigravity.util.AppUpdateState
import id.vern.antigravity.util.UpdateChecker
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.provider.DocumentsContract
import android.util.Log
import android.system.Os
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

// One installable core's update state — the single source the
// chat top bar button and the Settings sections both read, so
// they can never disagree. Keyed by core id in
// AntigravityViewModel.coreUpdateStates. downloadUrl/sha512 are
// the agy manifest payload; latestAdapterVersion is Claude's
// ACP adapter half of its pair. A failed check clears
// isUpdateAvailable: the button only ever shows what a fresh
// check confirmed.
data class CoreUpdateUiState(
    val isChecking: Boolean = false,
    val installedVersion: String = "",
    val latestVersion: String? = null,
    val installedAdapterVersion: String = "",
    val latestAdapterVersion: String? = null,
    val isUpdateAvailable: Boolean = false,
    val isUpdating: Boolean = false,
    val updateProgress: Float = 0f,
    val downloadUrl: String? = null,
    val sha512: String = "",
    val lastCheckedTime: Long = 0L,
    val error: String? = null
)

data class CustomizationInstallProgress(
    val title: String,
    val command: String,
    val lines: List<TerminalLine> = emptyList(),
    val isRunning: Boolean = true,
    val isSuccess: Boolean? = null
)

data class ConversationSummary(
    val id: String,
    val title: String,
    val timestamp: Long,
    val messageCount: Int,
    val isPinned: Boolean = false,
    val projectPath: String? = null
)

data class CustomizationItem(
    val id: String,
    val name: String,
    val description: String,
    val type: String,
    val isBuiltIn: Boolean = false,
    val path: String? = null
)

data class SkillCatalogueItem(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val isPlugin: Boolean = false,
    val defaultPrompt: String = "",
    val repoUrl: String = "",
    val subPath: String? = null
)

data class DiscoveredRepoSkill(
    val id: String,
    val name: String,
    val description: String,
    val subPath: String,
    val isSelected: Boolean = true
)

data class CustomizationRepoTrack(
    val id: String,
    val name: String,
    val repoUrl: String,
    val isPlugin: Boolean = false,
    val subPath: String? = null,
    val installedSha: String = "",
    val remoteSha: String? = null,
    val lastChecked: Long = 0L,
    val hasUpdate: Boolean = false
)

data class TokenUsageStats(
    val rulesTokens: Int,
    val rulesBreakdowns: List<Pair<String, Int>>,
    val skillsTokens: Int,
    val skillsBreakdowns: List<Pair<String, Int>>,
    val totalLimit: Int = 20000
)

class AntigravityViewModel : ViewModel() {

    companion object {
        // Minimum gap between per-core update checks (agy's
        // delegate throttles its manifest fetch the same way).
        const val CORE_UPDATE_CHECK_INTERVAL_MS = 15 * 60 * 1000L
        const val PREFS_NAME = "antigravity_prefs"
        const val KEY_THEME_MODE = "ag_theme_mode"
        const val KEY_ACCENT_COLOR = "ag_accent_color"
        const val KEY_WORKSPACE_PATH = "ag_workspace_path"
        const val KEY_SELECTED_MODEL = "ag_selected_model"
        const val KEY_SELECTED_MODEL_CLI_ID = "ag_selected_model_cli_id"
        const val KEY_CLI_MODELS_JSON = "ag_cli_models_json"
        const val KEY_CLI_MODELS_FETCHED_AT = "ag_cli_models_fetched_at"
        const val KEY_GEMINI_MODELS_JSON = "gemini_api_models_json"
        const val KEY_GEMINI_MODELS_FETCHED_AT = "gemini_api_models_fetched_at"
        const val KEY_MUSE_MODELS_JSON = "muse_api_models_json"
        const val KEY_MUSE_MODELS_FETCHED_AT = "muse_api_models_fetched_at"
        const val KEY_CODEX_MODELS_JSON = "codex_api_models_json"
        const val KEY_CODEX_MODELS_FETCHED_AT = "codex_api_models_fetched_at"
        const val KEY_CLAUDE_MODELS_JSON = "claude_api_models_json"
        const val KEY_CLAUDE_MODELS_FETCHED_AT = "claude_api_models_fetched_at"
        const val KEY_CLI_SLASH_COMMANDS = "ag_cli_slash_commands"
        const val KEY_CLI_SLASH_VERSION = "ag_cli_slash_version"
        const val KEY_CLI_SLASH_FETCHED_AT = "ag_cli_slash_fetched_at"
        const val CLI_MODELS_THROTTLE_MS = 10L * 60L * 1000L
        const val KEY_THINKING_BUDGET = "ag_thinking_budget"
        const val KEY_VERBOSE_THINKING = "ag_verbose_thinking"
        const val KEY_NOTIFY_ON_COMPLETION = "ag_notify_on_completion"
        const val KEY_CONVERSATION_WIDTH = "ag_conversation_width"
        const val KEY_THEME_PRESET = "ag_theme_preset"
        const val KEY_CUSTOM_THEME_BG = "ag_custom_theme_bg"
        const val KEY_CUSTOM_THEME_FG = "ag_custom_theme_fg"
        const val KEY_CUSTOM_THEME_ACCENT = "ag_custom_theme_accent"
        const val KEY_EDITOR_WORD_WRAP = "ag_editor_word_wrap"
        const val KEY_EDITOR_LINE_NUMBERS = "ag_editor_line_numbers"
        const val KEY_EDITOR_FONT_SIZE = "ag_editor_font_size"
        const val KEY_SKIP_PERMISSIONS = "ag_skip_permissions"
        const val KEY_PROJECT_SORT = "ag_project_sort"
        const val KEY_QUEUED_MESSAGES_MODE = "ag_queued_messages_mode"
        const val KEY_SECURITY_PRESET = "ag_security_preset"
        const val KEY_PLAN_REVIEW_POLICY = "ag_plan_review_policy"
        const val KEY_BROWSER_JS_POLICY = "ag_browser_js_policy"
        const val KEY_ENABLE_CREDIT_OVERAGES = "ag_enable_credit_overages"
        const val KEY_USER_PROJECTS = "ag_user_projects"
        const val KEY_CONVERSATION_HISTORY = "ag_conversation_history"
        const val KEY_CLI_SESSION_MAP = "ag_cli_session_map"
        const val KEY_CODEX_SESSION_MAP = "ag_codex_session_map"
        const val KEY_CODEX_SESSION_MAP_BAK = "ag_codex_session_map_bak"
        const val KEY_CLAUDE_SESSION_MAP = "ag_claude_session_map"
        const val KEY_CLAUDE_SESSION_MAP_BAK = "ag_claude_session_map_bak"
        const val KEY_LAST_ACTIVE_CONV_ID = "ag_last_active_conv_id"
        const val KEY_CUSTOMIZATION_TRACKING = "ag_customization_tracking"
        const val KEY_CUSTOMIZATION_LAST_CHECK = "ag_customization_last_check"
        const val KEY_CLI_SESSION_MAP_BAK = "ag_cli_session_map_bak"
        const val MAX_QUEUED_MESSAGES = 20
        const val MAX_LIVE_CONVERSATIONS = 8
        const val STALL_WATCHDOG_TIMEOUT_MS = 5L * 60L * 1000L
        const val STALL_WATCHDOG_CHECK_MS = 30_000L
    }

    private val projectWorkspaceDelegate = ProjectWorkspaceDelegate()
    private val conversationManagerDelegate = ConversationManagerDelegate()
    private val authDelegate = AuthDelegate()
    private val settingsPreferencesDelegate = SettingsPreferencesDelegate()
    private val customizationInstallerDelegate = CustomizationInstallerDelegate()
    private val customizationCatalogueDelegate = CustomizationCatalogueDelegate()

    private val mutableChatMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val chatMessages: StateFlow<List<ChatMessage>> = mutableChatMessages.asStateFlow()

    val conversationTitle: StateFlow<String> = conversationManagerDelegate.conversationTitle
    val activeConversationId: StateFlow<String?> = conversationManagerDelegate.activeConversationId
    val isConversationPinned: StateFlow<Boolean> = conversationManagerDelegate.isConversationPinned
    val conversationHistory: StateFlow<List<ConversationSummary>> = conversationManagerDelegate.conversationHistory

    val appearanceConfig: StateFlow<AppearanceConfig> = settingsPreferencesDelegate.appearanceConfig
    val workspacePath: StateFlow<String> = projectWorkspaceDelegate.workspacePath
    val selectedModel: StateFlow<String> = settingsPreferencesDelegate.selectedModel
    val selectedModelCliId: StateFlow<String?> = settingsPreferencesDelegate.selectedModelCliId
    val thinkingBudget: StateFlow<String> = settingsPreferencesDelegate.thinkingBudget
    val verboseThinking: StateFlow<Boolean> = settingsPreferencesDelegate.verboseThinking
    val notifyOnCompletion: StateFlow<Boolean> = settingsPreferencesDelegate.notifyOnCompletion
    val conversationWidth: StateFlow<String> = settingsPreferencesDelegate.conversationWidth
    val themePreset: StateFlow<String> = settingsPreferencesDelegate.themePreset
    val customThemeBg: StateFlow<String> = settingsPreferencesDelegate.customThemeBg
    val customThemeFg: StateFlow<String> = settingsPreferencesDelegate.customThemeFg
    val customThemeAccent: StateFlow<String> = settingsPreferencesDelegate.customThemeAccent
    val editorWordWrap: StateFlow<Boolean> = settingsPreferencesDelegate.editorWordWrap
    val editorLineNumbers: StateFlow<Boolean> = settingsPreferencesDelegate.editorLineNumbers
    val editorFontSize: StateFlow<Int> = settingsPreferencesDelegate.editorFontSize
    val skipPermissions: StateFlow<Boolean> = settingsPreferencesDelegate.skipPermissions
    val queuedMessagesMode: StateFlow<String> = settingsPreferencesDelegate.queuedMessagesMode
    val securityPreset: StateFlow<String> = settingsPreferencesDelegate.securityPreset

    // The active core's capability set (Phase 5): the single
    // reactive source the UI gates feature surfaces on. Updated
    // on load, on auth-mode switch, and on core switch, so the
    // visible feature set follows the core immediately.
    private val mutableCoreCapabilities = MutableStateFlow<Set<CoreCapability>>(emptySet())
    val coreCapabilities: StateFlow<Set<CoreCapability>> = mutableCoreCapabilities.asStateFlow()

    // The active core's id, kept beside its capability set so
    // per-core surfaces (the top bar update button) can pick
    // their slice of per-core state reactively.
    private val mutableActiveCoreId = MutableStateFlow(ProviderRegistry.CORE_AGY)
    val activeCoreId: StateFlow<String> = mutableActiveCoreId.asStateFlow()

    private fun refreshCoreCapabilities(context: Context) {
        mutableCoreCapabilities.value = ProviderRegistry.currentCapabilities(context)
        mutableActiveCoreId.value = AuthModeStore.getActiveCore(context)
    }
    val planReviewPolicy: StateFlow<String> = settingsPreferencesDelegate.planReviewPolicy
    val browserJsPolicy: StateFlow<String> = settingsPreferencesDelegate.browserJsPolicy
    val enableCreditOverages: StateFlow<Boolean> = settingsPreferencesDelegate.enableCreditOverages
    val permissionState: StateFlow<PermissionGrantsState> = settingsPreferencesDelegate.permissionState
    val installedRulesList: StateFlow<List<RuleItem>> = settingsPreferencesDelegate.installedRulesList
    val mcpServers: StateFlow<List<McpServerItem>> = settingsPreferencesDelegate.mcpServers

    val isAuthenticating: StateFlow<Boolean> = authDelegate.isAuthenticating
    val authError: StateFlow<String?> = authDelegate.authError
    val showGoogleSignInDialog: StateFlow<Boolean> = authDelegate.showGoogleSignInDialog
    private val _openApiKeySettings = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val openApiKeySettings: SharedFlow<Unit> = _openApiKeySettings.asSharedFlow()
    fun requestOpenApiKeySettings() { _openApiKeySettings.tryEmit(Unit) }
    val pendingAuthUrl: StateFlow<String?> = authDelegate.pendingAuthUrl
    val userEmail: StateFlow<String?> = authDelegate.userEmail
    val userName: StateFlow<String> = authDelegate.userName
    val userPicture: StateFlow<String?> = authDelegate.userPicture
    val accounts: StateFlow<List<StoredAccount>> = authDelegate.accounts

    val projectList: StateFlow<List<File>> = projectWorkspaceDelegate.projectList
    val projectSortOrder: StateFlow<ProjectSortOrder> = projectWorkspaceDelegate.projectSortOrder

    val installedSkills: StateFlow<List<CustomizationItem>> = customizationCatalogueDelegate.installedSkills
    val installedPlugins: StateFlow<List<CustomizationItem>> = customizationCatalogueDelegate.installedPlugins
    val customizationTracks: StateFlow<Map<String, CustomizationRepoTrack>> = customizationCatalogueDelegate.customizationTracks
    val isCheckingCustomizationUpdates: StateFlow<Boolean> = customizationCatalogueDelegate.isCheckingCustomizationUpdates
    val skillsCatalogue: StateFlow<List<SkillCatalogueItem>> = customizationCatalogueDelegate.skillsCatalogue
    val pluginsCatalogue: StateFlow<List<SkillCatalogueItem>> = customizationCatalogueDelegate.pluginsCatalogue
    val isFetchingCatalogue: StateFlow<Boolean> = customizationCatalogueDelegate.isFetchingCatalogue
    val installingItemId: StateFlow<String?> = customizationCatalogueDelegate.installingItemId
    val tokenUsageStats: StateFlow<TokenUsageStats> = customizationCatalogueDelegate.tokenUsageStats

    val activeInstallProgress: StateFlow<CustomizationInstallProgress?> = customizationInstallerDelegate.activeInstallProgress
    val isInspectingRepo: StateFlow<Boolean> = customizationInstallerDelegate.isInspectingRepo
    val discoveredRepoSkills: StateFlow<List<DiscoveredRepoSkill>> = customizationInstallerDelegate.discoveredRepoSkills
    val repoInspectionError: StateFlow<String?> = customizationInstallerDelegate.repoInspectionError
    private val mutableAttachedFiles = MutableStateFlow<List<AttachedFile>>(emptyList())
    val attachedFiles: StateFlow<List<AttachedFile>> = mutableAttachedFiles.asStateFlow()

    private val mutableIsExecuting = MutableStateFlow(false)
    val isExecuting: StateFlow<Boolean> = mutableIsExecuting.asStateFlow()

    private val mutableQueuedMessages = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<QueuedMessage>> = mutableQueuedMessages.asStateFlow()
    // QueuedMessage itself (data/) carries no conversation id, so the origin
    // conversation is kept here, keyed by queued-message id (VM-V-07).
    private val queuedMessageConversations = java.util.concurrent.ConcurrentHashMap<String, String>()

    private val mutableActiveWorkingStatus = MutableStateFlow<String?>(null)
    val activeWorkingStatus: StateFlow<String?> = mutableActiveWorkingStatus.asStateFlow()

    private val mutableRunningTasks = MutableStateFlow<List<RunningTask>>(emptyList())
    val runningTasks: StateFlow<List<RunningTask>> = mutableRunningTasks.asStateFlow()

    private val mutableRunningSubagents = MutableStateFlow<List<RunningSubagent>>(emptyList())
    val runningSubagents: StateFlow<List<RunningSubagent>> = mutableRunningSubagents.asStateFlow()

    private val mutableDaemonTasks = MutableStateFlow<List<DaemonTask>>(emptyList())
    val daemonTasks: StateFlow<List<DaemonTask>> = mutableDaemonTasks.asStateFlow()

    private val mutableExecutionLogs = MutableStateFlow<List<ExecutionLogEntry>>(emptyList())
    val executionLogs: StateFlow<List<ExecutionLogEntry>> = mutableExecutionLogs.asStateFlow()

    private val editorSessionDelegate = EditorSessionDelegate()
    val openEditorTabs: StateFlow<List<OpenTab>> = editorSessionDelegate.openTabs
    val activeEditorTabId: StateFlow<String?> = editorSessionDelegate.activeTabId

    fun openFileInEditor(file: File) = editorSessionDelegate.openFile(file)
    fun closeEditorTab(tabId: String): Boolean = editorSessionDelegate.closeTab(tabId)
    fun isEditorTabDirty(tabId: String): Boolean = editorSessionDelegate.isTabDirty(tabId)
    fun forceCloseEditorTab(tabId: String): Boolean = editorSessionDelegate.closeTab(tabId, force = true)
    fun selectEditorTab(tabId: String) = editorSessionDelegate.selectTab(tabId)
    fun updateEditorContent(tabId: String, newContent: String) = editorSessionDelegate.updateContent(tabId, newContent)
    fun setEditorTabDiffView(tabId: String, isDiff: Boolean) = editorSessionDelegate.setDiffView(tabId, isDiff)
    fun saveEditorTab(context: Context, tabId: String): Boolean = editorSessionDelegate.saveTab(context, tabId)

    private val artifactManagerDelegate = ArtifactManagerDelegate()
    val conversationArtifacts: StateFlow<List<ArtifactFileItem>> = artifactManagerDelegate.conversationArtifacts

    fun refreshConversationArtifacts(context: Context) {
        viewModelScope.launch {
            artifactManagerDelegate.refreshArtifacts(context, activeConversationId.value)
        }
    }

    private val gitStatusDelegate = GitStatusDelegate()
    val gitChangedFiles: StateFlow<List<ChangedFileItem>> = gitStatusDelegate.changedFiles
    val gitDiffCache: StateFlow<Map<String, String>> = gitStatusDelegate.diffCache
    val gitLoadingDiffs: StateFlow<Set<String>> = gitStatusDelegate.loadingDiffs

    suspend fun fetchGitChangedFiles(context: Context, workspacePath: String?): List<ChangedFileItem> =
        gitStatusDelegate.fetchGitChangedFiles(context, workspacePath)

    suspend fun fetchGitDiff(context: Context, workspacePath: String?, relativePath: String): String =
        gitStatusDelegate.fetchGitDiff(context, workspacePath, relativePath)

    fun clearGitDiffCache() = gitStatusDelegate.clearDiffCache()

    private val convIdToCliSessionId = java.util.concurrent.ConcurrentHashMap<String, String>()

    // Set when the stored session map failed to parse (and its backup too):
    // persisting the possibly-partial in-memory map would then destroy the
    // stored one, so persistCliSessionMap refuses until a good load happens.
    @Volatile
    private var cliSessionMapLoadFailed = false

    private fun persistCliSessionMap(context: Context) {
        if (cliSessionMapLoadFailed) return
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val json = JSONObject()
            for ((convId, cliSessionId) in convIdToCliSessionId) {
                json.put(convId, cliSessionId)
            }
            val editor = prefs.edit()
            val previous = prefs.getString(KEY_CLI_SESSION_MAP, null)
            if (previous != null) editor.putString(KEY_CLI_SESSION_MAP_BAK, previous)
            editor.putString(KEY_CLI_SESSION_MAP, json.toString())
            // commit(), not apply(): this map is small and written rarely,
            // and a process death right after a session is detected must not
            // lose the mapping.
            editor.commit()
        } catch (e: Exception) {}
    }

    private fun loadPersistedCliSessionMap(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_CLI_SESSION_MAP, null) ?: return
            if (parseCliSessionMap(raw)) return
            val backup = prefs.getString(KEY_CLI_SESSION_MAP_BAK, null)
            if (!backup.isNullOrBlank() && parseCliSessionMap(backup)) {
                addLog("Session", "CLI session map was corrupt; restored from backup")
                return
            }
            cliSessionMapLoadFailed = true
        } catch (e: Exception) {
            cliSessionMapLoadFailed = true
        }
    }

    private fun parseCliSessionMap(raw: String): Boolean {
        return try {
            val json = JSONObject(raw)
            val keys = json.keys()
            while (keys.hasNext()) {
                val convId = keys.next()
                val cliSessionId = json.optString(convId)
                if (cliSessionId.isNotBlank()) {
                    convIdToCliSessionId[convId] = cliSessionId
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun removePersistedCliSessionMapping(convId: String) {
        if (convIdToCliSessionId.remove(convId) != null) {
            try {
                persistCliSessionMap(AntigravityApp.instance)
            } catch (e: Exception) {}
        }
    }

    // Codex thread map: conversationId -> codex thread_id, mirroring
    // the agy session map above. Codex keeps its own session store
    // (rollout JSONL files under ~/.codex/sessions), so the app maps
    // its conversation to the thread_id the exec turn reported and
    // resumes it on the next turn. Same backup + load-failed guard
    // shape as the agy map.
    private val convIdToCodexThreadId = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile
    private var codexSessionMapLoadFailed = false

    private fun persistCodexSessionMap(context: Context) {
        if (codexSessionMapLoadFailed) return
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val json = JSONObject()
            for ((convId, threadId) in convIdToCodexThreadId) {
                json.put(convId, threadId)
            }
            val editor = prefs.edit()
            val previous = prefs.getString(KEY_CODEX_SESSION_MAP, null)
            if (previous != null) editor.putString(KEY_CODEX_SESSION_MAP_BAK, previous)
            editor.putString(KEY_CODEX_SESSION_MAP, json.toString())
            // commit(), not apply(): this map is small and written rarely,
            // and a process death right after a thread is detected must not
            // lose the mapping.
            editor.commit()
        } catch (e: Exception) {}
    }

    private fun loadPersistedCodexSessionMap(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_CODEX_SESSION_MAP, null) ?: return
            if (parseCodexSessionMap(raw)) return
            val backup = prefs.getString(KEY_CODEX_SESSION_MAP_BAK, null)
            if (!backup.isNullOrBlank() && parseCodexSessionMap(backup)) {
                addLog("Session", "Codex session map was corrupt; restored from backup")
                return
            }
            codexSessionMapLoadFailed = true
        } catch (e: Exception) {
            codexSessionMapLoadFailed = true
        }
    }

    private fun parseCodexSessionMap(raw: String): Boolean {
        return try {
            val json = JSONObject(raw)
            val keys = json.keys()
            while (keys.hasNext()) {
                val convId = keys.next()
                val threadId = json.optString(convId)
                if (threadId.isNotBlank()) {
                    convIdToCodexThreadId[convId] = threadId
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun removePersistedCodexSessionMapping(convId: String) {
        if (convIdToCodexThreadId.remove(convId) != null) {
            try {
                persistCodexSessionMap(AntigravityApp.instance)
            } catch (e: Exception) {}
        }
    }

    // Claude session map: conversationId -> claude session id,
    // mirroring the Codex thread map above. Claude keeps its own
    // session store (~/.claude/projects/<project>/<session-id>
    // .jsonl, where <project> is the cwd with non-alphanumerics
    // replaced by -), so the app maps its conversation to the
    // session id the turn reported and resumes it on the next
    // turn (ACP session/load, or --resume on the -p path). Same
    // backup + load-failed guard shape as the other maps.
    private val convIdToClaudeSessionId = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile
    private var claudeSessionMapLoadFailed = false

    private fun persistClaudeSessionMap(context: Context) {
        if (claudeSessionMapLoadFailed) return
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val json = JSONObject()
            for ((convId, sessionId) in convIdToClaudeSessionId) {
                json.put(convId, sessionId)
            }
            val editor = prefs.edit()
            val previous = prefs.getString(KEY_CLAUDE_SESSION_MAP, null)
            if (previous != null) editor.putString(KEY_CLAUDE_SESSION_MAP_BAK, previous)
            editor.putString(KEY_CLAUDE_SESSION_MAP, json.toString())
            // commit(), not apply(): this map is small and written
            // rarely, and a process death right after a session is
            // detected must not lose the mapping.
            editor.commit()
        } catch (e: Exception) {}
    }

    private fun loadPersistedClaudeSessionMap(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_CLAUDE_SESSION_MAP, null) ?: return
            if (parseClaudeSessionMap(raw)) return
            val backup = prefs.getString(KEY_CLAUDE_SESSION_MAP_BAK, null)
            if (!backup.isNullOrBlank() && parseClaudeSessionMap(backup)) {
                addLog("Session", "Claude session map was corrupt; restored from backup")
                return
            }
            claudeSessionMapLoadFailed = true
        } catch (e: Exception) {
            claudeSessionMapLoadFailed = true
        }
    }

    private fun parseClaudeSessionMap(raw: String): Boolean {
        return try {
            val json = JSONObject(raw)
            val keys = json.keys()
            while (keys.hasNext()) {
                val convId = keys.next()
                val sessionId = json.optString(convId)
                if (sessionId.isNotBlank()) {
                    convIdToClaudeSessionId[convId] = sessionId
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun removePersistedClaudeSessionMapping(convId: String) {
        if (convIdToClaudeSessionId.remove(convId) != null) {
            try {
                persistClaudeSessionMap(AntigravityApp.instance)
            } catch (e: Exception) {}
        }
    }

    init {
        try {
            loadPersistedCliSessionMap(AntigravityApp.instance)
        } catch (e: Exception) {}
        try {
            loadPersistedCodexSessionMap(AntigravityApp.instance)
        } catch (e: Exception) {}
        try {
            loadPersistedClaudeSessionMap(AntigravityApp.instance)
        } catch (e: Exception) {}
        try {
            refreshActiveGeminiKeyName(AntigravityApp.instance)
        } catch (e: Exception) {}
        AppLogger.setHandler { tag, message, isError ->
            val entry = ExecutionLogEntry(
                tag = tag,
                message = message,
                isError = isError
            )
            mutableExecutionLogs.update { current ->
                val capacity = 1000
                if (current.size >= capacity) {
                    val dropCount = current.size - capacity + 1
                    ArrayList<ExecutionLogEntry>(capacity).apply {
                        addAll(current.subList(dropCount, current.size))
                        add(entry)
                    }
                } else {
                    ArrayList<ExecutionLogEntry>(current.size + 1).apply {
                        addAll(current)
                        add(entry)
                    }
                }
            }
        }
    }

    private val mutableEngineStatus = MutableStateFlow(EngineStatus())
    val engineStatus: StateFlow<EngineStatus> = mutableEngineStatus.asStateFlow()

    private val mutablePendingInputText = MutableStateFlow<String?>(null)
    val pendingInputText: StateFlow<String?> = mutablePendingInputText.asStateFlow()

    fun clearPendingInputText() {
        mutablePendingInputText.value = null
    }

    private val mutableIsBooting = MutableStateFlow(true)
    val isBooting: StateFlow<Boolean> = mutableIsBooting.asStateFlow()

    private val mutableSetupProgress = MutableStateFlow(0f)
    val setupProgress: StateFlow<Float> = mutableSetupProgress.asStateFlow()

    private val mutableBootStatusText = MutableStateFlow(AntigravityApp.instance.getString(R.string.splash_status_initializing))
    val bootStatusText: StateFlow<String> = mutableBootStatusText.asStateFlow()

    private val mutableBootError = MutableStateFlow<String?>(null)
    val bootError: StateFlow<String?> = mutableBootError.asStateFlow()

    private val mutableBootErrorDetail = MutableStateFlow<String?>(null)
    val bootErrorDetail: StateFlow<String?> = mutableBootErrorDetail.asStateFlow()

    private val mutableUserQuotaSummary = MutableStateFlow<UserQuotaSummary?>(null)
    val userQuotaSummary: StateFlow<UserQuotaSummary?> = mutableUserQuotaSummary.asStateFlow()

    private val mutableCodeAssistTier = MutableStateFlow<CodeAssistTier?>(null)
    val codeAssistTier: StateFlow<CodeAssistTier?> = mutableCodeAssistTier.asStateFlow()

    private val mutableIsQuotaLoading = MutableStateFlow(false)
    val isQuotaLoading: StateFlow<Boolean> = mutableIsQuotaLoading.asStateFlow()

    private val mutableQuotaErrorMessage = MutableStateFlow<String?>(null)
    val quotaErrorMessage: StateFlow<String?> = mutableQuotaErrorMessage.asStateFlow()

    private val mutableCliModels = MutableStateFlow<List<CliModel>>(emptyList())
    val cliModels: StateFlow<List<CliModel>> = mutableCliModels.asStateFlow()

    private val mutableModelProbeEntries = MutableStateFlow<Map<String, ProbeEntry>>(emptyMap())
    val modelProbeEntries: StateFlow<Map<String, ProbeEntry>> = mutableModelProbeEntries.asStateFlow()

    private val mutableActiveGeminiKeyName = MutableStateFlow<String?>(null)
    val activeGeminiKeyName: StateFlow<String?> = mutableActiveGeminiKeyName.asStateFlow()

    fun refreshActiveGeminiKeyName(context: Context) {
        mutableActiveGeminiKeyName.value = AuthModeStore.getActiveGeminiKeyName(context)
    }

    private val mutableActiveMuseKeyName = MutableStateFlow<String?>(null)
    val activeMuseKeyName: StateFlow<String?> = mutableActiveMuseKeyName.asStateFlow()

    fun refreshActiveMuseKeyName(context: Context) {
        mutableActiveMuseKeyName.value = AuthModeStore.getActiveMuseKeyName(context)
    }

    private val mutableActiveCodexKeyName = MutableStateFlow<String?>(null)
    val activeCodexKeyName: StateFlow<String?> = mutableActiveCodexKeyName.asStateFlow()

    fun refreshActiveCodexKeyName(context: Context) {
        mutableActiveCodexKeyName.value = AuthModeStore.getActiveCodexKeyName(context)
    }

    private val mutableActiveClaudeKeyName = MutableStateFlow<String?>(null)
    val activeClaudeKeyName: StateFlow<String?> = mutableActiveClaudeKeyName.asStateFlow()

    fun refreshActiveClaudeKeyName(context: Context) {
        mutableActiveClaudeKeyName.value = AuthModeStore.getActiveClaudeKeyName(context)
    }

    // Claude catalog cache keys, namespaced by the active key's
    // kind: an Anthropic, OpenRouter, and Muse key each serve a
    // different catalog from a different endpoint, so one shared
    // cache would show (and reconcile the selection against) the
    // previous kind's models after a key switch. The Muse direct
    // provider keeps its own cache keys, so its catalog never
    // collides with the Claude-core-with-Muse-key catalog either.
    private fun claudeModelsCacheKeys(context: Context): Pair<String, String> {
        val kind = AuthModeStore.getActiveClaudeKeyEntry(context)?.kind
            ?: return KEY_CLAUDE_MODELS_JSON to KEY_CLAUDE_MODELS_FETCHED_AT
        val suffix = kind.name.lowercase()
        return "${KEY_CLAUDE_MODELS_JSON}_$suffix" to "${KEY_CLAUDE_MODELS_FETCHED_AT}_$suffix"
    }

    private val mutableModelProbeSweepState = MutableStateFlow(ModelProbeSweepState())
    val modelProbeSweepState: StateFlow<ModelProbeSweepState> = mutableModelProbeSweepState.asStateFlow()

    private var modelProbeJob: Job? = null

    fun refreshCliModels(context: Context, force: Boolean = false, forceProbe: Boolean = false) {
        viewModelScope.launch {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (AuthModeStore.isMuseCore(context)) {
                val lastMuseFetch = prefs.getLong(KEY_MUSE_MODELS_FETCHED_AT, 0L)
                if (!force && System.currentTimeMillis() - lastMuseFetch < CLI_MODELS_THROTTLE_MS && mutableCliModels.value.isNotEmpty()) return@launch
                val museResult = MuseApiService.fetchModels(context)
                if (museResult.models.isNotEmpty()) {
                    // Muse only: attach the effort variants for these
                    // base models, so the picker offers the reasoning
                    // the Responses API accepts (reasoning.effort)
                    // and the send path can use the exact variant ID.
                    // The probe keeps the base list: variant IDs are
                    // not real model IDs on the API.
                    val catalogWithVariants = museResult.models +
                        MuseApiService.deriveEffortVariants(museResult.models)
                    mutableCliModels.value = catalogWithVariants
                    prefs.edit()
                        .putString(KEY_MUSE_MODELS_JSON, AgyModelsService.encodeCliModels(catalogWithVariants))
                        .putLong(KEY_MUSE_MODELS_FETCHED_AT, System.currentTimeMillis())
                        .apply()
                    reconcileSelectionWithCatalog(prefs, catalogWithVariants)
                    mutableModelProbeEntries.value = MuseModelProbeService.getEntries(context)
                    startModelProbe(context, museResult.models, force = forceProbe)
                } else {
                    addLog("Models", "Muse API model fetch failed: ${museResult.error ?: "empty model list"}" + (museResult.detail?.let { " — $it" } ?: ""))
                }
                return@launch
            }
            if (AuthModeStore.isCodexCore(context)) {
                val lastCodexFetch = prefs.getLong(KEY_CODEX_MODELS_FETCHED_AT, 0L)
                if (!force && System.currentTimeMillis() - lastCodexFetch < CLI_MODELS_THROTTLE_MS && mutableCliModels.value.isNotEmpty()) return@launch
                val codexResult = CodexApiService.fetchModels(context)
                if (codexResult.models.isNotEmpty()) {
                    // Codex only: attach the effort variants for these
                    // base models, so the picker offers the reasoning
                    // the config accepts (model_reasoning_effort) and
                    // the send path can use the exact variant ID. The
                    // probe keeps the base list: variant IDs are not
                    // real model IDs on the API.
                    val catalogWithVariants = codexResult.models +
                        CodexApiService.deriveEffortVariants(codexResult.models)
                    mutableCliModels.value = catalogWithVariants
                    prefs.edit()
                        .putString(KEY_CODEX_MODELS_JSON, AgyModelsService.encodeCliModels(catalogWithVariants))
                        .putLong(KEY_CODEX_MODELS_FETCHED_AT, System.currentTimeMillis())
                        .apply()
                    reconcileSelectionWithCatalog(prefs, catalogWithVariants)
                    mutableModelProbeEntries.value = CodexModelProbeService.getEntries(context)
                    startModelProbe(context, codexResult.models, force = forceProbe)
                } else {
                    addLog("Models", "Codex API model fetch failed: ${codexResult.error ?: "empty model list"}" + (codexResult.detail?.let { " — $it" } ?: ""))
                }
                return@launch
            }
            if (AuthModeStore.isClaudeCore(context)) {
                val (claudeModelsKey, claudeFetchedKey) = claudeModelsCacheKeys(context)
                val lastClaudeFetch = prefs.getLong(claudeFetchedKey, 0L)
                if (!force && System.currentTimeMillis() - lastClaudeFetch < CLI_MODELS_THROTTLE_MS && mutableCliModels.value.isNotEmpty()) return@launch
                val claudeResult = ClaudeApiService.fetchModels(context)
                if (claudeResult.models.isNotEmpty()) {
                    // Claude only: no effort variants — Claude Code
                    // has no effort knob, so the catalog is the
                    // live base IDs as-is (Anthropic IDs,
                    // OpenRouter slugs, or Muse IDs, per the
                    // active key).
                    mutableCliModels.value = claudeResult.models
                    prefs.edit()
                        .putString(claudeModelsKey, AgyModelsService.encodeCliModels(claudeResult.models))
                        .putLong(claudeFetchedKey, System.currentTimeMillis())
                        .apply()
                    reconcileSelectionWithCatalog(prefs, claudeResult.models)
                    mutableModelProbeEntries.value = ClaudeModelProbeService.getEntries(context)
                    startModelProbe(context, claudeResult.models, force = forceProbe)
                } else {
                    addLog("Models", "Claude API model fetch failed: ${claudeResult.error ?: "empty model list"}" + (claudeResult.detail?.let { " — $it" } ?: ""))
                }
                return@launch
            }
            if (AuthModeStore.isGeminiKeyMode(context)) {
                val lastGeminiFetch = prefs.getLong(KEY_GEMINI_MODELS_FETCHED_AT, 0L)
                if (!force && System.currentTimeMillis() - lastGeminiFetch < CLI_MODELS_THROTTLE_MS && mutableCliModels.value.isNotEmpty()) return@launch
                val geminiResult = GeminiApiModelsService.fetchModels(context)
                if (geminiResult.models.isNotEmpty()) {
                    // Key mode only: attach the ACP effort variants for
                    // these base models, so the picker offers the
                    // reasoning the CLI catalog actually contains and
                    // the send path can use the exact variant ID. The
                    // cached/persisted catalog stays the base list; the
                    // variants are re-derived from the live CLI catalog
                    // on every refresh. The probe keeps the base list:
                    // variant IDs are not valid Gemini API IDs.
                    val cliCatalog = AgyModelsService.fetchCliModels(context)
                    // The ACP session catalog is the one source proven
                    // to hold effort variants in key mode (the CLI
                    // `models` query returns base API IDs there), so
                    // merge its IDs in: reasoning variants are derived
                    // even when the CLI query returns base IDs only.
                    val sessionModels = AgyModelsService.sessionModelsFromIds(
                        AgyModelsService.getSessionModelIds(context)
                    )
                    val catalogWithVariants = geminiResult.models +
                        AgyModelsService.deriveKeyModeVariants(
                            geminiResult.models, cliCatalog.models + sessionModels
                        )
                    mutableCliModels.value = catalogWithVariants
                    // Persist the merged catalog (base models plus
                    // their variants), so the picker offers reasoning
                    // from app start instead of only after a refresh
                    // that derives them. The probe still uses the base
                    // list passed below.
                    prefs.edit()
                        .putString(KEY_GEMINI_MODELS_JSON, AgyModelsService.encodeCliModels(catalogWithVariants))
                        .putLong(KEY_GEMINI_MODELS_FETCHED_AT, System.currentTimeMillis())
                        .apply()
                    reconcileSelectionWithCatalog(prefs, catalogWithVariants)
                    CliSettingsService.writeCustomModels(context, geminiResult.models)
                    mutableModelProbeEntries.value = GeminiModelProbeService.getEntries(context)
                    startModelProbe(context, geminiResult.models, force = forceProbe)
                } else {
                    addLog("Models", "Gemini API model fetch failed: ${geminiResult.error ?: "empty model list"}" + (geminiResult.detail?.let { " — $it" } ?: ""))
                }
                return@launch
            }
            val lastFetch = prefs.getLong(KEY_CLI_MODELS_FETCHED_AT, 0L)
            if (!force && System.currentTimeMillis() - lastFetch < CLI_MODELS_THROTTLE_MS && mutableCliModels.value.isNotEmpty()) return@launch
            val result = AgyModelsService.fetchCliModels(context, force = force)
            if (result.models.isNotEmpty()) {
                adoptCliCatalog(context, result.models)
                val currentAvail = mutableUserQuotaSummary.value?.availableModels.orEmpty()
                val hasUnmappedCliModel = currentAvail.isEmpty() || result.models.any { cli ->
                    currentAvail.none { avail ->
                        avail.modelId.equals(cli.cliId, ignoreCase = true) ||
                        avail.matches(cli.cliId) ||
                        avail.matches(cli.displayName)
                    }
                }
                if (hasUnmappedCliModel && !AuthModeStore.isGeminiKeyMode(context)) {
                    val refreshedQuota = CloudCodeQuotaService.fetchQuotaSummary(context, mutableCodeAssistTier.value)
                    if (refreshedQuota != null) {
                        mutableUserQuotaSummary.value = refreshedQuota
                    }
                }
            } else {
                val quotaFallback = mutableUserQuotaSummary.value?.pickerModels.orEmpty()
                if (mutableCliModels.value.isEmpty() && quotaFallback.isNotEmpty() && !AuthModeStore.isGeminiKeyMode(context)) {
                    adoptCliCatalog(context, quotaFallback)
                    addLog("Models", "Adopted backend model catalog as fallback (${quotaFallback.size} models)")
                } else if (mutableCliModels.value.isNotEmpty()) {
                    addLog("Models", "CLI model query skipped or timed out, keeping active catalog (${mutableCliModels.value.size} models)")
                } else if (result.error != null) {
                    addLog("Models", "agy models failed: ${result.error}" + (result.detail?.let { " — $it" } ?: ""))
                }
            }
        }
    }

    private fun startModelProbe(context: Context, models: List<CliModel>, force: Boolean = false) {
        val isMuse = AuthModeStore.isMuseCore(context)
        val isCodex = AuthModeStore.isCodexCore(context)
        val isClaude = AuthModeStore.isClaudeCore(context)
        if (!isMuse && !isCodex && !isClaude && !AuthModeStore.isGeminiKeyMode(context)) return
        modelProbeJob?.cancel()
        // Probe entries come from the active provider's service: the
        // onVerdict handler below reads them through this lambda, so
        // the same selection-clearing logic serves all providers.
        val probeEntriesFor: () -> Map<String, ProbeEntry> = when {
            isMuse -> { { MuseModelProbeService.getEntries(context) } }
            isCodex -> { { CodexModelProbeService.getEntries(context) } }
            isClaude -> { { ClaudeModelProbeService.getEntries(context) } }
            else -> { { GeminiModelProbeService.getEntries(context) } }
        }
        val launchedJob = viewModelScope.launch {
            mutableModelProbeSweepState.value = ModelProbeSweepState(sweeping = true)
            val onProgress: (checked: Int, total: Int, currentModelId: String?, backoff: Boolean) -> Unit =
                { checked, total, currentModelId, backoff ->
                    mutableModelProbeSweepState.value = ModelProbeSweepState(
                        sweeping = true,
                        checked = checked,
                        total = total,
                        currentModelId = currentModelId,
                        backoff = backoff
                    )
                }
            val onVerdict: (String, ModelChatVerdict) -> Unit = { probedId, verdict ->
                val entries = probeEntriesFor()
                mutableModelProbeEntries.value = entries
                // The selected model is re-checked once an hour, so a
                // re-probe that hits its quota must clear the selection
                // too — otherwise a hidden model stays selected.
                val quotaHit = entries[probedId]?.httpCode == 429
                // probedId is a base ID; the selection may hold an
                // effort variant ID, so compare by its base.
                if (probedId == selectedModelCliId.value?.let { AgyModelsService.baseIdOf(it) } &&
                    (verdict == ModelChatVerdict.NOT_CHAT || quotaHit)
                ) {
                    viewModelScope.launch {
                        settingsPreferencesDelegate.setSelectedModelCliIdDirect(null)
                        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit().remove(KEY_SELECTED_MODEL_CLI_ID).apply()
                        addLog(
                            "Model",
                            if (quotaHit) "Cleared selected model $probedId: hit quota limit (probe)"
                            else "Cleared selected model $probedId: not usable for chat (probe)"
                        )
                    }
                }
            }
            // Probe entries are keyed by base IDs: the selection may
            // hold an effort variant ID, so the hourly re-probe of
            // the selected model prioritizes its base.
            val prioritizeId = selectedModelCliId.value?.let { AgyModelsService.baseIdOf(it) }
            if (isMuse) {
                MuseModelProbeService.probeUncachedModels(
                    context,
                    models,
                    prioritizeId = prioritizeId,
                    forceReprobeUnknown = force,
                    onProgress = onProgress,
                    onVerdict = onVerdict
                )
            } else if (isCodex) {
                CodexModelProbeService.probeUncachedModels(
                    context,
                    models,
                    prioritizeId = prioritizeId,
                    forceReprobeUnknown = force,
                    onProgress = onProgress,
                    onVerdict = onVerdict
                )
            } else if (isClaude) {
                ClaudeModelProbeService.probeUncachedModels(
                    context,
                    models,
                    prioritizeId = prioritizeId,
                    forceReprobeUnknown = force,
                    onProgress = onProgress,
                    onVerdict = onVerdict
                )
            } else {
                GeminiModelProbeService.probeUncachedModels(
                    context,
                    models,
                    prioritizeId = prioritizeId,
                    forceReprobeUnknown = force,
                    onProgress = onProgress,
                    onVerdict = onVerdict
                )
            }
        }
        modelProbeJob = launchedJob
        launchedJob.invokeOnCompletion {
            // Only the current job may clear the state: a newer sweep
            // that cancelled this one owns the state now.
            if (modelProbeJob === launchedJob) {
                mutableModelProbeSweepState.value = mutableModelProbeSweepState.value.copy(
                    sweeping = false,
                    currentModelId = null,
                    backoff = false
                )
            }
        }
    }

    // Starts the probe sweep over the current catalog without fetching
    // the catalog first, e.g. when Models & Usage opens while the
    // fetch is throttled. Key mode only; a no-op when there is no
    // catalog yet or a sweep is already running. A manual refresh
    // passes force=true: the running sweep may be an automatic one
    // that skips failed models, so it is cancelled and restarted
    // with the forced retry.
    fun startModelProbeSweep(context: Context, force: Boolean = false) {
        if (!AuthModeStore.isGeminiKeyMode(context) && !AuthModeStore.isMuseCore(context) && !AuthModeStore.isCodexCore(context) && !AuthModeStore.isClaudeCore(context)) return
        if (!force && modelProbeJob?.isActive == true) return
        // Probe base API IDs only: the catalog also carries the ACP
        // effort variants, and variant IDs are not valid Gemini API
        // IDs, so probing one would record a false NOT_CHAT.
        val models = mutableCliModels.value.filter { it.effort.isEmpty() }
        if (models.isEmpty()) return
        startModelProbe(context, models, force = force)
    }

    fun setAuthMode(context: Context, mode: AuthMode) {
        AuthModeStore.setMode(context, mode)
        // An agy auth mode implies the agy core: switching back from
        // Muse restores the core together with the mode.
        AuthModeStore.setActiveCore(context, ProviderRegistry.CORE_AGY)
        refreshCoreCapabilities(context)
        checkCoreUpdates(context)
        refreshActiveGeminiKeyName(context)
        modelProbeJob?.cancel()
        mutableModelProbeEntries.value = emptyMap()
        CliSettingsService.applyAuthMode(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cacheKey = if (mode == AuthMode.GEMINI_KEY) KEY_GEMINI_MODELS_JSON else KEY_CLI_MODELS_JSON
        val cachedJson = prefs.getString(cacheKey, null)
        val cachedModels = if (!cachedJson.isNullOrBlank()) {
            AgyModelsService.decodeCliModels(cachedJson)
        } else {
            emptyList()
        }
        mutableCliModels.value = cachedModels
        if (cachedModels.isNotEmpty()) {
            reconcileSelectionWithCatalog(prefs, cachedModels)
        }
        CliSettingsService.syncSelectedModel(context)
        CloudCodeQuotaService.restartLocalLanguageServer(context)
        restartCoreService(context)
        refreshCliModels(context, force = true)
    }

    fun onGeminiApiKeyChanged(context: Context) {
        if (!AuthModeStore.isGeminiKeyMode(context)) return
        CliSettingsService.applyAuthMode(context)
        restartCoreService(context)
        modelProbeJob?.cancel()
        // Verdicts are stored per key fingerprint, so switching keys
        // must not wipe them: load the active key's own verdicts.
        mutableModelProbeEntries.value = GeminiModelProbeService.getEntries(context)
        refreshActiveGeminiKeyName(context)
        refreshCliModels(context, force = true)
    }

    // Switches the active provider core. Muse is the first core with
    // a UI caller: picking it stops the agy core service (it serves
    // no turn while Muse is active) and refreshes the Muse catalog;
    // picking agy again restores the stored agy auth mode (unchanged
    // while Muse was active) through setAuthMode. Codex and Claude
    // follow the same shape: the agy core service stops while they
    // are active, and their catalog (from the active key's API)
    // refreshes instead.
    fun setActiveProviderCore(context: Context, coreId: String) {
        if (!AuthModeStore.setActiveCore(context, coreId)) return
        refreshCoreCapabilities(context)
        checkCoreUpdates(context)
        if (coreId == ProviderRegistry.CORE_CLAUDE) {
            modelProbeJob?.cancel()
            mutableModelProbeEntries.value = ClaudeModelProbeService.getEntries(context)
            refreshActiveClaudeKeyName(context)
            stopCoreService(context)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cachedJson = prefs.getString(claudeModelsCacheKeys(context).first, null)
            val cachedModels = if (!cachedJson.isNullOrBlank()) {
                AgyModelsService.decodeCliModels(cachedJson)
            } else {
                emptyList()
            }
            mutableCliModels.value = cachedModels
            if (cachedModels.isNotEmpty()) {
                reconcileSelectionWithCatalog(prefs, cachedModels)
            }
            refreshCliModels(context, force = true)
        } else if (coreId == ProviderRegistry.CORE_CODEX) {
            modelProbeJob?.cancel()
            mutableModelProbeEntries.value = CodexModelProbeService.getEntries(context)
            refreshActiveCodexKeyName(context)
            stopCoreService(context)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cachedJson = prefs.getString(KEY_CODEX_MODELS_JSON, null)
            val cachedModels = if (!cachedJson.isNullOrBlank()) {
                AgyModelsService.decodeCliModels(cachedJson)
            } else {
                emptyList()
            }
            mutableCliModels.value = cachedModels
            if (cachedModels.isNotEmpty()) {
                reconcileSelectionWithCatalog(prefs, cachedModels)
            }
            refreshCliModels(context, force = true)
        } else if (coreId == ProviderRegistry.CORE_MUSE) {
            modelProbeJob?.cancel()
            mutableModelProbeEntries.value = MuseModelProbeService.getEntries(context)
            refreshActiveMuseKeyName(context)
            stopCoreService(context)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cachedJson = prefs.getString(KEY_MUSE_MODELS_JSON, null)
            val cachedModels = if (!cachedJson.isNullOrBlank()) {
                AgyModelsService.decodeCliModels(cachedJson)
            } else {
                emptyList()
            }
            mutableCliModels.value = cachedModels
            if (cachedModels.isNotEmpty()) {
                reconcileSelectionWithCatalog(prefs, cachedModels)
            }
            refreshCliModels(context, force = true)
        } else {
            setAuthMode(context, AuthModeStore.getMode(context))
        }
    }

    // A Muse key changed (added, activated, renamed, deleted): no
    // CLI settings to rewrite and no core to restart — Muse is
    // direct-API. Verdicts are stored per key fingerprint, so
    // switching keys must not wipe them: load the active key's own
    // verdicts, then refresh the catalog for that key.
    fun onMuseApiKeyChanged(context: Context) {
        if (!AuthModeStore.isMuseCore(context)) return
        modelProbeJob?.cancel()
        mutableModelProbeEntries.value = MuseModelProbeService.getEntries(context)
        refreshActiveMuseKeyName(context)
        refreshCliModels(context, force = true)
    }

    // A Codex key changed (added, activated, renamed, deleted): no
    // CLI settings to rewrite and no core to restart — the driver
    // rewrites config.toml before every turn from the active key.
    // Verdicts are stored per key fingerprint, so switching keys must
    // not wipe them: load the active key's own verdicts, then refresh
    // the catalog for that key.
    fun onCodexApiKeyChanged(context: Context) {
        if (!AuthModeStore.isCodexCore(context)) return
        modelProbeJob?.cancel()
        mutableModelProbeEntries.value = CodexModelProbeService.getEntries(context)
        refreshActiveCodexKeyName(context)
        refreshCliModels(context, force = true)
    }

    // A Claude key changed (added, activated, renamed, deleted):
    // no CLI settings to rewrite and no core to restart — the
    // driver reads the active key at spawn. Verdicts are stored
    // per key fingerprint, so switching keys must not wipe them:
    // load the active key's own verdicts, then refresh the
    // catalog for that key.
    fun onClaudeApiKeyChanged(context: Context) {
        if (!AuthModeStore.isClaudeCore(context)) return
        modelProbeJob?.cancel()
        mutableModelProbeEntries.value = ClaudeModelProbeService.getEntries(context)
        refreshActiveClaudeKeyName(context)
        refreshCliModels(context, force = true)
    }

    // The Codex install state shown by the provider card (install
    // button label and progress). Null before the first install
    // attempt in this process.
    private val mutableCodexInstallState = MutableStateFlow<CodexInstaller.InstallState?>(null)
    val codexInstallState: StateFlow<CodexInstaller.InstallState?> = mutableCodexInstallState.asStateFlow()

    // Downloads and installs the pinned Codex binary (see
    // CodexInstaller). Called from the provider card's install button.
    fun installCodexCore(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            mutableCodexInstallState.value = CodexInstaller.InstallState.Installing(0f)
            val result = CodexInstaller.install(context) { progress ->
                mutableCodexInstallState.value = CodexInstaller.InstallState.Installing(progress)
            }
            mutableCodexInstallState.value = result.fold(
                onSuccess = { CodexInstaller.InstallState.Installed(it) },
                onFailure = { CodexInstaller.InstallState.Failed(it.message ?: "install failed") }
            )
            result.onSuccess { version ->
                updateCoreUpdateState(ProviderRegistry.CORE_CODEX) {
                    it.copy(
                        installedVersion = version,
                        isUpdateAvailable = it.latestVersion?.let { latest ->
                            CodexInstaller.isNewerVersion(latest, version)
                        } ?: false,
                        error = null
                    )
                }
                checkCodexCoreUpdate(context, force = false)
            }
        }
    }

    fun isCodexInstalled(context: Context): Boolean = CodexInstaller.isInstalled(context)

    // The Claude install state shown by the provider card (install
    // button label and progress). Null before the first install
    // attempt in this process.
    private val mutableClaudeInstallState = MutableStateFlow<ClaudeInstaller.InstallState?>(null)
    val claudeInstallState: StateFlow<ClaudeInstaller.InstallState?> = mutableClaudeInstallState.asStateFlow()

    // Downloads and installs the pinned Claude core (see
    // ClaudeInstaller). Called from the provider card's install
    // button.
    fun installClaudeCore(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            mutableClaudeInstallState.value = ClaudeInstaller.InstallState.Installing(0f)
            val result = ClaudeInstaller.install(context) { progress ->
                mutableClaudeInstallState.value = ClaudeInstaller.InstallState.Installing(progress)
            }
            mutableClaudeInstallState.value = result.fold(
                onSuccess = { ClaudeInstaller.InstallState.Installed(it) },
                onFailure = { ClaudeInstaller.InstallState.Failed(it.message ?: "install failed") }
            )
            result.onSuccess { version ->
                val installedAdapter = ClaudeInstaller.getInstalledAdapterVersion(context)
                updateCoreUpdateState(ProviderRegistry.CORE_CLAUDE) {
                    it.copy(
                        installedVersion = version,
                        isUpdateAvailable =
                            (it.latestVersion?.let { latest ->
                                ClaudeInstaller.isNewerVersion(latest, version)
                            } ?: false) ||
                                (it.latestAdapterVersion?.let { latestAdapter ->
                                    ClaudeInstaller.isNewerVersion(latestAdapter, installedAdapter)
                                } ?: false),
                        error = null
                    )
                }
                checkClaudeCoreUpdate(context, force = false)
            }
        }
    }

    fun isClaudeInstalled(context: Context): Boolean = ClaudeInstaller.isInstalled(context)

    private fun adoptCliCatalog(context: Context, models: List<CliModel>) {
        if (models.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        mutableCliModels.value = models
        prefs.edit()
            .putString(KEY_CLI_MODELS_JSON, AgyModelsService.encodeCliModels(models))
            .putLong(KEY_CLI_MODELS_FETCHED_AT, System.currentTimeMillis())
            .apply()
        reconcileSelectionWithCatalog(prefs, models)
    }

    private fun reconcileSelectionWithCatalog(prefs: android.content.SharedPreferences, catalog: List<CliModel>) {
        var currentId = selectedModelCliId.value
        if (currentId != null && !AgyModelsService.isUsableStoredModelId(currentId)) {
            settingsPreferencesDelegate.setSelectedModelCliIdDirect(null)
            prefs.edit().remove(KEY_SELECTED_MODEL_CLI_ID).apply()
            addLog("Model", "Cleared invalid stored model id: $currentId")
            currentId = null
        }
        if (catalog.isEmpty()) {
            // No catalog means no valid selection: clear the pin explicitly
            // instead of leaving a stale model id behind.
            settingsPreferencesDelegate.setSelectedModelCliIdDirect(null)
            prefs.edit().remove(KEY_SELECTED_MODEL_CLI_ID).apply()
            addLog("Model", "CLI catalog empty; stored model id cleared")
            return
        }
        if (currentId != null && catalog.any { it.cliId == currentId }) return
        val currentName = selectedModel.value
        val family = catalog.filter { it.displayName == currentName }
        // Both branches yield an entry for a non-empty catalog, so `adopted`
        // is never null here; the empty-catalog case is handled above and
        // the old dead `else { remove pin }` branch is gone.
        val adopted: CliModel = when {
            family.isNotEmpty() -> family.firstOrNull { it.effort.equals(thinkingBudget.value, ignoreCase = true) }
                ?: family.firstOrNull { it.effort.isEmpty() }
                ?: family.first()
            else -> defaultCatalogEntry(catalog) ?: catalog.first()
        }
        settingsPreferencesDelegate.setSelectedModelCliIdDirect(adopted.cliId)
        val editor = prefs.edit()
        editor.putString(KEY_SELECTED_MODEL_CLI_ID, adopted.cliId)
        settingsPreferencesDelegate.setSelectedModelDirect(adopted.displayName)
        settingsPreferencesDelegate.setThinkingBudgetDirect(adopted.effort)
        editor.putString(KEY_SELECTED_MODEL, adopted.displayName)
        editor.putString(KEY_THINKING_BUDGET, adopted.effort)
        editor.apply()
        addLog("Model", "CLI catalog changed; stored model id reconciled to ${adopted.cliId}")
    }

    private fun defaultCatalogEntry(catalog: List<CliModel> = mutableCliModels.value): CliModel? {
        if (catalog.isEmpty()) return null
        return catalog.firstOrNull { it.isDefault }
            ?: catalog.firstOrNull { it.effort.equals("High", ignoreCase = true) }
            ?: catalog.firstOrNull { it.effort.isEmpty() }
            ?: catalog.firstOrNull()
    }

    fun refreshUserQuota(context: Context) {
        // In Gemini API key mode there is no OAuth quota: fetchQuotaSummary
        // can still return a non-null summary (CLI /usage, local language
        // server), and adopting its OAuth picker models would contaminate
        // the key-mode catalog. Skip the whole refresh in key mode. The
        // Muse, Codex, and Claude providers have no OAuth quota either:
        // their availability is probe-based, so the same skip applies.
        if (AuthModeStore.isGeminiKeyMode(context) || AuthModeStore.isMuseCore(context) || AuthModeStore.isCodexCore(context) || AuthModeStore.isClaudeCore(context)) return
        viewModelScope.launch {
            mutableIsQuotaLoading.value = true
            mutableQuotaErrorMessage.value = null
            try {
                val tier = CloudCodeQuotaService.fetchCodeAssistTier(context)
                val quota = CloudCodeQuotaService.fetchQuotaSummary(context, tier)
                mutableCodeAssistTier.value = tier
                mutableUserQuotaSummary.value = quota
                if (mutableCliModels.value.isEmpty()) {
                    quota?.pickerModels?.takeIf { it.isNotEmpty() }?.let { adoptCliCatalog(context, it) }
                }

                refreshCliModels(context)
                val currentSelected = selectedModel.value

                val currentAvailability = quota?.availableModels?.firstOrNull { it.matches(currentSelected) }?.availability ?: ModelAvailability.UNKNOWN
                if (currentAvailability == ModelAvailability.UNAVAILABLE) {

                    val fallback = defaultCatalogEntry()
                    settingsPreferencesDelegate.setSelectedModelDirect(fallback?.displayName ?: "")
                    settingsPreferencesDelegate.setSelectedModelCliIdDirect(fallback?.cliId)
                    settingsPreferencesDelegate.setThinkingBudgetDirect(fallback?.effort ?: "")
                    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    val editor = prefs.edit()
                    if (fallback != null) {
                        editor.putString(KEY_SELECTED_MODEL, fallback.displayName)
                        editor.putString(KEY_SELECTED_MODEL_CLI_ID, fallback.cliId)
                        editor.putString(KEY_THINKING_BUDGET, fallback.effort)
                    } else {
                        editor.remove(KEY_SELECTED_MODEL).remove(KEY_SELECTED_MODEL_CLI_ID).remove(KEY_THINKING_BUDGET)
                    }
                    editor.apply()
                    val fallbackMsg = if (fallback != null) {
                        context.getString(
                            R.string.model_switched_fallback,
                            currentSelected,
                            fallback.displayName
                        )
                    } else {
                        context.getString(R.string.model_switched_none, currentSelected)
                    }
                    addLog("Model", fallbackMsg)
                    Toast.makeText(context, fallbackMsg, Toast.LENGTH_SHORT).show()
                }
                if (quota?.modelsFetchFailed == true || (quota == null && tier == null)) {
                    mutableQuotaErrorMessage.value = context.getString(R.string.quota_models_load_failed)
                }
            } catch (e: Exception) {
                mutableQuotaErrorMessage.value = e.localizedMessage ?: context.getString(R.string.quota_network_error)
            } finally {
                mutableIsQuotaLoading.value = false
            }
        }
    }

    private val mutableShowModelSelector = MutableStateFlow(false)
    val showModelSelector: StateFlow<Boolean> = mutableShowModelSelector.asStateFlow()

    fun loadPreferences(context: Context) {
        // MainActivity calls this from onCreate (main thread), but the load
        // reads the conversation-history JSON and scans rules/skills from
        // disk. Run it on Dispatchers.IO; state updates below are all
        // StateFlow writes, which are thread-safe.
        refreshCoreCapabilities(context)
        viewModelScope.launch(Dispatchers.IO) {
            settingsPreferencesDelegate.loadPreferences(
                context = context,
                onCliModelsDecoded = { mutableCliModels.value = it },
                onWorkspaceLoaded = { projectWorkspaceDelegate.setWorkspacePathDirect(it) }
            )
            if (AuthModeStore.isMuseCore(context)) {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val museJson = prefs.getString(KEY_MUSE_MODELS_JSON, null)
                mutableCliModels.value = if (!museJson.isNullOrBlank()) {
                    AgyModelsService.decodeCliModels(museJson)
                } else {
                    emptyList()
                }
            } else if (AuthModeStore.isCodexCore(context)) {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val codexJson = prefs.getString(KEY_CODEX_MODELS_JSON, null)
                mutableCliModels.value = if (!codexJson.isNullOrBlank()) {
                    AgyModelsService.decodeCliModels(codexJson)
                } else {
                    emptyList()
                }
            } else if (AuthModeStore.isClaudeCore(context)) {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val claudeJson = prefs.getString(claudeModelsCacheKeys(context).first, null)
                mutableCliModels.value = if (!claudeJson.isNullOrBlank()) {
                    AgyModelsService.decodeCliModels(claudeJson)
                } else {
                    emptyList()
                }
            } else if (AuthModeStore.isGeminiKeyMode(context)) {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val geminiJson = prefs.getString(KEY_GEMINI_MODELS_JSON, null)
                mutableCliModels.value = if (!geminiJson.isNullOrBlank()) {
                    AgyModelsService.decodeCliModels(geminiJson)
                } else {
                    emptyList()
                }
            }
            refreshAuthState(context)
            refreshPermissions(context)
            refreshRules(context)
            refreshSkills(context)
            refreshPlugins(context)
            refreshMcpServers(context)
            loadProjects(context)
            loadConversationHistory(context)
        }
    }

    fun setModel(context: Context, model: String, budget: String = thinkingBudget.value, cliId: String? = null) {
        settingsPreferencesDelegate.setModel(context, model, budget, cliId, mutableUserQuotaSummary.value, ::addLog)
        if (AuthModeStore.isGeminiKeyMode(context)) {
            CliSettingsService.syncSelectedModel(context)
        }
    }

    fun setThinkingBudget(context: Context, budget: String) =
        settingsPreferencesDelegate.setThinkingBudget(context, budget)

    fun setVerboseThinking(context: Context, verbose: Boolean) =
        settingsPreferencesDelegate.setVerboseThinking(context, verbose)

    fun setNotifyOnCompletion(context: Context, enabled: Boolean) =
        settingsPreferencesDelegate.setNotifyOnCompletion(context, enabled)

    fun setConversationWidth(context: Context, width: String) =
        settingsPreferencesDelegate.setConversationWidth(context, width)

    fun setThemeMode(context: Context, mode: ThemeMode) =
        settingsPreferencesDelegate.setThemeMode(context, mode, ::addLog)

    fun setAccentColor(context: Context, accent: AccentColor) =
        settingsPreferencesDelegate.setAccentColor(context, accent, ::addLog)

    fun setThemePreset(context: Context, preset: String) =
        settingsPreferencesDelegate.setThemePreset(context, preset, ::addLog)

    fun updateCustomThemeColor(context: Context, target: String, newHex: String, currentPreset: ThemePreset) =
        settingsPreferencesDelegate.updateCustomThemeColor(context, target, newHex, currentPreset, ::addLog)

    fun setEditorWordWrap(context: Context, wrap: Boolean) =
        settingsPreferencesDelegate.setEditorWordWrap(context, wrap)

    fun setEditorLineNumbers(context: Context, show: Boolean) =
        settingsPreferencesDelegate.setEditorLineNumbers(context, show)

    fun setEditorFontSize(context: Context, size: Int) =
        settingsPreferencesDelegate.setEditorFontSize(context, size)

    fun setSkipPermissions(context: Context, skip: Boolean) =
        settingsPreferencesDelegate.setSkipPermissions(context, skip)

    fun setQueuedMessagesMode(context: Context, mode: String) =
        settingsPreferencesDelegate.setQueuedMessagesMode(context, mode, ::addLog)

    fun setSecurityPreset(context: Context, preset: String) =
        settingsPreferencesDelegate.setSecurityPreset(context, preset, viewModelScope, ::addLog)

    fun setPlanReviewPolicy(context: Context, policy: String) =
        settingsPreferencesDelegate.setPlanReviewPolicy(context, policy, viewModelScope, ::addLog)

    fun setBrowserJsPolicy(context: Context, policy: String) =
        settingsPreferencesDelegate.setBrowserJsPolicy(context, policy, ::addLog)

    fun setEnableCreditOverages(context: Context, enabled: Boolean) =
        settingsPreferencesDelegate.setEnableCreditOverages(context, enabled, ::addLog)

    fun refreshPermissions(context: Context) =
        settingsPreferencesDelegate.refreshPermissions(context, viewModelScope)

    fun addPermissionRule(context: Context, action: String, pattern: String, mode: String) =
        settingsPreferencesDelegate.addPermissionRule(context, action, pattern, mode, viewModelScope, ::addLog)

    fun updatePermissionRule(context: Context, action: String, oldPattern: String, newPattern: String, newMode: String) =
        settingsPreferencesDelegate.updatePermissionRule(context, action, oldPattern, newPattern, newMode, viewModelScope, ::addLog)

    fun removePermissionRule(context: Context, action: String, pattern: String) =
        settingsPreferencesDelegate.removePermissionRule(context, action, pattern, viewModelScope, ::addLog)

    fun refreshRules(context: Context) =
        settingsPreferencesDelegate.refreshRules(context, workspacePath.value, viewModelScope)

    fun saveRuleContent(context: Context, filePath: String, content: String, onComplete: ((Boolean) -> Unit)? = null) =
        settingsPreferencesDelegate.saveRuleContent(context, filePath, content, workspacePath.value, viewModelScope, ::addLog, onComplete)

    fun createRule(context: Context, ruleName: String, content: String, onComplete: ((Boolean) -> Unit)? = null) =
        settingsPreferencesDelegate.createRule(context, ruleName, content, workspacePath.value, viewModelScope, ::addLog, onComplete)

    fun deleteRule(context: Context, filePath: String, onComplete: ((Boolean) -> Unit)? = null) =
        settingsPreferencesDelegate.deleteRule(context, filePath, workspacePath.value, viewModelScope, ::addLog, onComplete)

    fun refreshMcpServers(context: Context) =
        settingsPreferencesDelegate.refreshMcpServers(context, viewModelScope)

    fun saveMcpServer(context: Context, server: McpServerItem, onComplete: ((Boolean) -> Unit)? = null) =
        settingsPreferencesDelegate.saveMcpServer(context, server, viewModelScope, ::addLog, onComplete)

    fun deleteMcpServer(context: Context, serverName: String, onComplete: ((Boolean) -> Unit)? = null) =
        settingsPreferencesDelegate.deleteMcpServer(context, serverName, viewModelScope, ::addLog, onComplete)

    suspend fun loadRawMcpConfig(context: Context): String =
        settingsPreferencesDelegate.loadRawMcpConfig(context)

    fun saveRawMcpConfig(context: Context, rawJson: String, onComplete: ((Boolean) -> Unit)? = null) =
        settingsPreferencesDelegate.saveRawMcpConfig(context, rawJson, viewModelScope, ::addLog, onComplete)

    fun refreshAuthState(context: Context) =
        authDelegate.refreshAuthState(context, viewModelScope, ::refreshUserQuota)

    fun switchAccount(context: Context, accountId: String) =
        authDelegate.switchAccount(context, accountId, viewModelScope) {
            mutableUserQuotaSummary.value = null
            mutableCodeAssistTier.value = null
            mutableCliModels.value = emptyList()
            refreshAuthState(context)
            CloudCodeQuotaService.restartLocalLanguageServer(context)
            restartCoreService(context)
            refreshUserQuota(context)
            refreshCliModels(context, force = true)
        }

    fun removeAccount(context: Context, accountId: String) =
        authDelegate.removeAccount(context, accountId, viewModelScope) {
            refreshAuthState(context)
            val currentActive = AccountManager.getActiveAccount(context)
            if (currentActive != null) {
                mutableUserQuotaSummary.value = null
                mutableCodeAssistTier.value = null
                mutableCliModels.value = emptyList()
                CloudCodeQuotaService.restartLocalLanguageServer(context)
                restartCoreService(context)
                refreshUserQuota(context)
                refreshCliModels(context, force = true)
            }
        }

    fun startGoogleSignIn(context: Context) =
        authDelegate.startGoogleSignIn(
            context = context,
            scope = viewModelScope,
            onSuccess = { email ->
                mutableUserQuotaSummary.value = null
                mutableCodeAssistTier.value = null
                mutableCliModels.value = emptyList()
                AgyModelsService.invalidateCache()
                refreshAuthState(context)
                CloudCodeQuotaService.restartLocalLanguageServer(context)
                restartCoreService(context)
                refreshCliModels(context, force = true)
                addLog("Auth", "Google sign-in successful: $email")
                Toast.makeText(context, context.getString(R.string.auth_signed_in_success, email ?: ""), Toast.LENGTH_SHORT).show()
                viewModelScope.launch {
                    delay(2500)
                    refreshUserQuota(context)
                }
            },
            onLog = ::addLog
        )

    fun onActivityResume(context: Context) =
        authDelegate.onActivityResume(
            context = context,
            scope = viewModelScope,
            onCheckUpdates = {
                checkCoreUpdates(it)
                checkForOtaUpdates(it)
            },
            onAccountChangeDetected = { email ->
                mutableUserQuotaSummary.value = null
                mutableCodeAssistTier.value = null
                mutableCliModels.value = emptyList()
                AgyModelsService.invalidateCache()
                CloudCodeQuotaService.restartLocalLanguageServer(context)
                restartCoreService(context)
                addLog("Auth", "Account switch detected on app resume: $email")
                refreshAuthState(context)
                refreshCliModels(context, force = true)
            }
        )

    fun exchangeManualAuthCode(context: Context, rawCodeOrToken: String) =
        authDelegate.exchangeManualAuthCode(
            context = context,
            rawCodeOrToken = rawCodeOrToken,
            scope = viewModelScope,
            onStdinSent = {
                viewModelScope.launch {
                    delay(1500)
                    OAuthManager.checkAndImportExistingToken(context)
                    refreshAuthState(context)
                    restartCoreService(context)
                }
            },
            onSuccess = { email ->
                mutableUserQuotaSummary.value = null
                mutableCodeAssistTier.value = null
                mutableCliModels.value = emptyList()
                AgyModelsService.invalidateCache()
                refreshAuthState(context)
                restartCoreService(context)
                refreshCliModels(context, force = true)
                addLog("Auth", "Google sign-in successful: $email")
                Toast.makeText(context, context.getString(R.string.auth_signed_in_success, email ?: ""), Toast.LENGTH_SHORT).show()
                viewModelScope.launch {
                    delay(2500)
                    refreshUserQuota(context)
                }
            },
            onLog = ::addLog
        )

    fun signOutGoogle(context: Context) =
        authDelegate.signOutGoogle(
            context = context,
            onSignedOut = {
                mutableUserQuotaSummary.value = null
                mutableCodeAssistTier.value = null
                mutableCliModels.value = emptyList()
                settingsPreferencesDelegate.setSelectedModelCliIdDirect(null)
                settingsPreferencesDelegate.setSelectedModelDirect("")
                settingsPreferencesDelegate.setThinkingBudgetDirect("")
                CloudCodeQuotaService.restartLocalLanguageServer(context)
                restartCoreService(context)
            },
            onLog = ::addLog
        )

    fun showGoogleSignInDialog() = authDelegate.showGoogleSignInDialog()
    fun dismissGoogleSignInDialog() = authDelegate.dismissGoogleSignInDialog()

    fun loadProjects(context: Context) = projectWorkspaceDelegate.loadProjects(context)
    fun saveProjects(context: Context, list: List<File>) = projectWorkspaceDelegate.saveProjects(context, list)
    fun addProject(context: Context, path: String): File = projectWorkspaceDelegate.addProject(context, path, ::addLog)
    fun removeProject(context: Context, path: String) = projectWorkspaceDelegate.removeProject(context, path, ::addLog)
    fun resolveTreeUriToFolder(context: Context, treeUri: Uri): File? = projectWorkspaceDelegate.resolveTreeUriToFolder(context, treeUri)
    fun addProjectFromTreeUri(context: Context, treeUri: Uri): File? = projectWorkspaceDelegate.addProjectFromTreeUri(context, treeUri, ::addLog)
    fun setProjectSortOrder(context: Context, order: ProjectSortOrder) = projectWorkspaceDelegate.setProjectSortOrder(context, order)
    fun createProjectInFolder(context: Context, name: String, parentDir: File): File? = projectWorkspaceDelegate.createProjectInFolder(context, name, parentDir, ::addLog)
    fun createProjectFolder(context: Context, name: String, targetBase: File? = null): File? = projectWorkspaceDelegate.createProjectFolder(context, name, targetBase, ::addLog)
    fun setWorkspacePath(context: Context, path: String) = projectWorkspaceDelegate.setWorkspacePath(context, path, ::addLog)

    fun saveConversationHistory(context: Context) = conversationManagerDelegate.saveConversationHistory(context)
    fun saveLastActiveConversationId(context: Context, id: String?) = conversationManagerDelegate.saveLastActiveConversationId(context, id)
    fun saveMessagesForConversation(context: Context, conversationId: String, messages: List<ChatMessage>) =
        conversationManagerDelegate.saveMessagesForConversation(context, conversationId, messages, viewModelScope)
    fun loadMessagesForConversation(context: Context, conversationId: String): List<ChatMessage> =
        conversationManagerDelegate.loadMessagesForConversation(context, conversationId)
    fun loadConversationHistory(context: Context) =
        conversationManagerDelegate.loadConversationHistory(
            context = context,
            onWorkspaceChange = { setWorkspacePath(context, it) },
            onMessagesLoaded = { mutableChatMessages.value = it }
        )

    override fun onCleared() {
        super.onCleared()
        // onCleared runs on the main thread and is NOT called on process
        // death, so this is a best-effort save for a normal destroy only.
        // The progressive snapshot during a turn is what protects against
        // process death. A detached IO scope is used because viewModelScope
        // is already cancelled by the time onCleared runs.
        val appContext = AntigravityApp.instance
        val activeId = activeConversationId.value
        val liveSnapshot = conversationLiveMessages.toMap()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val historyIds = ConversationPersistence.loadConversationHistory(appContext).map { it.id }.toSet()
                val convIds = (liveSnapshot.keys + listOfNotNull(activeId)).distinct()
                for (convId in convIds) {
                    // Never resurrect a conversation that no longer exists
                    // in history (deleted while its live entry survived).
                    // When history itself is empty the live entries are the
                    // only copy, so they are saved as-is.
                    if (historyIds.isNotEmpty() && convId !in historyIds) continue
                    var messages = liveSnapshot[convId]
                    if (messages == null && convId == activeId) {
                        messages = mutableChatMessages.value
                    }
                    if (!messages.isNullOrEmpty()) {
                        ConversationPersistence.saveMessagesForConversation(appContext, convId, messages)
                    }
                }
            } catch (e: Exception) {}
        }
    }

    fun startNewConversation(context: Context? = null, projectPath: String? = workspacePath.value) {
        activeConversationId.value?.let { prevId ->
            if (mutableChatMessages.value.isNotEmpty()) {
                rememberLiveMessages(prevId, mutableChatMessages.value)
            }
        }
        conversationManagerDelegate.startNewConversation(
            context = context,
            projectPath = projectPath,
            currentMessages = mutableChatMessages.value,
            scope = viewModelScope,
            onWorkspaceChange = { if (context != null) setWorkspacePath(context, it) else projectWorkspaceDelegate.setWorkspacePathDirect(it) },
            onClearState = {
                mutableChatMessages.value = emptyList()
                mutableAttachedFiles.value = emptyList()
                mutableIsExecuting.value = false
                mutableActiveWorkingStatus.value = null
            }
        )
    }
    fun loadConversation(context: Context, summary: ConversationSummary) {
        activeConversationId.value?.let { prevId ->
            if (mutableChatMessages.value.isNotEmpty()) {
                rememberLiveMessages(prevId, mutableChatMessages.value)
            }
        }
        conversationManagerDelegate.loadConversation(
            context = context,
            summary = summary,
            currentMessages = mutableChatMessages.value,
            scope = viewModelScope,
            onWorkspaceChange = { setWorkspacePath(context, it) },
            onMessagesLoaded = { diskMessages ->
                val live = conversationLiveMessages[summary.id]
                val resolved = if (live != null && executingConversations[summary.id] == true) live else diskMessages
                rememberLiveMessages(summary.id, resolved)
                mutableChatMessages.value = resolved
                mutableIsExecuting.value = executingConversations[summary.id] == true
                mutableActiveWorkingStatus.value = if (mutableIsExecuting.value) context.getString(R.string.chat_status_working) else null
            },
            onLog = ::addLog
        )
    }
    fun loadConversation(summary: ConversationSummary) =
        conversationManagerDelegate.loadConversation(
            summary = summary,
            onWorkspaceChange = { projectWorkspaceDelegate.setWorkspacePathDirect(it) },
            onLog = ::addLog
        )
    fun renameConversation(newTitle: String, summaryId: String? = null, context: Context? = null) =
        conversationManagerDelegate.renameConversation(
            newTitle = newTitle,
            summaryId = summaryId,
            context = context,
            currentMessageCount = mutableChatMessages.value.size,
            currentWorkspacePath = workspacePath.value,
            onLog = ::addLog
        )
    fun togglePinConversation(summaryId: String? = null, context: Context? = null): Boolean =
        conversationManagerDelegate.togglePinConversation(summaryId, context, ::addLog)
    fun deleteConversation(id: String) {
        cancelConversationExecution(id)
        removePersistedCliSessionMapping(id)
        removePersistedCodexSessionMapping(id)
        conversationManagerDelegate.deleteConversation(
            context = null,
            id = id,
            onNextSummaryLoaded = { loadConversation(it) },
            onCleared = {
                mutableChatMessages.value = emptyList()
                mutableAttachedFiles.value = emptyList()
            },
            onLog = ::addLog
        )
    }
    fun deleteConversation(context: Context, id: String) {
        cancelConversationExecution(id)
        removePersistedCliSessionMapping(id)
        removePersistedCodexSessionMapping(id)
        conversationManagerDelegate.deleteConversation(
            context = context,
            id = id,
            onNextSummaryLoaded = { loadConversation(context, it) },
            onCleared = {
                mutableChatMessages.value = emptyList()
                mutableAttachedFiles.value = emptyList()
            },
            onLog = ::addLog
        )
    }
    fun deleteCurrentConversation(context: Context) {
        activeConversationId.value?.let {
            cancelConversationExecution(it)
            removePersistedCliSessionMapping(it)
            removePersistedCodexSessionMapping(it)
        }
        conversationManagerDelegate.deleteCurrentConversation(
            context = context,
            onNextSummaryLoaded = { loadConversation(context, it) },
            onCleared = {
                mutableChatMessages.value = emptyList()
                mutableAttachedFiles.value = emptyList()
            },
            onLog = ::addLog
        )
    }
    fun archiveConversation(context: Context? = null) =
        conversationManagerDelegate.archiveConversation(context, mutableChatMessages.value, workspacePath.value)

    fun clearRepoInspection() = customizationInstallerDelegate.clearRepoInspection()
    fun toggleRepoSkillSelection(skillId: String) = customizationInstallerDelegate.toggleRepoSkillSelection(skillId)
    fun setAllRepoSkillsSelection(selectAll: Boolean) = customizationInstallerDelegate.setAllRepoSkillsSelection(selectAll)
    fun normalizeGitRepoUrl(rawUrl: String): Pair<String, String?> = customizationInstallerDelegate.normalizeGitRepoUrl(rawUrl)
    fun inspectRepoForSkills(context: Context, rawRepoUrl: String) = customizationInstallerDelegate.inspectRepoForSkills(context, rawRepoUrl, viewModelScope)
    fun installSkillViaTerminal(context: Context, skillItem: SkillCatalogueItem) =
        customizationInstallerDelegate.installSkillViaTerminal(context, skillItem, getBuiltinSkillsDir(context), viewModelScope, ::fetchLatestRepoCommitSha, ::registerTrackedCustomization, ::refreshSkills)
    fun installPluginViaTerminal(context: Context, pluginItem: SkillCatalogueItem) =
        customizationInstallerDelegate.installPluginViaTerminal(context, pluginItem, viewModelScope, ::fetchLatestRepoCommitSha, ::registerTrackedCustomization, ::refreshPlugins)
    fun updateCustomizationViaTerminal(context: Context, track: CustomizationRepoTrack) =
        customizationInstallerDelegate.updateCustomizationViaTerminal(context, track, viewModelScope, ::getTrackedCustomizations, ::saveTrackedCustomizations, ::refreshSkills, ::refreshPlugins)
    fun installCustomFromRepoViaTerminal(context: Context, rawRepoUrl: String, customName: String, subPath: String?, isPlugin: Boolean) =
        customizationInstallerDelegate.installCustomFromRepoViaTerminal(context, rawRepoUrl, customName, subPath, isPlugin, viewModelScope, ::fetchLatestRepoCommitSha, ::registerTrackedCustomization, ::refreshSkills, ::refreshPlugins)
    fun installSelectedRepoSkillsViaTerminal(context: Context, rawRepoUrl: String, selectedSkills: List<DiscoveredRepoSkill>) =
        customizationInstallerDelegate.installSelectedRepoSkillsViaTerminal(context, rawRepoUrl, selectedSkills, viewModelScope, ::fetchLatestRepoCommitSha, ::registerTrackedCustomization, ::refreshSkills)
    fun dismissInstallProgress() = customizationInstallerDelegate.dismissInstallProgress()

    fun getTrackedCustomizations(context: Context): Map<String, CustomizationRepoTrack> = customizationCatalogueDelegate.getTrackedCustomizations(context)
    fun saveTrackedCustomizations(context: Context, tracks: Map<String, CustomizationRepoTrack>) = customizationCatalogueDelegate.saveTrackedCustomizations(context, tracks)
    fun registerTrackedCustomization(context: Context, track: CustomizationRepoTrack) = customizationCatalogueDelegate.registerTrackedCustomization(context, track)
    fun unregisterTrackedCustomization(context: Context, id: String) = customizationCatalogueDelegate.unregisterTrackedCustomization(context, id)
    fun loadTrackedCustomizations(context: Context) = customizationCatalogueDelegate.loadTrackedCustomizations(context)
    fun fetchLatestRepoCommitSha(repoUrl: String, subPath: String? = null): String? = customizationCatalogueDelegate.fetchLatestRepoCommitSha(repoUrl, subPath)
    fun seedCatalogueTrackingIfInstalled(context: Context) = customizationCatalogueDelegate.seedCatalogueTrackingIfInstalled(context)
    fun checkForCustomizationUpdates(context: Context, force: Boolean = false) = customizationCatalogueDelegate.checkForCustomizationUpdates(context, viewModelScope, force)
    fun getGeminiConfigDir(context: Context): File = customizationCatalogueDelegate.getGeminiConfigDir(context)
    fun syncConfigBidirectional(context: Context) = customizationCatalogueDelegate.syncConfigBidirectional(context)
    fun syncConfigToRoot(context: Context) = customizationCatalogueDelegate.syncConfigToRoot(context)
    fun getBuiltinSkillsDir(context: Context): File = customizationCatalogueDelegate.getBuiltinSkillsDir(context)
    fun getInstalledSkills(context: Context): List<CustomizationItem> = customizationCatalogueDelegate.getInstalledSkills(context, workspacePath.value)
    fun refreshSkills(context: Context) = customizationCatalogueDelegate.refreshSkills(context, viewModelScope, workspacePath.value)
    fun installSkill(context: Context, name: String, description: String, content: String): Boolean = customizationCatalogueDelegate.installSkill(context, name, description, content, viewModelScope, ::addLog)
    fun uninstallSkill(context: Context, name: String): Boolean = customizationCatalogueDelegate.uninstallSkill(context, name, viewModelScope, ::addLog)
    fun getInstalledPlugins(context: Context): List<CustomizationItem> = customizationCatalogueDelegate.getInstalledPlugins(context)
    fun refreshPlugins(context: Context) = customizationCatalogueDelegate.refreshPlugins(context, viewModelScope)
    fun installPlugin(context: Context, name: String, description: String): Boolean = customizationCatalogueDelegate.installPlugin(context, name, description, viewModelScope, ::addLog)
    fun uninstallPlugin(context: Context, name: String): Boolean = customizationCatalogueDelegate.uninstallPlugin(context, name, viewModelScope, ::addLog)
    fun getAvailableSkillsCatalogue(): List<SkillCatalogueItem> = customizationCatalogueDelegate.getAvailableSkillsCatalogue()
    fun getDefaultSkillsCatalogue(): List<SkillCatalogueItem> = customizationCatalogueDelegate.getDefaultSkillsCatalogue()
    fun getAvailablePluginsCatalogue(): List<SkillCatalogueItem> = customizationCatalogueDelegate.getAvailablePluginsCatalogue()
    fun getDefaultPluginsCatalogue(): List<SkillCatalogueItem> = customizationCatalogueDelegate.getDefaultPluginsCatalogue()
    fun loadCachedCatalogue(context: Context) = customizationCatalogueDelegate.loadCachedCatalogue(context, viewModelScope)
    fun fetchRemoteCatalogue(context: Context, force: Boolean = false) = customizationCatalogueDelegate.fetchRemoteCatalogue(context, viewModelScope, force, ::addLog)
    fun getInstalledRules(context: Context): List<Pair<String, String>> = customizationCatalogueDelegate.getInstalledRules(context)
    fun installPluginFromCatalogueAsync(context: Context, pluginId: String, onComplete: (Boolean) -> Unit) = customizationCatalogueDelegate.installPluginFromCatalogueAsync(context, pluginId, viewModelScope, ::addLog, onComplete)
    fun installSkillFromCatalogueAsync(context: Context, skillId: String, onComplete: (Boolean) -> Unit) = customizationCatalogueDelegate.installSkillFromCatalogueAsync(context, skillId, viewModelScope, ::addLog, onComplete)
    fun calculateTokenUsage(context: Context): TokenUsageStats = customizationCatalogueDelegate.calculateTokenUsage(context)
    private val mutableOpenTerminalRequest = MutableStateFlow<String?>(null)
    val openTerminalRequest: StateFlow<String?> = mutableOpenTerminalRequest.asStateFlow()

    fun requestOpenTerminal(cmd: String? = null) {
        mutableOpenTerminalRequest.value = cmd ?: ""
    }

    fun consumeOpenTerminalRequest() {
        mutableOpenTerminalRequest.value = null
    }

    // Per-core update state for every installable core (agy,
    // Codex, Claude), keyed by core id. The chat top bar reads
    // the active core's slice; Settings reads each core's own.
    // Muse direct-API has no entry and never gets a button.
    val coreUpdateStates = MutableStateFlow<Map<String, CoreUpdateUiState>>(emptyMap())

    val otaState = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)

    fun checkForOtaUpdates(context: Context, isManualCheck: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            val newState = CoreUpdateDelegate.checkForOtaUpdates(context, isManualCheck)
            if (newState != null) {
                otaState.value = newState
            }
        }
    }

    fun startOtaDownload(context: Context, info: UpdateChecker.UpdateInfo) {
        otaState.value = AppUpdateState.Downloading(0)
        viewModelScope.launch(Dispatchers.IO) {
            CoreUpdateDelegate.startOtaDownload(context, info) { state ->
                otaState.value = state
            }
        }
    }

    fun dismissOtaUpdate() {
        otaState.value = AppUpdateState.Idle
    }

    private fun coreUpdateStateFor(coreId: String): CoreUpdateUiState =
        coreUpdateStates.value[coreId] ?: CoreUpdateUiState()

    private fun setCoreUpdateState(coreId: String, state: CoreUpdateUiState) {
        coreUpdateStates.value = coreUpdateStates.value + (coreId to state)
    }

    private fun updateCoreUpdateState(
        coreId: String,
        transform: (CoreUpdateUiState) -> CoreUpdateUiState
    ) {
        setCoreUpdateState(coreId, transform(coreUpdateStateFor(coreId)))
    }

    // Checks every installed installable core for an update,
    // each throttled to one network check per 15 minutes
    // unless forced. Triggered on chat start, on activity
    // resume, on core/auth switch, and when the Settings
    // account page composes. A core that is not installed is
    // not checked (its Settings section offers install, not
    // update); a failed check clears that core's update flag
    // so no false button ever shows.
    fun checkCoreUpdates(context: Context, force: Boolean = false) {
        checkAgyCoreUpdate(context, force)
        checkCodexCoreUpdate(context, force)
        checkClaudeCoreUpdate(context, force)
    }

    // The agy-only check the Developer settings section drives
    // (its Check button forces). Same state map, same throttle.
    fun checkForCoreEngineUpdate(context: Context, force: Boolean = false) {
        checkAgyCoreUpdate(context, force)
    }

    private fun checkAgyCoreUpdate(context: Context, force: Boolean) {
        val current = coreUpdateStateFor(ProviderRegistry.CORE_AGY)
        if (current.isChecking || current.isUpdating) return
        updateCoreUpdateState(ProviderRegistry.CORE_AGY) {
            it.copy(
                isChecking = true,
                installedVersion = CoreUpdateManager.getCurrentVersion(context),
                error = null
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = CoreUpdateDelegate.checkForCoreEngineUpdate(
                context, force, coreUpdateStateFor(ProviderRegistry.CORE_AGY)
            )
            if (result != null) {
                // Keep any in-flight update flags the check
                // snapshot predates.
                val latest = coreUpdateStateFor(ProviderRegistry.CORE_AGY)
                setCoreUpdateState(
                    ProviderRegistry.CORE_AGY,
                    result.copy(
                        isUpdating = latest.isUpdating,
                        updateProgress = latest.updateProgress
                    )
                )
            } else {
                // Throttled: nothing was checked.
                updateCoreUpdateState(ProviderRegistry.CORE_AGY) {
                    it.copy(isChecking = false)
                }
            }
        }
    }

    private fun checkCodexCoreUpdate(context: Context, force: Boolean) {
        if (!CodexInstaller.isInstalled(context)) return
        val current = coreUpdateStateFor(ProviderRegistry.CORE_CODEX)
        if (current.isChecking || current.isUpdating) return
        val now = System.currentTimeMillis()
        if (!force && current.lastCheckedTime > 0 &&
            now - current.lastCheckedTime < CORE_UPDATE_CHECK_INTERVAL_MS
        ) {
            return
        }
        updateCoreUpdateState(ProviderRegistry.CORE_CODEX) {
            it.copy(isChecking = true, installedVersion = CodexInstaller.getInstalledVersion(context))
        }
        viewModelScope.launch(Dispatchers.IO) {
            val installed = CodexInstaller.getInstalledVersion(context)
            val latest = CodexInstaller.fetchLatestRelease()
            if (latest == null) {
                // fetchLatestRelease already logged the failure.
                updateCoreUpdateState(ProviderRegistry.CORE_CODEX) {
                    it.copy(
                        isChecking = false,
                        installedVersion = installed,
                        isUpdateAvailable = false,
                        lastCheckedTime = System.currentTimeMillis(),
                        error = context.getString(R.string.core_update_error_network)
                    )
                }
                return@launch
            }
            val available = CodexInstaller.isNewerVersion(latest.version, installed)
            val line = if (available) {
                "Codex update check: ${latest.version} available (installed $installed)"
            } else {
                "Codex update check: $installed is current"
            }
            AppLogger.d("CoreUpdate", line)
            updateCoreUpdateState(ProviderRegistry.CORE_CODEX) {
                it.copy(
                    isChecking = false,
                    installedVersion = installed,
                    latestVersion = latest.version,
                    isUpdateAvailable = available,
                    lastCheckedTime = System.currentTimeMillis(),
                    error = null
                )
            }
        }
    }

    private fun checkClaudeCoreUpdate(context: Context, force: Boolean) {
        if (!ClaudeInstaller.isInstalled(context)) return
        val current = coreUpdateStateFor(ProviderRegistry.CORE_CLAUDE)
        if (current.isChecking || current.isUpdating) return
        val now = System.currentTimeMillis()
        if (!force && current.lastCheckedTime > 0 &&
            now - current.lastCheckedTime < CORE_UPDATE_CHECK_INTERVAL_MS
        ) {
            return
        }
        updateCoreUpdateState(ProviderRegistry.CORE_CLAUDE) {
            it.copy(isChecking = true, installedVersion = ClaudeInstaller.getInstalledVersion(context))
        }
        viewModelScope.launch(Dispatchers.IO) {
            val installed = ClaudeInstaller.getInstalledVersion(context)
            val installedAdapter = ClaudeInstaller.getInstalledAdapterVersion(context)
            val latest = ClaudeInstaller.fetchLatestVersions()
            if (latest.claude == null && latest.adapter == null) {
                // fetchLatestVersions already logged both failures.
                updateCoreUpdateState(ProviderRegistry.CORE_CLAUDE) {
                    it.copy(
                        isChecking = false,
                        installedVersion = installed,
                        installedAdapterVersion = installedAdapter,
                        isUpdateAvailable = false,
                        lastCheckedTime = System.currentTimeMillis(),
                        error = context.getString(R.string.core_update_error_network)
                    )
                }
                return@launch
            }
            val claudeAvailable = latest.claude != null &&
                ClaudeInstaller.isNewerVersion(latest.claude, installed)
            val adapterAvailable = latest.adapter != null &&
                ClaudeInstaller.isNewerVersion(latest.adapter, installedAdapter)
            val available = claudeAvailable || adapterAvailable
            val line = if (available) {
                "Claude update check: Claude ${latest.claude} / adapter " +
                    "${latest.adapter} available (installed $installed / $installedAdapter)"
            } else {
                "Claude update check: $installed / adapter $installedAdapter is current"
            }
            AppLogger.d("CoreUpdate", line)
            updateCoreUpdateState(ProviderRegistry.CORE_CLAUDE) {
                it.copy(
                    isChecking = false,
                    installedVersion = installed,
                    latestVersion = latest.claude,
                    installedAdapterVersion = installedAdapter,
                    latestAdapterVersion = latest.adapter,
                    isUpdateAvailable = available,
                    lastCheckedTime = System.currentTimeMillis(),
                    error = null
                )
            }
        }
    }

    // Runs the given core's update flow. Muse (and any unknown
    // core) is a no-op: direct-API has no core binary to update.
    fun applyCoreUpdate(context: Context, coreId: String) {
        when (coreId) {
            ProviderRegistry.CORE_AGY -> applyCoreEngineUpdate(context)
            ProviderRegistry.CORE_CODEX -> applyCodexCoreUpdate(context)
            ProviderRegistry.CORE_CLAUDE -> applyClaudeCoreUpdate(context)
            else -> AppLogger.d("CoreUpdate", "Update ignored for core $coreId: no core binary")
        }
    }

    fun applyCoreEngineUpdate(context: Context) {
        val state = coreUpdateStateFor(ProviderRegistry.CORE_AGY)
        if (state.isUpdating) return
        val latestVer = state.latestVersion ?: return
        if (state.downloadUrl.isNullOrBlank()) return
        updateCoreUpdateState(ProviderRegistry.CORE_AGY) {
            it.copy(isUpdating = true, updateProgress = 0f, error = null)
        }

        val initialLines = listOf(
            TerminalLine(text = "$ " + context.getString(R.string.core_update_cmd_title), isCommand = true),
            TerminalLine(text = context.getString(R.string.core_update_checking))
        )
        customizationInstallerDelegate.setActiveInstallProgressDirect(CustomizationInstallProgress(
            title = context.getString(R.string.core_update_dialog_title),
            command = "agy-upgrade core ($latestVer)",
            lines = initialLines,
            isRunning = true
        ))

        viewModelScope.launch(Dispatchers.IO) {
            val outputLines = mutableListOf<TerminalLine>().apply { addAll(initialLines) }
            CoreUpdateDelegate.applyCoreEngineUpdate(
                context = context,
                state = state,
                onOutputLine = { line ->
                    synchronized(outputLines) { outputLines.add(line) }
                    customizationInstallerDelegate.setActiveInstallProgressDirect(activeInstallProgress.value?.copy(
                        lines = outputLines.toList()
                    ))
                },
                onSuccess = { newVer ->
                    updateCoreUpdateState(ProviderRegistry.CORE_AGY) {
                        it.copy(
                            installedVersion = newVer,
                            isUpdateAvailable = false,
                            latestVersion = newVer,
                            isUpdating = false,
                            updateProgress = 1f,
                            error = null
                        )
                    }
                    customizationInstallerDelegate.setActiveInstallProgressDirect(activeInstallProgress.value?.copy(
                        lines = outputLines.toList(),
                        isRunning = false,
                        isSuccess = true
                    ))
                    if (engineStatus.value.isRunning) {
                        restartCoreService(context)
                    }
                },
                onError = { err ->
                    updateCoreUpdateState(ProviderRegistry.CORE_AGY) {
                        it.copy(isUpdating = false, updateProgress = 0f, error = err)
                    }
                    customizationInstallerDelegate.setActiveInstallProgressDirect(activeInstallProgress.value?.copy(
                        lines = outputLines.toList(),
                        isRunning = false,
                        isSuccess = false
                    ))
                }
            )
        }
    }


    private fun applyCodexCoreUpdate(context: Context) {
        val state = coreUpdateStateFor(ProviderRegistry.CORE_CODEX)
        if (state.isUpdating || codexInstallState.value is CodexInstaller.InstallState.Installing) {
            return
        }
        if (!CodexInstaller.isInstalled(context)) return
        updateCoreUpdateState(ProviderRegistry.CORE_CODEX) {
            it.copy(isUpdating = true, updateProgress = 0f, error = null)
        }
        viewModelScope.launch(Dispatchers.IO) {
            // Re-fetch at apply time: the download URL and digest
            // must be the release's current ones, and a release
            // that vanished since the check fails closed here.
            val latest = CodexInstaller.fetchLatestRelease()
            if (latest == null) {
                AppLogger.e("CoreUpdate", "Codex update failed: latest release unreadable at apply time")
                updateCoreUpdateState(ProviderRegistry.CORE_CODEX) {
                    it.copy(
                        isUpdating = false,
                        updateProgress = 0f,
                        error = context.getString(R.string.codex_update_failed)
                    )
                }
                return@launch
            }
            val result = CodexInstaller.update(context, latest) { progress ->
                updateCoreUpdateState(ProviderRegistry.CORE_CODEX) {
                    it.copy(updateProgress = progress)
                }
            }
            result.onSuccess { version ->
                AppLogger.d("CoreUpdate", "Codex update finished: $version installed")
                mutableCodexInstallState.value = CodexInstaller.InstallState.Installed(version)
                updateCoreUpdateState(ProviderRegistry.CORE_CODEX) {
                    it.copy(
                        installedVersion = version,
                        latestVersion = version,
                        isUpdateAvailable = false,
                        isUpdating = false,
                        updateProgress = 1f,
                        error = null
                    )
                }
            }.onFailure { failure ->
                AppLogger.e("CoreUpdate", "Codex update failed: ${failure.message}")
                updateCoreUpdateState(ProviderRegistry.CORE_CODEX) {
                    it.copy(
                        isUpdating = false,
                        updateProgress = 0f,
                        error = context.getString(R.string.codex_update_failed)
                    )
                }
            }
        }
    }

    private fun applyClaudeCoreUpdate(context: Context) {
        val state = coreUpdateStateFor(ProviderRegistry.CORE_CLAUDE)
        if (state.isUpdating || claudeInstallState.value is ClaudeInstaller.InstallState.Installing) {
            return
        }
        if (!ClaudeInstaller.isInstalled(context)) return
        updateCoreUpdateState(ProviderRegistry.CORE_CLAUDE) {
            it.copy(isUpdating = true, updateProgress = 0f, error = null)
        }
        viewModelScope.launch(Dispatchers.IO) {
            // Re-fetch at apply time so the pair that installs is
            // the current latest pair, hash-verified by the
            // installer as on first install.
            val latest = ClaudeInstaller.fetchLatestVersions()
            if (latest.claude == null && latest.adapter == null) {
                AppLogger.e("CoreUpdate", "Claude update failed: latest versions unreadable at apply time")
                updateCoreUpdateState(ProviderRegistry.CORE_CLAUDE) {
                    it.copy(
                        isUpdating = false,
                        updateProgress = 0f,
                        error = context.getString(R.string.claude_update_failed)
                    )
                }
                return@launch
            }
            val result = ClaudeInstaller.update(context, latest) { progress ->
                updateCoreUpdateState(ProviderRegistry.CORE_CLAUDE) {
                    it.copy(updateProgress = progress)
                }
            }
            result.onSuccess { version ->
                val installedAdapter = ClaudeInstaller.getInstalledAdapterVersion(context)
                AppLogger.d(
                    "CoreUpdate",
                    "Claude update finished: $version installed, adapter $installedAdapter"
                )
                mutableClaudeInstallState.value = ClaudeInstaller.InstallState.Installed(version)
                // The adapter half may still lag if its download
                // failed non-fatally; only clear the flag when
                // neither half is behind the latest just fetched.
                val stillAvailable =
                    (latest.claude != null &&
                        ClaudeInstaller.isNewerVersion(latest.claude, version)) ||
                        (latest.adapter != null &&
                            ClaudeInstaller.isNewerVersion(latest.adapter, installedAdapter))
                updateCoreUpdateState(ProviderRegistry.CORE_CLAUDE) {
                    it.copy(
                        installedVersion = version,
                        latestVersion = latest.claude ?: it.latestVersion,
                        installedAdapterVersion = installedAdapter,
                        latestAdapterVersion = latest.adapter ?: it.latestAdapterVersion,
                        isUpdateAvailable = stillAvailable,
                        isUpdating = false,
                        updateProgress = 1f,
                        error = null
                    )
                }
            }.onFailure { failure ->
                AppLogger.e("CoreUpdate", "Claude update failed: ${failure.message}")
                updateCoreUpdateState(ProviderRegistry.CORE_CLAUDE) {
                    it.copy(
                        isUpdating = false,
                        updateProgress = 0f,
                        error = context.getString(R.string.claude_update_failed)
                    )
                }
            }
        }
    }


    fun bootEngine(context: Context, onReady: () -> Unit) {
        viewModelScope.launch {
            mutableIsBooting.value = true
            mutableBootError.value = null
            mutableSetupProgress.value = 0.05f
            loadPreferences(context)

            mutableBootStatusText.value = context.getString(R.string.splash_status_checking_bootstrap)
            addLog("Boot", "Checking Linux userspace installation...")

            val installOk = BootstrapInstaller.installIfNeeded(context) { step, progress ->
                mutableBootStatusText.value = step
                mutableSetupProgress.value = progress
                addLog("Setup", step)
            }

            if (!installOk) {
                val detail = BootstrapInstaller.lastStackTrace
                    ?: BootstrapInstaller.lastError
                    ?: context.getString(R.string.splash_error_bootstrap_extract_detail)
                mutableBootError.value = BootstrapInstaller.lastError ?: context.getString(R.string.splash_error_bootstrap_extract)
                mutableBootErrorDetail.value = detail
                addLog("Boot", "Bootstrap installation failed: $detail", isError = true)
                mutableIsBooting.value = false
                return@launch
            }

            mutableSetupProgress.value = 0.90f
            mutableBootStatusText.value = context.getString(R.string.splash_status_starting_core_service)
            addLog("Boot", "Launching CoreServerService (port 45158 & 45161)...")
            startCoreService(context)

            delay(1000)
            mutableSetupProgress.value = 1.0f
            mutableBootStatusText.value = context.getString(R.string.splash_status_ready)
            addLog("Boot", "Antigravity ready")
            mutableIsBooting.value = false
            onReady()
        }
    }

    fun startCoreService(context: Context) {
        CoreServerService.startService(context)
        mutableEngineStatus.update { it.copy(isRunning = true) }
        addLog("Engine", "Core Server started")
    }

    fun stopCoreService(context: Context) {
        CoreServerService.stopService(context)
        mutableEngineStatus.update { it.copy(isRunning = false) }
        addLog("Engine", "Core Server stopped")
    }

    fun restartCoreService(context: Context) {
        viewModelScope.launch {
            addLog("Engine", "Restarting Core Server...")
            stopCoreService(context)
            delay(500)
            startCoreService(context)
        }
    }

    fun addLog(tag: String, message: String, isError: Boolean = false) {
        AppLogger.log(tag, message, isError)
    }

    fun clearLogs() {
        mutableExecutionLogs.value = emptyList()
    }

    fun copyLogsToClipboard(context: Context) {
        val logs = mutableExecutionLogs.value
        val logText = if (logs.isEmpty()) {
            context.getString(R.string.settings_logs_empty)
        } else {
            logs.joinToString("\n") { "[${it.formattedTime}] [${it.tag}] ${it.message}" }
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("Terminal Logs", logText)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(context, context.getString(R.string.splash_logs_copied), Toast.LENGTH_SHORT).show()
    }

    fun exportLogsToFile(context: Context) {
        viewModelScope.launch {
            try {
                val logs = mutableExecutionLogs.value
                val logDir = File(context.filesDir, "logs").apply { mkdirs() }
                val logFile = File(logDir, "execution_${System.currentTimeMillis()}.log")
                val logText = logs.joinToString("\n") { "[${it.formattedTime}] [${it.tag}] ${it.message}" }
                logFile.writeText(logText, Charsets.UTF_8)
                Toast.makeText(context, context.getString(R.string.vm_logs_exported, logFile.name), Toast.LENGTH_SHORT).show()
                addLog("Log", "Exported logs to ${logFile.absolutePath}")
            } catch (e: Exception) {
                addLog("Log", "Failed to export logs: ${e.message}", isError = true)
            }
        }
    }

    fun addAttachment(context: Context, uri: Uri): Boolean {
        if (mutableAttachedFiles.value.size >= 5) {
            return false
        }
        // The resolver query + file copy run on Dispatchers.IO: the picker
        // callback runs on the main thread and the copied file can be
        // arbitrarily large. The attachment appears in the list once the
        // copy finishes; `true` here means "accepted for copying".
        viewModelScope.launch(Dispatchers.IO) {
            try {
                var name = "file_${System.currentTimeMillis()}"
                var size = 0L
                val cursor = context.contentResolver.query(uri, null, null, null, null)
                cursor?.use {
                    if (it.moveToFirst()) {
                        val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIndex != -1) name = it.getString(nameIndex)
                        if (sizeIndex != -1) size = it.getLong(sizeIndex)
                    }
                }
                val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"

                val uploadsDir = File(context.filesDir, "uploads").apply { mkdirs() }
                uploadsDir.setReadable(true, false)
                uploadsDir.setExecutable(true, false)
                try { android.system.Os.chmod(uploadsDir.absolutePath, 493) } catch (e: Exception) {}

                val safeName = name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val targetFile = File(uploadsDir, "${System.currentTimeMillis()}_$safeName")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    targetFile.outputStream().use { output -> input.copyTo(output) }
                }
                targetFile.setReadable(true, false)
                try { android.system.Os.chmod(targetFile.absolutePath, 420) } catch (e: Exception) {}

                val file = AttachedFile(
                    id = UUID.randomUUID().toString(),
                    uri = uri,
                    name = name,
                    sizeBytes = if (size > 0L) size else targetFile.length(),
                    mimeType = mimeType,
                    localPath = targetFile.absolutePath
                )
                mutableAttachedFiles.update { if (it.size < 5) it + file else it }
                addLog("Chat", "Attached file: $name (${file.formattedSize})")
            } catch (e: Exception) {
                addLog("Chat", "Error attaching file: ${e.message}", isError = true)
            }
        }
        return true
    }

    fun removeAttachment(file: AttachedFile) {
        file.localPath?.let { path ->
            runCatching {
                val f = File(path)
                if (f.exists() && f.parentFile?.name == "uploads") {
                    f.delete()
                }
            }
        }
        mutableAttachedFiles.update { it.filter { item -> item.id != file.id } }
    }

    fun showModelSelector() {
        mutableShowModelSelector.value = true
    }

    fun dismissModelSelector() {
        mutableShowModelSelector.value = false
    }

    fun queueMessage(content: String, attachments: List<AttachedFile> = emptyList()): Boolean {
        if (content.isBlank() && attachments.isEmpty()) return false
        val originId = activeConversationId.value
        if (mutableQueuedMessages.value.size >= MAX_QUEUED_MESSAGES) {
            // Bounded queue: drop the oldest item and say so in the log
            // instead of growing without limit. The queue is intentionally
            // not persisted: queued attachments reference temporary upload
            // files that may not survive a process death.
            val oldest = mutableQueuedMessages.value.firstOrNull()
            if (oldest != null) {
                removeQueuedMessage(oldest.id)
                addLog("Chat", "Queued message dropped: queue is full (max $MAX_QUEUED_MESSAGES)")
            }
        }
        val item = QueuedMessage(
            content = content.trim(),
            attachments = attachments
        )
        mutableQueuedMessages.update { it + item }
        if (originId != null) {
            queuedMessageConversations[item.id] = originId
        }
        return true
    }

    private fun dropQueuedMessagesForConversation(convId: String) {
        val ids = queuedMessageConversations.filterValues { it == convId }.keys.toList()
        if (ids.isEmpty()) return
        ids.forEach { queuedMessageConversations.remove(it) }
        mutableQueuedMessages.update { list -> list.filter { it.id !in ids } }
    }

    fun addRunningTask(name: String, command: String): RunningTask {
        val task = RunningTask(name = name, command = command)
        mutableRunningTasks.update { it + task }
        return task
    }

    fun removeRunningTask(id: String) {
        mutableRunningTasks.update { list -> list.filter { it.id != id } }
    }

    fun stopRunningTask(id: String) {
        removeRunningTask(id)
        if (mutableRunningTasks.value.isEmpty()) {
            stopAiExecution()
        }
    }

    fun addRunningSubagent(subagent: RunningSubagent) {
        mutableRunningSubagents.update { list ->
            val idx = list.indexOfFirst { it.id == subagent.id || (it.conversationId != null && it.conversationId == subagent.conversationId) }
            if (idx >= 0) {
                list.toMutableList().apply { set(idx, subagent) }
            } else {
                list + subagent
            }
        }
    }

    fun completeSubagent(convIdOrId: String) {
        mutableRunningSubagents.update { list ->
            list.map { if (it.conversationId == convIdOrId || it.id == convIdOrId) it.copy(isRunning = false) else it }
        }
    }

    fun removeRunningSubagent(id: String) {
        mutableRunningSubagents.update { list -> list.filter { it.id != id && it.conversationId != id } }
    }

    fun stopSubagent(id: String) {
        removeRunningSubagent(id)
    }

    suspend fun loadSubagentMessages(context: Context, convId: String?): List<ChatMessage> = withContext(Dispatchers.IO) {
        if (convId.isNullOrBlank()) return@withContext emptyList()
        val persisted = ConversationPersistence.loadMessagesForConversation(context, convId)
        if (persisted.isNotEmpty()) return@withContext persisted
        TranscriptTurnParser.parseTranscriptToMessages(context, convId)
    }

    fun openSubagentAsActiveConversation(context: Context, subagent: RunningSubagent) {
        // History read/write plus the conversation load below do disk I/O;
        // the call site is a UI click handler, so move it off the main thread.
        viewModelScope.launch(Dispatchers.IO) {
            val convId = subagent.conversationId ?: subagent.id
            val title = subagent.role.ifEmpty { subagent.typeName.ifEmpty { context.getString(R.string.subagent_default_title) } }
            val summary = ConversationSummary(
                id = convId,
                title = title,
                timestamp = System.currentTimeMillis(),
                messageCount = 1,
                isPinned = false,
                projectPath = workspacePath.value
            )
            val history = ConversationPersistence.loadConversationHistory(context)
            if (history.none { it.id == convId }) {
                ConversationPersistence.saveConversationHistory(context, listOf(summary) + history)
            }
            loadConversation(context, summary)
        }
    }

    fun loadDaemonTasks(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val tasks = mutableListOf<DaemonTask>()
            val candidates = listOf(
                File(context.filesDir, ".gemini/antigravity-app/daemon/tasks.json"),
                File(context.filesDir, "home/.gemini/antigravity-app/daemon/tasks.json")
            )
            for (file in candidates) {
                if (file.exists() && file.isFile) {
                    try {
                        val text = file.readText()
                        val array = org.json.JSONArray(text)
                        for (i in 0 until array.length()) {
                            val obj = array.getJSONObject(i)
                            tasks.add(
                                DaemonTask(
                                    id = obj.optString("id", "task_$i"),
                                    name = obj.optString("name", obj.optString("id", "Task")),
                                    command = obj.optString("command", obj.optString("prompt", "")),
                                    triggerType = obj.optString("trigger_type", "interval"),
                                    intervalSec = obj.optInt("interval", 0),
                                    cron = obj.optString("cron", ""),
                                    enabled = obj.optBoolean("enabled", true),
                                    lastStatus = obj.optString("last_status", "idle")
                                )
                            )
                        }
                        break
                    } catch (e: Exception) {

                    }
                }
            }
            mutableDaemonTasks.value = tasks
        }
    }

    fun removeQueuedMessage(id: String) {
        queuedMessageConversations.remove(id)
        mutableQueuedMessages.update { list -> list.filter { it.id != id } }
    }

    fun editQueuedMessage(id: String): QueuedMessage? {
        val item = mutableQueuedMessages.value.find { it.id == id } ?: return null
        removeQueuedMessage(id)
        return item
    }

    fun processQueuedMessageNow(context: Context, id: String) {
        val item = mutableQueuedMessages.value.find { it.id == id } ?: return
        val originId = queuedMessageConversations[item.id]
        removeQueuedMessage(id)
        if (mutableIsExecuting.value) {
            stopAiExecution()
        }
        if (originId != null && !switchToConversation(context, originId)) return
        sendMessage(context, item.content, item.attachments)
    }

    fun processNextQueuedMessage(context: Context) {
        if (mutableIsExecuting.value) return
        val next = mutableQueuedMessages.value.firstOrNull() ?: return
        val originId = queuedMessageConversations[next.id]
        // Never start a second turn in a conversation that is already running.
        if (originId != null && executingConversations[originId] == true) return
        removeQueuedMessage(next.id)
        if (originId != null && !switchToConversation(context, originId)) return
        sendMessage(context, next.content, next.attachments)
    }

    /**
     * A queued message belongs to the conversation it was queued from, not
     * to whichever conversation is on screen when the turn ends. Switches
     * to the origin conversation; returns false (message dropped) when the
     * origin conversation no longer exists.
     */
    private fun switchToConversation(context: Context, convId: String): Boolean {
        if (convId == activeConversationId.value) return true
        val summary = conversationHistory.value.firstOrNull { it.id == convId } ?: run {
            addLog("Chat", "Queued message dropped: its conversation no longer exists")
            return false
        }
        loadConversation(context, summary)
        return true
    }

    fun getWorkspaceFiles(query: String = ""): List<String> {
        val rootPath = workspacePath.value
        val rootDir = if (!rootPath.isNullOrEmpty()) File(rootPath) else null
        val result = mutableListOf<String>()

        if (rootDir != null && rootDir.exists() && rootDir.isDirectory) {
            try {
                fun scan(dir: File, depth: Int) {
                    if (depth > 4 || result.size > 50) return
                    dir.listFiles()?.forEach { file ->
                        if (file.name.startsWith(".") || file.name == "build" || file.name == "node_modules" || file.name == ".git") return@forEach
                        val relPath = file.relativeTo(rootDir).path
                        if (query.isBlank() || relPath.contains(query, ignoreCase = true) || file.name.contains(query, ignoreCase = true)) {
                            result.add(relPath)
                        }
                        if (file.isDirectory) scan(file, depth + 1)
                    }
                }
                scan(rootDir, 0)
            } catch (e: Exception) {}
        }
        if (result.isEmpty()) {
            listOf("README.md", "build.gradle.kts", "AndroidManifest.xml", "settings.gradle.kts", "package.json").forEach {
                if (query.isBlank() || it.contains(query, ignoreCase = true)) result.add(it)
            }
        }
        return result.take(15)
    }

    private val mutableSlashActions = MutableStateFlow<List<SlashAction>>(SYSTEM_SLASH_COMMANDS)
    val slashActions: StateFlow<List<SlashAction>> = mutableSlashActions.asStateFlow()
    private var slashRefreshJob: Job? = null

    fun refreshCliSlashCommands(context: Context) {
        // The slash menu is agy CLI commands plus agy skills and
        // workflows; no other core backs it (Phase 5).
        if (!ProviderRegistry.hasCurrentCapability(context, CoreCapability.SLASH_COMMANDS)) return
        if (slashRefreshJob?.isActive == true) return
        slashRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            try {

                val skills = getInstalledSkills(context).map {
                    SlashAction(
                        cmd = it.name.lowercase().trimStart('/'),
                        descText = it.description.ifBlank { null },
                        category = if (it.isBuiltIn) context.getString(R.string.slash_category_builtin_skill) else context.getString(R.string.slash_category_skill)
                    )
                }

                val workflows = getDiscoveredWorkflows(context)

                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val cached = loadCachedSlashCommands(prefs)
                val cachedVersion = prefs.getString(KEY_CLI_SLASH_VERSION, null)

                var cliCommands = cached
                if (!EngineExecutor.isAgyRunning() && !mutableIsExecuting.value) {
                    val version = runAgyCapture(context, listOf("--version"), 10_000L)
                        ?.second?.lines()?.firstOrNull { it.isNotBlank() }?.trim()

                    if (version != null && (version != cachedVersion || cached.isEmpty())) {
                        val help = runAgyCapture(context, listOf("--help"), 15_000L)
                        val parsed = help?.second?.let { SlashCommandParser.parse(it) } ?: emptyList()
                        if (parsed.isNotEmpty()) {
                            saveCachedSlashCommands(prefs, parsed, version)
                            cliCommands = parsed
                        }
                    }
                }

                val allActions = mergeDynamicSlashActions(
                    systemCommands = SYSTEM_SLASH_COMMANDS,
                    cliCommands = cliCommands,
                    skills = skills,
                    workflows = workflows
                )

                mutableSlashActions.value = allActions
                addLog("Slash", "Loaded dynamic slash menu (${allActions.size} actions: ${skills.size} skills, ${workflows.size} workflows, ${cliCommands.size} CLI)")
            } catch (e: Exception) {
                try {
                    val fallbackSkills = getInstalledSkills(context).map {
                        SlashAction(it.name.lowercase().trimStart('/'), it.description.ifBlank { null }, context.getString(R.string.slash_category_skill))
                    }
                    mutableSlashActions.value = mergeDynamicSlashActions(
                        systemCommands = SYSTEM_SLASH_COMMANDS,
                        cliCommands = emptyList(),
                        skills = fallbackSkills,
                        workflows = emptyList()
                    )
                } catch (e: Exception) {}
                addLog("Slash", "Failed to load slash menu: ${e.message}", isError = true)
            }
        }
    }

    private fun getDiscoveredWorkflows(context: Context): List<SlashAction> {
        val list = mutableListOf<SlashAction>()
        val seen = mutableSetOf<String>()
        val configDir = getGeminiConfigDir(context)
        val dirs = mutableListOf(
            File(configDir, "workflows"),
            File(context.filesDir, ".gemini/config/workflows"),
            File(context.filesDir, "home/.gemini/config/workflows")
        )
        val wsPath = workspacePath.value
        if (!wsPath.isNullOrBlank()) {
            val wsDir = File(wsPath)
            dirs.add(File(wsDir, ".gemini/workflows"))
            dirs.add(File(wsDir, ".agents/workflows"))
            dirs.add(File(wsDir, ".agent/workflows"))
            dirs.add(File(wsDir, "workflows"))
        }
        for (dir in dirs) {
            if (dir.isDirectory) {
                dir.listFiles()?.filter { it.isFile && (it.extension == "md" || it.extension == "prompt" || it.extension == "yaml") }?.forEach { f ->
                    val name = f.nameWithoutExtension.lowercase()
                    if (!seen.contains(name)) {
                        seen.add(name)
                        var desc = context.getString(R.string.slash_workflow_from, f.name)
                        try {
                            val firstLine = f.readLines().firstOrNull { it.isNotBlank() && !it.startsWith("---") && !it.startsWith("#") }
                            if (!firstLine.isNullOrBlank()) desc = firstLine.trim()
                        } catch (e: Exception) {}
                        list.add(SlashAction(name, desc, context.getString(R.string.slash_category_workflow)))
                    }
                }
            }
        }
        return list
    }

    private suspend fun runAgyCapture(
        context: Context,
        args: List<String>,
        timeoutMs: Long,
    ): Pair<Int, String>? {
        val sb = StringBuilder()
        val wsDir = run {
            val currentWorkspace = workspacePath.value
            val dir = if (!currentWorkspace.isNullOrBlank()) File(currentWorkspace) else null
            if (dir != null && dir.exists() && dir.isDirectory) dir else null
        }
        val exit = withTimeoutOrNull(timeoutMs) {
            EngineExecutor.executeAgy(context, args, workingDir = wsDir) { line, isErr ->
                sb.appendLine(line)
            }
        } ?: return null
        if (exit != 0) return null
        return exit to sb.toString()
    }

    private fun loadCachedSlashCommands(
        prefs: SharedPreferences,
    ): List<CliSlashCommand> {
        val raw = prefs.getString(KEY_CLI_SLASH_COMMANDS, null) ?: return emptyList()
        val out = ArrayList<CliSlashCommand>()
        for (line in raw.lines()) {
            if (line.isBlank()) continue
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            out.add(CliSlashCommand(line.substring(0, tab), line.substring(tab + 1)))
        }
        return out
    }

    private fun saveCachedSlashCommands(
        prefs: SharedPreferences,
        commands: List<CliSlashCommand>,
        version: String?,
    ) {
        val text = commands.joinToString("\n") { cmd ->
            val desc = cmd.description.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
            "${cmd.cmd}\t$desc"
        }
        prefs.edit()
            .putString(KEY_CLI_SLASH_COMMANDS, text)
            .putString(KEY_CLI_SLASH_VERSION, version)
            .putLong(KEY_CLI_SLASH_FETCHED_AT, System.currentTimeMillis())
            .apply()
    }

    fun sendMessage(context: Context, content: String, attachments: List<AttachedFile> = emptyList()) {
        val currentAttachments = if (attachments.isNotEmpty()) attachments else mutableAttachedFiles.value
        if (content.isBlank() && currentAttachments.isEmpty()) return

        if (content.trim().equals("/clear", ignoreCase = true)) {
            val convId = activeConversationId.value
            mutableChatMessages.value = emptyList()
            if (convId != null) {
                // A real clear: stop any running turn first, then drop the
                // live messages, the CLI session mapping, and this
                // conversation's queued messages. Otherwise the next turn
                // resurrects the cleared messages from the live map and the
                // old CLI session keeps feeding them back as context.
                cancelConversationExecution(convId)
                removePersistedCliSessionMapping(convId)
                removePersistedCodexSessionMapping(convId)
                removePersistedClaudeSessionMapping(convId)
                dropQueuedMessagesForConversation(convId)
                saveMessagesForConversation(context, convId, emptyList())
                conversationManagerDelegate.updateConversationHistoryDirect { list ->
                    list.map { if (it.id == convId) it.copy(messageCount = 0) else it }
                }
                saveConversationHistory(context)
            }
            return
        }

        if (mutableIsExecuting.value) {
            if (queuedMessagesMode.value.equals("Send Immediately", ignoreCase = true)) {
                stopAiExecution()
            } else {
                queueMessage(content, currentAttachments)
                mutableAttachedFiles.value = emptyList()
                return
            }
        }

        var convId = activeConversationId.value
        val isFirstMessage = (convId == null || mutableChatMessages.value.isEmpty())
        if (convId == null) {
            convId = UUID.randomUUID().toString()
            conversationManagerDelegate.setActiveConversationIdDirect(convId)
        }

        var autoTitleSeed: String? = null
        if (conversationTitle.value == "New Conversation" || conversationTitle.value.isBlank()) {
            val titleCandidate = ConversationTitleGenerator.buildImmediateFallbackTitle(
                userPrompt = content,
                attachmentName = currentAttachments.firstOrNull()?.name
            )
            if (titleCandidate.isNotBlank() && titleCandidate != "New Conversation") {
                conversationManagerDelegate.setConversationTitleDirect(titleCandidate)
                if (isFirstMessage) {
                    autoTitleSeed = titleCandidate
                }
            }
        }

        val effectiveContent = if (content.isBlank() && currentAttachments.isNotEmpty()) {
            context.getString(R.string.chat_attached_files_prompt)
        } else {
            content
        }

        val userMessage = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = MessageRole.USER,
            content = effectiveContent,
            attachments = currentAttachments,
            provider = ProviderRegistry.currentProviderId(context),
            modelId = selectedModelCliId.value
        )
        val updatedMessages = mutableChatMessages.value + userMessage
        mutableChatMessages.value = updatedMessages
        mutableAttachedFiles.value = emptyList()

        val currentSummary = ConversationSummary(
            id = convId,
            title = conversationTitle.value,
            timestamp = System.currentTimeMillis(),
            messageCount = updatedMessages.size,
            isPinned = isConversationPinned.value,
            projectPath = workspacePath.value
        )
        conversationManagerDelegate.updateConversationHistoryDirect { list ->
            listOf(currentSummary) + list.filter { it.id != convId }
        }
        saveConversationHistory(context)
        saveMessagesForConversation(context, convId, updatedMessages)
        saveLastActiveConversationId(context, convId)

        val isShellCommand = content.startsWith("!") || content.startsWith("$ ")
        addLog("Chat", "User prompt: ${effectiveContent.take(150)}")
        // Capability gate (Phase 5): shell commands run in the app
        // userspace, which a chat-only core does not have. Refuse
        // with a clean error instead of executing under a core
        // whose UI shows no terminal.
        if (isShellCommand && !ProviderRegistry.hasCurrentCapability(context, CoreCapability.SHELL_COMMANDS)) {
            appendAssistantError(context, convId, context.getString(R.string.chat_shell_not_supported))
            return
        }
        // Attachments are staged only on the agy turn path; every
        // other core would silently drop them. Refuse up front
        // (Muse keeps its own wording below via the same check:
        // it has no ATTACHMENTS capability either).
        if (!isShellCommand && currentAttachments.isNotEmpty() &&
            !ProviderRegistry.hasCurrentCapability(context, CoreCapability.ATTACHMENTS)
        ) {
            appendAssistantError(
                context, convId,
                context.getString(
                    if (AuthModeStore.isMuseCore(context)) R.string.muse_attachments_not_supported
                    else R.string.chat_attachments_not_supported
                )
            )
            return
        }
        // Muse only: the readiness check is the Muse key, not the
        // Google token or the Gemini key. Without a Muse key the
        // turn cannot start; the account page is opened so the user
        // can add one.
        if (!isShellCommand && AuthModeStore.isMuseCore(context) && !AuthModeStore.hasMuseApiKey(context)) {
            requestOpenApiKeySettings()
            appendAssistantError(context, convId, context.getString(R.string.muse_api_key_required_error))
            return
        }
        // Codex only: the readiness check is the Codex key, not the
        // Google token or the Gemini key. Without a Codex key the
        // turn cannot start; the account page is opened so the user
        // can add one.
        if (!isShellCommand && AuthModeStore.isCodexCore(context) && !AuthModeStore.hasCodexApiKey(context)) {
            requestOpenApiKeySettings()
            appendAssistantError(context, convId, context.getString(R.string.codex_api_key_required_error))
            return
        }
        // Claude only: the readiness check is the Claude key, not
        // the Google token or the Gemini key. Without a Claude key
        // the turn cannot start; the account page is opened so the
        // user can add one.
        if (!isShellCommand && AuthModeStore.isClaudeCore(context) && !AuthModeStore.hasClaudeApiKey(context)) {
            requestOpenApiKeySettings()
            appendAssistantError(context, convId, context.getString(R.string.claude_api_key_required_error))
            return
        }
        // The generic OAuth/Gemini readiness check exempts every
        // non-agy core: Muse, Codex, and Claude each checked their
        // own key above. (The Muse exemption was missing — a
        // Muse-only user without an OAuth token or Gemini key hit
        // the Google sign-in dialog here.)
        if (!isShellCommand && !AuthModeStore.isMuseCore(context) && !AuthModeStore.isCodexCore(context) && !AuthModeStore.isClaudeCore(context) && !OAuthManager.hasToken(context) && !AuthModeStore.isGeminiKeyReady(context)) {
            val keyMode = AuthModeStore.isGeminiKeyMode(context)
            if (keyMode) {
                requestOpenApiKeySettings()
            } else {
                authDelegate.showGoogleSignInDialog()
            }
            val assistantMsg = ChatMessage(
                id = UUID.randomUUID().toString(),
                role = MessageRole.ASSISTANT,
                content = context.getString(if (keyMode) R.string.chat_api_key_required_error else R.string.chat_auth_required_error),
                status = MessageStatus.SENT,
                thinking = null,
                provider = ProviderRegistry.currentProviderId(context),
                modelId = selectedModelCliId.value
            )
            val finalMessages = updatedMessages + assistantMsg
            mutableChatMessages.value = finalMessages
            conversationManagerDelegate.updateConversationHistoryDirect { list ->
                list.map { if (it.id == convId) it.copy(messageCount = finalMessages.size) else it }
            }
            saveConversationHistory(context)
            saveMessagesForConversation(context, convId, finalMessages)
            return
        }

        if (!isShellCommand && AuthModeStore.isGeminiKeyMode(context)) {
            // Probe entries are keyed by the base Gemini API ID: the
            // probe calls generateContent with the base ID, and quota
            // is per base model. The selection may hold an effort
            // variant ID (the exact ACP ID), so every probe lookup
            // below maps it back to its base first.
            val selectedId = selectedModelCliId.value?.let { AgyModelsService.baseIdOf(it) }
            if (selectedId != null) {
                val cachedEntry = GeminiModelProbeService.getEntry(context, selectedId)
                if (cachedEntry?.verdict == ModelChatVerdict.NOT_CHAT) {
                    blockSendForUnusableModel(context, convId)
                    return
                }
                val retryDue = cachedEntry != null && cachedEntry.isRetryDue(System.currentTimeMillis())
                if (cachedEntry?.httpCode == 429 && !retryDue) {
                    blockSendForQuotaLimit(context, convId, selectedId, cachedEntry)
                    return
                }
                if (cachedEntry == null || cachedEntry.verdict == ModelChatVerdict.UNKNOWN || retryDue) {
                    val turnConvId = convId
                    viewModelScope.launch {
                        val freshEntry = GeminiModelProbeService.probeModel(context, selectedId)
                        if (freshEntry.verdict == ModelChatVerdict.NOT_CHAT) {
                            blockSendForUnusableModel(context, turnConvId)
                        } else if (freshEntry.httpCode == 429) {
                            blockSendForQuotaLimit(context, turnConvId, selectedId, freshEntry)
                        } else if (mutableIsExecuting.value) {
                            queueMessage(content, currentAttachments)
                        } else {
                            executeAiTurn(context, effectiveContent, turnConvId, currentAttachments, autoTitleSeed)
                        }
                    }
                    return
                }
            }
        }

        if (!isShellCommand && AuthModeStore.isMuseCore(context)) {
            // Probe entries are keyed by the base Muse API ID: the
            // probe calls the Responses API with the base ID, and
            // quota is per base model. The selection may hold an
            // effort variant ID (the exact picker ID), so every
            // probe lookup below maps it back to its base first.
            val selectedId = selectedModelCliId.value?.let { AgyModelsService.baseIdOf(it) }
            if (selectedId != null) {
                val cachedEntry = MuseModelProbeService.getEntry(context, selectedId)
                if (cachedEntry?.verdict == ModelChatVerdict.NOT_CHAT) {
                    blockSendForUnusableModel(context, convId)
                    return
                }
                val retryDue = cachedEntry != null && cachedEntry.isRetryDue(System.currentTimeMillis())
                if (cachedEntry?.httpCode == 429 && !retryDue) {
                    blockSendForQuotaLimit(context, convId, selectedId, cachedEntry)
                    return
                }
                if (cachedEntry == null || cachedEntry.verdict == ModelChatVerdict.UNKNOWN || retryDue) {
                    val turnConvId = convId
                    viewModelScope.launch {
                        val freshEntry = MuseModelProbeService.probeModel(context, selectedId)
                        if (freshEntry.verdict == ModelChatVerdict.NOT_CHAT) {
                            blockSendForUnusableModel(context, turnConvId)
                        } else if (freshEntry.httpCode == 429) {
                            blockSendForQuotaLimit(context, turnConvId, selectedId, freshEntry)
                        } else if (mutableIsExecuting.value) {
                            queueMessage(content, currentAttachments)
                        } else {
                            executeAiTurn(context, effectiveContent, turnConvId, currentAttachments, autoTitleSeed)
                        }
                    }
                    return
                }
            }
        }

        // Codex only: the catalog carries the exact model IDs the
        // exec path accepts (OpenAI base IDs or OpenRouter slugs), so
        // the probe lookup uses the selection as-is — no base-ID
        // mapping. An OpenRouter key's modelOverride only changes
        // the config.toml default; it never rewrites the selection.
        if (!isShellCommand && AuthModeStore.isCodexCore(context)) {
            val selectedId = selectedModelCliId.value
            if (selectedId != null) {
                val cachedEntry = CodexModelProbeService.getEntry(context, selectedId)
                if (cachedEntry?.verdict == ModelChatVerdict.NOT_CHAT) {
                    blockSendForUnusableModel(context, convId)
                    return
                }
                val retryDue = cachedEntry != null && cachedEntry.isRetryDue(System.currentTimeMillis())
                if (cachedEntry?.httpCode == 429 && !retryDue) {
                    blockSendForQuotaLimit(context, convId, selectedId, cachedEntry)
                    return
                }
                if (cachedEntry == null || cachedEntry.verdict == ModelChatVerdict.UNKNOWN || retryDue) {
                    val turnConvId = convId
                    viewModelScope.launch {
                        val freshEntry = CodexModelProbeService.probeModel(context, selectedId)
                        if (freshEntry.verdict == ModelChatVerdict.NOT_CHAT) {
                            blockSendForUnusableModel(context, turnConvId)
                        } else if (freshEntry.httpCode == 429) {
                            blockSendForQuotaLimit(context, turnConvId, selectedId, freshEntry)
                        } else if (mutableIsExecuting.value) {
                            queueMessage(content, currentAttachments)
                        } else {
                            executeAiTurn(context, effectiveContent, turnConvId, currentAttachments, autoTitleSeed)
                        }
                    }
                    return
                }
            }
        }

        // Claude only: the catalog carries the exact model IDs the
        // driver accepts (Anthropic IDs or OpenRouter slugs) and
        // there are no effort variants, so the probe lookup uses
        // the selection as-is — no base-ID mapping.
        if (!isShellCommand && AuthModeStore.isClaudeCore(context)) {
            val selectedId = selectedModelCliId.value
            if (selectedId != null) {
                val cachedEntry = ClaudeModelProbeService.getEntry(context, selectedId)
                if (cachedEntry?.verdict == ModelChatVerdict.NOT_CHAT) {
                    blockSendForUnusableModel(context, convId)
                    return
                }
                val retryDue = cachedEntry != null && cachedEntry.isRetryDue(System.currentTimeMillis())
                if (cachedEntry?.httpCode == 429 && !retryDue) {
                    blockSendForQuotaLimit(context, convId, selectedId, cachedEntry)
                    return
                }
                if (cachedEntry == null || cachedEntry.verdict == ModelChatVerdict.UNKNOWN || retryDue) {
                    val turnConvId = convId
                    viewModelScope.launch {
                        val freshEntry = ClaudeModelProbeService.probeModel(context, selectedId)
                        if (freshEntry.verdict == ModelChatVerdict.NOT_CHAT) {
                            blockSendForUnusableModel(context, turnConvId)
                        } else if (freshEntry.httpCode == 429) {
                            blockSendForQuotaLimit(context, turnConvId, selectedId, freshEntry)
                        } else if (mutableIsExecuting.value) {
                            queueMessage(content, currentAttachments)
                        } else {
                            executeAiTurn(context, effectiveContent, turnConvId, currentAttachments, autoTitleSeed)
                        }
                    }
                    return
                }
            }
        }

        executeAiTurn(context, effectiveContent, convId, currentAttachments, autoTitleSeed)
    }

    private fun appendAssistantError(context: Context, convId: String, message: String) {
        val assistantMsg = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = MessageRole.ASSISTANT,
            content = message,
            status = MessageStatus.SENT,
            thinking = null,
            provider = ProviderRegistry.currentProviderId(context),
            modelId = selectedModelCliId.value
        )
        val finalMessages = mutableChatMessages.value + assistantMsg
        mutableChatMessages.value = finalMessages
        conversationManagerDelegate.updateConversationHistoryDirect { list ->
            list.map { if (it.id == convId) it.copy(messageCount = finalMessages.size) else it }
        }
        saveConversationHistory(context)
        saveMessagesForConversation(context, convId, finalMessages)
    }

    private fun blockSendForUnusableModel(context: Context, convId: String) {
        appendAssistantError(context, convId, context.getString(R.string.chat_model_not_for_chat_error))
        settingsPreferencesDelegate.setSelectedModelCliIdDirect(null)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_SELECTED_MODEL_CLI_ID).apply()
        addLog("Model", "Blocked send: selected model is not usable for chat (probe)")
        showModelSelector()
    }

    private fun blockSendForQuotaLimit(context: Context, convId: String, modelId: String, entry: ProbeEntry) {
        appendAssistantError(context, convId, buildQuotaBlockedMessage(context, modelId, entry))
        addLog("Model", "Blocked send: selected model hit quota limit (probe)")
        showModelSelector()
    }

    fun quotaLabel(context: Context, entry: ProbeEntry): String {
        val kindLabel = when (entry.quotaKind) {
            "input_tokens" -> context.getString(R.string.quota_kind_input_tokens)
            "requests" -> context.getString(R.string.quota_kind_requests)
            else -> context.getString(R.string.quota_kind_generic)
        }
        val windowLabel = when (entry.quotaWindow) {
            "day" -> context.getString(R.string.quota_window_day)
            "minute" -> context.getString(R.string.quota_window_minute)
            "hour" -> context.getString(R.string.quota_window_hour)
            else -> null
        }
        return if (windowLabel != null) "$kindLabel $windowLabel" else kindLabel
    }

    fun formatRetryDuration(context: Context, totalSeconds: Long): String {
        val seconds = totalSeconds.coerceAtLeast(0L)
        val days = seconds / 86400L
        val hours = (seconds % 86400L) / 3600L
        val minutes = (seconds % 3600L) / 60L
        val secs = seconds % 60L
        val resources = context.resources
        val parts = mutableListOf<String>()
        if (days > 0) parts += resources.getQuantityString(R.plurals.duration_days, days.toInt(), days.toInt())
        if (hours > 0) parts += resources.getQuantityString(R.plurals.duration_hours, hours.toInt(), hours.toInt())
        if (minutes > 0) parts += resources.getQuantityString(R.plurals.duration_minutes, minutes.toInt(), minutes.toInt())
        if (secs > 0 && days == 0L && hours == 0L) parts += resources.getQuantityString(R.plurals.duration_seconds, secs.toInt(), secs.toInt())
        if (parts.isEmpty()) parts += resources.getQuantityString(R.plurals.duration_seconds, 0, 0)
        return parts.joinToString(" ")
    }

    private fun buildQuotaBlockedMessage(context: Context, modelId: String, entry: ProbeEntry): String {
        val modelName = selectedModel.value.ifBlank { modelId }
        val label = quotaLabel(context, entry)
        if (entry.quotaLimit == 0L) {
            return context.getString(R.string.chat_model_quota_no_allowance, modelName, label)
        }
        val limit = entry.quotaLimit
        val retryText = entry.retrySeconds?.let { formatRetryDuration(context, it) }
        return when {
            limit != null && retryText != null ->
                context.getString(R.string.chat_model_quota_blocked, modelName, label, limit, retryText)
            limit != null ->
                context.getString(R.string.chat_model_quota_blocked_no_time, modelName, label, limit)
            retryText != null ->
                context.getString(R.string.chat_model_quota_blocked_no_limit, modelName, label, retryText)
            else ->
                context.getString(R.string.chat_model_quota_blocked_plain, modelName, label)
        }
    }

    // The CLI prints a live quota failure into the turn output as
    // "Error 429 ..." plus the AGY_ERROR JSON with error_code 429 /
    // RESOURCE_EXHAUSTED. A bare "429" is not enough: token counts or
    // file contents can contain the digits.
    private fun isLiveQuotaFailure(output: String): Boolean {
        if (output.isBlank()) return false
        return output.contains("Error 429", ignoreCase = true) ||
            output.contains("RESOURCE_EXHAUSTED") ||
            Regex("\"error_code\"\\s*:\\s*429").containsMatchIn(output)
    }

    // The CLI prints a model-unavailable failure into the turn output
    // as "Error 503 ..." / "Service Unavailable" plus the AGY_ERROR
    // JSON with error_code 503. A bare "503" is not enough: token
    // counts or file contents can contain the digits.
    private fun isLiveModelUnavailable(output: String): Boolean {
        if (output.isBlank()) return false
        return output.contains("Error 503", ignoreCase = true) ||
            output.contains("Service Unavailable", ignoreCase = true) ||
            Regex("\"error_code\"\\s*:\\s*503").containsMatchIn(output)
    }

    // True when the executor output carries a model-not-found (HTTP
    // 404) signal: the model ID the turn used does not exist on the
    // backend. Key mode only in the caller; an ACP turn may 404 on a
    // variant ID, in which case the print fallback retries with the
    // base ID instead of failing the turn.
    private fun isLiveModelNotFound(output: String): Boolean {
        if (output.isBlank()) return false
        return output.contains("Error 404", ignoreCase = true) ||
            output.contains("404 Not Found", ignoreCase = true) ||
            Regex("\"error_code\"\\s*:\\s*404").containsMatchIn(output)
    }

    private val executionWakeLock = WakeLockHolder()
    private val activeExecutionJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val executingConversations = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val conversationLiveMessages = java.util.concurrent.ConcurrentHashMap<String, List<ChatMessage>>()

    // Generation counter per conversation: a stale turn's finally must not
    // clear the executing flag, process the queue, or overwrite the messages
    // of a newer turn started after a stop (VM-V-06).
    private val turnGenerations = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // Live entries explicitly dropped by /clear or delete: streaming
    // callbacks of a cancelled turn must not recreate them (VM-V-01/02/15).
    private val droppedLiveConversationIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val liveMessagesOrder = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val stallWatchdogJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    private fun nextTurnGeneration(convId: String): Long =
        turnGenerations.compute(convId) { _, current -> (current ?: 0L) + 1L } ?: 0L

    private fun rememberLiveMessages(convId: String, messages: List<ChatMessage>) {
        droppedLiveConversationIds.remove(convId)
        conversationLiveMessages[convId] = messages
        liveMessagesOrder.remove(convId)
        liveMessagesOrder.offer(convId)
        evictExcessLiveMessages(convId)
    }

    private fun forgetLiveMessages(convId: String) {
        conversationLiveMessages.remove(convId)
        liveMessagesOrder.remove(convId)
        droppedLiveConversationIds.add(convId)
    }

    private fun evictExcessLiveMessages(exceptConvId: String? = null) {
        while (conversationLiveMessages.size > MAX_LIVE_CONVERSATIONS) {
            val victim = liveMessagesOrder.firstOrNull {
                it != exceptConvId && it != activeConversationId.value && executingConversations[it] != true
            } ?: break
            liveMessagesOrder.remove(victim)
            conversationLiveMessages.remove(victim)
        }
    }

    /**
     * Stop any running turn for [convId] and drop its live state. Used
     * before a conversation's files are removed (delete) or its history is
     * cleared (/clear), so the cancelled turn cannot resurrect it.
     */
    private fun cancelConversationExecution(convId: String) {
        nextTurnGeneration(convId)
        forgetLiveMessages(convId)
        activeExecutionJobs.remove(convId)?.cancel()
        executingConversations.remove(convId)
        MuseApiService.cancelStream(convId)
        CodexDriver.cancelExecTurn(convId)
        ClaudeDriver.cancelTurn(convId)
        EngineExecutor.stopAgyProcess(convId)
        if (activeConversationId.value == convId) {
            mutableIsExecuting.value = false
            mutableActiveWorkingStatus.value = null
        }
    }

    private fun updateConvMessages(convId: String, transform: (List<ChatMessage>) -> List<ChatMessage>) {
        if (droppedLiveConversationIds.contains(convId)) return
        val updated = conversationLiveMessages.compute(convId) { _, existing ->
            transform(existing ?: if (activeConversationId.value == convId) mutableChatMessages.value else emptyList())
        } ?: return
        if (activeConversationId.value == convId) {
            mutableChatMessages.value = updated
        }
        liveMessagesOrder.remove(convId)
        liveMessagesOrder.offer(convId)
        evictExcessLiveMessages(convId)
    }

    fun isAnyConversationExecuting(): Boolean =
        executingConversations.values.any { it } || EngineExecutor.isAgyRunning()

    fun stopAiExecution() {
        val targetConvId = activeConversationId.value
        addLog("Chat", "AI generation stopped by user (conv=${targetConvId ?: "all"})")
        if (targetConvId != null) {
            nextTurnGeneration(targetConvId)
            activeExecutionJobs.remove(targetConvId)?.cancel()
            executingConversations.remove(targetConvId)
            MuseApiService.cancelStream(targetConvId)
            CodexDriver.cancelExecTurn(targetConvId)
            ClaudeDriver.cancelTurn(targetConvId)
            EngineExecutor.stopAgyProcess(targetConvId)
            updateConvMessages(targetConvId) { list ->
                list.map { msg ->
                    if (msg.status == MessageStatus.SENDING) {
                        msg.copy(
                            status = MessageStatus.SENT,
                            content = if (msg.content.isBlank()) AntigravityApp.instance.getString(R.string.chat_generation_stopped_by_user) else "${msg.content}\n\n" + AntigravityApp.instance.getString(R.string.chat_stopped_by_user_marker),
                            thinking = null
                        )
                    } else msg
                }
            }
        } else {
            activeExecutionJobs.keys.toList().forEach { nextTurnGeneration(it) }
            activeExecutionJobs.keys.toList().forEach { MuseApiService.cancelStream(it) }
            activeExecutionJobs.keys.toList().forEach { CodexDriver.cancelExecTurn(it) }
            activeExecutionJobs.keys.toList().forEach { ClaudeDriver.cancelTurn(it) }
            activeExecutionJobs.values.forEach { it.cancel() }
            activeExecutionJobs.clear()
            executingConversations.clear()
            EngineExecutor.stopAgyProcess(null)
            executionWakeLock.release(force = true)
            mutableChatMessages.update { list ->
                list.map { msg ->
                    if (msg.status == MessageStatus.SENDING) {
                        msg.copy(
                            status = MessageStatus.SENT,
                            content = if (msg.content.isBlank()) AntigravityApp.instance.getString(R.string.chat_generation_stopped_by_user) else "${msg.content}\n\n" + AntigravityApp.instance.getString(R.string.chat_stopped_by_user_marker),
                            thinking = null
                        )
                    } else msg
                }
            }
        }
        mutableIsExecuting.value = executingConversations[activeConversationId.value] == true
        mutableRunningTasks.value = emptyList()
    }

    fun undoPrompt(context: Context, userMessage: ChatMessage) {
        if (mutableIsExecuting.value) {
            stopAiExecution()
        }
        val promptText = userMessage.content
        mutablePendingInputText.value = promptText

        val current = mutableChatMessages.value.toMutableList()
        // Files this turn actually changed (recorded on the turn's assistant
        // message at the end of the turn). Undo is scoped to exactly those
        // files: it must never run `git restore .` over the whole workspace
        // and throw away unrelated uncommitted work. No confirmation dialog
        // is added here — that needs a UI change; the blast radius is now
        // limited to the turn's own files.
        val turnFiles = mutableListOf<ChangedFileDetail>()
        val userIdx = current.indexOfFirst { it.id == userMessage.id }
        if (userIdx != -1) {
            var scanIdx = userIdx + 1
            while (scanIdx < current.size && current[scanIdx].role != MessageRole.USER) {
                current[scanIdx].fileChanges?.files?.let { turnFiles.addAll(it) }
                scanIdx++
            }
            var endIdx = userIdx + 1
            while (endIdx < current.size && current[endIdx].role != MessageRole.USER) {
                endIdx++
            }
            current.subList(userIdx, endIdx).clear()
            mutableChatMessages.value = current
            val activeId = activeConversationId.value
            if (activeId != null) {
                rememberLiveMessages(activeId, current)
                conversationManagerDelegate.updateConversationHistoryDirect { list ->
                    list.map { if (it.id == activeId) it.copy(messageCount = current.size) else it }
                }
                saveConversationHistory(context)
                saveMessagesForConversation(context, activeId, current)
            }
        }

        val distinctFiles = turnFiles.distinctBy { it.relativePath }
        if (distinctFiles.isEmpty()) {
            Toast.makeText(context, context.getString(R.string.chat_toast_prompt_undone), Toast.LENGTH_SHORT).show()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val root = File(workspacePath.value)
            if (root.exists() && File(root, ".git").exists()) {
                val quoted = distinctFiles.joinToString(" ") { shellQuotePath(it.relativePath) }
                EngineExecutor.executeCommand(
                    context,
                    "cd '${root.absolutePath}' && (git restore --staged -- $quoted 2>/dev/null || true) && (git restore -- $quoted 2>/dev/null || true)"
                ) { _, _ -> }
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(context, context.getString(R.string.chat_toast_prompt_undone), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun shellQuotePath(path: String): String =
        "'" + path.replace("'", "'\\''") + "'"

    /**
     * Porcelain path for one `git status --porcelain` line: rename entries
     * are "old -> new" (the new path is the file), and paths with special
     * characters come back quoted.
     */
    private fun parsePorcelainPath(raw: String): String {
        val unquoted = raw.trim().trim('"', '\'')
        val arrowIdx = unquoted.indexOf(" -> ")
        return if (arrowIdx >= 0) unquoted.substring(arrowIdx + 4).trim() else unquoted
    }

    private fun executeAiTurn(
        context: Context,
        prompt: String,
        convId: String,
        attachments: List<AttachedFile> = emptyList(),
        autoTitleSeed: String? = null
    ) {
        activeExecutionJobs.remove(convId)?.cancel()
        val generation = nextTurnGeneration(convId)
        if (activeConversationId.value == convId) {
            rememberLiveMessages(convId, mutableChatMessages.value)
        }
        val notification = ForegroundNotification.beginExecution(
            context.getString(R.string.notification_agent_working)
        )
        val job = viewModelScope.launch(Dispatchers.IO) {
            executionWakeLock.acquire(context, 30 * 60 * 1000L)
            executingConversations[convId] = true
            if (activeConversationId.value == convId) {
                mutableIsExecuting.value = true
                mutableActiveWorkingStatus.value = context.getString(R.string.chat_status_working)
            }
            val turnStartTime = System.currentTimeMillis()
            // Clock fed by every engine output line; the watchdog below fires
            // when the engine goes silent for too long.
            val turnOutputClock = AtomicLong(System.currentTimeMillis())
            // Set once the engine calls have all returned and finalization
            // begins, so the watchdog cannot fire in that narrow window.
            val turnFinished = AtomicBoolean(false)

            val assistantMsgId = UUID.randomUUID().toString()
            val initialAssistantMsg = ChatMessage(
                id = assistantMsgId,
                role = MessageRole.ASSISTANT,
                content = "",
                status = MessageStatus.SENDING,
                thinking = null,
                provider = ProviderRegistry.currentProviderId(context),
                modelId = selectedModelCliId.value
            )
            updateConvMessages(convId) { it + initialAssistantMsg }

            val watchdogJob = viewModelScope.launch(Dispatchers.IO) {
                while (isActive) {
                    delay(STALL_WATCHDOG_CHECK_MS)
                    val idleMs = System.currentTimeMillis() - turnOutputClock.get()
                    if (idleMs > STALL_WATCHDOG_TIMEOUT_MS && !turnFinished.get() && executingConversations[convId] == true) {
                        addLog("Agent", "Turn stalled: no engine output for ${idleMs / 1000}s; cancelling turn")
                        when {
                            AuthModeStore.isMuseCore(context) -> MuseApiService.cancelStream(convId)
                            AuthModeStore.isCodexCore(context) -> CodexDriver.cancelExecTurn(convId)
                            AuthModeStore.isClaudeCore(context) -> ClaudeDriver.cancelTurn(convId)
                            else -> EngineExecutor.stopAgyProcess(convId)
                        }
                        updateConvMessages(convId) { list ->
                            list.map { msg ->
                                if (msg.id == assistantMsgId) {
                                    msg.copy(
                                        status = MessageStatus.ERROR,
                                        content = if (msg.content.isBlank()) context.getString(R.string.chat_execution_error, "engine produced no output for 5 minutes") else msg.content,
                                        thinking = null
                                    )
                                } else msg
                            }
                        }
                        conversationLiveMessages[convId]?.let { stalled ->
                            if (stalled.isNotEmpty()) saveMessagesForConversation(context, convId, stalled)
                        }
                        // Bumps the generation, so the cancelled turn's
                        // finally cannot undo this ERROR state or start the
                        // next queued message on a stalled engine.
                        cancelConversationExecution(convId)
                        break
                    }
                }
            }
            stallWatchdogJobs[convId] = watchdogJob

            val currentWorkspace = workspacePath.value
            val wsDir = if (!currentWorkspace.isNullOrBlank()) File(currentWorkspace) else null
            val validWsDir = if (wsDir != null && wsDir.exists() && wsDir.isDirectory) wsDir else null

            try {

                if (prompt.startsWith("!") || prompt.startsWith("$ ")) {
                    val cmd = if (prompt.startsWith("!")) prompt.substring(1).trim() else prompt.substring(2).trim()
                    ForegroundNotification.updateExecution(
                        notification, context.getString(R.string.notification_agent_command, cmd)
                    )
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(commandRun = cmd, thinking = context.getString(R.string.chat_executing_command_shell))
                            } else msg
                        }
                    }

                    val outputSb = StringBuilder()
                    val exitCode = EngineExecutor.executeCommand(context, cmd, workingDir = validWsDir) { line, exitCode ->
                        turnOutputClock.set(System.currentTimeMillis())
                        outputSb.append(line).append("\n")
                        updateConvMessages(convId) { list ->
                            list.map { msg ->
                                if (msg.id == assistantMsgId) {
                                    msg.copy(commandOutput = outputSb.toString())
                                } else msg
                            }
                        }
                    }

                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(
                                    status = if (exitCode == 0) MessageStatus.SENT else MessageStatus.ERROR,
                                    content = "",
                                    thinking = null
                                )
                            } else msg
                        }
                    }
                } else if (AuthModeStore.isMuseCore(context)) {
                    // Muse only: a direct-API turn, not ACP/print.
                    // The auto-title seed is not passed: the title
                    // generator runs the CLI print path, which has no
                    // Muse model — the seed title (prompt excerpt)
                    // stands for Muse turns.
                    runMuseTurn(context, prompt, convId, assistantMsgId, turnStartTime, turnOutputClock, turnFinished)
                } else if (AuthModeStore.isCodexCore(context)) {
                    // Codex only: an exec turn, not ACP/print. The
                    // auto-title seed is not passed: the title
                    // generator runs the CLI print path, which has no
                    // Codex model — the seed title (prompt excerpt)
                    // stands for Codex turns.
                    runCodexTurn(context, prompt, convId, assistantMsgId, turnStartTime, turnOutputClock, turnFinished, validWsDir)
                } else if (AuthModeStore.isClaudeCore(context)) {
                    // Claude only: an ACP turn through the adapter
                    // (or claude -p fallback), not agy ACP/print.
                    // The auto-title seed is not passed: the title
                    // generator runs the CLI print path, which has
                    // no Claude model — the seed title (prompt
                    // excerpt) stands for Claude turns.
                    runClaudeTurn(context, prompt, convId, assistantMsgId, turnStartTime, turnOutputClock, turnFinished, validWsDir)
                } else {

                    val stagedAttachments = mutableListOf<Triple<String, String, String>>()
                    if (attachments.isNotEmpty()) {
                        val targetDirs = listOf(
                            File(context.filesDir, ".gemini/antigravity-app/brain/$convId/.user_uploaded"),
                            File(context.filesDir, "home/.gemini/antigravity-app/brain/$convId/.user_uploaded")
                        )
                        for (dir in targetDirs) {
                            dir.mkdirs()
                            dir.setReadable(true, false)
                            dir.setExecutable(true, false)
                            try { android.system.Os.chmod(dir.absolutePath, 493) } catch (e: Exception) {}
                        }
                        for (att in attachments) {
                            val safeName = att.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                            var finalPath: String? = null
                            for (dir in targetDirs) {
                                val destFile = File(dir, safeName)
                                val sourceFile = att.localPath?.let { File(it) }
                                if (sourceFile != null && sourceFile.exists()) {
                                    runCatching { sourceFile.copyTo(destFile, overwrite = true) }
                                } else {
                                    runCatching {
                                        context.contentResolver.openInputStream(att.uri)?.use { input ->
                                            destFile.outputStream().use { output -> input.copyTo(output) }
                                        }
                                    }
                                }
                                destFile.setReadable(true, false)
                                try { android.system.Os.chmod(destFile.absolutePath, 420) } catch (e: Exception) {}
                                if (destFile.exists() && finalPath == null) {
                                    finalPath = destFile.absolutePath
                                }
                            }
                            stagedAttachments.add(Triple(att.name, finalPath ?: (att.localPath ?: att.name), att.mimeType))
                        }
                    }

                    val model = selectedModel.value
                    val thinking = thinkingBudget.value
                    val outputSb = StringBuilder()

                    val rawCliId = selectedModelCliId.value?.trim().orEmpty()
                    val cliId = AgyModelsService.cleanModelId(rawCliId)
                        .takeIf { it.isBlank() || AgyModelsService.isUsableStoredModelId(it) }.orEmpty()
                    if (rawCliId.isNotBlank() && cliId.isBlank()) {
                        addLog("Model", "Dropped invalid stored model id: $rawCliId; sending with CLI default")
                    }
                    // Key mode only: resolve the selection to the exact
                    // ACP catalog ID before sending. The picker stores
                    // the effort variant when the user picks one; a
                    // stored bare base ID (from before the mapping, or
                    // a family with no picker choice yet) resolves to
                    // the variant for the chosen effort, or the catalog
                    // default. The ACP session uses this resolved ID.
                    // The print fallback uses the base ID instead (see
                    // printCliId below): variant IDs do not exist on
                    // the Gemini API, so sending one to print 404s.
                    // The probe keeps the base ID (cliId above):
                    // variant IDs are not valid Gemini API IDs.
                    val sendCliId = if (AuthModeStore.isGeminiKeyMode(context) && cliId.isNotBlank()) {
                        val resolved = AgyModelsService.resolveKeyModeModelId(
                            cliId,
                            thinkingBudget.value,
                            mutableCliModels.value
                        )
                        if (!resolved.equals(cliId, ignoreCase = true)) {
                            addLog("Model", "Resolved key-mode model $cliId to ACP variant $resolved (effort ${thinkingBudget.value.ifBlank { "default" }})")
                        }
                        resolved
                    } else cliId
                    // Key mode only: the model ID for the print path.
                    // Print passes --model straight to the CLI/Gemini
                    // API, where effort-variant IDs do not exist, so
                    // print uses the base ID. OAuth is untouched: its
                    // catalog IDs already work through the CLI session
                    // path, so print keeps the same ID as ACP there.
                    val printCliId = if (AuthModeStore.isGeminiKeyMode(context)) {
                        AgyModelsService.baseIdOf(sendCliId)
                    } else {
                        sendCliId
                    }
                    val priorCliSession = convIdToCliSessionId[convId]

                    addLog("Agent", "Turn started: prompt='${prompt.take(120)}', attachments=${attachments.size}, model='${sendCliId.ifEmpty { "default" }}'")
                    TerminalSessionManager.ensureAgyLiveSession(autoSwitch = false)
                    TerminalSessionManager.appendAgyLine("[AGY] Turn started (model: ${sendCliId.ifEmpty { "default" }})", isCommand = true)
                    if (validWsDir != null) {
                        addLog("Agent", "Workspace: ${validWsDir.absolutePath}")
                        TerminalSessionManager.appendAgyLine("Working Directory: ${validWsDir.absolutePath}")
                    }

                    OAuthManager.checkAndImportExistingToken(context)
                    OAuthManager.refreshTokenIfNeeded(context)
                    OAuthManager.syncCompanionStateFiles(context)

                    var activeCliConvId: String? = priorCliSession
                    var lastStreamUpdateMs = 0L
                    var lastStreamPersistMs = 0L
                    val persistStreamSnapshot = {
                        val persistNow = System.currentTimeMillis()
                        if (persistNow - lastStreamPersistMs > 2000L) {
                            lastStreamPersistMs = persistNow
                            val snapshot = conversationLiveMessages[convId]
                            if (!snapshot.isNullOrEmpty()) {
                                saveMessagesForConversation(context, convId, snapshot)
                            }
                        }
                    }
                    var lastStepUpdateMs = 0L
                    val activeNotificationSteps = linkedMapOf<String, String>()
                    var lastTranscriptPollMs = 0L
                    var activeThoughtStartMs = 0L
                    val activeThoughtSb = StringBuilder()
                    val liveThoughtDurations = mutableListOf<Int>()
                    var lastAgentResponseDurationSec = 0
                    var thoughtSeq = 0
                    val authUrlRegex = "(https://accounts\\.google\\.com/o/oauth2/auth\\S+)".toRegex()

                    var currentTurn = 0
                    val maxAutoTurns = 8
                    var autoContinue = true
                    var exitCode = 0
                    var authRequired = false

                    while (autoContinue && currentTurn < maxAutoTurns && coroutineContext.isActive) {
                        currentTurn++
                        outputSb.clear()

                        val args = mutableListOf<String>()
                        val currentSec = securityPreset.value.lowercase()
                        args.add("--dangerously-skip-permissions")
                        if (currentSec == "request review" || currentSec == "request_review") {
                            args.add("--mode")
                            args.add("plan")
                        }
                        args.add("--output-format")
                        args.add("stream-json")
                        if (sendCliId.isNotBlank()) {
                            args.add("--model")
                            args.add(printCliId)
                            // Key mode only: the print path loses the
                            // effort encoded in the variant ID, so pass
                            // the user's chosen effort through the
                            // CLI's --effort flag (low|medium|high|
                            // xhigh|max). A blank or unknown effort
                            // leaves the flag off (CLI default).
                            if (AuthModeStore.isGeminiKeyMode(context)) {
                                val effortArg = thinkingBudget.value.trim().lowercase()
                                if (effortArg in listOf("low", "medium", "high", "xhigh", "max")) {
                                    args.add("--effort")
                                    args.add(effortArg)
                                }
                            }
                        }
                        if (validWsDir != null) {
                            args.add("--add-dir")
                            args.add(validWsDir.absolutePath)
                        }
                        val sessionToResume = activeCliConvId ?: priorCliSession
                        if (!sessionToResume.isNullOrBlank()) {
                            args.add("--conversation")
                            args.add(sessionToResume)
                        }
                        args.add("--print")
                        val currentPrompt = if (currentTurn == 1 && stagedAttachments.isNotEmpty()) {
                            buildString {
                                append("### USER ATTACHMENTS\n")
                                append("The user has attached the following ${stagedAttachments.size} file(s):\n")
                                stagedAttachments.forEachIndexed { idx, (name, path, mime) ->
                                    append("${idx + 1}. [Filename: $name]\n")
                                    append("   Path: $path\n")
                                    append("   MIME: $mime\n")
                                    if (mime.startsWith("image/")) {
                                        append("   Action: Call the `view_file` tool with AbsolutePath=\"$path\" to inspect this image.\n")
                                    } else {
                                        append("   Action: Call the `view_file` tool with AbsolutePath=\"$path\" to inspect this file.\n")
                                    }
                                }
                                append("MANDATORY: You must inspect the attached file(s) with the `view_file` tool before answering.\n\n")
                                append("### USER REQUEST\n")
                                append(if (prompt.isNotBlank()) prompt else "Please inspect the attached file(s) and assist the user.")
                            }
                        } else if (currentTurn == 1) {
                            prompt
                        } else {
                            "Continue and complete the task based on previous tool results. Provide thorough analysis or confirmation once finished."
                        }
                        args.add(currentPrompt)

                        if (currentTurn > 1) {
                            addLog("Agent", "Autonomous turn $currentTurn started...")
                        }

                        val onAgyLine: (String, Boolean) -> Unit = { line, _ ->
                        turnOutputClock.set(System.currentTimeMillis())
                        val trimmed = line.trim()
                        val match = authUrlRegex.find(trimmed)
                        if (match != null) {
                            val url = match.value
                            authDelegate.setPendingAuthUrl(url)
                            authDelegate.showGoogleSignInDialog()
                        }

                        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                            try {
                                val json = org.json.JSONObject(trimmed)
                                val event = json.optString("event")
                                val detectedConv = json.optString("conversation_id").ifBlank {
                                    json.optString("conversationId").ifBlank {
                                        json.optString("session_id").ifBlank {
                                            json.optString("sessionId")
                                        }
                                    }
                                }
                                if (detectedConv.isNotBlank() && activeCliConvId != detectedConv) {
                                    activeCliConvId = detectedConv
                                    convIdToCliSessionId[convId] = detectedConv
                                    persistCliSessionMap(context)
                                    addLog("Agent", "Linked conversation session: $detectedConv")
                                }

                                when (event) {
                                    "step_update" -> {
                                        val stepUpdate = json.optJSONObject("step_update")
                                        if (stepUpdate != null) {
                                            val stepType = stepUpdate.optString("step_type")
                                            val state = stepUpdate.optString("state")
                                            if (stepType == "tool") {
                                                val rawToolName = stepUpdate.optString("tool_name")
                                                val toolName = rawToolName.substringAfterLast(":")
                                                val toolInfo = stepUpdate.optJSONObject("tool_info")
                                                val params = toolInfo?.optJSONObject("parameters")
                                                    ?: toolInfo?.optJSONObject("args")
                                                    ?: toolInfo?.optJSONObject("arguments")
                                                    ?: stepUpdate.optJSONObject("parameters")
                                                    ?: stepUpdate.optJSONObject("args")
                                                    ?: toolInfo

                                                val stepKind: AgentStepKind
                                                val stepTitle: String
                                                val stepLines: String?
                                                val stepDiff: String?
                                                val stepFilePath: String?

                                                when (toolName) {
                                                    "read_file", "view_file" -> {
                                                        val path = extractPathFromParams(params)
                                                        stepFilePath = path.ifEmpty { null }
                                                        stepTitle = extractFileNameFromPath(path, fallback = "file")
                                                        val start = params?.optInt("StartLine", -1) ?: -1
                                                        val end = params?.optInt("EndLine", -1) ?: -1
                                                        stepLines = if (start > 0 && end >= start) "#L$start-$end" else if (start > 0) "#L$start" else null
                                                        stepDiff = null
                                                        stepKind = AgentStepKind.ANALYZED
                                                    }
                                                    "write_to_file", "replace_file_content" -> {
                                                        val path = extractPathFromParams(params)
                                                        stepFilePath = path.ifEmpty { null }
                                                        stepTitle = extractFileNameFromPath(path, fallback = "file")
                                                        stepLines = null
                                                        val targetContent = params?.optString("TargetContent") ?: ""
                                                        val replacementContent = params?.optString("ReplacementContent") ?: params?.optString("CodeContent") ?: ""
                                                        val delCount = if (targetContent.isNotBlank()) targetContent.count { it == '\n' } + 1 else 0
                                                        val addCount = if (replacementContent.isNotBlank()) replacementContent.count { it == '\n' } + 1 else 1
                                                        stepDiff = "+$addCount -$delCount"
                                                        stepKind = AgentStepKind.EDITED
                                                    }
                                                    "run_command" -> {
                                                        val action = params?.optString("toolAction")?.trim()?.removeSurrounding("\"")?.removeSurrounding("'") ?: ""
                                                        val summary = params?.optString("toolSummary")?.trim()?.removeSurrounding("\"")?.removeSurrounding("'") ?: ""
                                                        val cmd = params?.optString("CommandLine")?.trim()?.removeSurrounding("\"")?.removeSurrounding("'") ?: ""
                                                        val cleanCmd = cmd.trim()
                                                        stepTitle = when {
                                                            action.isNotBlank() -> action
                                                            summary.isNotBlank() -> summary
                                                            cleanCmd.isNotBlank() -> cleanCmd
                                                            else -> context.getString(R.string.chat_step_command_fallback)
                                                        }
                                                        stepFilePath = null
                                                        stepLines = null
                                                        stepDiff = null
                                                        stepKind = AgentStepKind.COMMAND
                                                    }
                                                    "invoke_subagent" -> {
                                                        val subList = params?.optJSONArray("Subagents")
                                                        val firstSub = subList?.optJSONObject(0) ?: params
                                                        val role = firstSub?.optString("Role")?.ifEmpty { firstSub.optString("role") } ?: ""
                                                        val type = firstSub?.optString("TypeName")?.ifEmpty { firstSub.optString("typeName") } ?: ""
                                                        stepTitle = role.ifEmpty { type.ifEmpty { context.getString(R.string.subagent_default_title) } }
                                                        stepFilePath = null
                                                        stepLines = null
                                                        stepDiff = null
                                                        stepKind = AgentStepKind.WORKING
                                                    }
                                                    "manage_task" -> {
                                                        val action = params?.optString("Action") ?: "status"
                                                        val taskId = params?.optString("TaskId") ?: ""
                                                        stepTitle = if (taskId.isNotBlank()) "manage_task $action $taskId" else "manage_task $action"
                                                        stepFilePath = null
                                                        stepLines = null
                                                        stepDiff = null
                                                        stepKind = AgentStepKind.COMMAND
                                                    }
                                                    "schedule" -> {
                                                        val dur = params?.optInt("DurationSeconds", 0) ?: 0
                                                        stepTitle = if (dur > 0) "schedule (${dur}s)" else "schedule task"
                                                        stepFilePath = null
                                                        stepLines = null
                                                        stepDiff = null
                                                        stepKind = AgentStepKind.COMMAND
                                                    }
                                                    "search_web" -> {
                                                        val q = params?.optString("query")?.trim()?.removeSurrounding("\"") ?: ""
                                                        stepTitle = q.ifEmpty { "web" }
                                                        stepFilePath = null
                                                        stepLines = null
                                                        stepDiff = null
                                                        stepKind = AgentStepKind.SEARCH
                                                    }
                                                    "grep_search" -> {
                                                        val q = params?.optString("query")?.trim()?.removeSurrounding("\"") ?: ""
                                                        stepTitle = q.ifEmpty { "code" }
                                                        stepFilePath = null
                                                        stepLines = null
                                                        stepDiff = null
                                                        stepKind = AgentStepKind.SEARCH
                                                    }
                                                    "list_dir" -> {
                                                        val path = extractPathFromParams(params)
                                                        stepFilePath = path.ifEmpty { null }
                                                        stepTitle = extractFileNameFromPath(path, fallback = "directory")
                                                        stepLines = null
                                                        stepDiff = null
                                                        stepKind = AgentStepKind.ANALYZED
                                                    }
                                                    else -> {
                                                        stepFilePath = null
                                                        stepTitle = toolName.replace('_', ' ')
                                                        stepLines = null
                                                        stepDiff = null
                                                        stepKind = AgentStepKind.COMMAND
                                                    }
                                                }

                                                val stepDetail = stepUpdate.optString("output").ifEmpty {
                                                    stepUpdate.optString("result").ifEmpty { null }
                                                }
                                                val safeDetail = stepDetail

                                                val stableStepId = "step_live_${stepKind.name}_${stepFilePath ?: stepTitle}_${stepLines ?: ""}".replace(" ", "_")
                                                val execStep = AgentExecutionStep(
                                                    id = stableStepId,
                                                    kind = stepKind,
                                                    title = stepTitle,
                                                    lines = stepLines,
                                                    diff = stepDiff,
                                                    filePath = stepFilePath,
                                                    detail = safeDetail,
                                                    isCompleted = state != "ACTIVE"
                                                )

                                                if (toolName == "run_command") {
                                                    val cmdClean = params?.optString("CommandLine")?.trim()?.removeSurrounding("\"")?.removeSurrounding("'") ?: ""
                                                    if (state == "ACTIVE") {
                                                        if (cmdClean.isNotBlank() && mutableRunningTasks.value.none { it.id == stableStepId || it.command == cmdClean }) {
                                                            mutableRunningTasks.update { it + RunningTask(id = stableStepId, name = stepTitle, command = cmdClean) }
                                                        }
                                                    } else {
                                                        removeRunningTask(stableStepId)
                                                        if (cmdClean.isNotBlank()) {
                                                            mutableRunningTasks.update { list -> list.filter { it.command != cmdClean } }
                                                        }
                                                    }
                                                } else if (toolName == "invoke_subagent") {
                                                    if (state == "ACTIVE") {
                                                        val subList = params?.optJSONArray("Subagents")
                                                        if (subList != null && subList.length() > 0) {
                                                            for (s in 0 until subList.length()) {
                                                                val sObj = subList.optJSONObject(s) ?: continue
                                                                val r = sObj.optString("Role").ifEmpty { sObj.optString("role") }
                                                                val t = sObj.optString("TypeName").ifEmpty { sObj.optString("typeName") }
                                                                val p = sObj.optString("Prompt").ifEmpty { sObj.optString("prompt") }
                                                                val subId = "${stableStepId}_$s"
                                                                addRunningSubagent(RunningSubagent(id = subId, typeName = t, role = r, prompt = p, isRunning = true))
                                                            }
                                                        } else {
                                                            val r = params?.optString("Role")?.ifEmpty { params.optString("role") } ?: context.getString(R.string.subagent_default_title)
                                                            val t = params?.optString("TypeName")?.ifEmpty { params.optString("typeName") } ?: ""
                                                            val p = params?.optString("Prompt")?.ifEmpty { params.optString("prompt") } ?: ""
                                                            addRunningSubagent(RunningSubagent(id = stableStepId, typeName = t, role = r, prompt = p, isRunning = true))
                                                        }
                                                    } else {
                                                        val detectedSubConvId = try {
                                                            if (!stepDetail.isNullOrBlank()) {
                                                                val detailJson = JSONObject(stepDetail)
                                                                val res = detailJson.optJSONObject("result")
                                                                res?.optString("conversationId")?.ifEmpty { null }
                                                                    ?: detailJson.optString("conversationId").ifEmpty { null }
                                                            } else null
                                                        } catch (e: Exception) {
                                                            val regex = "([a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12})".toRegex()
                                                            stepDetail?.let { regex.find(it)?.value }
                                                        }
                                                        if (!detectedSubConvId.isNullOrBlank()) {
                                                            mutableRunningSubagents.update { list ->
                                                                list.map { if (it.id.startsWith(stableStepId) && it.conversationId == null) it.copy(conversationId = detectedSubConvId) else it }
                                                            }
                                                            val summary = ConversationSummary(
                                                                id = detectedSubConvId,
                                                                title = stepTitle,
                                                                timestamp = System.currentTimeMillis(),
                                                                messageCount = 1,
                                                                isPinned = false,
                                                                projectPath = validWsDir?.absolutePath
                                                            )
                                                            val history = ConversationPersistence.loadConversationHistory(context)
                                                            if (history.none { it.id == detectedSubConvId }) {
                                                                ConversationPersistence.saveConversationHistory(context, listOf(summary) + history)
                                                            }
                                                        }
                                                    }
                                                }

                                                val notificationStepId = stepUpdate.optString("step_id").ifBlank { stableStepId }
                                                if (state == "ACTIVE") {
                                                    val toolDesc = when {
                                                        stepKind == AgentStepKind.COMMAND -> "$stepTitle"
                                                        stepKind == AgentStepKind.EDITED -> "Edit $stepTitle ${stepDiff ?: ""}".trim()
                                                        stepKind == AgentStepKind.ANALYZED -> "Read $stepTitle ${stepLines ?: ""}".trim()
                                                        stepKind == AgentStepKind.SEARCH -> "Search $stepTitle"
                                                        else -> "$toolName $stepTitle"
                                                    }
                                                    val command = if (toolName == "run_command") {
                                                        params?.optString("CommandLine").orEmpty().trim()
                                                    } else ""
                                                    val notificationText = when {
                                                        command.isNotBlank() -> context.getString(R.string.notification_agent_command, command)
                                                        stepKind == AgentStepKind.EDITED -> context.getString(R.string.notification_agent_edit, "${stepTitle} ${stepDiff ?: ""}".trim())
                                                        stepKind == AgentStepKind.ANALYZED -> context.getString(R.string.notification_agent_read, "${stepTitle} ${stepLines ?: ""}".trim())
                                                        stepKind == AgentStepKind.SEARCH -> context.getString(R.string.notification_agent_search, stepTitle)
                                                        stepKind == AgentStepKind.COMMAND -> context.getString(R.string.notification_agent_command, stepTitle)
                                                        else -> stepTitle
                                                    }
                                                    synchronized<Unit>(activeNotificationSteps) {
                                                        activeNotificationSteps.remove(notificationStepId)
                                                        activeNotificationSteps[notificationStepId] = notificationText
                                                        ForegroundNotification.updateExecution(notification, notificationText)
                                                    }
                                                    TerminalSessionManager.appendAgyLine("> $toolDesc", isCommand = true)
                                                } else {
                                                    synchronized<Unit>(activeNotificationSteps) {
                                                        if (activeNotificationSteps.remove(notificationStepId) != null) {
                                                            ForegroundNotification.updateExecution(
                                                                notification,
                                                                activeNotificationSteps.values.lastOrNull() ?: notification.text
                                                            )
                                                        }
                                                    }
                                                    if (!stepDetail.isNullOrBlank()) {
                                                        TerminalSessionManager.appendAgyLine(stepDetail)
                                                    }
                                                }

                                                val now = System.currentTimeMillis()
                                                if (state != "ACTIVE" || now - lastStepUpdateMs > 300L) {
                                                    lastStepUpdateMs = now
                                                    val liveParsed = if (now - lastTranscriptPollMs > 3000L || state != "ACTIVE") {
                                                        lastTranscriptPollMs = now
                                                        parseTranscriptTurn(context, activeCliConvId)
                                                    } else null
                                                    val liveThinking = liveParsed?.thinking
                                                    val liveThoughts = liveParsed?.steps?.filter { it.kind == AgentStepKind.THOUGHT }.orEmpty()

                                                    updateConvMessages(convId) { list ->
                                                        list.map { msg ->
                                                            if (msg.id == assistantMsgId) {
                                                                val curSteps = msg.steps
                                                                val completedSteps = curSteps.map { if (it.kind == AgentStepKind.THOUGHT && !it.isCompleted) it.copy(isCompleted = true) else it }
                                                                val existingIdx = completedSteps.indexOfFirst { it.id == stableStepId || (it.title == stepTitle && it.kind == stepKind) }
                                                                val baseSteps = if (existingIdx >= 0) {
                                                                    completedSteps.toMutableList().apply { set(existingIdx, execStep) }
                                                                } else {
                                                                    completedSteps + execStep
                                                                }
                                                                val updatedSteps = if (liveThoughts.isNotEmpty() && baseSteps.none { it.kind == AgentStepKind.THOUGHT }) {
                                                                    liveThoughts + baseSteps
                                                                } else {
                                                                    baseSteps
                                                                }
                                                                msg.copy(steps = updatedSteps, thinking = liveThinking ?: msg.thinking)
                                                            } else msg
                                                        }
                                                    }
                                                    persistStreamSnapshot()
                                                }
                                            } else if (stepType == "thought" || stepType == "reasoning") {
                                                val rawText = stepUpdate.optString("text", "")
                                                val textDelta = stepUpdate.optString("text_delta", "")
                                                if (rawText.isNotEmpty()) {
                                                    activeThoughtSb.clear()
                                                    activeThoughtSb.append(rawText)
                                                } else if (textDelta.isNotEmpty()) {
                                                    activeThoughtSb.append(textDelta)
                                                }
                                                val thoughtText = activeThoughtSb.toString()
                                                val now = System.currentTimeMillis()
                                                if (activeThoughtStartMs == 0L) {
                                                    activeThoughtStartMs = now
                                                }
                                                val rawDur = stepUpdate.optDouble("duration_seconds", 0.0).toInt()
                                                val duration = if (rawDur > 0) {
                                                    rawDur
                                                } else {
                                                    ((now - activeThoughtStartMs) / 1000L).toInt().coerceAtLeast(1)
                                                }
                                                val isDone = state == "DONE"
                                                val thoughtStep = AgentExecutionStep(
                                                    id = "step_live_thought_${assistantMsgId}_${thoughtSeq}",
                                                    kind = AgentStepKind.THOUGHT,
                                                    title = context.getString(R.string.chat_step_thought),
                                                    detail = thoughtText,
                                                    durationSeconds = duration,
                                                    isCompleted = isDone
                                                )
                                                if (isDone || now - lastStepUpdateMs > 150L) {
                                                    lastStepUpdateMs = now
                                                    if (thoughtText.isNotBlank() && isDone) {
                                                        TerminalSessionManager.appendAgyLine("* Thinking (${duration}s): ${thoughtText.replace('\n', ' ').take(200)}")
                                                    }
                                                    updateConvMessages(convId) { list ->
                                                        list.map { msg ->
                                                            if (msg.id == assistantMsgId) {
                                                                val curSteps = msg.steps
                                                                val updated = if (curSteps.isNotEmpty() && curSteps.last().kind == AgentStepKind.THOUGHT && !curSteps.last().isCompleted) {
                                                                    curSteps.dropLast(1) + curSteps.last().copy(
                                                                        detail = thoughtText,
                                                                        durationSeconds = duration,
                                                                        isCompleted = isDone
                                                                    )
                                                                } else {
                                                                    curSteps.map { it.copy(isCompleted = true) } + thoughtStep
                                                                }
                                                                msg.copy(thinking = thoughtText.ifBlank { msg.thinking }, steps = updated)
                                                            } else msg
                                                        }
                                                    }
                                                }
                                                if (isDone) {
                                                    liveThoughtDurations.add(duration)
                                                    thoughtSeq++
                                                    activeThoughtStartMs = 0L
                                                    activeThoughtSb.clear()
                                                }
                                            } else if (stepType == "agent_response") {
                                                val respDur = stepUpdate.optDouble("duration_seconds", 0.0).toInt()
                                                if (respDur > 0) {
                                                    lastAgentResponseDurationSec = respDur
                                                }
                                                val textDelta = stepUpdate.optString("text_delta", "")
                                                if (textDelta.isNotEmpty()) {
                                                    synchronized<Unit>(activeNotificationSteps) {
                                                        if (activeNotificationSteps.isEmpty()) {
                                                            ForegroundNotification.updateExecution(
                                                                notification, context.getString(R.string.notification_agent_responding)
                                                            )
                                                        }
                                                    }
                                                    outputSb.append(textDelta)
                                                    val now = System.currentTimeMillis()
                                                    if (now - lastStreamUpdateMs > 200L) {
                                                        lastStreamUpdateMs = now
                                                        val currentOutput = outputSb.toString()
                                                        updateConvMessages(convId) { list ->
                                                            list.map { msg ->
                                                                if (msg.id == assistantMsgId) {
                                                                    val finalizedSteps = msg.steps.map { step ->
                                                                        if (step.kind == AgentStepKind.THOUGHT && !step.isCompleted) {
                                                                            step.copy(isCompleted = true)
                                                                        } else step
                                                                    }
                                                                    msg.copy(content = currentOutput, steps = finalizedSteps)
                                                                } else msg
                                                            }
                                                        }
                                                        persistStreamSnapshot()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    "result" -> {
                                        val resultObj = json.optJSONObject("result")
                                        val finalResponse = resultObj?.optString("response")
                                        if (!finalResponse.isNullOrBlank()) {
                                            TerminalSessionManager.appendAgyLine(finalResponse)
                                            outputSb.clear()
                                            outputSb.append(finalResponse)
                                            val currentOutput = outputSb.toString().trim()
                                            val liveParsed = parseTranscriptTurn(context, activeCliConvId)
                                            val liveThinking = liveParsed.thinking
                                            val liveTranscriptSteps = liveParsed.steps
                                            updateConvMessages(convId) { list ->
                                                list.map { msg ->
                                                    if (msg.id == assistantMsgId) {
                                                        msg.copy(
                                                            content = currentOutput,
                                                            thinking = liveThinking ?: msg.thinking,
                                                            steps = liveTranscriptSteps ?: msg.steps
                                                        )
                                                    } else msg
                                                }
                                            }
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                TerminalSessionManager.appendAgyLine(line)
                                outputSb.append(line).append("\n")
                                val now = System.currentTimeMillis()
                                if (now - lastStreamUpdateMs > 250L) {
                                    lastStreamUpdateMs = now
                                    val currentOutput = outputSb.toString()
                                    updateConvMessages(convId) { list ->
                                        list.map { msg ->
                                            if (msg.id == assistantMsgId) {
                                                msg.copy(content = currentOutput)
                                            } else msg
                                        }
                                    }
                                    persistStreamSnapshot()
                                }
                            }
                        } else if (trimmed.isNotEmpty()) {
                            if (!trimmed.startsWith("Get:") && !trimmed.startsWith("#") && !trimmed.startsWith("Unpacking")) {
                                TerminalSessionManager.appendAgyLine(line)
                                outputSb.append(line).append("\n")
                                val now = System.currentTimeMillis()
                                if (now - lastStreamUpdateMs > 250L) {
                                    lastStreamUpdateMs = now
                                    val currentOutput = outputSb.toString()
                                    updateConvMessages(convId) { list ->
                                        list.map { msg ->
                                            if (msg.id == assistantMsgId) {
                                                msg.copy(content = currentOutput)
                                            } else msg
                                        }
                                    }
                                    persistStreamSnapshot()
                                }
                            }
                        }
                    }

                        val useAcp = currentSec != "request review" && currentSec != "request_review"
                        exitCode = if (useAcp) {
                            EngineExecutor.executeAgyAcpTurn(
                                context = context,
                                prompt = currentPrompt,
                                cliModelId = sendCliId.ifBlank { null },
                                thinkingEffort = thinkingBudget.value,
                                sessionToResume = sessionToResume,
                                workingDir = validWsDir,
                                conversationId = convId,
                                onOutputLine = onAgyLine
                            ).let { acpCode ->
                                if (acpCode == EngineExecutor.ACP_UNAVAILABLE) {
                                    EngineExecutor.executeAgy(context, args, workingDir = validWsDir, conversationId = convId, onOutputLine = onAgyLine)
                                } else if (acpCode != 0 && AuthModeStore.isGeminiKeyMode(context) && isLiveModelNotFound(outputSb.toString())) {
                                    // The ACP turn itself failed with a
                                    // model-not-found: the variant ID does
                                    // not exist on the backend. Retry once
                                    // through print, which uses the base
                                    // ID (see printCliId above).
                                    addLog("Model", "ACP turn failed with model-not-found; retrying print with base model $printCliId")
                                    EngineExecutor.executeAgy(context, args, workingDir = validWsDir, conversationId = convId, onOutputLine = onAgyLine)
                                } else acpCode
                            }
                        } else {
                            EngineExecutor.executeAgy(context, args, workingDir = validWsDir, conversationId = convId, onOutputLine = onAgyLine)
                        }

                        if (outputSb.isNotEmpty()) {
                            val finalCurrentOutput = outputSb.toString()
                            updateConvMessages(convId) { list ->
                                list.map { msg ->
                                    if (msg.id == assistantMsgId && msg.content != finalCurrentOutput) {
                                        msg.copy(content = finalCurrentOutput)
                                    } else msg
                                }
                            }
                        }

                        val outputStr = outputSb.toString()
                        authRequired = outputStr.contains("authentication required", ignoreCase = true) ||
                                outputStr.contains("authentication failed", ignoreCase = true) ||
                                outputStr.contains("visit the url to log in", ignoreCase = true)

                        val intermediateParsed = parseTranscriptTurn(context, activeCliConvId)
                        val transcriptResponse = intermediateParsed.assistantResponse
                        val hasTextOutput = outputSb.isNotBlank() || !transcriptResponse.isNullOrBlank()
                        val liveTranscriptSteps = intermediateParsed.steps
                        val hasExecutedSteps = !liveTranscriptSteps.isNullOrEmpty()

                        if (exitCode != 0 || authRequired || hasTextOutput || !hasExecutedSteps) {
                            autoContinue = false
                        } else {
                            addLog("Agent", "Turn $currentTurn completed with intermediate tool execution. Continuing to next turn for completion...")
                        }
                    }

                    turnFinished.set(true)
                    authDelegate.setPendingAuthUrl(null)

                    if (exitCode == 0) {
                        OAuthManager.checkAndImportExistingToken(context)
                        OAuthManager.syncCompanionStateFiles(context)
                        refreshAuthState(context)
                    } else if (authRequired) {
                        authDelegate.showGoogleSignInDialog()
                    }

                    val elapsedSec = ((System.currentTimeMillis() - turnStartTime) / 1000).coerceAtLeast(1)
                    val durText = if (elapsedSec >= 60) "${elapsedSec / 60}m" else "${elapsedSec}s"
                    val turnChanges = computeTurnFileChanges(context, workspacePath.value)

                    val currentSteps = conversationLiveMessages[convId]?.find { it.id == assistantMsgId }?.steps.orEmpty()
                    val finalParsed = parseTranscriptTurn(context, activeCliConvId)
                    val finalThinking = finalParsed.thinking
                        ?: currentSteps.find { it.kind == AgentStepKind.THOUGHT }?.detail

                    val transcriptSteps = finalParsed.steps
                    val finalSteps = if (!transcriptSteps.isNullOrEmpty()) {
                        val liveThoughtSteps = currentSteps.filter { it.kind == AgentStepKind.THOUGHT }
                        var thoughtIdx = 0
                        transcriptSteps.map { step ->
                            if (step.kind == AgentStepKind.THOUGHT) {
                                val resolvedDur = step.durationSeconds
                                    ?: liveThoughtDurations.getOrNull(thoughtIdx)
                                    ?: liveThoughtSteps.getOrNull(thoughtIdx)?.durationSeconds
                                    ?: if (thoughtIdx == 0 && lastAgentResponseDurationSec > 0) lastAgentResponseDurationSec else null
                                thoughtIdx++
                                step.copy(durationSeconds = resolvedDur, isCompleted = true)
                            } else {
                                step
                            }
                        }
                    } else if (currentSteps.isNotEmpty()) {
                        val hasThought = currentSteps.any { it.kind == AgentStepKind.THOUGHT }
                        if (!hasThought && finalThinking != null) {
                            val thoughtStep = AgentExecutionStep(
                                id = "step_thought_final",
                                kind = AgentStepKind.THOUGHT,
                                title = context.getString(R.string.chat_step_thought),
                                detail = finalThinking,
                                durationSeconds = elapsedSec.toInt(),
                                isCompleted = true
                            )
                            listOf(thoughtStep) + currentSteps.map { it.copy(isCompleted = true) }
                        } else {
                            currentSteps.map { it.copy(isCompleted = true) }
                        }
                    } else if (finalThinking != null) {
                        listOf(
                            AgentExecutionStep(
                                id = "step_thought_final",
                                kind = AgentStepKind.THOUGHT,
                                title = context.getString(R.string.chat_step_thought),
                                detail = finalThinking,
                                durationSeconds = elapsedSec.toInt(),
                                isCompleted = true
                            )
                        )
                    } else {
                        emptyList()
                    }

                    val transcriptResponse = finalParsed.assistantResponse
                    // A model with a cached CHAT verdict can still hit its
                    // live quota mid-turn. The executor then prints the raw
                    // 429 dump into the output: replace it with the clean
                    // quota message and record the 429, so the model hides
                    // and the next send is blocked until the retry time
                    // passes. Key mode only; the selection stays, the
                    // limit is temporary.
                    // Probe entries are keyed by base IDs: record a live
                    // failure under the base of the sent ID, which may
                    // hold an effort variant suffix.
                    val liveModelBaseId = AgyModelsService.baseIdOf(cliId)
                    val liveQuotaEntry = if (exitCode != 0 && !authRequired && cliId.isNotBlank() &&
                        AuthModeStore.isGeminiKeyMode(context) && isLiveQuotaFailure(outputSb.toString())
                    ) {
                        val entry = GeminiModelProbeService.recordLiveQuotaFailure(context, liveModelBaseId, outputSb.toString())
                        addLog("Model", "Live 429 recorded for $liveModelBaseId: ${entry.verdict} (retry ${entry.retrySeconds}s)")
                        entry
                    } else null
                    // A fallback turn whose model endpoint is
                    // unavailable (HTTP 503) must not dump the raw CLI
                    // error into the chat: show the clean message
                    // instead, and record the 503 so Usage and the
                    // picker show the overload label until the model
                    // recovers. Key mode only, mirroring the live-429
                    // handling above.
                    val liveUnavailableEntry = if (exitCode != 0 && !authRequired && cliId.isNotBlank() &&
                        AuthModeStore.isGeminiKeyMode(context) && liveQuotaEntry == null &&
                        isLiveModelUnavailable(outputSb.toString())
                    ) {
                        val entry = GeminiModelProbeService.recordLiveUnavailable(context, liveModelBaseId, outputSb.toString())
                        addLog("Model", "Live 503 recorded for $liveModelBaseId (retry ${entry.retrySeconds}s)")
                        entry
                    } else null
                    val liveUnavailable = liveUnavailableEntry != null
                    val finalContent = if (exitCode != 0 && authRequired) {
                        context.getString(R.string.chat_auth_required_error)
                    } else if (liveQuotaEntry != null) {
                        buildQuotaBlockedMessage(context, liveModelBaseId, liveQuotaEntry)
                    } else if (liveUnavailable) {
                        context.getString(R.string.chat_model_unavailable_error, selectedModel.value.ifBlank { liveModelBaseId })
                    } else if (outputSb.isNotEmpty()) {
                        outputSb.toString().trim()
                    } else if (!transcriptResponse.isNullOrBlank()) {
                        transcriptResponse
                    } else if (finalSteps.isNotEmpty()) {
                        val executedNames = finalSteps.filter { it.kind != AgentStepKind.THOUGHT }.map { it.title }
                        if (executedNames.isNotEmpty()) {
                            context.getString(R.string.chat_step_execution_finished, executedNames.joinToString(", "))
                        } else {
                            context.getString(R.string.chat_inspection_finished)
                        }
                    } else {
                        context.getString(R.string.chat_task_completed)
                    }

                    addLog("Agent", "Turn completed ($durText). Output: ${finalContent.take(150)}")
                    TerminalSessionManager.appendAgyLine("[AGY] Turn $currentTurn completed ($durText)")

                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                val summaryParts = mutableListOf<String>()
                                if (finalSteps.any { it.kind == AgentStepKind.ANALYZED }) summaryParts.add(context.getString(R.string.chat_action_explored_file))
                                if (finalSteps.any { it.kind == AgentStepKind.COMMAND }) summaryParts.add(context.getString(R.string.chat_action_ran_commands))
                                if (finalSteps.any { it.kind == AgentStepKind.EDITED } || (turnChanges != null && turnChanges.totalFiles > 0)) summaryParts.add(context.getString(R.string.chat_action_edited_file))
                                val actSummary = if (summaryParts.isNotEmpty()) summaryParts.joinToString(", ") else null

                                msg.copy(
                                    status = if (exitCode == 0) MessageStatus.SENT else MessageStatus.ERROR,
                                    content = finalContent,
                                    thinking = finalThinking,
                                    durationText = durText,
                                    actionSummary = actSummary,
                                    fileChanges = turnChanges,
                                    steps = finalSteps
                                )
                            } else msg
                        }
                    }

                    if (notifyOnCompletion.value) {
                        val activeTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                            ?: conversationTitle.value
                        AgentCompletionNotification.notifyTurnFinished(
                            context = context.applicationContext,
                            conversationTitle = activeTitle,
                            responsePreview = finalContent,
                            durationText = durText,
                            isError = exitCode != 0
                        )
                    }

                    if (autoTitleSeed != null && exitCode == 0 && !authRequired && finalContent.isNotBlank()) {
                        launchContextualAutoTitle(
                            context = context.applicationContext,
                            convId = convId,
                            expectedCurrentTitle = autoTitleSeed,
                            userPrompt = prompt,
                            assistantResponse = finalContent
                        )
                    }
                }
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) {
                    updateConvMessages(convId) { list ->
                        list.filter { it.id != assistantMsgId || it.content.isNotBlank() }
                    }
                } else {
                    val errorMsg = context.getString(R.string.chat_execution_error, e.message ?: "")
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(
                                    status = MessageStatus.ERROR,
                                    content = errorMsg,
                                    thinking = null
                                )
                            } else msg
                        }
                    }
                    if (notifyOnCompletion.value) {
                        val activeTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                            ?: conversationTitle.value
                        AgentCompletionNotification.notifyTurnFinished(
                            context = context.applicationContext,
                            conversationTitle = activeTitle,
                            responsePreview = errorMsg,
                            durationText = null,
                            isError = true
                        )
                    }
                }
            } finally {
                stallWatchdogJobs.remove(convId)?.cancel()
                ForegroundNotification.endExecution(notification)
                executionWakeLock.release()
                if (turnGenerations[convId] != generation) {
                    // Superseded (stopped, stalled, or replaced by a newer
                    // turn): this finally must not clear the new turn's
                    // executing flag, process the queue, or overwrite its
                    // messages with this turn's snapshot.
                } else {
                    executingConversations.remove(convId)
                    activeExecutionJobs.remove(convId)
                    if (activeConversationId.value == convId) {
                        mutableIsExecuting.value = false
                        mutableActiveWorkingStatus.value = null
                        mutableRunningTasks.value = emptyList()
                        mutableRunningSubagents.update { list -> list.map { it.copy(isRunning = false) } }
                    } else {
                        mutableIsExecuting.value = executingConversations[activeConversationId.value] == true
                    }
                    val currentList = conversationLiveMessages[convId] ?: if (activeConversationId.value == convId) mutableChatMessages.value else emptyList()
                    if (currentList.isNotEmpty()) {
                        conversationManagerDelegate.updateConversationHistoryDirect { list ->
                            list.map { if (it.id == convId) it.copy(messageCount = currentList.size, timestamp = System.currentTimeMillis()) else it }
                        }
                        saveConversationHistory(context)
                        saveMessagesForConversation(context, convId, currentList)
                    }
                    processNextQueuedMessage(context)
                    refreshUserQuota(context)
                }
            }
        }
        activeExecutionJobs[convId] = job
        job.invokeOnCompletion { ForegroundNotification.endExecution(notification) }
    }

    // A Muse direct-API turn. Unlike the ACP path there is no agent
    // loop, no tools, and no file access: the full conversation
    // history is re-sent as typed Responses input items and the
    // streamed answer becomes the assistant message. The outer
    // executeAiTurn job owns the wake lock, the watchdog, the
    // executing flags, and the finally cleanup; this function only
    // runs the HTTP turn and finalizes the placeholder message.
    // Cancellation (user stop, stall watchdog) disconnects the
    // stream in MuseApiService and surfaces as a
    // CancellationException, which the outer catch handles exactly
    // like an ACP turn stop — so this function rethrows it instead
    // of turning it into an error message.
    private suspend fun runMuseTurn(
        context: Context,
        prompt: String,
        convId: String,
        assistantMsgId: String,
        turnStartTime: Long,
        turnOutputClock: AtomicLong,
        turnFinished: AtomicBoolean
    ) {
        val rawCliId = selectedModelCliId.value?.trim().orEmpty()
        val cliId = AgyModelsService.cleanModelId(rawCliId)
            .takeIf { it.isBlank() || AgyModelsService.isUsableStoredModelId(it) }.orEmpty()
        // The Responses API knows base IDs only: the selection may
        // hold an effort variant ID (the exact picker ID), so the
        // call uses its base, and the effort rides in
        // reasoning.effort instead.
        val baseModelId = AgyModelsService.baseIdOf(cliId)
        val effort = AgyModelsService.effortSuffixOf(cliId)
            ?: AgyModelsService.normalizeEffort(thinkingBudget.value)
        addLog("Agent", "Muse turn started: prompt='${prompt.take(120)}', model='${baseModelId.ifEmpty { "default" }}', effort='${effort ?: "default"}'")
        val history = (conversationLiveMessages[convId] ?: emptyList())
            .filter { it.id != assistantMsgId }
            .mapNotNull { msg ->
                when (msg.role) {
                    MessageRole.USER -> if (msg.content.isNotBlank()) MuseInputMessage("user", msg.content) else null
                    MessageRole.ASSISTANT -> if (msg.content.isNotBlank() && msg.status != MessageStatus.ERROR) MuseInputMessage("assistant", msg.content) else null
                    // System messages carry no user/assistant turn
                    // content for a chat turn, so they are not sent.
                    MessageRole.SYSTEM -> null
                }
            }
        val textSb = StringBuilder()
        try {
            val result = MuseApiService.streamChat(
                context = context,
                modelId = baseModelId,
                effort = effort,
                input = history,
                convId = convId,
                onDelta = { delta ->
                    turnOutputClock.set(System.currentTimeMillis())
                    textSb.append(delta)
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) msg.copy(content = textSb.toString()) else msg
                        }
                    }
                }
            )
            turnFinished.set(true)
            val finalContent = textSb.toString().trim()
            val elapsedSec = (System.currentTimeMillis() - turnStartTime) / 1000
            val durText = if (elapsedSec >= 60) "${elapsedSec / 60}m" else "${elapsedSec}s"
            when (result) {
                is MuseChatResult.Success -> {
                    if (finalContent.isBlank()) {
                        updateConvMessages(convId) { list ->
                            list.map { msg ->
                                if (msg.id == assistantMsgId) {
                                    msg.copy(status = MessageStatus.ERROR, content = context.getString(R.string.chat_execution_error, "empty response"), thinking = null)
                                } else msg
                            }
                        }
                        addLog("Muse", "Turn finished with empty response ($durText)", isError = true)
                        return
                    }
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(status = MessageStatus.SENT, content = finalContent, thinking = null, durationText = durText)
                            } else msg
                        }
                    }
                    addLog("Agent", "Muse turn completed ($durText). Output: ${finalContent.take(150)}")
                    if (notifyOnCompletion.value) {
                        val activeTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                            ?: conversationTitle.value
                        AgentCompletionNotification.notifyTurnFinished(
                            context = context.applicationContext,
                            conversationTitle = activeTitle,
                            responsePreview = finalContent,
                            durationText = durText,
                            isError = false
                        )
                    }
                }
                is MuseChatResult.HttpError -> {
                    val errorText = when (result.code) {
                        429 -> {
                            val entry = MuseModelProbeService.recordLiveRateLimit(context, baseModelId, result.retrySeconds, result.message)
                            buildQuotaBlockedMessage(context, baseModelId, entry)
                        }
                        503 -> {
                            MuseModelProbeService.recordLiveUnavailable(context, baseModelId, result.message)
                            context.getString(R.string.chat_model_unavailable_error, selectedModel.value.ifBlank { baseModelId })
                        }
                        401, 403 -> context.getString(R.string.muse_api_key_invalid_error)
                        else -> context.getString(R.string.chat_execution_error, result.message)
                    }
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(status = MessageStatus.ERROR, content = errorText, thinking = null, durationText = durText)
                            } else msg
                        }
                    }
                    addLog("Muse", "Turn failed: HTTP ${result.code} ($durText)", isError = true)
                    if (notifyOnCompletion.value) {
                        val activeTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                            ?: conversationTitle.value
                        AgentCompletionNotification.notifyTurnFinished(
                            context = context.applicationContext,
                            conversationTitle = activeTitle,
                            responsePreview = errorText,
                            durationText = durText,
                            isError = true
                        )
                    }
                }
                is MuseChatResult.NetworkError -> {
                    val errorText = context.getString(R.string.chat_execution_error, result.message)
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(status = MessageStatus.ERROR, content = errorText, thinking = null, durationText = durText)
                            } else msg
                        }
                    }
                    addLog("Muse", "Turn failed: ${result.message} ($durText)", isError = true)
                    if (notifyOnCompletion.value) {
                        val activeTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                            ?: conversationTitle.value
                        AgentCompletionNotification.notifyTurnFinished(
                            context = context.applicationContext,
                            conversationTitle = activeTitle,
                            responsePreview = errorText,
                            durationText = durText,
                            isError = true
                        )
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            turnFinished.set(true)
            val errorText = context.getString(R.string.chat_execution_error, e.message ?: "")
            updateConvMessages(convId) { list ->
                list.map { msg ->
                    if (msg.id == assistantMsgId) {
                        msg.copy(status = MessageStatus.ERROR, content = errorText, thinking = null)
                    } else msg
                }
            }
            addLog("Muse", "Turn failed: ${e.message}", isError = true)
        }
    }

    // A Codex exec turn. Unlike the ACP path there is no agent loop
    // over stdio JSON-RPC: one `codex exec --json` process runs the
    // turn and streams JSON Lines, which the driver maps to text
    // deltas and execution steps. The outer executeAiTurn job owns
    // the wake lock, the watchdog, the executing flags, and the
    // finally cleanup; this function only runs the exec turn and
    // finalizes the placeholder message. Cancellation (user stop,
    // stall watchdog) destroys the exec process in CodexDriver and
    // surfaces as a CancellationException, which the outer catch
    // handles exactly like an ACP turn stop — so this function
    // rethrows it instead of turning it into an error message.
    private suspend fun runCodexTurn(
        context: Context,
        prompt: String,
        convId: String,
        assistantMsgId: String,
        turnStartTime: Long,
        turnOutputClock: AtomicLong,
        turnFinished: AtomicBoolean,
        workingDir: File?
    ) {
        val rawCliId = selectedModelCliId.value?.trim().orEmpty()
        val cliId = AgyModelsService.cleanModelId(rawCliId)
            .takeIf { it.isBlank() || AgyModelsService.isUsableStoredModelId(it) }.orEmpty()
        // The exec path accepts the catalog ID as-is: OpenAI base IDs
        // and OpenRouter slugs both work as -m values, and the effort
        // rides in config.toml (model_reasoning_effort), not in the ID.
        val effort = AgyModelsService.normalizeEffort(thinkingBudget.value)
        addLog("Agent", "Codex turn started: prompt='${prompt.take(120)}', model='${cliId.ifEmpty { "default" }}', effort='${effort ?: "default"}'")
        val textSb = StringBuilder()
        val steps = mutableListOf<AgentExecutionStep>()
        try {
            val result = CodexDriver.executeExecTurn(
                context = context,
                prompt = prompt,
                modelId = cliId.ifBlank { null },
                effort = effort,
                threadToResume = convIdToCodexThreadId[convId],
                workingDir = workingDir,
                conversationId = convId,
                onTextDelta = { delta ->
                    turnOutputClock.set(System.currentTimeMillis())
                    textSb.append(delta)
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) msg.copy(content = textSb.toString()) else msg
                        }
                    }
                },
                onStep = { step ->
                    turnOutputClock.set(System.currentTimeMillis())
                    steps.add(step)
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) msg.copy(steps = steps.toList()) else msg
                        }
                    }
                },
                onThreadId = { threadId ->
                    convIdToCodexThreadId[convId] = threadId
                    persistCodexSessionMap(context)
                }
            )
            turnFinished.set(true)
            val finalContent = textSb.toString().trim()
            val elapsedSec = (System.currentTimeMillis() - turnStartTime) / 1000
            val durText = if (elapsedSec >= 60) "${elapsedSec / 60}m" else "${elapsedSec}s"
            val finalSteps = steps.toList()
            when (result) {
                is CodexTurnResult.NotInstalled -> {
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(status = MessageStatus.ERROR, content = context.getString(R.string.codex_core_not_installed_error), thinking = null, durationText = durText)
                            } else msg
                        }
                    }
                    addLog("Codex", "Turn failed: Codex core not installed ($durText)", isError = true)
                }
                is CodexTurnResult.Success -> {
                    if (finalContent.isBlank()) {
                        updateConvMessages(convId) { list ->
                            list.map { msg ->
                                if (msg.id == assistantMsgId) {
                                    msg.copy(status = MessageStatus.ERROR, content = context.getString(R.string.chat_execution_error, "empty response"), thinking = null, steps = finalSteps, durationText = durText)
                                } else msg
                            }
                        }
                        addLog("Codex", "Turn finished with empty response ($durText)", isError = true)
                        return
                    }
                    val summaryParts = mutableListOf<String>()
                    if (finalSteps.any { it.kind == AgentStepKind.ANALYZED }) summaryParts.add(context.getString(R.string.chat_action_explored_file))
                    if (finalSteps.any { it.kind == AgentStepKind.COMMAND }) summaryParts.add(context.getString(R.string.chat_action_ran_commands))
                    if (finalSteps.any { it.kind == AgentStepKind.EDITED }) summaryParts.add(context.getString(R.string.chat_action_edited_file))
                    val actSummary = if (summaryParts.isNotEmpty()) summaryParts.joinToString(", ") else null
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(status = MessageStatus.SENT, content = finalContent, thinking = null, durationText = durText, actionSummary = actSummary, steps = finalSteps)
                            } else msg
                        }
                    }
                    val tokenText = if (result.inputTokens != null || result.outputTokens != null) {
                        " Tokens: in=${result.inputTokens ?: "?"} out=${result.outputTokens ?: "?"}."
                    } else ""
                    addLog("Agent", "Codex turn completed ($durText).$tokenText Output: ${finalContent.take(150)}")
                    if (notifyOnCompletion.value) {
                        val activeTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                            ?: conversationTitle.value
                        AgentCompletionNotification.notifyTurnFinished(
                            context = context.applicationContext,
                            conversationTitle = activeTitle,
                            responsePreview = finalContent,
                            durationText = durText,
                            isError = false
                        )
                    }
                }
                is CodexTurnResult.Failed -> {
                    val errorText = when (result.httpCode) {
                        429 -> if (cliId.isNotBlank()) {
                            val entry = CodexModelProbeService.recordLiveRateLimit(context, cliId, null, result.message)
                            buildQuotaBlockedMessage(context, cliId, entry)
                        } else {
                            context.getString(R.string.chat_execution_error, result.message)
                        }
                        503 -> if (cliId.isNotBlank()) {
                            CodexModelProbeService.recordLiveUnavailable(context, cliId, result.message)
                            context.getString(R.string.chat_model_unavailable_error, selectedModel.value.ifBlank { cliId })
                        } else {
                            context.getString(R.string.chat_execution_error, result.message)
                        }
                        401, 403 -> context.getString(R.string.codex_api_key_invalid_error)
                        else -> context.getString(R.string.chat_execution_error, result.message)
                    }
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(status = MessageStatus.ERROR, content = errorText, thinking = null, steps = finalSteps, durationText = durText)
                            } else msg
                        }
                    }
                    addLog("Codex", "Turn failed: ${result.message} ($durText)", isError = true)
                    if (notifyOnCompletion.value) {
                        val activeTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                            ?: conversationTitle.value
                        AgentCompletionNotification.notifyTurnFinished(
                            context = context.applicationContext,
                            conversationTitle = activeTitle,
                            responsePreview = errorText,
                            durationText = durText,
                            isError = true
                        )
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            turnFinished.set(true)
            val errorText = context.getString(R.string.chat_execution_error, e.message ?: "")
            updateConvMessages(convId) { list ->
                list.map { msg ->
                    if (msg.id == assistantMsgId) {
                        msg.copy(status = MessageStatus.ERROR, content = errorText, thinking = null, steps = steps.toList())
                    } else msg
                }
            }
            addLog("Codex", "Turn failed: ${e.message}", isError = true)
        }
    }

    private suspend fun runClaudeTurn(
        context: Context,
        prompt: String,
        convId: String,
        assistantMsgId: String,
        turnStartTime: Long,
        turnOutputClock: AtomicLong,
        turnFinished: AtomicBoolean,
        workingDir: File?
    ) {
        val rawCliId = selectedModelCliId.value?.trim().orEmpty()
        val cliId = AgyModelsService.cleanModelId(rawCliId)
            .takeIf { it.isBlank() || AgyModelsService.isUsableStoredModelId(it) }.orEmpty()
        // The driver accepts the catalog ID as-is: Anthropic IDs
        // ride session/set_model or --model, OpenRouter slugs ride
        // the ANTHROPIC_DEFAULT_*_MODEL env vars. Claude has no
        // effort knob, so none is read here.
        addLog("Agent", "Claude turn started: prompt='${prompt.take(120)}', model='${cliId.ifEmpty { "default" }}'")
        val textSb = StringBuilder()
        val steps = mutableListOf<AgentExecutionStep>()
        try {
            val result = ClaudeDriver.executeTurn(
                context = context,
                prompt = prompt,
                modelId = cliId.ifBlank { null },
                sessionToResume = convIdToClaudeSessionId[convId],
                workingDir = workingDir,
                conversationId = convId,
                onTextDelta = { delta ->
                    turnOutputClock.set(System.currentTimeMillis())
                    if (delta.isNotEmpty()) {
                        textSb.append(delta)
                        updateConvMessages(convId) { list ->
                            list.map { msg ->
                                if (msg.id == assistantMsgId) msg.copy(content = textSb.toString()) else msg
                            }
                        }
                    }
                },
                onStep = { step ->
                    turnOutputClock.set(System.currentTimeMillis())
                    steps.add(step)
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) msg.copy(steps = steps.toList()) else msg
                        }
                    }
                },
                onSessionId = { sessionId ->
                    convIdToClaudeSessionId[convId] = sessionId
                    persistClaudeSessionMap(context)
                }
            )
            turnFinished.set(true)
            val finalContent = textSb.toString().trim()
            val elapsedSec = (System.currentTimeMillis() - turnStartTime) / 1000
            val durText = if (elapsedSec >= 60) "${elapsedSec / 60}m" else "${elapsedSec}s"
            val finalSteps = steps.toList()
            when (result) {
                is ClaudeTurnResult.NotInstalled -> {
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(status = MessageStatus.ERROR, content = context.getString(R.string.claude_core_not_installed_error), thinking = null, durationText = durText)
                            } else msg
                        }
                    }
                    addLog("Claude", "Turn failed: Claude core not installed ($durText)", isError = true)
                }
                is ClaudeTurnResult.Success -> {
                    if (finalContent.isBlank()) {
                        updateConvMessages(convId) { list ->
                            list.map { msg ->
                                if (msg.id == assistantMsgId) {
                                    msg.copy(status = MessageStatus.ERROR, content = context.getString(R.string.chat_execution_error, "empty response"), thinking = null, steps = finalSteps, durationText = durText)
                                } else msg
                            }
                        }
                        addLog("Claude", "Turn finished with empty response ($durText)", isError = true)
                        return
                    }
                    val summaryParts = mutableListOf<String>()
                    if (finalSteps.any { it.kind == AgentStepKind.ANALYZED }) summaryParts.add(context.getString(R.string.chat_action_explored_file))
                    if (finalSteps.any { it.kind == AgentStepKind.COMMAND }) summaryParts.add(context.getString(R.string.chat_action_ran_commands))
                    if (finalSteps.any { it.kind == AgentStepKind.EDITED }) summaryParts.add(context.getString(R.string.chat_action_edited_file))
                    val actSummary = if (summaryParts.isNotEmpty()) summaryParts.joinToString(", ") else null
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(status = MessageStatus.SENT, content = finalContent, thinking = null, durationText = durText, actionSummary = actSummary, steps = finalSteps)
                            } else msg
                        }
                    }
                    val tokenText = if (result.inputTokens != null || result.outputTokens != null) {
                        " Tokens: in=${result.inputTokens ?: "?"} out=${result.outputTokens ?: "?"}."
                    } else ""
                    addLog("Agent", "Claude turn completed ($durText).$tokenText Output: ${finalContent.take(150)}")
                    if (notifyOnCompletion.value) {
                        val activeTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                            ?: conversationTitle.value
                        AgentCompletionNotification.notifyTurnFinished(
                            context = context.applicationContext,
                            conversationTitle = activeTitle,
                            responsePreview = finalContent,
                            durationText = durText,
                            isError = false
                        )
                    }
                }
                is ClaudeTurnResult.Failed -> {
                    val errorText = when (result.httpCode) {
                        429 -> if (cliId.isNotBlank()) {
                            val entry = ClaudeModelProbeService.recordLiveRateLimit(context, cliId, null, result.message)
                            buildQuotaBlockedMessage(context, cliId, entry)
                        } else {
                            context.getString(R.string.chat_execution_error, result.message)
                        }
                        503 -> if (cliId.isNotBlank()) {
                            ClaudeModelProbeService.recordLiveUnavailable(context, cliId, result.message)
                            context.getString(R.string.chat_model_unavailable_error, selectedModel.value.ifBlank { cliId })
                        } else {
                            context.getString(R.string.chat_execution_error, result.message)
                        }
                        401, 403 -> context.getString(R.string.claude_api_key_invalid_error)
                        else -> context.getString(R.string.chat_execution_error, result.message)
                    }
                    updateConvMessages(convId) { list ->
                        list.map { msg ->
                            if (msg.id == assistantMsgId) {
                                msg.copy(status = MessageStatus.ERROR, content = errorText, thinking = null, steps = finalSteps, durationText = durText)
                            } else msg
                        }
                    }
                    addLog("Claude", "Turn failed: ${result.message} ($durText)", isError = true)
                    if (notifyOnCompletion.value) {
                        val activeTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                            ?: conversationTitle.value
                        AgentCompletionNotification.notifyTurnFinished(
                            context = context.applicationContext,
                            conversationTitle = activeTitle,
                            responsePreview = errorText,
                            durationText = durText,
                            isError = true
                        )
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            turnFinished.set(true)
            val errorText = context.getString(R.string.chat_execution_error, e.message ?: "")
            updateConvMessages(convId) { list ->
                list.map { msg ->
                    if (msg.id == assistantMsgId) {
                        msg.copy(status = MessageStatus.ERROR, content = errorText, thinking = null, steps = steps.toList())
                    } else msg
                }
            }
            addLog("Claude", "Turn failed: ${e.message}", isError = true)
        }
    }

    private fun launchContextualAutoTitle(
        context: Context,
        convId: String,
        expectedCurrentTitle: String,
        userPrompt: String,
        assistantResponse: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val generated = ConversationTitleGenerator.generateContextualTitle(
                    context = context,
                    userPrompt = userPrompt,
                    assistantResponse = assistantResponse,
                    availableModels = mutableCliModels.value,
                    fallbackModelId = selectedModelCliId.value
                ) ?: return@launch

                val currentStoredTitle = conversationHistory.value.firstOrNull { it.id == convId }?.title
                if (currentStoredTitle != expectedCurrentTitle) {
                    return@launch
                }

                conversationManagerDelegate.renameConversation(
                    newTitle = generated,
                    summaryId = convId,
                    context = context,
                    onLog = ::addLog
                )
            } catch (e: Exception) {
                addLog("Conversation", "Auto-title skipped: ${e.message}")
            }
        }
    }

    suspend fun computeTurnFileChanges(context: Context, workspacePath: String?): TurnFileChanges? = withContext(Dispatchers.IO) {
        val root = workspacePath?.let { File(it) } ?: return@withContext null
        if (!root.exists() || !root.isDirectory || !File(root, ".git").exists()) return@withContext null

        val fileList = mutableListOf<ChangedFileDetail>()
        var totalAdd = 0
        var totalDel = 0

        try {
            val statusMap = mutableMapOf<String, String>()
            EngineExecutor.executeCommand(context, "cd '${root.absolutePath}' && git status --porcelain 2>/dev/null") { line, exitCode ->
                val trimmed = line.trim()
                if (trimmed.length >= 3) {
                    val st = trimmed.substring(0, 2).trim()
                    val path = parsePorcelainPath(trimmed.substring(2).trim())
                    val statusDesc = when {
                        st.contains("D") -> "D"
                        st.contains("A") || st.contains("?") -> "A"
                        else -> "M"
                    }
                    statusMap[path] = statusDesc
                }
            }

            val numstats = mutableListOf<Triple<String, Int, Int>>()
            EngineExecutor.executeCommand(context, "cd '${root.absolutePath}' && git diff --numstat 2>/dev/null") { line, exitCode ->
                val parts = line.trim().split(Regex("""\s+"""))
                if (parts.size >= 3) {
                    val add = parts[0].toIntOrNull() ?: 0
                    val del = parts[1].toIntOrNull() ?: 0
                    val path = parts[2].trim().trim('"', '\'')
                    numstats.add(Triple(path, add, del))
                }
            }

            val diffsMap = mutableMapOf<String, String>()
            if (numstats.isNotEmpty() && numstats.size <= 30) {
                val combinedDiffSb = StringBuilder()
                EngineExecutor.executeCommand(context, "cd '${root.absolutePath}' && git diff -U3 2>/dev/null | head -n 1200") { line, isErr ->
                    combinedDiffSb.append(line).append("\n")
                }
                val fullDiff = combinedDiffSb.toString()
                if (fullDiff.isNotBlank()) {
                    val fileBlocks = fullDiff.split(Regex("""(?=diff --git)"""))
                    for (block in fileBlocks) {
                        val headerMatch = Regex("""diff --git a/(.+?) b/""").find(block)
                        if (headerMatch != null) {
                            val p = headerMatch.groupValues[1].trim()
                            diffsMap[p] = block.take(5000)
                        }
                    }
                }
            }

            for ((path, add, del) in numstats) {
                totalAdd += add
                totalDel += del
                val st = statusMap[path] ?: "M"
                val diffContent = diffsMap[path] ?: context.getString(R.string.chat_diff_file_modified, add, del)
                fileList.add(
                    ChangedFileDetail(
                        name = path.substringAfterLast('/'),
                        relativePath = path,
                        status = st,
                        additions = add,
                        deletions = del,
                        diff = diffContent
                    )
                )
            }

            for ((path, st) in statusMap) {
                if (fileList.none { it.relativePath == path }) {
                    val diffContent = diffsMap[path] ?: if (st == "A") context.getString(R.string.chat_diff_new_file_created) else context.getString(R.string.chat_diff_file_deleted)
                    fileList.add(
                        ChangedFileDetail(
                            name = path.substringAfterLast('/'),
                            relativePath = path,
                            status = st,
                            additions = if (st == "A") 1 else 0,
                            deletions = if (st == "D") 1 else 0,
                            diff = diffContent
                        )
                    )
                    if (st == "A") totalAdd++
                    if (st == "D") totalDel++
                }
            }
        } catch (e: Throwable) {}

        if (fileList.isNotEmpty()) {
            TurnFileChanges(
                totalFiles = fileList.size,
                totalAdditions = totalAdd,
                totalDeletions = totalDel,
                files = fileList
            )
        } else null
    }

    private fun extractPathFromParams(params: JSONObject?): String =
        TranscriptTurnParser.extractPathFromParams(params)

    private fun extractFileNameFromPath(path: String, fallback: String = "file"): String =
        TranscriptTurnParser.extractFileNameFromPath(path, fallback)

    fun findActiveTranscriptFile(context: Context, cliConvId: String?): File? =
        TranscriptTurnParser.findActiveTranscriptFile(context, cliConvId)

    fun parseTranscriptTurn(context: Context, cliConvId: String?): ParsedTranscriptTurn =
        TranscriptTurnParser.parseTranscriptTurn(context, cliConvId)

    fun extractStepsFromCliTranscript(context: Context, cliConvId: String?): List<AgentExecutionStep>? =
        TranscriptTurnParser.parseTranscriptTurn(context, cliConvId).steps

    fun extractAllThinkingFromCliTranscript(context: Context, cliConvId: String?): String? =
        TranscriptTurnParser.parseTranscriptTurn(context, cliConvId).thinking

    fun extractAssistantResponseFromCliTranscript(context: Context, cliConvId: String?): String? =
        TranscriptTurnParser.parseTranscriptTurn(context, cliConvId).assistantResponse
}
