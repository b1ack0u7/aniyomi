package eu.kanade.domain.sync

import android.util.Log
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.SyncConflictSummary
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncException
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus
import eu.kanade.tachiyomi.sync.v3.LatteSyncFailure
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

internal class LibrarySyncStatusAggregator {
    data class Review(val generation: Long = 0, val active: Boolean = false)

    class DeliveryReview(
        val review: LibrarySyncReview,
        val repository: SyncDeliveryPersistence,
        val isCurrent: () -> Boolean,
    )

    private val mutableState = MutableStateFlow(LibrarySyncState())
    private val catalogueGeneration = AtomicLong()
    private val deliveryReviewsLock = Any()
    private val deliveryReviews = mutableMapOf<Stack, DeliveryReview>()

    val state = mutableState.asStateFlow()

    private val reviewsLock = Any()

    @Volatile
    var reviews = Stack.entries.associateWith { Review() }

    fun beginReview(stack: Stack): Review = synchronized(reviewsLock) {
        val previous = reviews.getValue(stack)
        check(!previous.active) { "A library review is already active" }
        val next = Review(previous.generation + 1, active = true)
        reviews = reviews + (stack to next)
        next
    }

    fun endReview(stack: Stack, review: Review) = synchronized(reviewsLock) {
        reviews = reviews + (stack to review.copy(active = false))
    }

    fun markProfileReadFailed() {
        mutableState.update { it.copy(profileReadFailed = true, conflictSummary = SyncConflictSummary()) }
    }

    fun markSwitchingProfile() {
        synchronized(deliveryReviewsLock) { deliveryReviews.clear() }
        mutableState.value = LibrarySyncState(
            switchingProfile = true,
            catalogueGeneration = catalogueGeneration.incrementAndGet(),
        )
    }

    fun markCapturingOffline(capturing: Boolean) {
        mutableState.update { it.copy(capturingOffline = capturing) }
    }

    fun updateGlobalIncognito(globalIncognito: Boolean) {
        mutableState.update { it.copy(globalIncognito = globalIncognito) }
    }

    fun updateUnavailable(online: Boolean) {
        mutableState.update { it.withUnavailableSync(online) }
    }

    fun markPendingLocalChanges(stack: Stack, online: Boolean) {
        mutableState.update { it.withPendingLocalChanges(stack).withUnavailableSync(online) }
    }

    fun resetTransportProgress() {
        synchronized(deliveryReviewsLock) { deliveryReviews.clear() }
        mutableState.update {
            it.copy(
                deliveryReviews = emptyMap(),
                progress = Stack.entries.associateWith { LibrarySyncProgress() },
            )
        }
    }

    fun reconcileSnapshot(
        globalIncognito: Boolean,
        authenticated: Boolean,
        enabled: Boolean,
        ready: Boolean,
        differentProfileOwner: Boolean,
        capturingOffline: Boolean,
    ) {
        val previous = mutableState.value
        val keepStackConflicts = enabled && !differentProfileOwner && !previous.profileReadFailed
        mutableState.value = LibrarySyncState(
            catalogueGeneration = catalogueGeneration.incrementAndGet(),
            globalIncognito = globalIncognito,
            authenticated = authenticated,
            enabled = enabled,
            ready = ready,
            differentProfileOwner = differentProfileOwner,
            profileReadFailed = previous.profileReadFailed,
            capturingOffline = capturingOffline,
            progress = Stack.entries.associateWith {
                LibrarySyncProgress(
                    health = if (!authenticated) LibrarySyncHealth.SIGN_IN_REQUIRED else LibrarySyncHealth.ACTIVE,
                )
            },
            conflictSummary = if (keepStackConflicts) {
                previous.conflictSummary.copy(settingsConflictCount = 0)
            } else {
                SyncConflictSummary()
            },
        )
    }

    fun update(stack: Stack, status: LibrarySyncStatus) {
        mutableState.update {
            val previous = it.progress.getValue(stack)
            val progress = when (status) {
                LibrarySyncStatus.INCORPORATE, LibrarySyncStatus.REVIEW_PENDING ->
                    previous.copy(health = LibrarySyncHealth.REVIEW_REQUIRED, retryAt = null, quietCheck = false)
                LibrarySyncStatus.CURRENT -> previous.copy(
                    phase = LibrarySyncPhase.IDLE,
                    health = LibrarySyncHealth.CURRENT,
                    processed = null,
                    total = null,
                    unit = null,
                    lastCheckedAt = System.currentTimeMillis(),
                    retryAt = null,
                    quietCheck = false,
                )
                LibrarySyncStatus.FAILED ->
                    previous.copy(health = LibrarySyncHealth.FAILED, retryAt = null, quietCheck = false)
                LibrarySyncStatus.WAITING -> previous
            }
            it.copy(stacks = it.stacks + (stack to status), progress = it.progress + (stack to progress))
        }
    }

    fun updatePendingProgress(stack: Stack, pending: LibrarySyncPending) {
        mutableState.update {
            val previous = it.progress.getValue(stack)
            it.copy(
                progress = it.progress + (
                    stack to previous.copy(
                        phase = pending.phase ?: previous.phase,
                        health = pending.health,
                        retryAt = pending.retryAt,
                        quietCheck = false,
                    )
                    ),
            )
        }
    }

    fun updateTransientFailureProgress(stack: Stack, retryAt: Long) {
        mutableState.update {
            val previous = it.progress.getValue(stack)
            it.copy(
                progress = it.progress + (
                    stack to previous.copy(
                        health = LibrarySyncHealth.RETRYING,
                        retryAt = retryAt,
                        quietCheck = false,
                    )
                    ),
            )
        }
    }

    fun reportProgress(stack: Stack?, update: LibrarySyncProgressUpdate, isCurrent: () -> Boolean) {
        if (stack == null || !isCurrent()) return
        val now = System.currentTimeMillis()
        val elapsed = System.nanoTime()
        mutableState.update {
            if (!isCurrent()) return@update it
            val previous = it.progress.getValue(stack)
            val phaseChanged = previous.phase != update.phase || previous.health != LibrarySyncHealth.ACTIVE
            val finished = update.total != null && update.processed == update.total
            if (!phaseChanged &&
                !finished &&
                update.advanced &&
                previous.emittedAtNanos != 0L &&
                elapsed - previous.emittedAtNanos < 250_000_000
            ) {
                it
            } else {
                it.copy(
                    progress = it.progress + (stack to previous.advance(update, now).copy(emittedAtNanos = elapsed)),
                )
            }
        }
    }

    fun deliveryReview(stack: Stack): DeliveryReview? = synchronized(deliveryReviewsLock) {
        deliveryReviews[stack]
    }

    fun updateReview(stack: Stack, decision: DeliveryReview?) {
        val snapshot = synchronized(deliveryReviewsLock) {
            if (decision == null) deliveryReviews.remove(stack) else deliveryReviews[stack] = decision
            deliveryReviews.mapValues { (_, value) -> value.review }
        }
        mutableState.update { it.copy(deliveryReviews = snapshot) }
    }

    fun clearReviewIfCurrent(stack: Stack, decision: DeliveryReview) {
        val snapshot = synchronized(deliveryReviewsLock) {
            if (!decision.isCurrent() || deliveryReviews[stack] !== decision) return
            deliveryReviews.remove(stack)
            deliveryReviews.mapValues { (_, value) -> value.review }
        }
        mutableState.update { it.copy(deliveryReviews = snapshot) }
    }

    fun updateSettingsSyncChecking(checking: Boolean) {
        mutableState.update { it.copy(settingsSyncChecking = checking) }
    }

    fun updateSettingsSync(result: CloudSettingsSyncStatus) {
        mutableState.update {
            val next = if (result.retryPending) {
                it.settingsSync.copy(failed = false, checked = false, retryPending = true)
            } else {
                result.copy(checked = true)
            }
            it.copy(
                settingsSync = next,
                conflictSummary = it.conflictSummary.copy(settingsConflictCount = next.conflicts.size),
            )
        }
    }

    fun markSettingsSyncFailed() {
        mutableState.update {
            it.copy(settingsSync = it.settingsSync.copy(failed = true, checked = false, retryPending = false))
        }
    }

    fun updateLastSyncAt(timestamp: Long) {
        mutableState.update { it.copy(lastSyncAt = timestamp) }
    }

    fun updateConflictSummary(manga: StackConflictSummary, anime: StackConflictSummary) {
        mutableState.update { current ->
            current.copy(
                conflictSummary = SyncConflictSummary(
                    manga = manga,
                    anime = anime,
                    settingsConflictCount = current.settingsSync.conflicts.size,
                ),
            )
        }
    }

    fun updateStackConflictSummary(stack: Stack, summary: StackConflictSummary) {
        mutableState.update { current ->
            val updated = when (stack) {
                Stack.MANGA -> current.conflictSummary.copy(manga = summary)
                Stack.ANIME -> current.conflictSummary.copy(anime = summary)
            }
            current.copy(conflictSummary = updated)
        }
    }

    fun logStackFailure(stack: Stack, phase: String, error: Exception) {
        runCatching { Log.w("LibrarySync", librarySyncFailureTrace(stack, phase, error)) }
    }

    fun logSettingsFailure(error: Exception) {
        runCatching { Log.w("LibrarySync", settingsSyncFailureTrace(error)) }
    }
}

private val FAILURE_CODE_REGEX = Regex("[a-z0-9-]{1,64}")

internal fun librarySyncFailureTrace(stack: Stack, phase: String, error: Exception): String = buildString {
    val stage = phase.takeIf { it in setOf("open", "delivery", "incorporation", "mount") } ?: "unknown"
    append("LibrarySyncFailure stack=").append(stack.name)
    append(" phase=").append(stage)
    append(" exception=").append(error.javaClass.simpleName)
    (error as? LatteSyncFailure)?.let {
        val code = it.code.takeIf { code -> code.matches(FAILURE_CODE_REGEX) } ?: "unclassified"
        append(" code=").append(code)
        append(" http=").append(it.httpStatus ?: 0)
        append(" retryable=").append(it.retryable)
    }
    error.stackTrace.take(8).forEach { frame ->
        append(
            " frame=",
        ).append(frame.className).append('#').append(frame.methodName).append(':').append(frame.lineNumber)
    }
}

internal fun settingsSyncFailureTrace(error: Exception): String = buildString {
    val wrapped = error as? CloudSettingsSyncException
    val cause = wrapped?.cause ?: error
    append("SettingsSyncFailure phase=").append(wrapped?.phase?.name ?: "UNKNOWN")
    append(" exception=").append(cause.javaClass.simpleName)
    (cause as? LatteSyncFailure)?.let {
        val code = it.code.takeIf { code -> code.matches(FAILURE_CODE_REGEX) } ?: "unclassified"
        append(" code=").append(code)
        append(" http=").append(it.httpStatus ?: 0)
        append(" retryable=").append(it.retryable)
    }
    cause.stackTrace.take(8).forEach { frame ->
        append(" frame=").append(frame.className).append('#').append(frame.methodName).append(':')
            .append(frame.lineNumber)
    }
}

internal fun Exception.isTransientSyncFailure(): Boolean = when (this) {
    is LatteSyncFailure -> retryable
    is IOException -> true
    else -> false
}
