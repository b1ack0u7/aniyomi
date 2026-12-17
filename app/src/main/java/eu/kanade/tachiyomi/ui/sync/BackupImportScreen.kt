package eu.kanade.tachiyomi.ui.sync

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.BackupImportConstraint
import aniyomi.domain.sync.causal.IncorporationEntry
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.syncProgressPercent
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.ExpandableDiscrepancyGroupCard
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.SyncDiscrepancyOutcomeBanner
import eu.kanade.presentation.components.groupSyncDiscrepancies
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.backup.importer.BackupImportOptions
import eu.kanade.tachiyomi.data.backup.importer.BackupImportReader
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.category.CategoryReferenceReviewScreen
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import java.time.Instant

class BackupImportScreen : Screen() {
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val model = rememberScreenModel { BackupImportScreenModel() }
        val state by model.state.collectAsStateWithLifecycle()
        var stack by remember { mutableStateOf(Stack.ANIME) }
        val selected = state.stacks.getValue(stack)
        val editable = !state.reading && state.stacks.values.none { it.busy }
        val context = LocalContext.current
        var options by remember { mutableStateOf(BackupImportOptions()) }
        val chooseFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                val selectedOptions = options
                model.readFile { BackupImportReader().read(context, uri, selectedOptions) }
            }
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(MR.strings.pref_restore_backup),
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
                    TabRow(selectedTabIndex = if (stack == Stack.ANIME) 0 else 1) {
                        listOf(Stack.ANIME, Stack.MANGA).forEach { value ->
                            Tab(
                                selected = stack == value,
                                onClick = { stack = value },
                                text = {
                                    Text(
                                        stringResource(
                                            if (value == Stack.ANIME) {
                                                AYMR.strings.label_anime
                                            } else {
                                                AYMR.strings.label_manga
                                            },
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }
                item {
                    Text(
                        text = stringResource(AYMR.strings.sync_backup_import_summary),
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                item {
                    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                        BackupImportSectionTitle(stringResource(AYMR.strings.sync_backup_import_data_section))
                        LabeledCheckbox(
                            stringResource(AYMR.strings.sync_backup_import_progress),
                            options.libraryEntries,
                            onCheckedChange = {
                                model.clearFile()
                                options = options.copy(libraryEntries = it)
                            },
                            enabled = editable,
                        )
                        LabeledCheckbox(
                            stringResource(AYMR.strings.general_categories),
                            options.categories,
                            onCheckedChange = {
                                model.clearFile()
                                options = options.copy(categories = it)
                            },
                            enabled = editable,
                        )
                        LabeledCheckbox(
                            stringResource(AYMR.strings.sync_backup_import_history),
                            options.history,
                            onCheckedChange = {
                                model.clearFile()
                                options = options.copy(history = it)
                            },
                            enabled = editable,
                        )
                    }
                }
                item {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BackupImportSectionTitle(stringResource(AYMR.strings.sync_backup_import_file_section))
                        state.fileId?.let { id ->
                            Text(stringResource(AYMR.strings.sync_backup_import_source, id))
                            Text(
                                stringResource(
                                    if (state.legacy) {
                                        AYMR.strings.sync_backup_import_legacy
                                    } else {
                                        AYMR.strings.sync_backup_import_current
                                    },
                                ),
                            )
                        }
                        if (state.readFailed) {
                            Text(
                                stringResource(AYMR.strings.sync_backup_import_read_failed),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (selected.failed) {
                            Text(
                                stringResource(
                                    when (selected.constraint) {
                                        BackupImportConstraint.FILE_CATEGORIES ->
                                            AYMR.strings.sync_backup_import_categories_limit
                                        BackupImportConstraint.LOCAL_ORGANIZATION ->
                                            AYMR.strings.sync_backup_import_local_limit
                                        BackupImportConstraint.FILE_ORGANIZATION ->
                                            AYMR.strings.sync_backup_import_organization_limit
                                        null -> AYMR.strings.sync_incorporation_failed
                                    },
                                ),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (!selected.available) {
                            Text(stringResource(AYMR.strings.sync_incorporation_unavailable))
                        } else if (state.isPrivate || selected.hasIncognitoExtensions) {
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
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = editable &&
                                    (options.libraryEntries || options.categories || options.history),
                                onClick = { chooseFile.launch(arrayOf("*/*")) },
                            ) {
                                Text(stringResource(AYMR.strings.sync_backup_import_choose))
                            }
                            if (LibrarySyncPlatform.hasArchivedEpochImport) {
                                TextButton(
                                    enabled = editable && (options.libraryEntries || options.categories),
                                    onClick = {
                                        val selectedOptions = options.copy(history = false)
                                        model.readFile {
                                            BackupImportReader().read(
                                                LibrarySyncPlatform.archivedEpochImport(),
                                                selectedOptions,
                                            )
                                        }
                                    },
                                ) { Text(stringResource(AYMR.strings.sync_library_epoch_import_previous)) }
                            }
                            Button(
                                enabled = selected.available &&
                                    !selected.privacyBlocked &&
                                    !selected.busy &&
                                    !state.reading &&
                                    selected.source != null,
                                onClick = { model.preview(stack) },
                            ) { Text(stringResource(AYMR.strings.sync_backup_import_review)) }
                            TextButton(enabled = !selected.busy, onClick = { model.refresh(stack) }) {
                                Text(stringResource(AYMR.strings.sync_incorporation_refresh))
                            }
                        }
                        if (selected.busy || state.reading) CircularProgressIndicator()
                    }
                }
                item {
                    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                        CompletedCategoryReferences(
                            stack = stack,
                            complete = selected.jobs.any { it.status == LocalIncorporationStatus.COMPLETE },
                            busy = selected.busy || state.reading,
                            privateMode = false,
                            onReview = { navigator.push(CategoryReferenceReviewScreen(it)) },
                        )
                    }
                }
                items(selected.jobs, key = { it.jobId }) { job ->
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HorizontalDivider()
                        Text(
                            stringResource(
                                when (job.status) {
                                    LocalIncorporationStatus.COMPLETE -> AYMR.strings.sync_backup_import_complete
                                    LocalIncorporationStatus.STALE -> AYMR.strings.sync_incorporation_stale
                                    LocalIncorporationStatus.RUNNING -> AYMR.strings.sync_incorporation_pending
                                },
                                job.completed,
                                job.total,
                            ),
                        )
                        job.message?.let { Text(it) }
                        if (job.status == LocalIncorporationStatus.RUNNING &&
                            job.total > 0 &&
                            job.completed in 0..job.total
                        ) {
                            LinearProgressIndicator(
                                progress = { (job.completed.toDouble() / job.total).toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                stringResource(
                                    AYMR.strings.sync_status_percent,
                                    syncProgressPercent(job.completed.toLong(), job.total.toLong()),
                                ),
                            )
                        }
                        if (job.status == LocalIncorporationStatus.RUNNING) {
                            TextButton(
                                enabled = !selected.busy && !selected.privacyBlocked && selected.available,
                                onClick = { model.resume(stack, job) },
                            ) { Text(stringResource(AYMR.strings.sync_incorporation_resume)) }
                        }
                    }
                }
                item {
                    Text(
                        text = stringResource(AYMR.strings.sync_backup_import_limits),
                        modifier = Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                item {
                    Text(
                        stringResource(AYMR.strings.sync_incorporation_categories),
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    TextButton(
                        onClick = {
                            if (stack == Stack.MANGA) CategoriesTab.showMangaCategory()
                            navigator.push(CategoriesTab)
                        },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) { Text(stringResource(AYMR.strings.general_categories)) }
                }
            }
        }

        selected.preview?.let { decision ->
            BackupImportPreviewDialog(
                stack = stack,
                decision = decision,
                onDismiss = { model.dismiss(stack) },
                onConfirm = { recover -> model.confirm(stack, decision, recover) },
            )
        }
    }
}

@Composable
private fun BackupImportPreviewDialog(
    stack: Stack,
    decision: BackupImportPreviewDecision,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
) {
    val preview = decision.preview
    var recovery by remember(decision) { mutableStateOf(emptySet<String>()) }
    val discrepancyGroups = remember(preview.discrepancies) { groupSyncDiscrepancies(preview.discrepancies) }
    BackupImportReviewDialog(stack, onDismiss, { onConfirm(recovery) }) {
        item(key = "outcome-banner") { SyncDiscrepancyOutcomeBanner(preview.discrepancies.size) }
        item(key = "titles-header") {
            BackupImportSectionTitle(stringResource(AYMR.strings.sync_backup_import_titles_section))
        }
        if (preview.entries.isEmpty()) {
            item(key = "no-entries") { Text(stringResource(AYMR.strings.sync_incorporation_no_entries)) }
        }
        items(preview.entries, key = { it.stableId }) { entry ->
            BackupImportEntrySummary(stack = stack, entry = entry)
        }
        if (preview.categories.isNotEmpty()) {
            item(key = "categories-header") {
                BackupImportSectionTitle(stringResource(AYMR.strings.general_categories))
            }
            items(preview.categories, key = { "cat-${it.stableId}" }) { category ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(AYMR.strings.sync_incorporation_category, category.name, category.order))
                    if (category.retained) Text(stringResource(AYMR.strings.sync_incorporation_retained_category))
                }
            }
            item(key = "categories-note") { Text(stringResource(AYMR.strings.sync_incorporation_categories)) }
        }
        if (discrepancyGroups.isNotEmpty()) {
            item(key = "differences-header") {
                BackupImportSectionTitle(stringResource(AYMR.strings.sync_backup_import_differences_section))
            }
            items(discrepancyGroups, key = { "disc-${it.key}" }) { group ->
                ExpandableDiscrepancyGroupCard(group = group, isBackupImport = true, stack = stack)
            }
        }
        if (preview.recoverableHistory.isNotEmpty()) {
            item(key = "recovery-header") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    BackupImportSectionTitle(stringResource(AYMR.strings.sync_backup_import_recovery_section))
                    Text(stringResource(AYMR.strings.sync_backup_import_recovery))
                }
            }
            items(preview.recoverableHistory, key = { it.id }) { history ->
                BackupImportRecoveryOption(
                    title = history.title,
                    item = history.item,
                    dateUtc = Instant.ofEpochMilli(history.occurredAtUtcMs).toString(),
                    identification = listOf(
                        stringResource(AYMR.strings.sync_incorporation_source, history.sourceId.toString()),
                        history.titleUrl,
                        history.itemUrl,
                    ),
                    checked = history.id in recovery,
                    onCheckedChange = { checked ->
                        recovery = if (checked) recovery + history.id else recovery - history.id
                    },
                )
            }
        }
        if (preview.exclusions.isNotEmpty()) {
            item(key = "exclusions-header") {
                BackupImportSectionTitle(stringResource(AYMR.strings.sync_backup_import_exclusions_section))
            }
            itemsIndexed(
                preview.exclusions,
                key = { index, reason -> "excl-$index-$reason" },
            ) { _, reason ->
                Text(reason)
            }
        }
    }
}

@Composable
private fun BackupImportEntrySummary(stack: Stack, entry: IncorporationEntry) {
    var showItems by rememberSaveable(entry.stableId) { mutableStateOf(false) }
    var itemLimit by rememberSaveable(entry.stableId) { mutableStateOf(50) }
    var technical by rememberSaveable("${entry.stableId}-tech") { mutableStateOf(false) }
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
            entry.items.take(itemLimit).forEach { item ->
                Text(item.name, style = MaterialTheme.typography.bodySmall)
            }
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
            entry.details.take(50).forEach { detail ->
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun BackupImportSectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
internal fun BackupImportReviewDialog(
    stack: Stack,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = { Text(stringResource(AYMR.strings.sync_backup_import_preview)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = responsiveDialogBodyMaxHeight()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "library-label") {
                        Text(stack.historyLibraryLabel(), style = MaterialTheme.typography.titleSmall)
                    }
                    content()
                }
                HorizontalDivider()
                Text(stringResource(AYMR.strings.sync_backup_import_confirmation_effect))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(AYMR.strings.sync_backup_import_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

@Composable
internal fun BackupImportRecoveryOption(
    title: String,
    item: String,
    dateUtc: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    identification: List<String> = emptyList(),
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(checked, role = Role.Checkbox, onValueChange = onCheckedChange)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(item)
            Text(dateUtc, style = MaterialTheme.typography.bodySmall)
            identification.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
