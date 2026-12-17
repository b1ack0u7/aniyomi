package eu.kanade.tachiyomi.ui.sync

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncPhase
import eu.kanade.domain.sync.LibrarySyncProgress
import eu.kanade.domain.sync.LibrarySyncProgressUnit
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.domain.sync.LibrarySyncStatus
import eu.kanade.domain.sync.LocalIncorporationRunState
import eu.kanade.domain.sync.syncProgressPercent
import eu.kanade.presentation.util.relativeTimeSpanString
import kotlinx.coroutines.delay
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

internal val LibrarySyncPhase.label
    get() = when (this) {
        LibrarySyncPhase.PREPARING -> AYMR.strings.sync_status_preparing
        LibrarySyncPhase.CONNECTING -> AYMR.strings.sync_status_connecting
        LibrarySyncPhase.DOWNLOADING -> AYMR.strings.sync_status_downloading
        LibrarySyncPhase.VERIFYING -> AYMR.strings.sync_status_verifying
        LibrarySyncPhase.APPLYING -> AYMR.strings.sync_status_applying
        LibrarySyncPhase.PUBLISHING -> AYMR.strings.sync_status_publishing
        LibrarySyncPhase.CHECKING -> AYMR.strings.sync_status_checking
        LibrarySyncPhase.INDEXING -> AYMR.strings.sync_status_indexing
        LibrarySyncPhase.IDLE -> AYMR.strings.sync_status_idle
    }

internal val LibrarySyncHealth.label
    get() = when (this) {
        LibrarySyncHealth.ACTIVE -> null
        LibrarySyncHealth.WAITING_FOREGROUND -> AYMR.strings.sync_status_waiting_foreground
        LibrarySyncHealth.WAITING_CONNECTION -> AYMR.strings.sync_status_waiting_connection
        LibrarySyncHealth.RETRYING -> AYMR.strings.sync_status_retrying
        LibrarySyncHealth.REVIEW_REQUIRED -> AYMR.strings.sync_manage_review_pending
        LibrarySyncHealth.SIGN_IN_REQUIRED -> AYMR.strings.sync_manage_sign_in
        LibrarySyncHealth.FAILED -> AYMR.strings.sync_library_error
        LibrarySyncHealth.CURRENT -> AYMR.strings.sync_manage_current
    }

@Composable
internal fun SyncProgressContent(
    progress: LibrarySyncProgress,
    stack: Stack,
    expanded: Boolean = true,
    conflictCount: Int = 0,
    showChangeCounts: Boolean = expanded,
    stackStatus: LibrarySyncStatus? = null,
    onRetry: (() -> Unit)? = null,
    onReview: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val displayCurrent = progress.displayCurrent
    val working = progress.working && !displayCurrent
    val waiting = progress.health in setOf(
        LibrarySyncHealth.WAITING_FOREGROUND,
        LibrarySyncHealth.WAITING_CONNECTION,
        LibrarySyncHealth.RETRYING,
    )
    val timestamp = if (displayCurrent) {
        progress.lastCheckedAt
    } else {
        progress.lastProgressAt
    }
    val hasTimestamp = timestamp != null && timestamp > 0L
    val retryAt = progress.retryAt
    val hasRetryTarget = retryAt != null && retryAt > 0L
    val now by produceState(System.currentTimeMillis(), hasTimestamp, hasRetryTarget) {
        if (!hasTimestamp && !hasRetryTarget) return@produceState
        val tickMs = if (hasRetryTarget) 1_000L else 15_000L
        while (true) {
            delay(tickMs)
            value = System.currentTimeMillis()
        }
    }
    val phaseLabel = when {
        progress.phase == LibrarySyncPhase.PUBLISHING -> if (stack == Stack.MANGA) {
            AYMR.strings.sync_status_publishing_manga
        } else {
            AYMR.strings.sync_status_publishing_anime
        }
        progress.unit == LibrarySyncProgressUnit.CHANGES &&
            progress.phase in setOf(LibrarySyncPhase.DOWNLOADING, LibrarySyncPhase.APPLYING) ->
            AYMR.strings.sync_status_receiving_changes
        else -> progress.phase.label
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val statusText = when {
            displayCurrent && conflictCount == 1 ->
                stringResource(AYMR.strings.sync_conflicts_synced_with_count_one)
            displayCurrent && conflictCount > 1 ->
                stringResource(AYMR.strings.sync_conflicts_synced_with_count_other, conflictCount)
            displayCurrent -> stringResource(AYMR.strings.sync_manage_current)
            else -> stringResource(progress.health.label ?: phaseLabel)
        }
        Text(
            statusText,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (expanded && waiting) {
            Text(stringResource(phaseLabel), style = MaterialTheme.typography.bodyMedium)
        }
        if (!displayCurrent && retryAt != null && retryAt > now) {
            val remainingSeconds = ((retryAt - now) + 999L) / 1_000L
            Text(
                stringResource(AYMR.strings.sync_status_retry_in, DateUtils.formatElapsedTime(remainingSeconds)),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (expanded && (working || waiting)) {
            val processed = progress.processed
            val total = progress.total
            val unit = progress.unit
            if (processed != null && total != null && total > 0L && unit != null) {
                val label = when (unit) {
                    LibrarySyncProgressUnit.BYTES -> stringResource(
                        AYMR.strings.sync_status_bytes_progress,
                        Formatter.formatShortFileSize(context, processed),
                        Formatter.formatShortFileSize(context, total),
                    )
                    LibrarySyncProgressUnit.TITLES -> stringResource(
                        when {
                            progress.phase != LibrarySyncPhase.PUBLISHING -> AYMR.strings.sync_status_titles_progress
                            stack == Stack.MANGA -> AYMR.strings.sync_status_manga_progress
                            else -> AYMR.strings.sync_status_anime_progress
                        },
                        processed,
                        total,
                    )
                    LibrarySyncProgressUnit.CHANGES -> stringResource(
                        AYMR.strings.sync_status_changes_progress,
                        processed,
                        total,
                    )
                }
                Text(label)
                LinearProgressIndicator(
                    progress = { (processed.toDouble() / total).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(AYMR.strings.sync_status_percent, syncProgressPercent(processed, total)),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else if (working) {
                Text(stringResource(AYMR.strings.sync_status_count_preparing))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(stringResource(AYMR.strings.sync_status_phase_only), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (showChangeCounts &&
            progress.phase != LibrarySyncPhase.PUBLISHING &&
            (progress.confirmedChanges > 0L || progress.pendingChanges != null)
        ) {
            if (progress.confirmedChanges > 0L) {
                Text(stringResource(AYMR.strings.sync_status_confirmed_changes, progress.confirmedChanges))
            }
            progress.pendingChanges?.let {
                Text(stringResource(AYMR.strings.sync_status_pending_changes, it))
            }
        }
        if (hasTimestamp) {
            Text(
                stringResource(
                    when {
                        displayCurrent -> AYMR.strings.sync_status_last_checked
                        else -> AYMR.strings.sync_status_last_progress
                    },
                    relativeTimeSpanString(timestamp.coerceAtMost(now)),
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            if (expanded && working && now - timestamp >= 120_000L) {
                Text(
                    stringResource(AYMR.strings.sync_status_no_recent_progress),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (!displayCurrent &&
            onRetry != null &&
            progress.health in setOf(
                LibrarySyncHealth.FAILED,
                LibrarySyncHealth.WAITING_CONNECTION,
                LibrarySyncHealth.RETRYING,
            )
        ) {
            OutlinedButton(onClick = onRetry) {
                Text(stringResource(MR.strings.action_retry))
            }
        }
        if (onReview != null && shouldShowReviewAction(progress, stackStatus)) {
            OutlinedButton(onClick = onReview) {
                Text(stringResource(AYMR.strings.sync_library_review_action))
            }
        }
    }
}

internal fun shouldShowReviewAction(
    progress: LibrarySyncProgress,
    stackStatus: LibrarySyncStatus? = null,
): Boolean {
    if (progress.displayCurrent) return false
    if (progress.health == LibrarySyncHealth.REVIEW_REQUIRED) return true
    return stackStatus in setOf(LibrarySyncStatus.INCORPORATE, LibrarySyncStatus.REVIEW_PENDING) &&
        progress.health == LibrarySyncHealth.ACTIVE &&
        progress.phase in setOf(
            LibrarySyncPhase.IDLE,
            LibrarySyncPhase.CONNECTING,
            LibrarySyncPhase.CHECKING,
            LibrarySyncPhase.PREPARING,
        ) &&
        progress.processed == null &&
        progress.total == null
}

internal data class StackIncorporationProgress(
    val completed: Int?,
    val total: Int?,
) {
    val hasCounts: Boolean get() = completed != null && total != null && total > 0
    val fraction: Float?
        get() = if (hasCounts) {
            (completed!!.toFloat() / total!!).coerceIn(0f, 1f)
        } else {
            null
        }
}

internal sealed interface StackOverviewVisualState {
    data class Incorporating(val progress: StackIncorporationProgress) : StackOverviewVisualState
    data class SyncProgress(val progress: LibrarySyncProgress) : StackOverviewVisualState
    data class StatusOnly(val showReviewAction: Boolean) : StackOverviewVisualState
}

internal enum class SyncLibraryReviewTabMode {
    UNAVAILABLE,
    DISCONNECTED,
    DELIVERY_REVIEW,
    INCORPORATING,
    INCORPORATE_REVIEW,
    CURRENT,
    WAITING_CHECK,
}

internal fun activeLocalIncorporationProgress(
    state: LibrarySyncState,
    stack: Stack,
    runState: LocalIncorporationRunState?,
): StackIncorporationProgress? {
    if (!state.connected) return null
    if (state.stacks[stack] == LibrarySyncStatus.REVIEW_PENDING) return null
    if (runState?.running != true) return null
    val activeJob = runState.job?.takeIf {
        it.stack == stack && it.status == LocalIncorporationStatus.RUNNING && it.total > 0
    }
    return StackIncorporationProgress(
        completed = activeJob?.completed?.coerceIn(0, activeJob.total),
        total = activeJob?.total,
    )
}

internal fun resolveStackOverviewVisualState(
    state: LibrarySyncState,
    stack: Stack,
    runState: LocalIncorporationRunState?,
): StackOverviewVisualState {
    val incorporating = activeLocalIncorporationProgress(state, stack, runState)
    if (incorporating != null) {
        return StackOverviewVisualState.Incorporating(incorporating)
    }
    val progress = state.progress[stack]
    if (state.connected && progress != null) {
        return StackOverviewVisualState.SyncProgress(progress)
    }
    val showReviewAction = state.connected &&
        progress == null &&
        state.stacks[stack] in setOf(
            LibrarySyncStatus.INCORPORATE,
            LibrarySyncStatus.REVIEW_PENDING,
        )
    return StackOverviewVisualState.StatusOnly(showReviewAction = showReviewAction)
}

internal fun resolveSyncLibraryReviewTabMode(
    state: LibrarySyncState,
    stack: Stack,
    canShowLibrary: Boolean,
    runState: LocalIncorporationRunState?,
): SyncLibraryReviewTabMode = when {
    !canShowLibrary -> SyncLibraryReviewTabMode.UNAVAILABLE
    !state.connected -> SyncLibraryReviewTabMode.DISCONNECTED
    state.stacks[stack] == LibrarySyncStatus.REVIEW_PENDING -> SyncLibraryReviewTabMode.DELIVERY_REVIEW
    activeLocalIncorporationProgress(state, stack, runState) != null -> SyncLibraryReviewTabMode.INCORPORATING
    state.stacks[stack] == LibrarySyncStatus.INCORPORATE -> SyncLibraryReviewTabMode.INCORPORATE_REVIEW
    state.stacks[stack] == LibrarySyncStatus.CURRENT -> SyncLibraryReviewTabMode.CURRENT
    else -> SyncLibraryReviewTabMode.WAITING_CHECK
}

@Composable
internal fun LocalIncorporationProgressContent(
    progress: StackIncorporationProgress,
    expanded: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(AYMR.strings.sync_incorporation_in_progress),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        val completed = progress.completed
        val total = progress.total
        val fraction = progress.fraction
        if (completed != null && total != null && fraction != null) {
            Text(
                text = stringResource(
                    AYMR.strings.sync_incorporation_progress_count,
                    completed,
                    total,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (expanded) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(
                        AYMR.strings.sync_status_percent,
                        syncProgressPercent(completed.toLong(), total.toLong()),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        } else if (expanded) {
            Text(
                text = stringResource(AYMR.strings.sync_status_count_preparing),
                style = MaterialTheme.typography.bodyMedium,
            )
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}
