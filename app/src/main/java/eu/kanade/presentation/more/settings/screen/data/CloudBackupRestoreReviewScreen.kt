package eu.kanade.presentation.more.settings.screen.data

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.RestorePublicationInvalidated
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.util.relativeTimeSpanString
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupRestoredReview
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupService
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupJournal
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPublication
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPublicationJob
import eu.kanade.tachiyomi.ui.sync.ManageLibrarySyncScreen
import eu.kanade.tachiyomi.ui.sync.SyncSection
import eu.kanade.tachiyomi.ui.sync.navigateSync
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

internal class CloudBackupRestoreReviewScreen : Screen() {
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Content() {
        val context = LocalContext.current.applicationContext
        val navigator = LocalNavigator.currentOrThrow
        val model = rememberScreenModel { CloudBackupRestoreReviewModel(context) }
        val state by model.state.collectAsState()
        val runtimeState = LibrarySyncPlatform.runtime()?.state?.collectAsStateWithLifecycle()?.value
        val service = LibrarySyncPlatform.cloudBackup()
        val blocked = cloudBackupReadBlock(runtimeState, service != null)
        var confirmDiscard by remember { mutableStateOf(false) }
        val selectedCount = state.entries.count { it.stableKey in state.approved }
        LaunchedEffect(service, blocked) { model.load() }
        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(AYMR.strings.backup_sync_result_review_cloud),
                    navigateUp = navigator::pop,
                    scrollBehavior = it,
                )
            },
        ) { padding ->
            LazyColumn(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    blocked != null -> item(key = "restore-blocked") {
                        SyncSection {
                            Text(stringResource(blocked))
                            Button(onClick = { navigator.navigateSync(ManageLibrarySyncScreen()) }) {
                                Text(stringResource(AYMR.strings.sync_redesign_backup_review_connection))
                            }
                        }
                    }
                    state.loading -> item(key = "restore-loading") {
                        SyncSection { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    }
                    state.failed -> item(key = "restore-failed") {
                        SyncSection {
                            Text(stringResource(AYMR.strings.backup_sync_cloud_error))
                            Button(onClick = model::load) { Text(stringResource(MR.strings.action_retry)) }
                        }
                    }
                    state.entries.isEmpty() -> item(key = "restore-empty") {
                        SyncSection(highlighted = false) {
                            Text(stringResource(AYMR.strings.backup_sync_no_differences))
                        }
                    }
                    else -> {
                        item(key = "restore-instructions") {
                            val totalRestoredEntries = state.entries
                                .map { it.publication }
                                .distinct()
                                .sumOf { it.selection?.entries?.size ?: 0 }
                            val latestTimestamp = state.entries
                                .maxOfOrNull { it.publication.createdAt }
                                ?.takeIf { it > 0L }
                            SyncSection(highlighted = false) {
                                Text(
                                    text = if (state.entries.size == 1) {
                                        stringResource(AYMR.strings.backup_sync_publication_summary_count_one)
                                    } else {
                                        stringResource(
                                            AYMR.strings.backup_sync_publication_summary_count_other,
                                            state.entries.size,
                                        )
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                if (totalRestoredEntries > 0 && latestTimestamp != null) {
                                    Text(
                                        text = stringResource(
                                            AYMR.strings.backup_sync_publication_restored_items,
                                            totalRestoredEntries,
                                            relativeTimeSpanString(latestTimestamp),
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Text(stringResource(AYMR.strings.backup_sync_publication_review_instructions))
                                Text(stringResource(AYMR.strings.sync_redesign_backup_publication_explained))
                                if (state.entries.any { it.review.version != null } && !state.saving) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OutlinedButton(onClick = model::selectAll) {
                                            Text(stringResource(AYMR.strings.backup_sync_publication_select_all))
                                        }
                                        OutlinedButton(onClick = model::clearAll) {
                                            Text(stringResource(AYMR.strings.backup_sync_publication_clear_all))
                                        }
                                    }
                                }
                            }
                        }
                        items(state.entries, key = { it.stableKey }) { entry ->
                            val review = entry.review
                            SyncSection {
                                Text(
                                    text = review.label.ifBlank {
                                        stringResource(AYMR.strings.backup_sync_publication_unavailable)
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                if (entry.publication.createdAt > 0L) {
                                    Text(
                                        text = relativeTimeSpanString(entry.publication.createdAt),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (review.localChanged) {
                                    Text(stringResource(AYMR.strings.backup_sync_publication_device_changed))
                                }
                                if (review.cloudChanged) {
                                    Text(stringResource(AYMR.strings.backup_sync_publication_cloud_changed))
                                }
                                LabeledCheckbox(
                                    label = stringResource(AYMR.strings.backup_sync_publication_use_device),
                                    checked = entry.stableKey in state.approved,
                                    enabled = review.version != null && !state.saving,
                                    onCheckedChange = { model.choose(entry.stableKey, it) },
                                )
                            }
                        }
                        item(key = "restore-authorize") {
                            Button(
                                onClick = {
                                    if (selectedCount == 0) {
                                        confirmDiscard = true
                                    } else {
                                        model.confirm {
                                            context.toast(AYMR.strings.sync_redesign_backup_publication_queued)
                                            navigator.pop()
                                        }
                                    }
                                },
                                enabled = !state.saving,
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                            ) {
                                Text(
                                    if (selectedCount == 0) {
                                        stringResource(AYMR.strings.backup_sync_discard_publication)
                                    } else {
                                        stringResource(AYMR.strings.backup_sync_publish_selected, selectedCount)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        if (confirmDiscard && selectedCount == 0 && !state.saving) {
            AlertDialog(
                onDismissRequest = { confirmDiscard = false },
                title = { Text(stringResource(AYMR.strings.backup_sync_discard_publication)) },
                text = { Text(stringResource(AYMR.strings.backup_sync_discard_publication_confirm)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmDiscard = false
                            model.confirm { navigator.pop() }
                        },
                    ) {
                        Text(stringResource(MR.strings.action_ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDiscard = false }) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }
    }
}

private class CloudBackupRestoreReviewModel(private val context: Context) :
    StateScreenModel<CloudBackupRestoreReviewModel.State>(State(loading = true)) {
    private var observedService: CloudBackupService? = null

    fun load() {
        mutableState.value = State(loading = true)
        screenModelScope.launch {
            try {
                val service = checkNotNull(LibrarySyncPlatform.cloudBackup())
                check(cloudBackupReadBlock(LibrarySyncPlatform.runtime()?.state?.value, true) == null)
                val pending = withContext(Dispatchers.IO) { ReviewedBackupJournal.pending(context) }
                val entries = pending.filter { (_, publication) ->
                    publication.requiresReview.isNotEmpty() && service.ownsRestore(publication)
                }.flatMapIndexed { pubIndex, (journal, publication) ->
                    try {
                        service.reviewRestored(publication).map { review ->
                            val key = "$pubIndex:${publication.createdAt}:${review.ref.kind.name}:${review.ref.key}"
                            Entry(journal, publication, review, key)
                        }
                    } catch (_: RestorePublicationInvalidated) {
                        withContext(Dispatchers.IO) { journal.finishPublication(publication, null) }
                        emptyList()
                    }
                }
                check(LibrarySyncPlatform.cloudBackup() === service)
                check(cloudBackupReadBlock(LibrarySyncPlatform.runtime()?.state?.value, true) == null)
                observedService = service
                mutableState.value = State(entries = entries)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                mutableState.value = State(failed = true)
            }
        }
    }

    fun choose(entryKey: String, approved: Boolean) {
        val entry = state.value.entries.firstOrNull { it.stableKey == entryKey } ?: return
        if (state.value.saving || entry.review.version == null) return
        mutableState.update {
            it.copy(approved = if (approved) it.approved + entryKey else it.approved - entryKey)
        }
    }

    fun selectAll() {
        if (state.value.saving) return
        val selectable = state.value.entries
            .filter { it.review.version != null }
            .mapTo(mutableSetOf()) { it.stableKey }
        mutableState.update { it.copy(approved = selectable) }
    }

    fun clearAll() {
        if (state.value.saving) return
        mutableState.update { it.copy(approved = emptySet()) }
    }

    fun confirm(done: () -> Unit) {
        val state = state.value
        val service = observedService
        if (state.loading ||
            state.failed ||
            state.saving ||
            service == null ||
            LibrarySyncPlatform.cloudBackup() !== service ||
            cloudBackupReadBlock(LibrarySyncPlatform.runtime()?.state?.value, true) != null
        ) {
            return
        }
        mutableState.update { it.copy(saving = true) }
        screenModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val approved = state.entries.filterTo(mutableSetOf()) { it.stableKey in state.approved }
                    for ((journal, entries) in state.entries.groupBy { it.journal }) {
                        check(LibrarySyncPlatform.cloudBackup() === service)
                        check(cloudBackupReadBlock(LibrarySyncPlatform.runtime()?.state?.value, true) == null)
                        val publication = entries.first().publication
                        val selection = checkNotNull(publication.selection)
                        val reviewed = entries.filter { it in approved }.map { it.review }
                        val updated = if (reviewed.isNotEmpty()) {
                            publication.copy(
                                selection = selection.copy(
                                    components = reviewed.map { checkNotNull(it.version) },
                                    permissionGenerations = reviewed.mapNotNull {
                                        it.permissionGeneration?.let { generation -> it.ref.kind to generation }
                                    }.toMap(),
                                ),
                                requiresReview = emptySet(),
                            )
                        } else {
                            null
                        }
                        journal.finishPublication(publication, updated)
                    }
                    ReviewedBackupPublicationJob.enqueue(context)
                }
                done()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                mutableState.update { it.copy(saving = false, failed = true) }
            }
        }
    }

    data class Entry(
        val journal: ReviewedBackupJournal,
        val publication: ReviewedBackupPublication,
        val review: CloudBackupRestoredReview,
        val stableKey: String,
    )

    data class State(
        val loading: Boolean = false,
        val failed: Boolean = false,
        val saving: Boolean = false,
        val entries: List<Entry> = emptyList(),
        val approved: Set<String> = emptySet(),
    )
}
