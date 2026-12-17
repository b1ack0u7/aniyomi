package eu.kanade.presentation.entries.anime

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.Value
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import eu.kanade.presentation.entries.components.classifyOperationProvenance
import eu.kanade.presentation.entries.components.conflictProvenanceLabel
import eu.kanade.tachiyomi.ui.entries.anime.SeasonConflictCard
import eu.kanade.tachiyomi.ui.entries.anime.SeasonConflictDecision
import eu.kanade.tachiyomi.ui.entries.anime.SeasonCycleCard
import eu.kanade.tachiyomi.ui.entries.anime.buildSeasonCycleLoopChain
import eu.kanade.tachiyomi.ui.entries.anime.hasVisibleChoices
import eu.kanade.tachiyomi.ui.entries.anime.hasVisibleEdge
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun SeasonConflictDialog(
    decision: SeasonConflictDecision,
    onDismiss: () -> Unit,
    onConfirm: (SeasonConflictCard, Value) -> Unit,
    onBreakCycle: (SeasonCycleCard) -> Unit,
    onResolveAllByOrigin: ((Boolean) -> Unit)? = null,
) {
    key(decision) {
        SeasonConflictDialog(
            cards = decision.cards,
            names = decision.names,
            hasCycle = decision.hasCycle,
            cycles = decision.cycles,
            resolvedCount = decision.resolvedCount,
            onDismiss = onDismiss,
            onConfirm = onConfirm,
            onBreakCycle = onBreakCycle,
            onResolveAllByOrigin = onResolveAllByOrigin,
        )
    }
}

@Composable
internal fun SeasonConflictDialog(
    cards: List<SeasonConflictCard>,
    names: Map<String, String>,
    hasCycle: Boolean,
    cycles: List<SeasonCycleCard>,
    resolvedCount: Int = 0,
    onDismiss: () -> Unit,
    onConfirm: (SeasonConflictCard, Value) -> Unit,
    onBreakCycle: (SeasonCycleCard) -> Unit,
    onResolveAllByOrigin: ((Boolean) -> Unit)? = null,
) {
    val showCycleStep = hasCycle || cycles.isNotEmpty()
    val orderedCards = remember(cards, names) {
        cards.sortedBy { !it.hasVisibleChoices(names) }
    }
    var cardOffset by rememberSaveable(orderedCards.map { it.field.toString() }.joinToString("|")) {
        mutableStateOf(0)
    }
    val activeCard = orderedCards.getOrNull(cardOffset.coerceIn(0, (orderedCards.size - 1).coerceAtLeast(0)))
    val activeKey = when {
        showCycleStep -> "cycle:${cycles.joinToString(",") { "${it.childId}->${it.parentId}" }}"
        activeCard != null -> "card:${activeCard.field}:${activeCard.preview?.conflictId.orEmpty()}"
        else -> "empty"
    }
    var selectedChoiceIndex by rememberSaveable(activeKey) { mutableStateOf<Int?>(null) }
    var selectedCycleIndex by rememberSaveable(activeKey) { mutableStateOf<Int?>(null) }
    var submitting by remember(activeKey) { mutableStateOf(false) }

    val selectedCycle = selectedCycleIndex?.let { cycles.getOrNull(it) }
    val selectedCardChoice = if (activeCard != null) {
        selectedChoiceIndex?.let { activeCard.candidates.getOrNull(it) }?.let { activeCard to it }
    } else {
        null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = {
            Text(
                stringResource(
                    if (showCycleStep) {
                        AYMR.strings.sync_season_cycle_section
                    } else {
                        AYMR.strings.sync_season_resolve
                    },
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = responsiveDialogBodyMaxHeight(520.dp)),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (resolvedCount > 0 && (showCycleStep || orderedCards.isNotEmpty())) {
                    val remaining = (if (showCycleStep) 1 else 0) + orderedCards.size
                    Text(
                        text = stringResource(AYMR.strings.sync_content_step_progress, resolvedCount, remaining),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val scrollState = key(activeKey) { rememberScrollState() }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState)
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when {
                        !showCycleStep && orderedCards.isEmpty() -> {
                            Text(stringResource(AYMR.strings.sync_season_conflict_empty))
                        }
                        showCycleStep -> {
                            SeasonCycleStep(
                                names = names,
                                hasCycle = hasCycle,
                                cycles = cycles,
                                pendingCardsCount = orderedCards.size,
                                selectedIndex = selectedCycleIndex,
                                enabled = !submitting,
                                onSelect = { selectedCycleIndex = it },
                            )
                        }
                        activeCard != null -> {
                            Text(
                                text = stringResource(
                                    AYMR.strings.sync_season_step_header,
                                    resolvedCount + cardOffset + 1,
                                    resolvedCount + orderedCards.size,
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            SeasonConflictStep(
                                card = activeCard,
                                names = names,
                                selectedIndex = selectedChoiceIndex,
                                enabled = !submitting,
                                onSelect = { selectedChoiceIndex = it },
                            )
                        }
                    }
                }
                if (!showCycleStep && activeCard != null && orderedCards.size > 1 && onResolveAllByOrigin != null) {
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(AYMR.strings.sync_content_bulk_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (submitting) return@OutlinedButton
                                    submitting = true
                                    onResolveAllByOrigin(true)
                                },
                                enabled = !submitting,
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = stringResource(AYMR.strings.sync_season_bulk_keep_device),
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    if (submitting) return@OutlinedButton
                                    submitting = true
                                    onResolveAllByOrigin(false)
                                },
                                enabled = !submitting,
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = stringResource(AYMR.strings.sync_season_bulk_use_remote),
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!showCycleStep && orderedCards.size > 1) {
                    TextButton(
                        enabled = !submitting,
                        onClick = {
                            selectedChoiceIndex = null
                            cardOffset = (cardOffset + 1) % orderedCards.size
                        },
                    ) {
                        Text(stringResource(AYMR.strings.backup_sync_skip))
                    }
                }
                TextButton(
                    enabled = !submitting && if (showCycleStep) selectedCycle != null else selectedCardChoice != null,
                    onClick = {
                        if (submitting) return@TextButton
                        if (showCycleStep) {
                            selectedCycle?.let {
                                submitting = true
                                onBreakCycle(it)
                            }
                        } else {
                            selectedCardChoice?.let {
                                submitting = true
                                onConfirm(it.first, it.second)
                            }
                        }
                    },
                ) {
                    val action = if (showCycleStep) {
                        AYMR.strings.sync_season_remove_link
                    } else {
                        AYMR.strings.sync_content_apply_choice
                    }
                    Text(stringResource(action))
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

@Composable
private fun SeasonCycleStep(
    names: Map<String, String>,
    hasCycle: Boolean,
    cycles: List<SeasonCycleCard>,
    pendingCardsCount: Int,
    selectedIndex: Int?,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val loopChain = remember(cycles, names) { buildSeasonCycleLoopChain(cycles, names) }
        if (loopChain != null) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ) {
                Text(
                    text = stringResource(AYMR.strings.sync_season_cycle_loop, loopChain),
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        if (hasCycle) Text(stringResource(AYMR.strings.sync_season_conflict_cycle))
        if (cycles.any { !it.hasVisibleEdge(names) }) {
            Text(
                stringResource(AYMR.strings.sync_season_conflict_unavailable),
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (cycles.any { it.hasVisibleEdge(names) }) {
            Text(
                stringResource(AYMR.strings.sync_season_cycle_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val unavailable = stringResource(AYMR.strings.sync_content_item_unavailable)
        cycles.forEachIndexed { index, card ->
            val child = names[card.childId] ?: unavailable
            val parent = names[card.parentId] ?: unavailable
            SeasonConflictChoice(
                label = stringResource(AYMR.strings.sync_season_cycle_remove_edge, child, parent),
                detail = stringResource(AYMR.strings.sync_season_cycle_parent, parent),
                selected = selectedIndex == index,
                enabled = enabled && card.hasVisibleEdge(names),
                onClick = { onSelect(index) },
            )
        }
        if (pendingCardsCount > 0) {
            Text(
                text = stringResource(AYMR.strings.sync_season_cycle_pending_after, pendingCardsCount),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SeasonConflictStep(
    card: SeasonConflictCard,
    names: Map<String, String>,
    selectedIndex: Int?,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    val title = if (card.field.kind == Field.SEASON_PARENT) {
        AYMR.strings.sync_season_relationship_section
    } else {
        AYMR.strings.sync_season_order_section
    }
    val labels = card.candidates.map { seasonChoiceLabel(it, names) }
    val available = card.preview != null && labels.none { it == null }
    val distinct = labels.distinct().size == labels.size
    val preview = card.preview
    val registerCandidates = preview?.state?.organization?.registers?.get(card.field)?.candidates.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(card.subject, style = MaterialTheme.typography.bodyMedium)
        }
        if (!available) {
            Text(
                stringResource(AYMR.strings.sync_season_conflict_unavailable),
                color = MaterialTheme.colorScheme.error,
            )
        } else if (!distinct) {
            Text(
                stringResource(AYMR.strings.sync_content_indistinguishable),
                color = MaterialTheme.colorScheme.error,
            )
        }
        card.candidates.forEachIndexed { index, value ->
            val label = labels[index] ?: stringResource(AYMR.strings.sync_content_item_unavailable)
            val consequence = seasonChoiceConsequence(value, names)
            val matchingCandidate = registerCandidates.firstOrNull { it.value == value }
            val provenance = if (
                preview != null &&
                matchingCandidate != null &&
                preview.operationOrigins.isNotEmpty()
            ) {
                val kind = classifyOperationProvenance(
                    provenanceIds = matchingCandidate.provenance,
                    operationOrigins = preview.operationOrigins,
                    localDeviceId = preview.scope.deviceId,
                )
                conflictProvenanceLabel(kind, matchingCandidate.provenance.size)
            } else {
                null
            }
            SeasonConflictChoice(
                label = label,
                provenance = provenance,
                detail = consequence,
                selected = selectedIndex == index,
                enabled = enabled && available && distinct,
                onClick = { onSelect(index) },
            )
        }
    }
}

@Composable
private fun SeasonConflictChoice(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    provenance: String? = null,
    detail: String? = null,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
                .heightIn(min = 52.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                modifier = Modifier.padding(top = 2.dp),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
                )
                if (provenance != null) {
                    Text(
                        provenance,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.38f),
                    )
                }
                if (detail != null) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
                    )
                }
            }
        }
    }
}

@Composable
private fun seasonChoiceLabel(value: Value, names: Map<String, String>): String? {
    return when (value) {
        is Value.SeasonParentValue -> {
            val parent = if (value.parentId == null) {
                stringResource(AYMR.strings.sync_season_no_parent)
            } else {
                names[value.parentId] ?: return null
            }
            value.number?.let { stringResource(AYMR.strings.sync_season_number_value, parent, it) } ?: parent
        }
        is Value.IdsValue -> {
            val titles = value.ids.map { names[it] ?: return null }
            if (titles.isEmpty()) stringResource(AYMR.strings.sync_season_order_empty) else titles.joinToString(" → ")
        }
        else -> null
    }
}

@Composable
private fun seasonChoiceConsequence(value: Value, names: Map<String, String>): String? = when (value) {
    is Value.SeasonParentValue -> if (value.parentId == null) {
        stringResource(AYMR.strings.sync_season_consequence_no_parent)
    } else {
        names[value.parentId]?.let { parent ->
            stringResource(AYMR.strings.sync_season_consequence_parent, parent)
        }
    }
    is Value.IdsValue -> stringResource(AYMR.strings.sync_season_consequence_order)
    else -> null
}
