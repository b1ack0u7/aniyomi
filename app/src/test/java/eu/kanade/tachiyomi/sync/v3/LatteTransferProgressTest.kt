package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.SyncPublicationProgress
import aniyomi.domain.sync.causal.SyncPublicationTitleProgress
import eu.kanade.domain.sync.LibrarySyncPhase
import eu.kanade.domain.sync.LibrarySyncProgressUnit
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class LatteTransferProgressTest {
    @Test
    fun `upload counts complete titles independently of their chapter and operation counts`() {
        val tracker = LattePublicationProgress()
        val initial = tracker.update(SyncPublicationProgress(12, 4), titles = SyncPublicationTitleProgress(3, 1))
        initial.processed shouldBe 1L
        initial.total shouldBe 3L
        initial.unit shouldBe LibrarySyncProgressUnit.TITLES
        initial.advanced shouldBe false
        val committed = tracker.update(
            SyncPublicationProgress(5, 11),
            committed = true,
            titles = SyncPublicationTitleProgress(3, 2),
        )
        committed.processed shouldBe 2L
        committed.total shouldBe 3L
        committed.confirmedChanges shouldBe 11L
        committed.pendingChanges shouldBe 5L
        committed.advanced shouldBe true
        tracker.update(
            SyncPublicationProgress(5, 11),
            committed = true,
            titles = SyncPublicationTitleProgress(3, 2),
        ) shouldBe committed.copy(advanced = false)
    }

    @Test
    fun `new titles can grow the total without inventing publication confirmations`() {
        val tracker = LattePublicationProgress()
        tracker.update(SyncPublicationProgress(10, 3), titles = SyncPublicationTitleProgress(3, 1))
        val grew = tracker.update(
            SyncPublicationProgress(20, 5),
            committed = true,
            titles = SyncPublicationTitleProgress(4, 1),
        )
        grew.total shouldBe 4L
        grew.processed shouldBe 1L
        val control = tracker.update(
            SyncPublicationProgress(18, 5),
            committed = true,
            titles = SyncPublicationTitleProgress(4, 1),
        )
        control.total shouldBe 4L
        control.processed shouldBe 1L
        control.confirmedChanges shouldBe 5L
        control.advanced shouldBe false
        val drained = tracker.update(
            SyncPublicationProgress(0, 23),
            committed = true,
            titles = SyncPublicationTitleProgress(4, 4),
        )
        drained.processed shouldBe 4L
        drained.total shouldBe 4L
        drained.pendingChanges shouldBe 0L
    }

    @Test
    fun `empty and unknown queues do not report an invented completed upload`() {
        val tracker = LattePublicationProgress()
        val empty = tracker.update(SyncPublicationProgress(0, 0))
        empty.phase shouldBe LibrarySyncPhase.CHECKING
        empty.total shouldBe null
        empty.processed shouldBe null
        empty.advanced shouldBe false
        val old = tracker.update(SyncPublicationProgress(0, 1_000))
        old.phase shouldBe LibrarySyncPhase.CHECKING
        old.confirmedChanges shouldBe 1_000L
        old.total shouldBe null
        tracker.update(null).total shouldBe null
    }

    @Test
    fun `operation counts never become a substitute title count`() {
        val value = LattePublicationProgress().update(SyncPublicationProgress(2, Long.MAX_VALUE))
        value.total shouldBe null
        value.processed shouldBe null
        value.confirmedChanges shouldBe Long.MAX_VALUE
        value.unit shouldBe LibrarySyncProgressUnit.TITLES
    }

    @Test
    fun `a resumed delivery uses its durable absolute revision and a fixed upper cut`() {
        for (revision in listOf(128L, 2_048L, 4_096L)) {
            val value = latteDeliveryProgress(LibrarySyncPhase.DOWNLOADING, revision, 82_054)
            value.processed shouldBe revision
            value.total shouldBe 82_054L
            value.advanced shouldBe false
        }
        val committed = latteDeliveryProgress(LibrarySyncPhase.APPLYING, 4_224, 82_054, advanced = true)
        committed.processed shouldBe 4_224L
        committed.total shouldBe 82_054L
        committed.advanced shouldBe true
    }

    @Test
    fun `terminal revisions need an acknowledged complete privacy phase before showing one hundred percent`() {
        for (phase in listOf(LibrarySyncPhase.DOWNLOADING, LibrarySyncPhase.APPLYING)) {
            latteDeliveryProgress(phase, 100, 100).total shouldBe null
        }
        val acknowledged = latteDeliveryProgress(LibrarySyncPhase.APPLYING, 100, 100, complete = true)
        acknowledged.processed shouldBe 100L
        acknowledged.total shouldBe 100L
        latteDeliveryProgress(LibrarySyncPhase.APPLYING, 0, 0, complete = true).total shouldBe null
        latteDeliveryProgress(LibrarySyncPhase.DOWNLOADING, 120, 100).total shouldBe null
    }
}
