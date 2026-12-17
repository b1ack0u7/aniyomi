package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncProgress
import eu.kanade.domain.sync.LibrarySyncReview
import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.domain.sync.LibrarySyncStatus
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupRestoreJob
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.flow.map
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.UUID

internal data class LibraryRestoreGate(val ready: Boolean = false, val activeWork: UUID? = null) {
    val blocked: Boolean get() = !ready || activeWork != null
}

@Composable
internal fun rememberLibraryRestoreGate(): LibraryRestoreGate {
    val context = LocalContext.current
    val gate by remember(context) {
        context.workManager.getWorkInfosForUniqueWorkFlow(ReviewedBackupRestoreJob.NAME).map { work ->
            LibraryRestoreGate(ready = true, activeWork = work.firstOrNull { !it.state.isFinished }?.id)
        }
    }.collectAsState(initial = LibraryRestoreGate())
    return gate
}

@Composable
internal fun LibrarySyncDeliveryReview(runtime: LibrarySyncRuntime, stack: Stack) {
    val state by runtime.state.collectAsStateWithLifecycle()
    val review = state.deliveryReviews[stack] ?: return
    var confirm by remember(stack, review) { mutableStateOf(false) }
    var showTechnical by remember(stack, review) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val description = when (review) {
            is LibrarySyncReview.Epoch -> {
                when {
                    review.preview.protectedPending ->
                        stringResource(AYMR.strings.sync_library_epoch_protected_pending)
                    !review.preview.projectionCompatible ->
                        stringResource(AYMR.strings.sync_library_epoch_projection_blocked)
                    else -> stringResource(AYMR.strings.sync_library_epoch_review_details, review.preview.through)
                }
            }
            is LibrarySyncReview.Pending ->
                stringResource(AYMR.strings.sync_library_archive_pending_details, review.preview.drafts)
        }
        val retainedDraftCount = (review as? LibrarySyncReview.Epoch)?.preview?.retainedDrafts ?: 0
        val canReview = when (review) {
            is LibrarySyncReview.Epoch -> review.preview.projectionCompatible && !review.preview.protectedPending
            is LibrarySyncReview.Pending -> true
        }
        Text(
            text = stringResource(AYMR.strings.sync_delivery_review_heading),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(AYMR.strings.sync_delivery_review_body),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (!canReview) {
            Text(description, style = MaterialTheme.typography.bodyMedium)
        }
        TextButton(onClick = { showTechnical = !showTechnical }) {
            Text(stringResource(AYMR.strings.sync_delivery_review_technical))
        }
        if (showTechnical) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (retainedDraftCount > 0) {
                    Text(
                        text = stringResource(AYMR.strings.sync_library_epoch_retained_count, retainedDraftCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (canReview && confirm) {
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text(stringResource(AYMR.strings.sync_library_review_action)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(AYMR.strings.sync_delivery_review_body))
                        Text(
                            text = description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            confirm = false
                            runtime.confirmDeliveryReview(stack, review)
                        },
                    ) {
                        Text(
                            stringResource(
                                if (review is LibrarySyncReview.Epoch) {
                                    AYMR.strings.sync_library_accept_epoch
                                } else {
                                    AYMR.strings.sync_library_archive_pending
                                },
                            ),
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirm = false }) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }
        if (canReview) {
            Button(onClick = { confirm = true }) {
                Text(stringResource(AYMR.strings.sync_library_review_action))
            }
        }
    }
}

internal val LibrarySyncStatus.label
    get() = when (this) {
        LibrarySyncStatus.WAITING -> AYMR.strings.sync_library_waiting
        LibrarySyncStatus.INCORPORATE -> AYMR.strings.sync_manage_review_pending
        LibrarySyncStatus.REVIEW_PENDING -> AYMR.strings.sync_library_prior_review
        LibrarySyncStatus.CURRENT -> AYMR.strings.sync_manage_current
        LibrarySyncStatus.FAILED -> AYMR.strings.sync_library_error
    }

internal fun LibrarySyncStatus.labelFor(progress: LibrarySyncProgress?) = when {
    this == LibrarySyncStatus.WAITING && progress?.health == LibrarySyncHealth.RETRYING ->
        AYMR.strings.sync_status_retrying
    else -> label
}
