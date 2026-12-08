package id.vern.antigravity.oauth

import android.content.Context

// One provider an account or key can belong to. Phase 1 registers
// the two agy-backed providers; later phases add entries (and cores)
// here without touching callers that only need a provider id.
//
// Per-provider launch fields exist so later cores do not have to fit
// the agy spawn shape. The Claude core (decision 8 Dec 2026) runs the
// stock Anthropic linux-arm64 glibc binary through the app's own glibc
// loader (gtbuchanan/claude-code-termux mechanism: no patchelf, NDK
// launcher + LD_PRELOAD shims, Go claudeacp adapter), so it needs its
// own binary path, loader args, and env overrides. In particular,
// LD_PRELOAD must be SET on the Claude path only: EngineExecutor
// removes it at every agy spawn site, and that removal stays the
// default for providers whose envOverrides do not set it.
data class ProviderInfo(
    val id: String,
    val core: String,
    val authMode: AuthMode,
    val binaryPath: String? = null,
    val loaderArgs: List<String> = emptyList(),
    val envOverrides: Map<String, String> = emptyMap()
)

object ProviderRegistry {
    val ANTIGRAVITY = ProviderInfo(id = "antigravity", core = "agy", authMode = AuthMode.ANTIGRAVITY)
    val GEMINI = ProviderInfo(id = "gemini", core = "agy", authMode = AuthMode.GEMINI_KEY)

    val providers: List<ProviderInfo> = listOf(ANTIGRAVITY, GEMINI)

    fun forAuthMode(mode: AuthMode): ProviderInfo =
        providers.firstOrNull { it.authMode == mode } ?: GEMINI

    fun currentProvider(context: Context): ProviderInfo =
        forAuthMode(AuthModeStore.getMode(context))

    fun currentProviderId(context: Context): String = currentProvider(context).id
}
