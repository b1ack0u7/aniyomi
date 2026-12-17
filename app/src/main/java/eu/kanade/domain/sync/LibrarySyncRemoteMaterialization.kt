package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.RemoteLibraryMaterialization
import aniyomi.domain.sync.causal.SyncPersistence
import kotlinx.coroutines.yield

internal suspend fun materializeReceivedLibrary(
    repository: SyncPersistence,
    pass: LibrarySyncPass,
    incorporated: Boolean,
    epochChanged: Boolean,
    isCurrent: () -> Boolean,
    progress: (Int) -> Unit,
): RemoteLibraryMaterialization? {
    if (!incorporated || epochChanged || !pass.caughtUp) return null
    check(isCurrent()) { "Remote materialization context expired" }
    while (!repository.prepareReviewedBackupProjection(128) { check(isCurrent()) }) {
        check(isCurrent()) { "Remote materialization context expired" }
        yield()
    }
    var applied = 0
    var editionsCreated = 0
    while (true) {
        check(isCurrent()) { "Remote materialization context expired" }
        val next = repository.materializeRemoteLibrary(32, isCurrent)
        check(isCurrent()) { "Remote materialization context expired" }
        applied += next.applied
        editionsCreated += next.editionsCreated
        if (next.applied > 0) progress(applied)
        if (next.complete || next.requiresReview || next.applied == 0) {
            return next.copy(applied = applied, editionsCreated = editionsCreated)
        }
        yield()
    }
}
