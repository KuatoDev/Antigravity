package id.vern.antigravity.oauth

import android.content.Context

// One provider an account or key can belong to. Phase 1 registers
// the two agy-backed providers; Phase 2 added the Muse direct-API
// provider, Phase 3 the Codex CLI core, and Phase 4 the Claude
// Code core. Later phases add entries (and cores) here without
// touching callers that only need a provider id.
//
// Per-provider launch fields exist so later cores do not have to fit
// the agy spawn shape. The Claude core (decision 8 Dec 2026) runs the
// stock Anthropic linux-arm64 glibc binary through the app's own glibc
// loader (gtbuchanan/claude-code-termux mechanism: no patchelf, NDK
// launcher + LD_PRELOAD shims, official claude-agent-acp adapter —
// the Go adapter publishes no release binaries), so it needs its
// own binary path, loader args, and env overrides. In particular,
// LD_PRELOAD must be SET on the Claude path only: EngineExecutor
// removes it at every agy spawn site, and that removal stays the
// default for providers whose envOverrides do not set it. The
// Claude driver sets it per spawn (shim paths are runtime filesDir
// paths, not constants), so envOverrides stays empty here.
//
// A provider is not just a key value. Claude can also run against
// OpenRouter instead of Anthropic directly (OpenRouter Claude Code
// guide, verified 8 Dec 2026): ANTHROPIC_BASE_URL points at
// https://openrouter.ai/api (no /v1), the OpenRouter key goes in
// ANTHROPIC_AUTH_TOKEN, ANTHROPIC_API_KEY is set explicitly empty or
// the CLI falls back to Anthropic, and the model comes from
// ANTHROPIC_DEFAULT_OPUS/SONNET/HAIKU_MODEL. The same shape plugs a
// Muse key into the Claude core (Meta Model API docs, verified
// 8 Dec 2026): ANTHROPIC_BASE_URL is https://api.meta.ai (the CLI
// appends /v1/messages), the MODEL_API_KEY goes in
// ANTHROPIC_AUTH_TOKEN as a bearer token, and ANTHROPIC_MODEL plus
// the DEFAULT_* vars pin every alias to a Muse model, so Muse
// drives the full Claude Code agent instead of chat only. baseUrl
// carries the endpoint override; keyEnvVar names the env var the
// ring's key value is written to at spawn, so an OpenRouter or
// Muse key becomes a provider entry under the Claude core without
// a new storage shape.
data class ProviderInfo(
    val id: String,
    val core: String,
    val authMode: AuthMode,
    val binaryPath: String? = null,
    val loaderArgs: List<String> = emptyList(),
    val baseUrl: String? = null,
    val keyEnvVar: String? = null,
    val envOverrides: Map<String, String> = emptyMap()
)

enum class KeyKind {
    GEMINI_API_KEY,
    ANTHROPIC_API_KEY,
    OPENROUTER_API_KEY,
    OPENAI_API_KEY,
    MODEL_API_KEY
}

// One core and the key kinds it can plug in. Keys live once in a
// shared vault; a core's picker lists the compatible keys from that
// pool, so the user never re-enters the same key for another core.
// A raw Gemini API key plugs into agy only, never directly into
// Claude Code: Gemini models under the Claude core go through an
// OpenRouter key with a google/gemini-... model override. An
// OpenRouter key plugs into Claude Code and into Codex as a custom
// provider, since OpenRouter speaks the OpenAI-compatible protocol.
// A Muse key plugs into the Muse direct provider (chat only) and
// into the Claude core, where Meta's Anthropic-compatible Messages
// endpoint lets Muse drive the full agent with terminal and file
// tools — the same stored key, never re-entered.
// One feature surface a core can actually back. The UI reads
// this set instead of scattered core-id checks: a core only
// shows or enables what it supports (Phase 5, Vern 8 Dec 2026:
// "sesuaikan semua fitur yg ada di aplikasi sesuai dengan core
// yang dipakai"). Muse is direct-API chat-only, so its set is
// empty — no terminal, no file workspace, no attachments, no
// mentions or slash menu. Codex and Claude are file-capable CLI
// cores with their own config, but neither backs agy's
// skills/plugins/marketplace, its CLI slash commands, its
// permission presets, or its core service. Attachments are
// staged only on the agy turn path today, so only agy lists
// ATTACHMENTS; offering the attach button on another core would
// silently drop the files. Terminal Logs is app logging, not a
// core feature, and is deliberately not a capability: it stays
// visible for every core. CORE_UPDATE marks the cores with an
// installable binary the app can update in place (agy, Codex,
// Claude): the chat top bar shows its update button only when
// the active core carries this capability and that core has an
// update available (Vern, 8 Dec 2026). Muse is direct-API —
// there is no core binary, so there is never an update button.
enum class CoreCapability {
    TERMINAL,
    SHELL_COMMANDS,
    FILE_WORKSPACE,
    ATTACHMENTS,
    MENTIONS,
    SLASH_COMMANDS,
    AGY_CUSTOMIZATIONS,
    AGY_PERMISSIONS,
    AGENT_OVERVIEW,
    AGY_AGENT_ACTIVITY,
    OAUTH_QUOTA,
    AGY_CORE_SERVICE,
    USERSPACE_BOOTSTRAP,
    CORE_UPDATE
}

data class CoreInfo(
    val id: String,
    val supportedKeyKinds: List<KeyKind>,
    val capabilities: Set<CoreCapability> = emptySet()
)

object ProviderRegistry {
    val ANTIGRAVITY = ProviderInfo(id = "antigravity", core = "agy", authMode = AuthMode.ANTIGRAVITY)
    val GEMINI = ProviderInfo(id = "gemini", core = "agy", authMode = AuthMode.GEMINI_KEY)
    // Muse is a direct-API provider: no CLI binary, no ACP — the
    // driver calls https://api.meta.ai/v1 with a MODEL_API_KEY.
    val MUSE = ProviderInfo(id = "muse", core = CORE_MUSE, authMode = AuthMode.MUSE, baseUrl = "https://api.meta.ai/v1", keyEnvVar = "MODEL_API_KEY")
    // Codex is a CLI core like agy, but its binary is the upstream
    // static musl build (codex-aarch64-unknown-linux-musl.tar.gz):
    // it execs directly, with no glibc loader in front of it, so
    // loaderArgs stays empty. The driver runs `codex exec --json`
    // (no ACP adapter exists as a release binary), and the auth key
    // env var depends on the active key kind: OPENAI_API_KEY for an
    // OpenAI key, OPENROUTER_API_KEY for an OpenRouter key (custom
    // provider via config.toml). keyEnvVar therefore stays null
    // here — CodexApiService.resolveEndpoint picks it per key.
    val CODEX = ProviderInfo(id = "codex", core = CORE_CODEX, authMode = AuthMode.CODEX, baseUrl = "https://api.openai.com/v1")
    // Claude is a CLI core like agy: the stock Anthropic glibc
    // binary runs through the app's own glibc loader, started by
    // the app launcher with the LD_PRELOAD shims armed (see
    // ClaudeInstaller / ClaudeDriver). binaryPath and loaderArgs
    // stay unset here — both are runtime filesDir paths the
    // installer resolves. The auth key env var depends on the
    // active key kind: ANTHROPIC_API_KEY for an Anthropic key,
    // ANTHROPIC_AUTH_TOKEN (plus ANTHROPIC_API_KEY explicitly
    // empty) for an OpenRouter or Muse key. keyEnvVar therefore
    // stays null here — ClaudeApiService.resolveEndpoint picks it
    // per key, and baseUrl is the Anthropic default an OpenRouter
    // or Muse key overrides per entry.
    val CLAUDE = ProviderInfo(id = "claude", core = CORE_CLAUDE, authMode = AuthMode.CLAUDE, baseUrl = "https://api.anthropic.com")

    val providers: List<ProviderInfo> = listOf(ANTIGRAVITY, GEMINI, MUSE, CODEX, CLAUDE)

    const val CORE_AGY = "agy"
    const val CORE_CLAUDE = "claude"
    const val CORE_CODEX = "codex"
    const val CORE_MUSE = "muse"

    // The file-capable CLI cores share one capability shape: a
    // workspace they can read and edit, the app terminal and
    // shell commands in that workspace, file mentions, the
    // agent overview panel, the userspace bootstrap the
    // terminal (and, for Claude, the loader) runs on, and an
    // in-place core update the top bar can offer.
    private val fileCoreCapabilities: Set<CoreCapability> = setOf(
        CoreCapability.TERMINAL,
        CoreCapability.SHELL_COMMANDS,
        CoreCapability.FILE_WORKSPACE,
        CoreCapability.MENTIONS,
        CoreCapability.AGENT_OVERVIEW,
        CoreCapability.USERSPACE_BOOTSTRAP,
        CoreCapability.CORE_UPDATE
    )

    val cores: List<CoreInfo> = listOf(
        CoreInfo(
            CORE_AGY,
            listOf(KeyKind.GEMINI_API_KEY),
            fileCoreCapabilities + setOf(
                CoreCapability.ATTACHMENTS,
                CoreCapability.SLASH_COMMANDS,
                CoreCapability.AGY_CUSTOMIZATIONS,
                CoreCapability.AGY_PERMISSIONS,
                CoreCapability.AGY_CORE_SERVICE,
                CoreCapability.AGY_AGENT_ACTIVITY
            )
        ),
        CoreInfo(CORE_CLAUDE, listOf(KeyKind.ANTHROPIC_API_KEY, KeyKind.OPENROUTER_API_KEY, KeyKind.MODEL_API_KEY), fileCoreCapabilities),
        CoreInfo(CORE_CODEX, listOf(KeyKind.OPENAI_API_KEY, KeyKind.OPENROUTER_API_KEY), fileCoreCapabilities),
        CoreInfo(CORE_MUSE, listOf(KeyKind.MODEL_API_KEY))
    )

    fun coreInfo(coreId: String): CoreInfo? =
        cores.firstOrNull { it.id == coreId }

    fun supportedKeyKinds(coreId: String): List<KeyKind> =
        coreInfo(coreId)?.supportedKeyKinds ?: emptyList()

    fun isKeyCompatible(kind: KeyKind, coreId: String): Boolean =
        kind in supportedKeyKinds(coreId)

    fun compatibleKeys(keys: List<ApiKeyEntry>, coreId: String): List<ApiKeyEntry> =
        keys.filter { isKeyCompatible(it.kind, coreId) }

    fun capabilities(coreId: String): Set<CoreCapability> =
        coreInfo(coreId)?.capabilities ?: emptySet()

    fun hasCapability(coreId: String, capability: CoreCapability): Boolean =
        capability in capabilities(coreId)

    // The active core's capabilities, with the one provider-level
    // split: Google account quota exists only on the agy core in
    // OAuth mode. Gemini-key mode and every other core read
    // availability from their probe instead.
    fun currentCapabilities(context: Context): Set<CoreCapability> {
        val coreId = AuthModeStore.getActiveCore(context)
        val base = capabilities(coreId)
        return if (coreId == CORE_AGY && AuthModeStore.getMode(context) == AuthMode.ANTIGRAVITY) {
            base + CoreCapability.OAUTH_QUOTA
        } else {
            base
        }
    }

    fun hasCurrentCapability(context: Context, capability: CoreCapability): Boolean =
        capability in currentCapabilities(context)

    fun forAuthMode(mode: AuthMode): ProviderInfo =
        providers.firstOrNull { it.authMode == mode } ?: GEMINI

    // The active core decides the provider: when Muse, Codex, or
    // Claude is active the provider is that core regardless of the
    // stored agy auth mode (the mode is preserved while another
    // core is active, so switching back to agy restores it).
    fun currentProvider(context: Context): ProviderInfo {
        when (AuthModeStore.getActiveCore(context)) {
            CORE_MUSE -> return MUSE
            CORE_CODEX -> return CODEX
            CORE_CLAUDE -> return CLAUDE
        }
        return forAuthMode(AuthModeStore.getMode(context))
    }

    fun currentProviderId(context: Context): String = currentProvider(context).id
}
