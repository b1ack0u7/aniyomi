package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.Stack

internal enum class LibrarySyncPhase {
    IDLE,
    CONNECTING,
    PREPARING,
    DOWNLOADING,
    VERIFYING,
    APPLYING,
    PUBLISHING,
    CHECKING,
    INDEXING,
}

internal enum class LibrarySyncHealth {
    ACTIVE,
    WAITING_FOREGROUND,
    WAITING_CONNECTION,
    RETRYING,
    REVIEW_REQUIRED,
    SIGN_IN_REQUIRED,
    FAILED,
    CURRENT,
}

internal fun LibrarySyncState.withPendingLocalChanges(stack: Stack): LibrarySyncState {
    if (stacks[stack] != LibrarySyncStatus.CURRENT) return this
    return copy(stacks = stacks + (stack to LibrarySyncStatus.WAITING))
}

internal fun LibrarySyncState.withUnavailableSync(online: Boolean): LibrarySyncState = copy(
    progress = progress.mapValues { (stack, progress) ->
        if (stacks.getValue(stack) == LibrarySyncStatus.WAITING) {
            progress.copy(
                health = if (online) LibrarySyncHealth.WAITING_FOREGROUND else LibrarySyncHealth.WAITING_CONNECTION,
                quietCheck = false,
            )
        } else {
            progress
        }
    },
)

internal enum class LibrarySyncProgressUnit { BYTES, TITLES, CHANGES }

internal fun syncProgressPercent(processed: Long, total: Long): Int {
    require(total > 0 && processed in 0..total)
    if (processed == total) return 100
    return (processed.toDouble() / total * 100).toInt().coerceIn(0, 99)
}

internal data class LibrarySyncProgress(
    val phase: LibrarySyncPhase = LibrarySyncPhase.IDLE,
    val health: LibrarySyncHealth = LibrarySyncHealth.ACTIVE,
    val processed: Long? = null,
    val total: Long? = null,
    val unit: LibrarySyncProgressUnit? = null,
    val pendingChanges: Long? = null,
    val confirmedChanges: Long = 0,
    val lastProgressAt: Long? = null,
    val lastCheckedAt: Long? = null,
    val retryAt: Long? = null,
    val emittedAtNanos: Long = 0,
    val quietCheck: Boolean = false,
) {
    val working: Boolean get() = health == LibrarySyncHealth.ACTIVE && phase != LibrarySyncPhase.IDLE
    val displayCurrent: Boolean get() = health == LibrarySyncHealth.CURRENT ||
        health == LibrarySyncHealth.ACTIVE &&
        quietCheck
}

internal data class LibrarySyncProgressUpdate(
    val phase: LibrarySyncPhase,
    val processed: Long? = null,
    val total: Long? = null,
    val unit: LibrarySyncProgressUnit? = null,
    val pendingChanges: Long? = null,
    val confirmedChanges: Long? = null,
    val advanced: Boolean = false,
    val quiet: Boolean = false,
)

internal data class LibrarySyncSummary(
    val titles: Long,
    val favorites: Long,
    val items: Long,
    val categories: Long,
)

internal val LibrarySyncState.settingsLibrariesReady: Boolean
    get() = Stack.entries.all {
        stacks[it] == LibrarySyncStatus.CURRENT && progress[it]?.health == LibrarySyncHealth.CURRENT
    }

internal fun LibrarySyncProgress.advance(update: LibrarySyncProgressUpdate, now: Long): LibrarySyncProgress {
    require(update.processed == null || update.processed >= 0)
    require(update.total == null || update.total > 0)
    require(update.total == null || update.processed == null || update.processed <= update.total)
    require(update.pendingChanges == null || update.pendingChanges >= 0)
    require(update.confirmedChanges == null || update.confirmedChanges >= 0)
    val keepTransfer = phase in setOf(
        LibrarySyncPhase.PUBLISHING,
        LibrarySyncPhase.DOWNLOADING,
        LibrarySyncPhase.APPLYING,
    ) &&
        health != LibrarySyncHealth.CURRENT &&
        update.phase in setOf(
            LibrarySyncPhase.CONNECTING,
            LibrarySyncPhase.CHECKING,
            LibrarySyncPhase.PREPARING,
        ) &&
        update.processed == null &&
        update.total == null
    val quiet = displayCurrent &&
        (
            update.quiet ||
                update.phase in setOf(LibrarySyncPhase.CONNECTING, LibrarySyncPhase.CHECKING) &&
                update.processed == null &&
                update.total == null &&
                (update.pendingChanges == null || update.pendingChanges == 0L)
            )
    return copy(
        phase = if (keepTransfer) phase else update.phase,
        health = LibrarySyncHealth.ACTIVE,
        processed = if (keepTransfer) processed else update.processed,
        total = if (keepTransfer) total else update.total,
        unit = if (keepTransfer) unit else update.unit,
        pendingChanges = update.pendingChanges ?: pendingChanges,
        confirmedChanges = update.confirmedChanges ?: confirmedChanges,
        lastProgressAt = if (update.advanced) now else lastProgressAt,
        retryAt = null,
        quietCheck = quiet,
    )
}
