package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.category.CategoryReferenceReviewScreen
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

class SnapshotRecoveryScreen : Screen(), SyncDestination {
    override val syncDestination = "sync-local-recovery-points"

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val model = rememberScreenModel { SnapshotRecoveryScreenModel() }
        val state by model.state.collectAsStateWithLifecycle()
        var stack by rememberSaveable { mutableStateOf(Stack.ANIME) }
        val selected = state.stacks.getValue(stack)
        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(AYMR.strings.sync_snapshot_title),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { padding ->
            LazyColumn(
                contentPadding = padding,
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
                                            if (value ==
                                                Stack.ANIME
                                            ) {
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
                        stringResource(AYMR.strings.sync_redesign_local_points),
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                if (selected.pendingClear || selected.blocked || !selected.available) {
                    item {
                        Text(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            text = stringResource(
                                when {
                                    selected.pendingClear -> AYMR.strings.sync_snapshot_pending_clear
                                    selected.blocked -> AYMR.strings.sync_incorporation_private
                                    else -> AYMR.strings.sync_incorporation_unavailable
                                },
                            ),
                        )
                    }
                }
                item {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        Button(
                            enabled = selected.available &&
                                !selected.blocked &&
                                !selected.busy &&
                                !selected.pendingClear,
                            onClick = { model.prepare(stack) },
                        ) { Text(stringResource(AYMR.strings.sync_snapshot_prepare)) }
                        TextButton(enabled = !selected.busy, onClick = { model.refresh(stack) }) {
                            Text(stringResource(AYMR.strings.sync_incorporation_refresh))
                        }
                    }
                }
                if (selected.busy) item { CircularProgressIndicator(Modifier.padding(16.dp)) }
                if (selected.failed) {
                    item {
                        Text(
                            stringResource(AYMR.strings.sync_incorporation_failed),
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
                items(selected.jobs, key = { it.snapshotId }) { job ->
                    SyncSection(
                        highlighted = job.phase in setOf(
                            SnapshotPhase.CAPTURED,
                            SnapshotPhase.BUILDING,
                            SnapshotPhase.VERIFIED,
                            SnapshotPhase.REVIEW,
                            SnapshotPhase.INVALID,
                        ) ||
                            job.requiresIncorporation,
                    ) {
                        var showDetails by rememberSaveable(job.snapshotId) { mutableStateOf(false) }
                        Text(stringResource(AYMR.strings.sync_redesign_local_point))
                        TextButton(onClick = { showDetails = !showDetails }) {
                            Text(stringResource(AYMR.strings.sync_redesign_support_details))
                        }
                        if (showDetails) Text(job.snapshotId)
                        Text(
                            stringResource(
                                when (job.phase) {
                                    SnapshotPhase.CAPTURED -> AYMR.strings.sync_snapshot_captured
                                    SnapshotPhase.BUILDING -> AYMR.strings.sync_snapshot_building
                                    SnapshotPhase.VERIFIED -> AYMR.strings.sync_snapshot_verified
                                    SnapshotPhase.REVIEW -> AYMR.strings.sync_snapshot_staged
                                    SnapshotPhase.ACTIVE -> AYMR.strings.sync_snapshot_active
                                    SnapshotPhase.INVALID -> AYMR.strings.sync_snapshot_invalid
                                },
                            ),
                        )
                        if (job.phase == SnapshotPhase.ACTIVE) {
                            if (job.requiresIncorporation) {
                                Text(stringResource(AYMR.strings.sync_snapshot_catalog_pending))
                            }
                            TextButton(
                                enabled = !selected.busy && selected.available && !selected.blocked,
                                onClick = {
                                    val selectedStack = stack
                                    model.openIncorporation(selectedStack, job) {
                                        navigator.navigateSync(
                                            LocalIncorporationScreen(
                                                selectedStack,
                                                allowIncorporation = job.requiresIncorporation,
                                            ),
                                        )
                                    }
                                },
                            ) { Text(stringResource(AYMR.strings.sync_incorporation_title)) }
                        }
                        if (job.phase == SnapshotPhase.CAPTURED || job.phase == SnapshotPhase.BUILDING) {
                            TextButton(enabled = !selected.busy, onClick = { model.resume(stack, job.snapshotId) }) {
                                Text(stringResource(AYMR.strings.sync_snapshot_resume))
                            }
                        }
                        if (job.phase == SnapshotPhase.VERIFIED || job.phase == SnapshotPhase.REVIEW) {
                            TextButton(enabled = !selected.busy, onClick = { model.review(stack, job.snapshotId) }) {
                                Text(stringResource(AYMR.strings.sync_snapshot_review))
                            }
                        }
                    }
                }
                item {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        CompletedCategoryReferences(
                            stack,
                            selected.jobs.any { it.phase == SnapshotPhase.ACTIVE },
                            selected.busy,
                            selected.blocked,
                        ) { navigator.push(CategoryReferenceReviewScreen(it)) }
                    }
                }
            }
        }
        selected.review?.let { review ->
            AlertDialog(
                onDismissRequest = { model.dismiss(stack, review) },
                title = { Text(stringResource(AYMR.strings.sync_snapshot_review)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(AYMR.strings.sync_snapshot_review_summary))
                        Text(stringResource(AYMR.strings.sync_snapshot_conflicts, review.preview.conflictIds.size))
                    }
                },
                confirmButton = {
                    TextButton(enabled = !selected.busy, onClick = { model.activate(stack, review) }) {
                        Text(stringResource(AYMR.strings.sync_snapshot_activate))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { model.dismiss(stack, review) }) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }
    }
}
