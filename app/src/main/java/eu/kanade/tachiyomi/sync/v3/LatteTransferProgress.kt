package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.SyncPublicationProgress
import aniyomi.domain.sync.causal.SyncPublicationTitleProgress
import eu.kanade.domain.sync.LibrarySyncPhase
import eu.kanade.domain.sync.LibrarySyncProgressUnit
import eu.kanade.domain.sync.LibrarySyncProgressUpdate

internal class LattePublicationProgress {
    private var previous: SyncPublicationProgress? = null

    fun update(
        counts: SyncPublicationProgress?,
        committed: Boolean = false,
        titles: SyncPublicationTitleProgress? = null,
    ): LibrarySyncProgressUpdate {
        if (counts == null) return LibrarySyncProgressUpdate(LibrarySyncPhase.PUBLISHING)
        require(counts.pending >= 0 && counts.confirmed >= 0)
        require(titles == null || titles.total >= 0 && titles.confirmed in 0..titles.total)
        if (!committed && counts.pending == 0L) {
            previous = counts
            return LibrarySyncProgressUpdate(
                LibrarySyncPhase.CHECKING,
                pendingChanges = 0,
                confirmedChanges = counts.confirmed,
            )
        }
        val advanced = committed && previous?.let { counts.confirmed > it.confirmed } == true
        previous = counts
        return LibrarySyncProgressUpdate(
            LibrarySyncPhase.PUBLISHING,
            processed = titles?.confirmed,
            total = titles?.total?.takeIf { it > 0 },
            unit = LibrarySyncProgressUnit.TITLES,
            pendingChanges = counts.pending,
            confirmedChanges = counts.confirmed,
            advanced = advanced,
        )
    }
}

internal fun latteDeliveryProgress(
    phase: LibrarySyncPhase,
    revision: Long,
    upper: Long,
    complete: Boolean = false,
    advanced: Boolean = false,
    quiet: Boolean = false,
): LibrarySyncProgressUpdate = LibrarySyncProgressUpdate(
    phase,
    processed = revision,
    total = upper.takeIf { it > 0 && it >= revision && (revision < it || complete) },
    unit = LibrarySyncProgressUnit.CHANGES,
    advanced = advanced,
    quiet = quiet || phase == LibrarySyncPhase.DOWNLOADING && revision == upper && !complete,
)
