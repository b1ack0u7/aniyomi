package eu.kanade.tachiyomi.ui.category

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.presentation.category.components.categoryReferenceLabel
import eu.kanade.presentation.category.visualName
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.getCategoriesLabel
import eu.kanade.presentation.more.settings.widget.TriStateListDialog
import eu.kanade.presentation.util.Screen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

class CategoryReferenceReviewScreen(private val stack: Stack, private val initialKey: String? = null) : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val referenceRevision by CategoryReferenceSafety.changes(stack).collectAsState()
        val providerRevision by ContentSessions.providerChanges.collectAsState()
        val privacyRevision by ContentPrivacyBoundary.changes.collectAsState()
        val currentRevision = CategoryReferenceReviewDecisions.Revision(
            referenceRevision,
            providerRevision,
            privacyRevision,
        )
        var review by remember { mutableStateOf<LocalCategoryReferences.Review?>(null) }
        val decisions = remember { CategoryReferenceReviewDecisions() }
        var selected by remember { mutableStateOf<CategoryReferenceReviewDecisions.Decision?>(null) }
        var ready by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        var loading by remember { mutableStateOf(true) }
        suspend fun reload() {
            val request = decisions.beginReload()
            selected = null
            loading = true
            try {
                val next = LocalCategoryReferences.openReview(stack)
                val valid = CategoryReferenceSafety.allowed(stack)
                if (!decisions.isCurrentReload(request)) return
                review = next
                ready = valid
                failed = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (decisions.isCurrentReload(request)) {
                    review = null
                    failed = true
                }
            } finally {
                if (decisions.isCurrentReload(request)) loading = false
            }
        }
        LaunchedEffect(Unit) {
            reload()
            val currentReview = review
            if (currentReview != null && initialKey != null) {
                val keys = LocalCategoryReferences.keys(stack)
                val pair = CategoryReferenceReviewDecisions.includeExcludePairFor(initialKey)
                selected = if (pair != null && pair.includeKey in keys && pair.excludeKey in keys) {
                    decisions.openPair(pair.includeKey, pair.excludeKey, currentReview.revision())
                } else {
                    decisions.open(initialKey, currentReview.revision())
                }
            }
        }
        LaunchedEffect(currentRevision) {
            if (decisions.invalidateRevision(currentRevision)) selected = null
        }
        val displayCurrent = CategoryReferenceReviewDecisions.isDisplayCurrent(review?.revision(), currentRevision)
        val entries = remember(stack) { buildReferenceEntries(LocalCategoryReferences.keys(stack)) }
        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(AYMR.strings.sync_reference_review),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { padding ->
            Column(
                Modifier.padding(padding).padding(MaterialTheme.padding.medium).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(
                        if (stack == Stack.MANGA) AYMR.strings.label_manga else AYMR.strings.label_anime,
                    ),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(AYMR.strings.sync_reference_review_notice),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ReferenceStatusBanner(
                    failed = failed,
                    ready = ready && displayCurrent && !loading,
                )
                review?.let { currentReview ->
                    entries.forEach { entry ->
                        when (entry) {
                            is ReferenceEntry.Single -> {
                                val valid = CategoryReferenceReviewDecisions.isValidPreference(
                                    currentReview,
                                    entry.key,
                                )
                                ReferenceEntryCard(
                                    title = categoryReferenceLabel(entry.key),
                                    summary = singleReferenceSummary(currentReview, entry.key, valid),
                                    valid = valid,
                                    enabled = !loading && displayCurrent,
                                    onClick = {
                                        selected = decisions.open(entry.key, review?.revision())
                                    },
                                )
                            }
                            is ReferenceEntry.IncludeExclude -> {
                                val pair = entry.pair
                                val valid = CategoryReferenceReviewDecisions.isValidPreference(
                                    currentReview,
                                    pair.includeKey,
                                ) &&
                                    CategoryReferenceReviewDecisions.isValidPreference(
                                        currentReview,
                                        pair.excludeKey,
                                    )
                                ReferenceEntryCard(
                                    title = includeExcludePairTitle(pair),
                                    summary = includeExcludeSummary(currentReview, pair, valid),
                                    valid = valid,
                                    enabled = !loading && displayCurrent,
                                    onClick = {
                                        selected = decisions.openPair(
                                            pair.includeKey,
                                            pair.excludeKey,
                                            review?.revision(),
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
                TextButton(enabled = !loading, onClick = { scope.launch { reload() } }) {
                    Text(stringResource(AYMR.strings.sync_reference_recheck))
                }
            }
        }
        val observed = review
        val decision = selected
        if (observed != null && decision != null) {
            val secondaryKey = decision.secondaryPreferenceKey
            if (secondaryKey != null) {
                val pair = CategoryReferenceReviewDecisions.IncludeExcludePair(
                    decision.preferenceKey,
                    secondaryKey,
                )
                key(observed, decision) {
                    ReferenceIncludeExcludeDialog(
                        review = observed,
                        pair = pair,
                        onDismiss = { if (decisions.cancel(decision)) selected = null },
                        onConfirm = confirm@{ includeIds, excludeIds ->
                            if (!decisions.consume(decision)) return@confirm
                            selected = null
                            loading = true
                            scope.launch {
                                try {
                                    val currentObserved = LocalCategoryReferences.observed(observed.stack)
                                    check(
                                        currentObserved[pair.includeKey] == observed.observations[pair.includeKey],
                                    ) { "Setting changed" }
                                    check(
                                        currentObserved[pair.excludeKey] == observed.observations[pair.excludeKey],
                                    ) { "Setting changed" }
                                    LocalCategoryReferences.confirmReview(observed, pair.includeKey, includeIds)
                                    ready = LocalCategoryReferences.confirmReview(
                                        observed,
                                        pair.excludeKey,
                                        excludeIds,
                                    )
                                    if (initialKey != null) {
                                        navigator.pop()
                                    } else {
                                        reload()
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    failed = true
                                    review = null
                                    loading = false
                                }
                            }
                        },
                    )
                }
            } else {
                val key = decision.preferenceKey
                ReferenceSelectionDialog(
                    review = observed,
                    preferenceKey = key,
                    onDismiss = { if (decisions.cancel(decision)) selected = null },
                    onConfirm = confirm@{ ids ->
                        if (!decisions.consume(decision)) return@confirm
                        selected = null
                        loading = true
                        scope.launch {
                            try {
                                ready = LocalCategoryReferences.confirmReview(observed, key, ids)
                                if (initialKey != null) {
                                    navigator.pop()
                                } else {
                                    reload()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                failed = true
                                review = null
                                loading = false
                            }
                        }
                    },
                )
            }
        }
    }
}

private sealed interface ReferenceEntry {
    data class Single(val key: String) : ReferenceEntry
    data class IncludeExclude(val pair: CategoryReferenceReviewDecisions.IncludeExcludePair) : ReferenceEntry
}

private fun buildReferenceEntries(keys: Set<String>): List<ReferenceEntry> {
    val entries = mutableListOf<ReferenceEntry>()
    val consumed = mutableSetOf<String>()
    for (key in keys) {
        if (key in consumed) continue
        val pair = CategoryReferenceReviewDecisions.includeExcludePairFor(key)
        if (pair != null && pair.includeKey in keys && pair.excludeKey in keys) {
            entries.add(ReferenceEntry.IncludeExclude(pair))
            consumed.add(pair.includeKey)
            consumed.add(pair.excludeKey)
        } else {
            entries.add(ReferenceEntry.Single(key))
            consumed.add(key)
        }
    }
    return entries
}

private fun isDefaultCategoryKey(key: String): Boolean =
    key == LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY ||
        key == LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY

private fun LocalCategoryReferences.Review.revision() =
    CategoryReferenceReviewDecisions.Revision(token, providerGeneration, privacyGeneration)

@Composable
private fun ReferenceStatusBanner(
    failed: Boolean,
    ready: Boolean,
) {
    val containerColor = when {
        failed -> MaterialTheme.colorScheme.errorContainer
        ready -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = when {
        failed -> MaterialTheme.colorScheme.onErrorContainer
        ready -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = stringResource(
                when {
                    failed -> AYMR.strings.sync_reference_review_changed
                    ready -> AYMR.strings.sync_reference_review_ready
                    else -> AYMR.strings.sync_reference_review_pending
                },
            ),
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun ReferenceEntryCard(
    title: String,
    summary: String,
    valid: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ReferenceStatusChip(valid = valid)
        }
    }
}

@Composable
private fun ReferenceStatusChip(valid: Boolean) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (valid) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.errorContainer
        },
        contentColor = if (valid) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onErrorContainer
        },
    ) {
        Text(
            text = stringResource(
                if (valid) {
                    AYMR.strings.sync_reference_setting_valid
                } else {
                    AYMR.strings.sync_reference_setting_review
                },
            ),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun includeExcludePairTitle(pair: CategoryReferenceReviewDecisions.IncludeExcludePair): String =
    when (pair.includeKey) {
        "library_update_categories", "animelib_update_categories" ->
            stringResource(MR.strings.pref_category_library_update)
        "download_new_categories", "download_new_anime_categories" ->
            stringResource(MR.strings.pref_category_auto_download)
        else -> stringResource(AYMR.strings.sync_reference_include_exclude_title)
    }

@Composable
private fun singleReferenceSummary(
    review: LocalCategoryReferences.Review,
    preferenceKey: String,
    valid: Boolean,
): String {
    val default = isDefaultCategoryKey(preferenceKey)
    val options = review.categories.filter { !default || it.id <= Int.MAX_VALUE }
    val selectedIds = CategoryReferenceReviewDecisions.initialSelection(
        preferenceKey,
        review.values[preferenceKey],
        review.values[CategoryPreferenceWitness.PREFIX + preferenceKey] as? String,
        review.identities,
        options.map { it.id }.toSet(),
    )
    if (default) {
        if (!valid) return stringResource(AYMR.strings.sync_reference_summary_none)
        if (selectedIds.isEmpty()) return stringResource(MR.strings.default_category_summary)
        return options.firstOrNull { it.id in selectedIds }?.visualName
            ?: stringResource(AYMR.strings.sync_reference_summary_none)
    }
    val names = options
        .filter { it.id in selectedIds }
        .sortedBy { it.order }
        .map { it.visualName }
    return if (names.isEmpty()) {
        stringResource(AYMR.strings.sync_reference_summary_none)
    } else {
        names.joinToString()
    }
}

@Composable
private fun includeExcludeSummary(
    review: LocalCategoryReferences.Review,
    pair: CategoryReferenceReviewDecisions.IncludeExcludePair,
    valid: Boolean,
): String {
    val availableIds = review.categories.map { it.id }.toSet()
    val includedIds = CategoryReferenceReviewDecisions.initialSelection(
        pair.includeKey,
        review.values[pair.includeKey],
        review.values[CategoryPreferenceWitness.PREFIX + pair.includeKey] as? String,
        review.identities,
        availableIds,
    )
    val excludedIds = CategoryReferenceReviewDecisions.initialSelection(
        pair.excludeKey,
        review.values[pair.excludeKey],
        review.values[CategoryPreferenceWitness.PREFIX + pair.excludeKey] as? String,
        review.identities,
        availableIds,
    ) - includedIds
    if (!valid && includedIds.isEmpty() && excludedIds.isEmpty()) {
        return stringResource(AYMR.strings.sync_reference_summary_none)
    }
    return getCategoriesLabel(
        allCategories = review.categories,
        included = includedIds.map(Long::toString).toSet(),
        excluded = excludedIds.map(Long::toString).toSet(),
    )
}

@Composable
private fun ReferenceIncludeExcludeDialog(
    review: LocalCategoryReferences.Review,
    pair: CategoryReferenceReviewDecisions.IncludeExcludePair,
    onDismiss: () -> Unit,
    onConfirm: (Set<Long>, Set<Long>) -> Unit,
) {
    val options = review.categories
    val labels = options.map { it.visualName }
    val duplicateLabels = labels.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    val availableIds = options.map { it.id }.toSet()
    val initialIncludedIds = CategoryReferenceReviewDecisions.initialSelection(
        pair.includeKey,
        review.values[pair.includeKey],
        review.values[CategoryPreferenceWitness.PREFIX + pair.includeKey] as? String,
        review.identities,
        availableIds,
    )
    val initialExcludedIds = CategoryReferenceReviewDecisions.initialSelection(
        pair.excludeKey,
        review.values[pair.excludeKey],
        review.values[CategoryPreferenceWitness.PREFIX + pair.excludeKey] as? String,
        review.identities,
        availableIds,
    ) - initialIncludedIds
    val valid = CategoryReferenceReviewDecisions.isValidPreference(review, pair.includeKey) &&
        CategoryReferenceReviewDecisions.isValidPreference(review, pair.excludeKey)
    val notice = stringResource(AYMR.strings.sync_reference_review_notice)
    val sectionTitle = includeExcludePairTitle(pair)
    val message = if (valid) {
        "$sectionTitle\n$notice"
    } else {
        "$sectionTitle\n$notice\n${stringResource(AYMR.strings.sync_reference_review_obsolete)}"
    }
    TriStateListDialog(
        title = stringResource(AYMR.strings.sync_reference_include_exclude_title),
        message = message,
        items = options,
        initialChecked = options.filter { it.id in initialIncludedIds },
        initialInversed = options.filter { it.id in initialExcludedIds },
        itemLabel = { category ->
            val label = category.visualName
            if (label in duplicateLabels) {
                val localRow = stringResource(AYMR.strings.sync_reference_local_row, category.id, category.order)
                if (category.hidden) {
                    "$label ($localRow · ${stringResource(MR.strings.sync_associate_hidden)})"
                } else {
                    "$label ($localRow)"
                }
            } else {
                label
            }
        },
        onDismissRequest = onDismiss,
        onValueChanged = { included, excluded ->
            onConfirm(
                included.map { it.id }.toSet(),
                excluded.map { it.id }.toSet(),
            )
        },
    )
}

@Composable
private fun ReferenceSelectionDialog(
    review: LocalCategoryReferences.Review,
    preferenceKey: String,
    onDismiss: () -> Unit,
    onConfirm: (Set<Long>) -> Unit,
) {
    val default = isDefaultCategoryKey(preferenceKey)
    val options = review.categories.filter { !default || it.id <= Int.MAX_VALUE }
    val labels = options.map { it.visualName }
    val duplicateLabels = labels.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    var selected by remember(review, preferenceKey) {
        mutableStateOf(
            CategoryReferenceReviewDecisions.initialSelection(
                preferenceKey,
                review.values[preferenceKey],
                review.values[CategoryPreferenceWitness.PREFIX + preferenceKey] as? String,
                review.identities,
                options.map { it.id }.toSet(),
            ),
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(categoryReferenceLabel(preferenceKey)) },
        text = {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .then(if (default) Modifier.selectableGroup() else Modifier),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(stringResource(AYMR.strings.sync_reference_review_notice))
                if (!LocalCategoryReferences.expectedShape(preferenceKey, review.values[preferenceKey]) ||
                    !CategoryPreferenceWitness.matches(
                        review.values[preferenceKey],
                        review.values[CategoryPreferenceWitness.PREFIX + preferenceKey] as? String,
                        review.identities,
                    )
                ) {
                    Text(
                        text = stringResource(AYMR.strings.sync_reference_review_obsolete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (default) {
                    val alwaysAskSelected = selected.isEmpty()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = alwaysAskSelected,
                                role = Role.RadioButton,
                                onClick = { selected = emptySet() },
                            )
                            .heightIn(min = 48.dp)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = alwaysAskSelected, onClick = null)
                        Text(stringResource(MR.strings.default_category_summary))
                    }
                }
                options.forEachIndexed { index, category ->
                    val isSelected = category.id in selected
                    val interaction = if (default) {
                        Modifier.selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = { selected = setOf(category.id) },
                        )
                    } else {
                        Modifier.toggleable(
                            value = isSelected,
                            role = Role.Checkbox,
                            onValueChange = { checked ->
                                selected = if (checked) selected + category.id else selected - category.id
                            },
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(interaction)
                            .heightIn(min = 48.dp)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (default) {
                            RadioButton(selected = isSelected, onClick = null)
                        } else {
                            Checkbox(checked = isSelected, onCheckedChange = null)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(labels[index])
                            if (labels[index] in duplicateLabels) {
                                Text(
                                    text = stringResource(
                                        AYMR.strings.sync_reference_local_row,
                                        category.id,
                                        category.order,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (category.hidden) {
                                    Text(
                                        text = stringResource(MR.strings.sync_associate_hidden),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected) }) { Text(stringResource(MR.strings.action_ok)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}
