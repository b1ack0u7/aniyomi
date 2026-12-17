package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.IncorporationEntry
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.ExpandableDiscrepancyGroupCard
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.SyncDiscrepancyOutcomeBanner
import eu.kanade.presentation.components.groupSyncDiscrepancies
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.LibraryExtensionsScreen
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.category.CategoryReferenceReviewScreen
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreen
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

class LocalIncorporationScreen(
    val stack: Stack,
    val allowIncorporation: Boolean = true,
) : Screen(), SyncDestination {
    override val syncDestination = "sync-incorporation-${stack.name}-$allowIncorporation"

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val model = rememberScreenModel { LocalIncorporationScreenModel(targetStack = stack) }
        val state by model.state.collectAsStateWithLifecycle()
        val runtime = LibrarySyncPlatform.runtime()
        val syncState = runtime?.state?.collectAsStateWithLifecycle()?.value
        val incorporationStates = runtime?.localIncorporationState?.collectAsStateWithLifecycle()?.value.orEmpty()
        val library = state.stacks.getValue(stack)
        val status = syncState?.stacks?.get(stack)
        val incorporating = syncState != null &&
            activeLocalIncorporationProgress(syncState, stack, incorporationStates[stack]) != null
        val canReview = allowIncorporation &&
            library.available &&
            !library.privacyBlocked &&
            library.jobs.none { it.status == LocalIncorporationStatus.RUNNING }
        var query by rememberSaveable { mutableStateOf("") }
        var visibleEntries by rememberSaveable { mutableStateOf(50) }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(
                        if (!allowIncorporation) {
                            AYMR.strings.sync_redesign_incorporated_titles
                        } else {
                            AYMR.strings.sync_incorporation_title
                        },
                    ),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            LazyColumn(
                modifier = Modifier.padding(contentPadding),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Text(
                        text = stringResource(
                            if (allowIncorporation) {
                                AYMR.strings.sync_redesign_incorporation_scope
                            } else {
                                AYMR.strings.sync_redesign_incorporated_titles_summary
                            },
                        ),
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                item {
                    FlowRow(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (allowIncorporation) {
                            Button(
                                enabled = canReview && !library.busy,
                                onClick = { model.preview(stack) },
                            ) { Text(stringResource(AYMR.strings.sync_incorporation_preview)) }
                        }
                        TextButton(enabled = !library.busy, onClick = { model.refresh(stack) }) {
                            Text(stringResource(AYMR.strings.sync_incorporation_refresh))
                        }
                    }
                }
                if (library.entries.isNotEmpty()) {
                    item {
                        OutlinedTextField(
                            value = query,
                            onValueChange = {
                                query = it
                                visibleEntries = 50
                            },
                            label = { Text(stringResource(AYMR.strings.sync_overhaul_search_titles)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        )
                    }
                }
                item(key = "heading-${stack.name}") {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        Text(stringResource(stack.label), style = MaterialTheme.typography.titleMedium)
                        if (incorporating) {
                            Text(stringResource(AYMR.strings.sync_incorporation_in_progress))
                        } else if (status != null) {
                            Text(stringResource(status.labelFor(syncState?.progress?.get(stack))))
                        }
                        if (!library.available) {
                            Text(stringResource(AYMR.strings.sync_incorporation_unavailable))
                        } else if (state.isPrivate || library.hasIncognitoExtensions) {
                            Text(
                                stringResource(
                                    if (state.isPrivate) {
                                        AYMR.strings.sync_incorporation_private
                                    } else {
                                        AYMR.strings.sync_incorporation_source_private
                                    },
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (library.busy) item { CircularProgressIndicator(modifier = Modifier.padding(16.dp)) }
                if (library.failed) {
                    item {
                        Text(
                            stringResource(AYMR.strings.sync_incorporation_failed),
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                item {
                    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                        CompletedCategoryReferences(
                            stack = stack,
                            complete = library.jobs.any { it.status == LocalIncorporationStatus.COMPLETE },
                            busy = library.busy,
                            privateMode = false,
                            onReview = { navigator.push(CategoryReferenceReviewScreen(it)) },
                        )
                    }
                }
                val visibleJobs = visibleIncorporationJobs(library.jobs)
                items(visibleJobs, key = { "${stack.name}-job-${it.jobId}" }) { job ->
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HorizontalDivider()
                        Text(
                            stringResource(
                                when (job.status) {
                                    LocalIncorporationStatus.COMPLETE -> AYMR.strings.sync_incorporation_complete
                                    LocalIncorporationStatus.STALE -> AYMR.strings.sync_incorporation_stale
                                    LocalIncorporationStatus.RUNNING -> AYMR.strings.sync_incorporation_pending
                                },
                                job.completed,
                                job.total,
                            ),
                        )
                        if (job.status == LocalIncorporationStatus.RUNNING && job.total > 0) {
                            LinearProgressIndicator(
                                progress = { (job.completed.toFloat() / job.total).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (job.status == LocalIncorporationStatus.RUNNING) {
                            TextButton(
                                enabled = !library.busy && !library.privacyBlocked && library.available,
                                onClick = { model.resume(stack, job) },
                            ) { Text(stringResource(AYMR.strings.sync_incorporation_resume)) }
                        }
                    }
                }
                val sources = library.entries.map { it.sourceId }.filterNot { it == 0L }.toSet()
                if (sources.isNotEmpty() &&
                    !library.busy &&
                    !library.privacyBlocked &&
                    library.jobs.any { it.status == LocalIncorporationStatus.COMPLETE }
                ) {
                    item {
                        TextButton(
                            onClick = { navigator.push(LibraryExtensionsScreen(stack, sources)) },
                            modifier = Modifier.padding(horizontal = 16.dp),
                        ) { Text(stringResource(AYMR.strings.sync_extensions_review)) }
                    }
                }
                val filtered = library.entries.filter { it.name.contains(query, ignoreCase = true) }
                items(filtered.take(visibleEntries), key = { "${stack.name}-entry-${it.stableId}" }) { entry ->
                    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                        HorizontalDivider()
                        IncorporationEntrySummary(stack, entry)
                        TextButton(
                            enabled = !library.busy && !library.privacyBlocked,
                            onClick = {
                                model.openEntry(stack, entry) { localId ->
                                    navigator.push(
                                        if (stack == Stack.MANGA) {
                                            MangaScreen(localId)
                                        } else {
                                            AnimeScreen(localId)
                                        },
                                    )
                                }
                            },
                        ) { Text(stringResource(AYMR.strings.sync_incorporation_open)) }
                    }
                }
                if (filtered.size > visibleEntries) {
                    item {
                        TextButton(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            onClick = { visibleEntries += 50 },
                        ) {
                            Text(stringResource(AYMR.strings.sync_overhaul_show_more))
                        }
                    }
                }
                item {
                    Text(
                        stringResource(AYMR.strings.sync_incorporation_categories),
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    TextButton(
                        onClick = {
                            if (stack == Stack.MANGA) {
                                CategoriesTab.showMangaCategory()
                            } else {
                                CategoriesTab.showAnimeCategory()
                            }
                            navigator.push(CategoriesTab)
                        },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) { Text(stringResource(AYMR.strings.general_categories)) }
                }
            }
        }

        val preview = library.preview
        if (preview != null && !library.busy) {
            IncorporationPreviewDialog(
                stack = stack,
                decision = preview,
                onDismiss = { model.dismiss(stack) },
                onConfirm = { model.confirm(stack, preview) },
            )
        }
    }
}

internal fun visibleIncorporationJobs(jobs: List<LocalIncorporationJob>): List<LocalIncorporationJob> {
    val active = jobs.filter { it.status != LocalIncorporationStatus.COMPLETE }
    val latestComplete = jobs.lastOrNull { it.status == LocalIncorporationStatus.COMPLETE }
    return if (latestComplete != null) active + latestComplete else active
}

@Composable
private fun IncorporationPreviewDialog(
    stack: Stack,
    decision: IncorporationPreviewDecision,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    var query by remember(decision) { mutableStateOf("") }
    val initialFocus = remember(decision) { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(decision) {
        initialFocus.requestFocus()
        keyboardController?.hide()
    }
    val preview = decision.preview
    val filteredEntries = preview.entries.filter { it.name.contains(query, ignoreCase = true) }
    val discrepancyGroups = groupSyncDiscrepancies(preview.discrepancies).filter { group ->
        query.isBlank() ||
            group.title.contains(query, ignoreCase = true) ||
            group.items.any { it.itemName?.contains(query, ignoreCase = true) == true }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = { Text(stringResource(AYMR.strings.sync_incorporation_preview)) },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = responsiveDialogBodyMaxHeight()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "outcome-banner") {
                    Box(modifier = Modifier.focusRequester(initialFocus).focusable()) {
                        SyncDiscrepancyOutcomeBanner(preview.discrepancies.size, isBackupImport = false)
                    }
                }
                item(key = "review-notice") { Text(stringResource(AYMR.strings.sync_incorporation_review)) }
                item(key = "search-field") {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text(stringResource(AYMR.strings.sync_overhaul_search_titles)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item(key = "${stack.name}-summary") {
                    val summary = summarizeIncorporationPreview(preview)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(stack.label), style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(
                                AYMR.strings.sync_overhaul_preview_summary_split,
                                summary.matching,
                                summary.localOnly,
                                summary.cloudOnly,
                                summary.differences,
                            ),
                        )
                    }
                }
                if (preview.entries.isEmpty()) {
                    item(key = "${stack.name}-no-entries") {
                        Text(stringResource(AYMR.strings.sync_incorporation_no_entries))
                    }
                }
                items(
                    filteredEntries,
                    key = { "${stack.name}-preview-${it.stableId}" },
                ) { entry ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        HorizontalDivider()
                        IncorporationEntrySummary(stack, entry)
                    }
                }
                items(
                    preview.categories,
                    key = { "${stack.name}-cat-${it.stableId}" },
                ) { category ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        HorizontalDivider()
                        Text(
                            stringResource(AYMR.strings.sync_incorporation_category, category.name, category.order),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (category.retained) {
                            Text(stringResource(AYMR.strings.sync_incorporation_retained_category))
                        }
                    }
                }
                items(
                    discrepancyGroups,
                    key = { "${stack.name}-disc-${it.key}" },
                ) { group ->
                    ExpandableDiscrepancyGroupCard(group = group, isBackupImport = false, stack = stack)
                }
                if (preview.categoryAssociations.isNotEmpty()) {
                    item(key = "${stack.name}-assoc-header") {
                        Text(stringResource(AYMR.strings.sync_incorporation_categories))
                    }
                    itemsIndexed(
                        preview.categoryAssociations,
                        key = { index, proposal ->
                            "${stack.name}-assoc-$index-${proposal.localName}-${proposal.sharedName}"
                        },
                    ) { _, proposal ->
                        Text("${proposal.localName} ↔ ${proposal.sharedName}")
                    }
                }
                item(key = "${stack.name}-excluded-count") {
                    Text(stringResource(AYMR.strings.sync_incorporation_excluded, preview.excludedCount))
                }
                itemsIndexed(
                    preview.exclusions,
                    key = { index, reason -> "${stack.name}-excl-$index-$reason" },
                ) { _, reason ->
                    Text(reason)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(AYMR.strings.sync_incorporation_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

@Composable
private fun IncorporationEntrySummary(stack: Stack, entry: IncorporationEntry) {
    var technical by remember(entry) { mutableStateOf(false) }
    var showItems by remember(entry) { mutableStateOf(false) }
    var itemLimit by remember(entry) { mutableStateOf(50) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(entry.name, style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(
                if (entry.matching) {
                    AYMR.strings.sync_incorporation_match
                } else {
                    AYMR.strings.sync_incorporation_exclusive
                },
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        if (entry.items.isNotEmpty()) {
            TextButton(onClick = { showItems = !showItems }) {
                Text(
                    stringResource(
                        AYMR.strings.sync_overhaul_entry_items,
                        entry.items.size,
                        stringResource(
                            if (stack == Stack.MANGA) {
                                AYMR.strings.sync_overhaul_chapters
                            } else {
                                AYMR.strings.sync_overhaul_episodes
                            },
                        ),
                    ),
                )
            }
        }
        if (showItems) {
            entry.items.take(itemLimit).forEach { Text(it.name, style = MaterialTheme.typography.bodySmall) }
            if (entry.items.size > itemLimit) {
                TextButton(onClick = { itemLimit += 50 }) {
                    Text(stringResource(AYMR.strings.sync_overhaul_show_more))
                }
            }
        }
        TextButton(onClick = { technical = !technical }) {
            Text(stringResource(AYMR.strings.sync_overhaul_technical_details))
        }
        if (technical) {
            Text(
                stringResource(AYMR.strings.sync_incorporation_source, entry.sourceId.toString()),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(entry.url, style = MaterialTheme.typography.bodySmall)
            entry.details.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

internal data class IncorporationPreviewSummaryCounts(
    val matching: Int,
    val localOnly: Int,
    val cloudOnly: Int,
    val differences: Int,
)

internal fun summarizeIncorporationPreview(preview: LocalIncorporationPreview): IncorporationPreviewSummaryCounts {
    var matching = 0
    var localOnly = 0
    var cloudOnly = 0
    for (entry in preview.entries) {
        when {
            entry.matching -> matching++
            entry.localId != null -> localOnly++
            else -> cloudOnly++
        }
    }
    return IncorporationPreviewSummaryCounts(
        matching = matching,
        localOnly = localOnly,
        cloudOnly = cloudOnly,
        differences = preview.discrepancies.size,
    )
}
