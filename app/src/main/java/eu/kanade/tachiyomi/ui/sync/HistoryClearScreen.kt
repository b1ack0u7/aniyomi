package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

class HistoryClearScreen : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val model = rememberScreenModel { HistoryClearScreenModel() }
        val state by model.state.collectAsStateWithLifecycle()
        val syncState = LibrarySyncPlatform.runtime()?.state?.collectAsStateWithLifecycle()?.value
        LaunchedEffect(syncState?.lastSyncAt, syncState?.stacks, syncState?.enabled, syncState?.globalIncognito) {
            if (!state.busy && state.preview == null && state.review == null) {
                model.refresh()
            }
        }
        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(AYMR.strings.sync_history_title),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier.padding(padding).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { Text(stringResource(AYMR.strings.sync_history_summary)) }
                item {
                    Button(
                        enabled = !state.busy && state.availableStacks.isNotEmpty(),
                        onClick = model::preview,
                    ) {
                        Text(
                            stringResource(
                                if (state.availableStacks.size == Stack.entries.size) {
                                    AYMR.strings.sync_history_both
                                } else {
                                    AYMR.strings.sync_history_clear_available
                                },
                            ),
                        )
                    }
                }
                item {
                    TextButton(enabled = !state.busy, onClick = model::refresh) {
                        Text(stringResource(AYMR.strings.sync_incorporation_refresh))
                    }
                }
                if (state.hasConfirmedIntents) {
                    item {
                        TextButton(enabled = !state.busy, onClick = model::pruneConfirmed) {
                            Text(stringResource(AYMR.strings.sync_history_prune_confirmed))
                        }
                    }
                }
                if (state.busy) item { CircularProgressIndicator() }
                if (state.failed) {
                    item {
                        Text(
                            text = stringResource(AYMR.strings.sync_history_review),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (state.intents.isEmpty() && !state.busy) {
                    item {
                        Text(
                            text = stringResource(AYMR.strings.sync_history_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(state.intents, key = { it.id }) { intent ->
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        for ((stack, part) in intent.parts) {
                            HistoryClearPartSummary(
                                stack = stack,
                                state = part.state,
                                confirmed = (intent.id to stack) in state.confirmedParts,
                                enabled = !state.busy,
                                onReview = { model.review(intent.id, stack) },
                            )
                        }
                    }
                }
            }
        }
        state.review?.let { review ->
            HistoryClearConfirmation(
                scopeLabel = stringResource(
                    AYMR.strings.sync_history_pending_library,
                    review.stack.historyLibraryLabel(),
                ),
                resumeStack = review.stack,
                enabled = !state.busy,
                onDismiss = { model.dismissReview(review) },
                onConfirm = { model.resume(review) },
            )
        }
        state.preview?.let { preview ->
            HistoryClearConfirmation(
                scopeLabel = if (preview.size == Stack.entries.size) {
                    stringResource(AYMR.strings.sync_history_both_scope)
                } else {
                    preview.keys.single().historyLibraryLabel()
                },
                enabled = !state.busy,
                onDismiss = { model.dismissPreview(preview) },
                onConfirm = { model.confirm(preview) },
            )
        }
    }
}

@Composable
internal fun HistoryClearPartSummary(
    stack: Stack,
    state: HistoryClearLocalState,
    confirmed: Boolean = false,
    enabled: Boolean = true,
    onReview: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stack.historyLibraryLabel(), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(
                when (state) {
                    HistoryClearLocalState.LOCAL_COMMITTED -> if (confirmed) {
                        AYMR.strings.sync_history_confirmed
                    } else {
                        AYMR.strings.sync_history_local_pending
                    }
                    HistoryClearLocalState.PENDING -> AYMR.strings.sync_history_uncommitted
                    HistoryClearLocalState.REVIEW_REQUIRED -> AYMR.strings.sync_history_review
                },
            ),
        )
        if (state != HistoryClearLocalState.LOCAL_COMMITTED) {
            TextButton(enabled = enabled, onClick = onReview) {
                Text(stringResource(AYMR.strings.sync_history_resume))
            }
        }
    }
}

@Composable
internal fun HistoryClearConfirmation(
    scopeLabel: String,
    resumeStack: Stack? = null,
    enabled: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AYMR.strings.sync_history_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(scopeLabel, style = MaterialTheme.typography.titleSmall)
                if (resumeStack != null) {
                    Text(stringResource(AYMR.strings.sync_history_resume_summary))
                }
                Text(stringResource(AYMR.strings.sync_history_preserved))
                Text(stringResource(AYMR.strings.sync_history_external_limits))
                Text(stringResource(AYMR.strings.sync_history_remote_pending))
            }
        },
        confirmButton = {
            TextButton(enabled = enabled, onClick = onConfirm) {
                Text(
                    if (resumeStack == null) {
                        stringResource(AYMR.strings.sync_history_title)
                    } else {
                        stringResource(AYMR.strings.sync_history_resume_stack, resumeStack.historyLibraryLabel())
                    },
                )
            }
        },
        dismissButton = {
            TextButton(enabled = enabled, onClick = onDismiss) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
internal fun Stack.historyLibraryLabel(): String =
    stringResource(if (this == Stack.MANGA) AYMR.strings.label_manga else AYMR.strings.label_anime)
