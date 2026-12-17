package eu.kanade.presentation.browse.migration

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.BackupImportHistory
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationItem
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.MigrationPlan
import aniyomi.domain.sync.causal.MigrationSnapshot
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.MigrationCoordinator
import eu.kanade.presentation.components.ExpandableDiscrepancyGroupCard
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.SyncDiscrepancyGroup
import eu.kanade.presentation.components.formatPositionMilliseconds
import eu.kanade.presentation.components.groupSyncDiscrepancies
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import eu.kanade.tachiyomi.data.track.TrackerManager
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant

internal const val MAX_MIGRATION_PAIRS = 16_384

internal enum class TrackerCopyEligibility {
    NONE,
    ALLOWED,
    BLOCKED_BY_POLICY,
    COLLIDES_WITH_DESTINATION,
}

internal enum class AdjustPairsFilter {
    WITH_PROGRESS,
    UNMATCHED,
    ALL,
}

internal data class MigrationDestinationConflicts(
    val destinationFavorite: Boolean = false,
    val overwrittenDestinationItems: Int = 0,
    val replacesDestinationCategories: Boolean = false,
    val replacesDestinationDefaults: Boolean = false,
    val hasPreviousReceipts: Boolean = false,
) {
    val any: Boolean
        get() = destinationFavorite ||
            overwrittenDestinationItems > 0 ||
            replacesDestinationCategories ||
            replacesDestinationDefaults ||
            hasPreviousReceipts
}

internal data class MigrationReviewAssessment(
    val unmatchedWithProgress: List<MigrationItem> = emptyList(),
    val partialPositionPairs: List<MigrationPair> = emptyList(),
    val destinationConflicts: MigrationDestinationConflicts = MigrationDestinationConflicts(),
    val hasDiscrepancies: Boolean = false,
    val hasRecoverableHistory: Boolean = false,
) {
    val requiresReview: Boolean
        get() = hasDiscrepancies ||
            hasRecoverableHistory ||
            unmatchedWithProgress.isNotEmpty() ||
            partialPositionPairs.isNotEmpty() ||
            destinationConflicts.any
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MigrationPreviewDialog(
    state: MigrationCoordinator.State,
    onDismissRequest: () -> Unit,
    onSubmit: (MigrationChoices, (MigrationPlan) -> Boolean) -> Unit,
    onConfirm: (Set<String>) -> Unit,
    onComplete: () -> Unit,
    onInspect: () -> Unit,
    onEditSelection: (() -> Unit)? = null,
    onSeasons: (() -> Unit)? = null,
    copyAssociationsAllowed: (Set<Long>) -> Boolean = { true },
    resolveSourceName: (Stack, Long) -> String? = ::resolveMigrationSourceName,
    resolveTrackerName: (Long) -> String? = ::resolveMigrationTrackerName,
) {
    val snapshot = state.snapshot
    val plan = state.plan
    val initialPairs = remember(snapshot) {
        snapshot?.let { computeUnambiguousNumberMatches(it, emptyList()) }.orEmpty()
    }
    var selectedPairs by remember(snapshot) { mutableStateOf(initialPairs) }
    var chaptersEnabled by remember(snapshot) {
        mutableStateOf(snapshot?.destination?.items?.isNotEmpty() == true)
    }
    var categoriesEnabled by remember(snapshot) {
        mutableStateOf(snapshot?.source?.categories?.any { it != 0L } == true)
    }
    var defaultsEnabled by remember(snapshot) {
        mutableStateOf(
            snapshot != null && (snapshot.source.viewerFlags != 0L || snapshot.source.itemFlags != 0L),
        )
    }
    val trackerEligibility = remember(snapshot, copyAssociationsAllowed) {
        snapshot?.let { evaluateTrackerCopyEligibility(it, copyAssociationsAllowed) }
            ?: TrackerCopyEligibility.NONE
    }
    var associationsEnabled by remember(snapshot, trackerEligibility) {
        mutableStateOf(trackerEligibility == TrackerCopyEligibility.ALLOWED)
    }
    var hasUserAdjustedPairs by remember(snapshot) { mutableStateOf(false) }
    var adjustDialogFilter by remember(snapshot) { mutableStateOf<AdjustPairsFilter?>(null) }
    var recovery by remember(plan) { mutableStateOf(emptySet<String>()) }

    val sourceById = remember(snapshot) {
        snapshot?.source?.items?.associateBy { it.identity.itemId }.orEmpty()
    }
    val destinationById = remember(snapshot) {
        snapshot?.destination?.items?.associateBy { it.identity.itemId }.orEmpty()
    }
    val sourceByUrl = remember(snapshot) {
        snapshot?.source?.items?.associateBy { it.identity.itemUrl }.orEmpty()
    }
    val destinationByUrl = remember(snapshot) {
        snapshot?.destination?.items?.associateBy { it.identity.itemUrl }.orEmpty()
    }
    val effectivePairs = remember(chaptersEnabled, selectedPairs) {
        if (chaptersEnabled) selectedPairs.take(MAX_MIGRATION_PAIRS) else emptyList()
    }
    val hasCategories = remember(snapshot) {
        snapshot?.source?.categories?.any { it != 0L } == true
    }
    val hasLocalDefaults = remember(snapshot) {
        snapshot != null && (snapshot.source.viewerFlags != 0L || snapshot.source.itemFlags != 0L)
    }
    val sourceHasHistory = remember(snapshot) {
        snapshot?.source?.items?.any { it.historyUtcMs != null } == true
    }
    val matchedProgressCount = remember(effectivePairs, sourceById) {
        effectivePairs.count { sourceById[it.sourceItemId]?.hasPersonalProgress() == true }
    }
    val unmatchedProgressItems = remember(snapshot, effectivePairs) {
        if (snapshot == null) {
            emptyList()
        } else {
            val pairedIds = effectivePairs.map { it.sourceItemId }.toSet()
            snapshot.source.items.filter { it.hasPersonalProgress() && it.identity.itemId !in pairedIds }
        }
    }
    val discrepancyGroups = remember(plan?.importPreview?.discrepancies) {
        groupSyncDiscrepancies(plan?.importPreview?.discrepancies.orEmpty())
    }
    val reviewAssessment = remember(snapshot, plan, hasUserAdjustedPairs, chaptersEnabled) {
        if (snapshot != null && plan != null) {
            assessMigrationReview(
                snapshot = snapshot,
                plan = plan,
                hasUserAdjustedPairs = hasUserAdjustedPairs,
                chaptersEnabled = chaptersEnabled,
                sourceById = sourceById,
                destinationById = destinationById,
            )
        } else {
            null
        }
    }
    val originSourceName = remember(
        snapshot?.stack,
        snapshot?.source?.identity?.sourceId,
        resolveSourceName,
    ) {
        snapshot?.let { resolveSourceName(it.stack, it.source.identity.sourceId) }
    }
    val destinationSourceName = remember(
        snapshot?.stack,
        snapshot?.destination?.identity?.sourceId,
        resolveSourceName,
    ) {
        snapshot?.let { resolveSourceName(it.stack, it.destination.identity.sourceId) }
    }
    val categoriesDisplay = remember(snapshot) {
        snapshot?.source?.categories
            ?.filter { it != 0L }
            ?.mapNotNull { snapshot.categoryNames[it] }
            ?.joinToString()
            .orEmpty()
    }
    val associationsDisplay = remember(snapshot?.source?.associations, resolveTrackerName) {
        snapshot?.source?.associations?.joinToString { association ->
            val trackerName = resolveTrackerName(association.serviceId) ?: association.serviceId.toString()
            if (association.label.isNotBlank()) {
                "$trackerName: ${association.label}"
            } else {
                trackerName
            }
        }.orEmpty()
    }

    fun submitAction(replace: Boolean, suppressHistory: Boolean = false) {
        val activeSnapshot = snapshot ?: return
        val choices = buildMigrationChoices(
            snapshot = activeSnapshot,
            replace = replace,
            chaptersEnabled = chaptersEnabled,
            selectedPairs = selectedPairs,
            categoriesEnabled = categoriesEnabled,
            defaultsEnabled = defaultsEnabled,
            associationsEnabled = associationsEnabled,
            trackerEligibility = trackerEligibility,
            suppressHistory = suppressHistory,
            sourceById = sourceById,
        )
        onSubmit(choices) { candidatePlan ->
            !assessMigrationReview(
                snapshot = activeSnapshot,
                plan = candidatePlan,
                hasUserAdjustedPairs = hasUserAdjustedPairs,
                chaptersEnabled = chaptersEnabled,
                sourceById = sourceById,
                destinationById = destinationById,
            ).requiresReview
        }
    }

    val requiredRecoveryIds = remember(plan) {
        plan?.sourceRecoverableHistory?.map { it.id }?.toSet().orEmpty()
    }
    val allRequiredRecoverySelected = remember(requiredRecoveryIds, recovery) {
        requiredRecoveryIds.all { it in recovery }
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = {
            val isAnime = snapshot?.stack == Stack.ANIME || (snapshot == null && onSeasons != null)
            val title = when {
                state.complete || state.rejected || snapshot == null -> AYMR.strings.sync_migration_2b18_title
                plan != null -> AYMR.strings.sync_migration_review_title
                isAnime -> AYMR.strings.sync_migration_title_anime
                else -> AYMR.strings.sync_migration_title_manga
            }
            Text(stringResource(title))
        },
        text = {
            val listState = key(snapshot, plan != null, state.complete) { rememberLazyListState() }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = responsiveDialogBodyMaxHeight()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.loading) {
                    item(key = "loading") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                }
                if (state.rejected) {
                    item(key = "rejected") {
                        Text(
                            text = stringResource(rejectionReasonString(state.rejectionReason)),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (state.complete) {
                    item(key = "complete") { Text(stringResource(AYMR.strings.sync_migration_2b18_complete)) }
                }
                if (snapshot != null && !state.complete) {
                    item(key = "identity") {
                        MigrationHeaderSummary(
                            snapshot = snapshot,
                            originSourceName = originSourceName,
                            destinationSourceName = destinationSourceName,
                        )
                    }
                }
                if (!state.complete) {
                    item(key = "inspect-actions") {
                        val isAnime = snapshot?.stack == Stack.ANIME || (snapshot == null && onSeasons != null)
                        val emphasizeSeasons = state.rejectionReason ==
                            MigrationCoordinator.RejectionReason.INCOMPATIBLE_ANIME_SHAPE
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = onInspect) {
                                Text(
                                    stringResource(
                                        if (isAnime) AYMR.strings.action_show_anime else MR.strings.action_show_manga,
                                    ),
                                )
                            }
                            onSeasons?.let { action ->
                                if (emphasizeSeasons) {
                                    OutlinedButton(onClick = action) {
                                        Text(stringResource(AYMR.strings.label_show_seasons))
                                    }
                                } else {
                                    TextButton(onClick = action) {
                                        Text(stringResource(AYMR.strings.label_show_seasons))
                                    }
                                }
                            }
                        }
                    }
                }
                if (snapshot != null && !state.complete) {
                    item(key = "section-divider") { HorizontalDivider() }
                    if (plan == null) {
                        compactSelectionItems(
                            snapshot = snapshot,
                            chaptersEnabled = chaptersEnabled,
                            onChaptersEnabledChange = { chaptersEnabled = it },
                            effectivePairsCount = effectivePairs.size,
                            matchedProgressCount = matchedProgressCount,
                            unmatchedProgressCount = unmatchedProgressItems.size,
                            pairLimitReached = selectedPairs.size > MAX_MIGRATION_PAIRS,
                            sourceHasHistory = sourceHasHistory,
                            hasCategories = hasCategories,
                            categoriesEnabled = categoriesEnabled,
                            categoriesDisplay = categoriesDisplay,
                            onCategoriesEnabledChange = { categoriesEnabled = it },
                            hasLocalDefaults = hasLocalDefaults,
                            defaultsEnabled = defaultsEnabled,
                            onDefaultsEnabledChange = { defaultsEnabled = it },
                            trackerEligibility = trackerEligibility,
                            associationsEnabled = associationsEnabled,
                            associationsDisplay = associationsDisplay,
                            onAssociationsEnabledChange = { associationsEnabled = it },
                            onAdjustPairs = {
                                hasUserAdjustedPairs = true
                                adjustDialogFilter = when {
                                    unmatchedProgressItems.isNotEmpty() -> AdjustPairsFilter.UNMATCHED
                                    matchedProgressCount > 0 -> AdjustPairsFilter.WITH_PROGRESS
                                    else -> AdjustPairsFilter.ALL
                                }
                            },
                        )
                    } else if (reviewAssessment != null) {
                        compactReviewItems(
                            snapshot = snapshot,
                            plan = plan,
                            assessment = reviewAssessment,
                            sourceById = sourceById,
                            destinationById = destinationById,
                            sourceByUrl = sourceByUrl,
                            destinationByUrl = destinationByUrl,
                            discrepancyGroups = discrepancyGroups,
                            categoriesDisplay = categoriesDisplay,
                            associationsDisplay = associationsDisplay,
                            recovery = recovery,
                            onRecoveryChange = { id, checked ->
                                recovery = if (checked) recovery + id else recovery - id
                            },
                            onAdjustUnmatched = {
                                hasUserAdjustedPairs = true
                                onEditSelection?.invoke()
                                adjustDialogFilter = AdjustPairsFilter.UNMATCHED
                            },
                            onContinueWithoutHistory = {
                                submitAction(replace = plan.choices.replace, suppressHistory = true)
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            when {
                state.complete -> {
                    TextButton(onClick = onComplete) { Text(stringResource(MR.strings.action_close)) }
                }
                plan != null -> {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) }
                        onEditSelection?.let { editSelection ->
                            TextButton(
                                enabled = !state.loading && !state.rejected,
                                onClick = editSelection,
                            ) {
                                Text(stringResource(AYMR.strings.sync_migration_edit_selection))
                            }
                        }
                        Button(
                            enabled = !state.loading && !state.rejected && allRequiredRecoverySelected,
                            onClick = { onConfirm(recovery) },
                        ) {
                            val label = if (reviewAssessment?.unmatchedWithProgress?.isNotEmpty() == true) {
                                AYMR.strings.sync_migration_apply_anyway
                            } else {
                                MR.strings.action_apply
                            }
                            Text(stringResource(label))
                        }
                    }
                }
                snapshot != null -> {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) }
                        TextButton(
                            enabled = !state.loading && !state.rejected,
                            onClick = { submitAction(replace = false) },
                        ) {
                            Text(stringResource(MR.strings.copy))
                        }
                        Button(
                            enabled = !state.loading && !state.rejected,
                            onClick = { submitAction(replace = true) },
                        ) {
                            Text(stringResource(MR.strings.migrate))
                        }
                    }
                }
                else -> {
                    TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) }
                }
            }
        },
        dismissButton = {},
    )

    if (snapshot != null && plan == null && !state.complete) {
        adjustDialogFilter?.let { initialFilter ->
            MigrationAdjustPairsDialog(
                snapshot = snapshot,
                sourceById = sourceById,
                destinationById = destinationById,
                initialNumberMatches = initialPairs,
                pairs = selectedPairs,
                initialFilter = initialFilter,
                onPairsChange = { updated ->
                    selectedPairs = updated
                    hasUserAdjustedPairs = true
                },
                onDismissRequest = { adjustDialogFilter = null },
            )
        }
    }
}

@Composable
private fun MigrationHeaderSummary(
    snapshot: MigrationSnapshot,
    originSourceName: String?,
    destinationSourceName: String?,
) {
    val originSource = originSourceName ?: stringResource(
        AYMR.strings.sync_migration_2b18_source_id,
        snapshot.source.identity.sourceId,
    )
    val destinationSource = destinationSourceName ?: stringResource(
        AYMR.strings.sync_migration_2b18_source_id,
        snapshot.destination.identity.sourceId,
    )
    val titleText = if (snapshot.source.name == snapshot.destination.name) {
        snapshot.source.name
    } else {
        "${snapshot.source.name} → ${snapshot.destination.name}"
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = titleText, style = MaterialTheme.typography.titleSmall)
        Text(
            text = "$originSource → $destinationSource",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun LazyListScope.compactSelectionItems(
    snapshot: MigrationSnapshot,
    chaptersEnabled: Boolean,
    onChaptersEnabledChange: (Boolean) -> Unit,
    effectivePairsCount: Int,
    matchedProgressCount: Int,
    unmatchedProgressCount: Int,
    pairLimitReached: Boolean,
    sourceHasHistory: Boolean,
    hasCategories: Boolean,
    categoriesEnabled: Boolean,
    categoriesDisplay: String,
    onCategoriesEnabledChange: (Boolean) -> Unit,
    hasLocalDefaults: Boolean,
    defaultsEnabled: Boolean,
    onDefaultsEnabledChange: (Boolean) -> Unit,
    trackerEligibility: TrackerCopyEligibility,
    associationsEnabled: Boolean,
    associationsDisplay: String,
    onAssociationsEnabledChange: (Boolean) -> Unit,
    onAdjustPairs: () -> Unit,
) {
    val isAnime = snapshot.stack == Stack.ANIME
    if (snapshot.destination.items.isEmpty()) {
        item(key = "no-destination-items") {
            Text(
                text = stringResource(
                    if (isAnime) {
                        AYMR.strings.sync_migration_destination_no_episodes
                    } else {
                        AYMR.strings.sync_migration_destination_no_chapters
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        item(key = "chapters-option") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val includeHistoryLabel = sourceHasHistory && !snapshot.legacyHistoryBlocked
                val labelRes = when {
                    isAnime && includeHistoryLabel -> AYMR.strings.sync_migration_episodes_progress_history
                    isAnime -> AYMR.strings.sync_migration_episodes_and_progress
                    includeHistoryLabel -> AYMR.strings.sync_migration_chapters_progress_history
                    else -> AYMR.strings.sync_migration_chapters_and_progress
                }
                LabeledCheckbox(
                    label = stringResource(labelRes),
                    checked = chaptersEnabled,
                    onCheckedChange = onChaptersEnabledChange,
                )
                if (chaptersEnabled) {
                    val totalSource = snapshot.source.items.size
                    val summary = if (matchedProgressCount > 0) {
                        stringResource(
                            AYMR.strings.sync_migration_matched_with_progress,
                            effectivePairsCount,
                            totalSource,
                            matchedProgressCount,
                        )
                    } else {
                        stringResource(
                            AYMR.strings.sync_migration_matched_summary,
                            effectivePairsCount,
                            totalSource,
                        )
                    }
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 48.dp),
                    )
                    if (unmatchedProgressCount > 0) {
                        Text(
                            text = stringResource(
                                AYMR.strings.sync_migration_unmatched_progress_warning,
                                unmatchedProgressCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(start = 48.dp),
                        )
                    }
                    if (pairLimitReached) {
                        Text(
                            text = stringResource(AYMR.strings.sync_migration_pair_limit_warning, MAX_MIGRATION_PAIRS),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 48.dp),
                        )
                    }
                    if (snapshot.source.items.isNotEmpty()) {
                        TextButton(
                            onClick = onAdjustPairs,
                            modifier = Modifier.padding(start = 36.dp),
                        ) {
                            Text(
                                stringResource(
                                    if (isAnime) {
                                        AYMR.strings.sync_migration_adjust_episodes
                                    } else {
                                        AYMR.strings.sync_migration_adjust_chapters
                                    },
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    if (hasCategories) {
        item(key = "categories-option") {
            val label = if (categoriesDisplay.isNotBlank()) {
                stringResource(AYMR.strings.sync_migration_categories_summary, categoriesDisplay)
            } else {
                stringResource(MR.strings.categories)
            }
            LabeledCheckbox(
                label = label,
                checked = categoriesEnabled,
                onCheckedChange = onCategoriesEnabledChange,
            )
        }
    }

    if (hasLocalDefaults) {
        item(key = "defaults-option") {
            LabeledCheckbox(
                label = stringResource(
                    if (isAnime) {
                        AYMR.strings.sync_migration_player_defaults
                    } else {
                        AYMR.strings.sync_migration_reader_defaults
                    },
                ),
                checked = defaultsEnabled,
                onCheckedChange = onDefaultsEnabledChange,
            )
        }
    }

    if (trackerEligibility == TrackerCopyEligibility.ALLOWED) {
        item(key = "associations-option") {
            val label = if (associationsDisplay.isNotBlank()) {
                stringResource(AYMR.strings.sync_migration_trackers_local, associationsDisplay)
            } else {
                stringResource(AYMR.strings.sync_migration_2b18_associations)
            }
            LabeledCheckbox(
                label = label,
                checked = associationsEnabled,
                onCheckedChange = onAssociationsEnabledChange,
            )
        }
    }

    item(key = "notes") {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when (trackerEligibility) {
                TrackerCopyEligibility.BLOCKED_BY_POLICY -> Text(
                    text = stringResource(AYMR.strings.sync_migration_trackers_blocked_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TrackerCopyEligibility.COLLIDES_WITH_DESTINATION -> Text(
                    text = stringResource(AYMR.strings.sync_migration_trackers_collision_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> Unit
            }
            if (snapshot.legacyHistoryBlocked && sourceHasHistory) {
                Text(
                    text = stringResource(AYMR.strings.sync_migration_legacy_history_blocked_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isAnime) {
                Text(
                    text = stringResource(AYMR.strings.sync_migration_2b18_seasons),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = stringResource(AYMR.strings.sync_migration_origin_preserved_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun LazyListScope.compactReviewItems(
    snapshot: MigrationSnapshot,
    plan: MigrationPlan,
    assessment: MigrationReviewAssessment,
    sourceById: Map<Long, MigrationItem>,
    destinationById: Map<Long, MigrationItem>,
    sourceByUrl: Map<String?, MigrationItem>,
    destinationByUrl: Map<String?, MigrationItem>,
    discrepancyGroups: List<SyncDiscrepancyGroup>,
    categoriesDisplay: String,
    associationsDisplay: String,
    recovery: Set<String>,
    onRecoveryChange: (String, Boolean) -> Unit,
    onAdjustUnmatched: () -> Unit,
    onContinueWithoutHistory: () -> Unit,
) {
    val choices = plan.choices
    val isAnime = snapshot.stack == Stack.ANIME

    item(key = "review-action-summary") {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(
                    if (choices.replace) {
                        AYMR.strings.sync_migration_review_action_migrate
                    } else {
                        AYMR.strings.sync_migration_review_action_copy
                    },
                ),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = stringResource(AYMR.strings.sync_migration_2b18_selected_pairs, choices.pairs.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (choices.categories && categoriesDisplay.isNotBlank()) {
                Text(
                    text = stringResource(AYMR.strings.sync_migration_categories_summary, categoriesDisplay),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (choices.associations && associationsDisplay.isNotBlank()) {
                Text(
                    text = stringResource(AYMR.strings.sync_migration_trackers_local, associationsDisplay),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (assessment.unmatchedWithProgress.isNotEmpty()) {
        item(key = "review-unmatched-header") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider()
                Text(
                    text = stringResource(
                        AYMR.strings.sync_migration_review_unmatched_title,
                        assessment.unmatchedWithProgress.size,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = stringResource(AYMR.strings.sync_migration_review_unmatched_body),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        items(
            items = assessment.unmatchedWithProgress.take(10),
            key = { "unmatched:${it.identity.itemId}" },
        ) { item ->
            MigrationItemRowSummary(stack = snapshot.stack, item = item)
        }
        item(key = "review-adjust-unmatched") {
            OutlinedButton(onClick = onAdjustUnmatched) {
                Text(
                    stringResource(
                        if (isAnime) {
                            AYMR.strings.sync_migration_adjust_episodes
                        } else {
                            AYMR.strings.sync_migration_adjust_chapters
                        },
                    ),
                )
            }
        }
    }

    if (assessment.partialPositionPairs.isNotEmpty()) {
        item(key = "review-partial-header") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider()
                Text(
                    text = stringResource(
                        AYMR.strings.sync_migration_review_partial_title,
                        assessment.partialPositionPairs.size,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(AYMR.strings.sync_migration_review_partial_body),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        items(
            items = assessment.partialPositionPairs.take(10),
            key = { "partial:${it.sourceItemId}:${it.destinationItemId}" },
        ) { pair ->
            val src = sourceById[pair.sourceItemId]
            val dst = destinationById[pair.destinationItemId]
            if (src != null && dst != null) {
                val srcPos = formatMigrationPosition(snapshot.stack, src.position)
                val dstPos = formatMigrationPosition(snapshot.stack, dst.position)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val label = if (src.name == dst.name) src.name else "${src.name} → ${dst.name}"
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "$srcPos → $dstPos",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (assessment.destinationConflicts.any) {
        val conflicts = assessment.destinationConflicts
        item(key = "review-destination-conflicts") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider()
                Text(
                    text = stringResource(AYMR.strings.sync_migration_review_destination_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (conflicts.destinationFavorite) {
                    Text(
                        text = stringResource(AYMR.strings.sync_migration_review_destination_favorite),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (conflicts.overwrittenDestinationItems > 0) {
                    Text(
                        text = stringResource(
                            AYMR.strings.sync_migration_review_destination_progress,
                            conflicts.overwrittenDestinationItems,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (conflicts.replacesDestinationCategories) {
                    Text(
                        text = stringResource(AYMR.strings.sync_migration_review_destination_categories),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (conflicts.replacesDestinationDefaults) {
                    Text(
                        text = stringResource(AYMR.strings.sync_migration_review_destination_defaults),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (conflicts.hasPreviousReceipts) {
                    Text(
                        text = stringResource(
                            AYMR.strings.sync_migration_2b18_previous,
                            snapshot.previousReceipts.size,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }

    if (discrepancyGroups.isNotEmpty()) {
        item(key = "discrepancies-divider") { HorizontalDivider() }
        items(
            items = discrepancyGroups,
            key = { "discrepancy:${it.key}" },
        ) { group ->
            ExpandableDiscrepancyGroupCard(group = group, isBackupImport = true, stack = snapshot.stack)
        }
    }

    if (plan.sourceRecoverableHistory.isNotEmpty()) {
        item(key = "source-recovery-header") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider()
                Text(
                    text = stringResource(AYMR.strings.sync_migration_review_recovery_required_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(AYMR.strings.sync_migration_review_recovery_required_body),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        itemsIndexed(
            items = plan.sourceRecoverableHistory,
            key = { index, record -> "src-recovery:$index:${record.id}" },
        ) { _, record ->
            val label = formatRecoverableHistoryLabel(snapshot, record, sourceByUrl, destinationByUrl)
            LabeledCheckbox(
                label = label,
                checked = record.id in recovery,
                onCheckedChange = { onRecoveryChange(record.id, it) },
            )
        }
        item(key = "continue-without-history") {
            TextButton(onClick = onContinueWithoutHistory) {
                Text(stringResource(AYMR.strings.sync_migration_continue_without_history))
            }
        }
    }

    val destinationRecoverable = plan.importPreview?.recoverableHistory.orEmpty()
    if (destinationRecoverable.isNotEmpty()) {
        item(key = "dest-recovery-header") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider()
                Text(
                    text = stringResource(AYMR.strings.sync_migration_2b18_recovery_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(AYMR.strings.sync_migration_2b18_recovery_notice),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        itemsIndexed(
            items = destinationRecoverable,
            key = { index, record -> "dst-recovery:$index:${record.id}" },
        ) { _, record ->
            val label = formatRecoverableHistoryLabel(snapshot, record, sourceByUrl, destinationByUrl)
            LabeledCheckbox(
                label = label,
                checked = record.id in recovery,
                onCheckedChange = { onRecoveryChange(record.id, it) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MigrationAdjustPairsDialog(
    snapshot: MigrationSnapshot,
    sourceById: Map<Long, MigrationItem>,
    destinationById: Map<Long, MigrationItem>,
    initialNumberMatches: List<MigrationPair>,
    pairs: List<MigrationPair>,
    initialFilter: AdjustPairsFilter,
    onPairsChange: (List<MigrationPair>) -> Unit,
    onDismissRequest: () -> Unit,
) {
    var filter by remember(snapshot, initialFilter) { mutableStateOf(initialFilter) }
    var query by remember(snapshot) { mutableStateOf("") }
    var pickerSourceId by remember(snapshot) { mutableStateOf<Long?>(null) }

    val pairBySourceId = remember(pairs) { pairs.associateBy { it.sourceItemId } }
    val usedDestinationIds = remember(pairs) {
        pairs.mapTo(HashSet(pairs.size * 2)) { it.destinationItemId }
    }
    val suggestedPairs = remember(initialNumberMatches, pairBySourceId, usedDestinationIds) {
        val remainingBudget = (MAX_MIGRATION_PAIRS - pairs.size).coerceAtLeast(0)
        if (remainingBudget == 0) {
            emptyList()
        } else {
            initialNumberMatches.asSequence()
                .filter { it.sourceItemId !in pairBySourceId && it.destinationItemId !in usedDestinationIds }
                .take(remainingBudget)
                .toList()
        }
    }

    val unmatchedKey = if (filter == AdjustPairsFilter.UNMATCHED) pairBySourceId else null
    val filteredSourceItems = remember(snapshot, unmatchedKey, filter, query) {
        val needle = query.trim()
        snapshot.source.items.filter { item ->
            val matchesFilter = when (filter) {
                AdjustPairsFilter.WITH_PROGRESS -> item.hasPersonalProgress()
                AdjustPairsFilter.UNMATCHED -> item.identity.itemId !in pairBySourceId
                AdjustPairsFilter.ALL -> true
            }
            matchesFilter && (needle.isEmpty() || matchesMigrationQuery(item, needle))
        }
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = {
            Text(
                stringResource(
                    if (snapshot.stack == Stack.ANIME) {
                        AYMR.strings.sync_migration_adjust_episodes
                    } else {
                        AYMR.strings.sync_migration_adjust_chapters
                    },
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = responsiveDialogBodyMaxHeight()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(AYMR.strings.sync_migration_search_source)) },
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilterChip(
                        selected = filter == AdjustPairsFilter.WITH_PROGRESS,
                        onClick = { filter = AdjustPairsFilter.WITH_PROGRESS },
                        label = { Text(stringResource(AYMR.strings.sync_migration_filter_progress)) },
                    )
                    FilterChip(
                        selected = filter == AdjustPairsFilter.UNMATCHED,
                        onClick = { filter = AdjustPairsFilter.UNMATCHED },
                        label = { Text(stringResource(AYMR.strings.sync_migration_filter_unmatched)) },
                    )
                    FilterChip(
                        selected = filter == AdjustPairsFilter.ALL,
                        onClick = { filter = AdjustPairsFilter.ALL },
                        label = { Text(stringResource(AYMR.strings.sync_migration_filter_all)) },
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedButton(
                        enabled = suggestedPairs.isNotEmpty(),
                        onClick = { onPairsChange(pairs + suggestedPairs) },
                    ) {
                        Text(stringResource(AYMR.strings.sync_migration_match_by_number))
                    }
                    if (pairs.isNotEmpty()) {
                        TextButton(onClick = { onPairsChange(emptyList()) }) {
                            Text(stringResource(AYMR.strings.sync_migration_clear_pairs))
                        }
                    }
                }
                HorizontalDivider()
                if (filteredSourceItems.isEmpty()) {
                    Text(
                        text = stringResource(AYMR.strings.sync_migration_no_filtered_items),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            items = filteredSourceItems,
                            key = { "adjust:${it.identity.itemId}" },
                        ) { source ->
                            val id = source.identity.itemId
                            val selected = pairBySourceId[id]
                            val target = selected?.let { destinationById[it.destinationItemId] }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                MigrationItemRowSummary(stack = snapshot.stack, item = source)
                                TextButton(onClick = { pickerSourceId = id }) {
                                    Text(target?.name ?: stringResource(AYMR.strings.sync_migration_2b18_select))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_ok)) }
        },
    )

    pickerSourceId?.let { sourceId ->
        val sourceItem = sourceById[sourceId]
        if (sourceItem != null) {
            MigrationDestinationPickerDialog(
                stack = snapshot.stack,
                source = sourceItem,
                destinationItems = snapshot.destination.items,
                currentDestinationId = pairBySourceId[sourceId]?.destinationItemId,
                usedDestinationIds = usedDestinationIds,
                onDismissRequest = { pickerSourceId = null },
                onSelectNone = {
                    onPairsChange(pairs.filter { it.sourceItemId != sourceId })
                    pickerSourceId = null
                },
                onSelectDestination = { destinationId ->
                    val updatedPairs = buildList(pairs.size + 1) {
                        for (pair in pairs) {
                            if (pair.sourceItemId != sourceId) add(pair)
                        }
                        add(MigrationPair(sourceId, destinationId))
                    }
                    onPairsChange(updatedPairs)
                    pickerSourceId = null
                },
            )
        }
    }
}

@Composable
private fun MigrationDestinationPickerDialog(
    stack: Stack,
    source: MigrationItem,
    destinationItems: List<MigrationItem>,
    currentDestinationId: Long?,
    usedDestinationIds: Set<Long>,
    onDismissRequest: () -> Unit,
    onSelectNone: () -> Unit,
    onSelectDestination: (Long) -> Unit,
) {
    val sourceId = source.identity.itemId
    val sortedCandidates = remember(destinationItems, source.number) {
        buildList(destinationItems.size) {
            for (item in destinationItems) {
                if (item.number == source.number) add(item)
            }
            for (item in destinationItems) {
                if (item.number != source.number) add(item)
            }
        }
    }
    var query by remember(sourceId) { mutableStateOf("") }
    val filteredCandidates = remember(sortedCandidates, query) {
        val needle = query.trim()
        if (needle.isEmpty()) {
            sortedCandidates
        } else {
            sortedCandidates.filter { candidate -> matchesMigrationQuery(candidate, needle) }
        }
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = { Text(stringResource(AYMR.strings.sync_migration_choose_destination)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = responsiveDialogBodyMaxHeight()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = source.name,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(AYMR.strings.sync_migration_search_destination)) },
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item(key = "none") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .selectable(
                                    selected = currentDestinationId == null,
                                    role = Role.RadioButton,
                                    onClick = onSelectNone,
                                )
                                .heightIn(min = 48.dp)
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = currentDestinationId == null, onClick = null)
                            Text(
                                text = stringResource(AYMR.strings.sync_migration_2b18_none),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                    items(
                        items = filteredCandidates,
                        key = { "dest:${it.identity.itemId}" },
                    ) { candidate ->
                        val destinationId = candidate.identity.itemId
                        val selected = destinationId == currentDestinationId
                        val enabled = selected || destinationId !in usedDestinationIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .selectable(
                                    selected = selected,
                                    enabled = enabled,
                                    role = Role.RadioButton,
                                    onClick = { onSelectDestination(destinationId) },
                                )
                                .heightIn(min = 48.dp)
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null, enabled = enabled)
                            val contentColor = MaterialTheme.colorScheme.onSurface.copy(
                                alpha = if (enabled) 1f else 0.38f,
                            )
                            CompositionLocalProvider(LocalContentColor provides contentColor) {
                                Column(modifier = Modifier.weight(1f)) {
                                    MigrationItemRowSummary(stack = stack, item = candidate)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

@Composable
private fun MigrationItemRowSummary(stack: Stack, item: MigrationItem) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(item.name, style = MaterialTheme.typography.titleSmall)
        Text(
            text = formatMigrationItemState(stack, item),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun formatMigrationItemState(stack: Stack, item: MigrationItem): String {
    val parts = buildList {
        when {
            item.completed -> add(stringResource(AYMR.strings.sync_migration_item_state_completed))
            item.position > 0L -> add(formatMigrationPosition(stack, item.position))
            else -> add(
                stringResource(
                    if (stack == Stack.ANIME) {
                        AYMR.strings.sync_migration_item_state_unwatched
                    } else {
                        AYMR.strings.sync_migration_item_state_unread
                    },
                ),
            )
        }
        if (item.bookmark) {
            add(stringResource(AYMR.strings.sync_migration_item_state_bookmarked))
        }
        if (item.filler == true) {
            add(stringResource(AYMR.strings.sync_migration_item_state_filler))
        }
    }
    return parts.joinToString(" · ")
}

@Composable
private fun formatMigrationPosition(stack: Stack, position: Long): String = when (stack) {
    Stack.MANGA -> stringResource(AYMR.strings.sync_content_page, position + 1)
    Stack.ANIME -> formatPositionMilliseconds(position)
}

@Composable
private fun formatRecoverableHistoryLabel(
    snapshot: MigrationSnapshot,
    record: BackupImportHistory,
    sourceByUrl: Map<String?, MigrationItem>,
    destinationByUrl: Map<String?, MigrationItem>,
): String {
    val isSource = record.sourceId == snapshot.source.identity.sourceId &&
        record.titleUrl == snapshot.source.identity.url
    val isDestination = record.sourceId == snapshot.destination.identity.sourceId &&
        record.titleUrl == snapshot.destination.identity.url
    val titleName = when {
        isSource -> snapshot.source.name
        isDestination -> snapshot.destination.name
        else -> record.title
    }
    val itemName = when {
        isSource -> sourceByUrl[record.itemUrl]?.name
        isDestination -> destinationByUrl[record.itemUrl]?.name
        else -> null
    } ?: record.item
    val date = stringResource(
        AYMR.strings.sync_migration_2b18_original_history_date,
        Instant.ofEpochMilli(record.occurredAtUtcMs).toString(),
    )
    return "$titleName\n$itemName\n$date"
}

private fun rejectionReasonString(reason: MigrationCoordinator.RejectionReason?) = when (reason) {
    MigrationCoordinator.RejectionReason.LOCAL_SOURCE -> AYMR.strings.sync_migration_rejected_local
    MigrationCoordinator.RejectionReason.INCOMPATIBLE_ANIME_SHAPE -> AYMR.strings.sync_migration_rejected_anime_shape
    MigrationCoordinator.RejectionReason.RELATED_TARGET -> AYMR.strings.sync_migration_rejected_related
    MigrationCoordinator.RejectionReason.CATALOG_LOAD_FAILED -> AYMR.strings.sync_migration_rejected_catalog
    MigrationCoordinator.RejectionReason.UNRESOLVED_SYNC_CONFLICT -> AYMR.strings.sync_migration_rejected_sync_conflict
    MigrationCoordinator.RejectionReason.TOPOLOGY_CONFLICT -> AYMR.strings.sync_migration_rejected_topology
    MigrationCoordinator.RejectionReason.DATA_CHANGED -> AYMR.strings.sync_migration_rejected_data_changed
    MigrationCoordinator.RejectionReason.PRIVATE_OR_CHANGED -> AYMR.strings.sync_migration_rejected_private
    MigrationCoordinator.RejectionReason.UNAVAILABLE, null -> AYMR.strings.sync_migration_2b18_rejected
}

internal fun MigrationItem.hasPersonalProgress(): Boolean =
    completed || bookmark || position > 0L || filler == true || historyUtcMs != null

internal fun MigrationItem.hasPartialPosition(): Boolean = !completed && position > 0L

internal fun evaluateTrackerCopyEligibility(
    snapshot: MigrationSnapshot,
    copyAssociationsAllowed: (Set<Long>) -> Boolean,
): TrackerCopyEligibility {
    val sourceServices = snapshot.source.associations.map { it.serviceId }.toSet()
    if (sourceServices.isEmpty()) return TrackerCopyEligibility.NONE
    if (!copyAssociationsAllowed(sourceServices)) return TrackerCopyEligibility.BLOCKED_BY_POLICY
    val destinationServices = snapshot.destination.associations.map { it.serviceId }.toSet()
    if (sourceServices.any { it in destinationServices }) {
        return TrackerCopyEligibility.COLLIDES_WITH_DESTINATION
    }
    return TrackerCopyEligibility.ALLOWED
}

internal fun buildMigrationChoices(
    snapshot: MigrationSnapshot,
    replace: Boolean,
    chaptersEnabled: Boolean,
    selectedPairs: List<MigrationPair>,
    categoriesEnabled: Boolean,
    defaultsEnabled: Boolean,
    associationsEnabled: Boolean,
    trackerEligibility: TrackerCopyEligibility,
    suppressHistory: Boolean = false,
    sourceById: Map<Long, MigrationItem> = snapshot.source.items.associateBy { it.identity.itemId },
): MigrationChoices {
    val effectivePairs = if (chaptersEnabled) selectedPairs.take(MAX_MIGRATION_PAIRS) else emptyList()
    val effectiveHistory = !suppressHistory &&
        chaptersEnabled &&
        !snapshot.legacyHistoryBlocked &&
        effectivePairs.any { sourceById[it.sourceItemId]?.historyUtcMs != null }
    return MigrationChoices(
        replace = replace,
        pairs = effectivePairs,
        categories = categoriesEnabled && snapshot.source.categories.any { it != 0L },
        associations = associationsEnabled && trackerEligibility == TrackerCopyEligibility.ALLOWED,
        localDefaults = defaultsEnabled &&
            (snapshot.source.viewerFlags != 0L || snapshot.source.itemFlags != 0L),
        history = effectiveHistory,
    )
}

internal fun computeDestinationConflicts(
    snapshot: MigrationSnapshot,
    choices: MigrationChoices,
    sourceById: Map<Long, MigrationItem> = snapshot.source.items.associateBy { it.identity.itemId },
    destinationById: Map<Long, MigrationItem> = snapshot.destination.items.associateBy { it.identity.itemId },
): MigrationDestinationConflicts {
    val overwrittenItems = choices.pairs.count { pair ->
        val src = sourceById[pair.sourceItemId] ?: return@count false
        val dst = destinationById[pair.destinationItemId] ?: return@count false
        dst.hasPersonalProgress() && (
            dst.completed != src.completed ||
                dst.bookmark != src.bookmark ||
                dst.position != src.position ||
                dst.filler != src.filler ||
                (choices.history && dst.historyUtcMs != null && dst.historyUtcMs != src.historyUtcMs)
            )
    }
    val replacesCategories = choices.categories &&
        snapshot.destination.categories.any { it != 0L && it !in snapshot.source.categories }
    val destination = snapshot.destination
    val source = snapshot.source
    val replacesDefaults = choices.localDefaults &&
        (
            (destination.viewerFlags != 0L && destination.viewerFlags != source.viewerFlags) ||
                (destination.itemFlags != 0L && destination.itemFlags != source.itemFlags)
            )
    return MigrationDestinationConflicts(
        destinationFavorite = snapshot.destination.favorite,
        overwrittenDestinationItems = overwrittenItems,
        replacesDestinationCategories = replacesCategories,
        replacesDestinationDefaults = replacesDefaults,
        hasPreviousReceipts = snapshot.previousReceipts.isNotEmpty(),
    )
}

internal fun assessMigrationReview(
    snapshot: MigrationSnapshot,
    plan: MigrationPlan,
    hasUserAdjustedPairs: Boolean,
    chaptersEnabled: Boolean,
    sourceById: Map<Long, MigrationItem> = snapshot.source.items.associateBy { it.identity.itemId },
    destinationById: Map<Long, MigrationItem> = snapshot.destination.items.associateBy { it.identity.itemId },
): MigrationReviewAssessment {
    val choices = plan.choices
    val pairedSourceIds = choices.pairs.mapTo(HashSet(choices.pairs.size * 2)) { it.sourceItemId }
    val unmatchedWithProgress = if (chaptersEnabled && !hasUserAdjustedPairs) {
        snapshot.source.items.filter { it.hasPersonalProgress() && it.identity.itemId !in pairedSourceIds }
    } else {
        emptyList()
    }
    val partialPositionPairs = if (chaptersEnabled) {
        choices.pairs.filter { pair ->
            val src = sourceById[pair.sourceItemId] ?: return@filter false
            val dst = destinationById[pair.destinationItemId] ?: return@filter false
            src.hasPartialPosition() && src.position != dst.position
        }
    } else {
        emptyList()
    }
    return MigrationReviewAssessment(
        unmatchedWithProgress = unmatchedWithProgress,
        partialPositionPairs = partialPositionPairs,
        destinationConflicts = computeDestinationConflicts(snapshot, choices, sourceById, destinationById),
        hasDiscrepancies = !plan.importPreview?.discrepancies.isNullOrEmpty(),
        hasRecoverableHistory = plan.sourceRecoverableHistory.isNotEmpty() ||
            !plan.importPreview?.recoverableHistory.isNullOrEmpty(),
    )
}

internal fun computeUnambiguousNumberMatches(
    snapshot: MigrationSnapshot,
    existingPairs: List<MigrationPair>,
    includeZero: Boolean = false,
    maxPairs: Int = MAX_MIGRATION_PAIRS,
): List<MigrationPair> {
    if (snapshot.source.items.isEmpty() || snapshot.destination.items.isEmpty()) return emptyList()
    val remainingBudget = (maxPairs - existingPairs.size).coerceAtLeast(0)
    if (remainingBudget == 0) return emptyList()
    fun eligibleNumber(number: Double) = number.isFinite() && (if (includeZero) number >= 0.0 else number > 0.0)
    val uniqueSourceByNumber = snapshot.source.items
        .filter { eligibleNumber(it.number) }
        .groupBy { normalizeMigrationNumber(it.number) }
        .mapNotNull { (number, items) -> items.singleOrNull()?.let { number to it } }
        .toMap()
    val uniqueDestinationByNumber = snapshot.destination.items
        .filter { eligibleNumber(it.number) }
        .groupBy { normalizeMigrationNumber(it.number) }
        .mapNotNull { (number, items) -> items.singleOrNull()?.let { number to it } }
        .toMap()
    val pairedSourceIds = existingPairs.map { it.sourceItemId }.toSet()
    val pairedDestinationIds = existingPairs.map { it.destinationItemId }.toSet()
    return buildList {
        for (source in snapshot.source.items) {
            if (size >= remainingBudget) break
            if (source.identity.itemId in pairedSourceIds) continue
            if (!eligibleNumber(source.number)) continue
            val normalized = normalizeMigrationNumber(source.number)
            if (uniqueSourceByNumber[normalized]?.identity?.itemId != source.identity.itemId) continue
            val destination = uniqueDestinationByNumber[normalized] ?: continue
            if (destination.identity.itemId in pairedDestinationIds) continue
            add(MigrationPair(source.identity.itemId, destination.identity.itemId))
        }
    }
}

private fun normalizeMigrationNumber(number: Double): Double = if (number == 0.0) 0.0 else number

private fun matchesMigrationQuery(item: MigrationItem, needle: String): Boolean {
    if (item.name.contains(needle, ignoreCase = true)) return true
    if (item.number < 0.0 || !item.number.isFinite()) return false
    return formatMigrationNumber(item.number).contains(needle, ignoreCase = true)
}

private fun formatMigrationNumber(number: Double): String {
    val normalized = normalizeMigrationNumber(number)
    return if (normalized % 1.0 == 0.0) normalized.toLong().toString() else normalized.toString()
}

private fun resolveMigrationSourceName(stack: Stack, sourceId: Long): String? = runCatching {
    when (stack) {
        Stack.ANIME -> Injekt.get<AnimeSourceManager>().getOrStub(sourceId).name
        Stack.MANGA -> Injekt.get<MangaSourceManager>().getOrStub(sourceId).name
    }
}.getOrNull()?.takeIf(String::isNotBlank)

private fun resolveMigrationTrackerName(serviceId: Long): String? = runCatching {
    Injekt.get<TrackerManager>().get(serviceId)?.name
}.getOrNull()?.takeIf(String::isNotBlank)
