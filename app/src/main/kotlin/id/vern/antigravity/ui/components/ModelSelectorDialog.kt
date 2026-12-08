package id.vern.antigravity.ui.components

import id.vern.antigravity.ui.theme.SemanticColors

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import id.vern.antigravity.R
import id.vern.antigravity.data.CodeAssistTier
import id.vern.antigravity.data.SubscriptionTierType
import id.vern.antigravity.data.ModelAvailability
import id.vern.antigravity.data.UserQuotaSummary
import id.vern.antigravity.service.AgyModelsService
import id.vern.antigravity.service.CliModel
import id.vern.antigravity.service.ModelChatVerdict
import id.vern.antigravity.service.ModelProbeSweepState
import id.vern.antigravity.service.ProbeEntry
import id.vern.antigravity.ui.theme.AntigravityBlue
import id.vern.antigravity.ui.theme.AntigravityGreen

data class DisplayAiModel(
    val id: String,
    val name: String,
    val provider: String,
    val description: String,
    val iconRes: Int? = null,
    val iconVector: ImageVector? = null,

    val cliId: String? = null,

    val effortCliIds: Map<String, String> = emptyMap(),

    val efforts: List<String> = emptyList(),

    val descriptionRes: Int? = null
) {

    fun cliIdFor(effort: String?): String? {
        // Reasoning is bound to the model: an effort resolves only to the
        // exact catalog variant registered for it in effortCliIds. There is
        // no substitute variant: an effort this family does not offer
        // resolves to null, never to another effort's model ID. A family
        // with no effort variants at all has a single model ID, and that ID
        // applies to any effort selection.
        if (effort.isNullOrBlank()) return cliId
        if (effortCliIds.isEmpty()) return cliId
        return effortCliIds.entries.firstOrNull { it.key.equals(effort, ignoreCase = true) }?.value
    }
}

fun List<CliModel>.toDisplayAiModels(): List<DisplayAiModel> {
    val grouped = linkedMapOf<String, MutableList<CliModel>>()
    forEach { grouped.getOrPut(it.displayName) { mutableListOf() }.add(it) }
    return grouped.values.map { variants ->
        val first = variants.first()
        val bare = variants.firstOrNull { it.effort.isEmpty() }
        val effortCliIds = variants.filter { it.effort.isNotEmpty() }
            .associate { it.effort to it.cliId }
        val provider = first.provider.ifBlank { AgyModelsService.providerForDisplayName(first.displayName) }
        DisplayAiModel(
            id = first.displayName,
            name = first.displayName,
            provider = provider,
            description = "",
            descriptionRes = null,
            iconRes = when {
                provider.equals("Google", ignoreCase = true) || first.displayName.contains("Gemini", ignoreCase = true) -> R.drawable.ic_model_gemini
                provider.equals("Anthropic", ignoreCase = true) || first.displayName.contains("Claude", ignoreCase = true) -> R.drawable.ic_model_claude
                provider.equals("OpenAI", ignoreCase = true) || first.displayName.contains("GPT", ignoreCase = true) -> R.drawable.ic_model_gpt
                else -> null
            },
            cliId = bare?.cliId,
            effortCliIds = effortCliIds,
            // Offered efforts are exactly the variants present in this
            // family's catalog (the keys of effortCliIds), so tiers with
            // more variants (e.g. XHigh, Max) appear automatically.
            // EFFORT_LEVELS only supplies the display priority order;
            // catalog efforts outside it follow alphabetically.
            efforts = effortCliIds.keys.sortedWith(
                compareBy<String> { effort ->
                    AgyModelsService.EFFORT_LEVELS.indexOfFirst { it.equals(effort, ignoreCase = true) }
                        .let { index -> if (index >= 0) index else Int.MAX_VALUE }
                }.thenBy { it.lowercase() }
            )
        )
    }
}

internal fun getModelQuotaPercentage(
    modelId: String,
    summary: UserQuotaSummary?
): Pair<Int?, String?> {
    if (summary == null) return Pair(null, null)

    // 1. Find matching model in availableModels
    val matchingAvail = summary.availableModels.firstOrNull { it.matches(modelId) }

    // 2. Find the model's group from server
    val ownerGroup = summary.groups.firstOrNull { group ->
        (matchingAvail?.groupName != null && group.displayName.equals(matchingAvail.groupName, ignoreCase = true)) ||
        group.modelIds.any { it.equals(modelId, ignoreCase = true) || (matchingAvail != null && it.equals(matchingAvail.modelId, ignoreCase = true)) } ||
        group.sharedModels.any { shared ->
            matchingAvail?.matches(shared) == true ||
            id.vern.antigravity.data.AvailableModelInfo.normalizeForMatch(shared) == id.vern.antigravity.data.AvailableModelInfo.normalizeForMatch(modelId)
        }
    } ?: if (matchingAvail != null) {
        summary.groups.firstOrNull { group ->
            (matchingAvail.provider.isNotBlank() && group.displayName.contains(matchingAvail.provider, ignoreCase = true)) ||
            (matchingAvail.displayName.isNotBlank() && group.displayName.contains(matchingAvail.displayName.split(" ").firstOrNull().orEmpty(), ignoreCase = true))
        }
    } else null

    // 3. If a group with buckets was found, derive percentage & subtext from buckets
    if (ownerGroup != null && ownerGroup.buckets.isNotEmpty()) {
        val fiveHB = ownerGroup.buckets.firstOrNull {
            it.window.equals("5h", ignoreCase = true) ||
            it.bucketId.contains("5h", ignoreCase = true) ||
            it.displayName.contains("5h", ignoreCase = true) ||
            it.displayName.contains("Five Hour", ignoreCase = true)
        }
        val weeklyB = ownerGroup.buckets.firstOrNull {
            it.window.equals("weekly", ignoreCase = true) ||
            it.bucketId.contains("weekly", ignoreCase = true) ||
            it.displayName.contains("weekly", ignoreCase = true)
        }

        if (fiveHB != null && weeklyB != null) {
            val sub = "${fiveHB.subtext ?: ""} (Weekly: ${weeklyB.percentage}%)".trim()
            return Pair(fiveHB.percentage, sub)
        } else if (fiveHB != null) {
            return Pair(fiveHB.percentage, fiveHB.subtext)
        } else if (weeklyB != null) {
            return Pair(weeklyB.percentage, weeklyB.subtext)
        } else {
            val b = ownerGroup.buckets.first()
            return Pair(b.percentage, b.subtext)
        }
    }

    // 4. Fallback to model's individual quotaInfo if no group buckets
    if (matchingAvail != null && matchingAvail.percentage != null) {
        val sub = matchingAvail.resetTime?.let { id.vern.antigravity.service.CloudCodeQuotaService.formatSubtext(it) }
        return Pair(matchingAvail.percentage, sub)
    }

    return Pair(null, null)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelSelectorDialog(
    selectedModel: String,
    selectedThinking: String,
    userQuotaSummary: UserQuotaSummary? = null,
    codeAssistTier: CodeAssistTier? = null,
    cliModels: List<CliModel> = emptyList(),
    probeEntries: Map<String, ProbeEntry> = emptyMap(),
    sweepState: ModelProbeSweepState = ModelProbeSweepState(),
    isKeyMode: Boolean = false,
    formatRetryDuration: ((Long) -> String)? = null,
    quotaLabel: ((ProbeEntry) -> String)? = null,
    modelsErrorMessage: String? = null,
    // Shown instead of an empty list when the active provider has
    // no configured key (Muse with no MODEL_API_KEY yet).
    modelsEmptyMessage: String? = null,
    onRetryLoadModels: (() -> Unit)? = null,
    onModelSelected: (model: String, thinking: String, cliId: String?) -> Unit,
    onDismissRequest: () -> Unit
) {
    val context = LocalContext.current
    var showUsageDialog by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val displayedModels = remember(cliModels, probeEntries, selectedThinking, isKeyMode) {
        cliModels
            .filter { model ->
                // NOT_CHAT stays hidden. A 429 model stays visible but
                // disabled (see the card below) so its recovery time
                // remains visible instead of vanishing with the info.
                // Look the verdict up by the base API ID, so a
                // rejected base hides its effort variants as well;
                // probe entries are keyed by base IDs.
                probeEntries[AgyModelsService.baseIdOf(model.cliId)]?.verdict != ModelChatVerdict.NOT_CHAT
            }
            .toDisplayAiModels()
            .filter { display ->
                // Key mode only: a family appears only once its probe
                // has landed for the selected effort — Available
                // appears at once, Limited appears disabled, and
                // families not yet swept do not appear at all. A
                // family whose probe failed stays out too, until a
                // successful probe lands: a failed check must never
                // present the family as available.
                // OAuth lists everything as before.
                if (!isKeyMode) return@filter true
                // Probe entries are keyed by the base API ID: look
                // the family up by its bare ID, not by the variant
                // for the selected effort. Quota is per base model,
                // so one probe verdict governs every effort variant.
                val lookupId = display.cliId ?: display.cliIdFor(selectedThinking)
                val entry = lookupId?.let { probeEntries[it] }
                entry != null && !entry.isCheckFailed()
            }
    }

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        dragHandle = { BottomSheetDefaults.DragHandle() },
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.dialog_model_selector_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    if (codeAssistTier != null) {
                        val tierType = codeAssistTier.tierType
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = when (tierType) {
                                SubscriptionTierType.ULTRA -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.15f)
                                SubscriptionTierType.PRO -> AntigravityBlue.copy(alpha = 0.15f)
                                SubscriptionTierType.ENTERPRISE -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.15f)
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            }
                        ) {
                            Text(
                                text = when (tierType) {
                                    SubscriptionTierType.ULTRA -> stringResource(R.string.account_tier_ultra)
                                    SubscriptionTierType.PRO -> stringResource(R.string.account_tier_pro)
                                    SubscriptionTierType.ENTERPRISE -> stringResource(R.string.account_tier_enterprise)
                                    else -> stringResource(R.string.account_tier_free)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = when (tierType) {
                                    SubscriptionTierType.ULTRA -> MaterialTheme.colorScheme.tertiary
                                    SubscriptionTierType.PRO -> AntigravityBlue
                                    SubscriptionTierType.ENTERPRISE -> MaterialTheme.colorScheme.secondary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Key mode only: while the sweep runs, show what has
                // been checked so far. The list below fills in live
                // as probes land; the line goes away when the sweep
                // finishes. Gated on a non-zero total so a sweep with
                // nothing due never flashes a "0 of 0" line.
                if (isKeyMode && sweepState.sweeping && sweepState.total > 0) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (sweepState.backoff) {
                                stringResource(
                                    R.string.model_probe_paused,
                                    sweepState.checked,
                                    sweepState.total
                                )
                            } else {
                                stringResource(
                                    R.string.model_probe_checking_progress,
                                    sweepState.checked,
                                    sweepState.total
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // A provider with no configured key shows its
                    // not-configured note instead of an empty list.
                    if (displayedModels.isEmpty() && !modelsEmptyMessage.isNullOrBlank()) {
                        Text(
                            text = modelsEmptyMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    }
                    displayedModels.forEach { model ->
                        key(model.id) {
                        val isSelected = model.id.equals(selectedModel, ignoreCase = true) ||
                                model.name.equals(selectedModel, ignoreCase = true) ||
                                model.cliId == selectedModel ||
                                model.effortCliIds.values.contains(selectedModel)
                        val quotaModel = remember(model.id, userQuotaSummary) {
                            userQuotaSummary?.availableModels?.firstOrNull { it.matches(model.id) }
                        }
                        val (quotaPct, quotaSubtext) = remember(model.id, userQuotaSummary) {
                            getModelQuotaPercentage(model.id, userQuotaSummary)
                        }

                        val modelAvailability = quotaModel?.availability
                            ?: if (userQuotaSummary != null && userQuotaSummary.availableModels.isNotEmpty()) {
                                ModelAvailability.UNAVAILABLE
                            } else {
                                ModelAvailability.UNKNOWN
                            }
                        val isAvailableForAccount = modelAvailability != ModelAvailability.UNAVAILABLE

                        // Key mode only: the probe entries are the source
                        // of truth. A 429 model stays visible but disabled,
                        // with its limit and recovery time. The lookup uses
                        // the family's bare base ID — the same ID the send
                        // guard checks — so a 429 on the base disables
                        // every effort variant of the family.
                        val probeEntry = if (isKeyMode) {
                            val lookupId = model.cliId ?: model.cliIdFor(selectedThinking)
                            lookupId?.let { probeEntries[it] }
                        } else null
                        val isProbeLimited = probeEntry?.httpCode == 429
                        // A 503 is a definitive server state (the server
                        // answered "overloaded"), so the family stays
                        // visible but disabled with the overload label,
                        // like a 429 — unlike a failed check, which
                        // stays hidden.
                        val isServerOverloaded = probeEntry?.isServerOverloaded() == true
                        val isCardEnabled = isAvailableForAccount && !isProbeLimited && !isServerOverloaded
                        val probeInfoText = if ((isProbeLimited || isServerOverloaded) && probeEntry != null) {
                            val recoveryText = probeEntry.remainingRetrySeconds(System.currentTimeMillis())
                                ?.takeIf { it > 0 }
                                ?.let { formatRetryDuration?.invoke(it) }
                                ?.let { stringResource(R.string.model_available_again_in, it) }
                            if (isServerOverloaded) {
                                listOfNotNull(stringResource(R.string.model_server_overloaded), recoveryText).joinToString(" · ").takeIf { it.isNotBlank() }
                            } else {
                                val limitText = probeEntry.quotaLimit?.let { limit ->
                                    val label = quotaLabel?.invoke(probeEntry)
                                    if (label != null) "$label · ${stringResource(R.string.model_quota_limit_value, limit)}" else null
                                } ?: quotaLabel?.invoke(probeEntry)
                                listOfNotNull(limitText, recoveryText).joinToString(" · ").takeIf { it.isNotBlank() }
                            }
                        } else null

                        Card(
                            shape = RoundedCornerShape(10.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f)
                                else if (!isCardEnabled) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.15f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                            ),
                            border = if (isSelected) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isCardEnabled) 0.3f else 0.15f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    if (isCardEnabled) {
                                        onModelSelected(model.id, selectedThinking, model.cliIdFor(selectedThinking))
                                    } else if (isProbeLimited || isServerOverloaded) {
                                        Toast.makeText(
                                            context,
                                            probeInfoText ?: context.getString(R.string.model_toast_not_available, model.name),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    } else {
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.model_toast_not_available, model.name),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp)
                                    .alpha(if (isCardEnabled) 1f else 0.55f)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    if (model.iconRes != null) {
                                        Icon(
                                            painter = painterResource(model.iconRes),
                                            contentDescription = null,
                                            tint = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    } else if (model.iconVector != null) {
                                        Icon(
                                            imageVector = model.iconVector,
                                            contentDescription = null,
                                            tint = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = model.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    if (!isAvailableForAccount) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(4.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Lock,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(10.dp),
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Spacer(modifier = Modifier.width(3.dp))
                                                val lockLabel = stringResource(R.string.model_status_unavailable_account)
                                                Text(
                                                    text = lockLabel,
                                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.weight(1f))
                                    if (isSelected) {
                                        Icon(
                                            imageVector = Icons.Default.Check,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }

                                val descText = model.descriptionRes?.let { stringResource(it, model.provider) } ?: model.description
                                if (descText.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = descText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        lineHeight = 16.sp
                                    )
                                }

                                if (probeInfoText != null) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = probeInfoText,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }

                                if (quotaPct != null) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = stringResource(R.string.status_remaining_pct, quotaPct),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (quotaPct > 20) AntigravityGreen else MaterialTheme.colorScheme.error
                                        )
                                        if (!quotaSubtext.isNullOrBlank()) {
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = "· $quotaSubtext",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }

                                if ((model.effortCliIds.size >= 2 || model.efforts.size >= 2) && isSelected && isAvailableForAccount) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                                    Spacer(modifier = Modifier.height(8.dp))

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = stringResource(R.string.model_selector_reasoning),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        model.efforts.forEach { effort ->
                                            val isEffortSelected = selectedThinking.equals(effort, ignoreCase = true)
                                            FilterChip(
                                                selected = isEffortSelected,
                                                onClick = {

                                                    onModelSelected(model.id, effort, model.cliIdFor(effort))
                                                },
                                                label = {
                                                    Text(
                                                        text = effort,
                                                        fontSize = 11.sp,
                                                        fontWeight = if (isEffortSelected) FontWeight.Bold else FontWeight.Normal
                                                    )
                                                },
                                                colors = FilterChipDefaults.filterChipColors(
                                                    selectedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                                    selectedLabelColor = MaterialTheme.colorScheme.onSurface
                                                ),
                                                border = FilterChipDefaults.filterChipBorder(
                                                    enabled = true,
                                                    selected = isEffortSelected,
                                                    borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                                    selectedBorderColor = MaterialTheme.colorScheme.outlineVariant
                                                ),
                                                shape = RoundedCornerShape(8.dp),
                                                modifier = Modifier.height(26.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        }
                    }
                }

                if (!modelsErrorMessage.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.model_list_stale_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        if (onRetryLoadModels != null) {
                            TextButton(
                                onClick = onRetryLoadModels,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.model_list_retry),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AntigravityBlue
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                Spacer(modifier = Modifier.height(10.dp))

                val allQuotaBuckets = remember(userQuotaSummary) {
                    userQuotaSummary?.groups?.flatMap { it.buckets } ?: emptyList()
                }
                val hasZeroQuota = remember(allQuotaBuckets) {
                    allQuotaBuckets.any { it.percentage == 0 }
                }
                val lowestQuotaPct = remember(allQuotaBuckets) {
                    allQuotaBuckets.minOfOrNull { it.percentage }
                }
                val usageIconColor = when {
                    hasZeroQuota -> SemanticColors.StatusError
                    lowestQuotaPct != null && lowestQuotaPct < 50 -> SemanticColors.StatusWarning
                    else -> AntigravityGreen
                }

                if (userQuotaSummary != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        TextButton(
                            onClick = { showUsageDialog = true }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Speed,
                                contentDescription = null,
                                tint = usageIconColor,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.model_btn_view_usage),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = AntigravityBlue
                            )
                        }
                    }
                }
            }
        }

    if (showUsageDialog) {
        UsageLimitsDialog(
            userQuotaSummary = userQuotaSummary,
            codeAssistTier = codeAssistTier,
            onDismiss = { showUsageDialog = false }
        )
    }
}

@Composable
fun UsageLimitsDialog(
    userQuotaSummary: UserQuotaSummary?,
    codeAssistTier: CodeAssistTier? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val groups = userQuotaSummary?.groups ?: emptyList()
    val curTier = codeAssistTier?.currentTier

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        DialogBlurEffect()
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            shadowElevation = 16.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)),
            modifier = Modifier
                .widthIn(min = 320.dp, max = 400.dp)
                .fillMaxWidth(0.92f)
                .wrapContentHeight()
                .padding(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.usage_limits_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 500.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    if (curTier != null && curTier.name.isNotBlank()) {
                        val planName = curTier.name
                        val upgradeDesc = curTier.upgradeSubscriptionText.ifBlank { curTier.description }
                        val upgradeUri = curTier.upgradeSubscriptionUri.ifBlank {
                            codeAssistTier?.paidTier?.upgradeSubscriptionUri ?: ""
                        }

                        Card(
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                    Text(
                                        text = stringResource(R.string.model_plan_current, planName),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    if (upgradeDesc.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(3.dp))
                                        Text(
                                            text = upgradeDesc,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            lineHeight = 16.sp
                                        )
                                    }
                                }
                                if (upgradeUri.isNotBlank()) {
                                    Button(
                                        onClick = {
                                            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(upgradeUri))
                                            context.startActivity(intent)
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = AntigravityBlue),
                                        shape = RoundedCornerShape(8.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.common_btn_upgrade),
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color.White
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (groups.isEmpty()) {
                        Text(
                            text = stringResource(R.string.usage_limits_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        groups.forEach { group ->
                            QuotaGroupCard(group = group)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuotaGroupCard(
    group: id.vern.antigravity.data.QuotaGroup
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = group.displayName,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(4.dp))

        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                group.buckets.forEachIndexed { bucketIndex, bucket ->
                    if (bucketIndex > 0) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f),
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                    QuotaLimitItemRow(
                        label = bucket.displayName,
                        subtext = bucket.description.ifBlank { bucket.subtext ?: "" },
                        percentage = bucket.percentage,
                        disabled = bucket.disabled
                    )
                }
            }
        }
    }
}

@Composable
private fun QuotaLimitItemRow(
    label: String,
    subtext: String,
    percentage: Int,
    disabled: Boolean = false,
    modifier: Modifier = Modifier
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (disabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
            )
            if (subtext.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtext,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 15.sp
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "$percentage%",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = if (disabled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f) else MaterialTheme.colorScheme.onSurface
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(32.dp)
            ) {
                val sweepAngle = (percentage / 100f) * 360f
                val strokeColor = when {
                    disabled -> SemanticColors.DarkChipBorder
                    percentage == 0 -> SemanticColors.StatusError
                    percentage < 50 -> SemanticColors.StatusWarning
                    else -> AntigravityGreen
                }
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(2.dp)
                ) {
                    drawArc(
                        color = SemanticColors.DarkChipBg,
                        startAngle = -90f,
                        sweepAngle = 360f,
                        useCenter = false,
                        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                    )
                    if (sweepAngle > 0f) {
                        drawArc(
                            color = strokeColor,
                            startAngle = -90f,
                            sweepAngle = sweepAngle,
                            useCenter = false,
                            style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }
                }
            }
        }
    }
}

