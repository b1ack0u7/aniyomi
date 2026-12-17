package eu.kanade.tachiyomi.ui.sync

import eu.kanade.domain.sync.LibrarySyncSummary
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class SyncLibrarySummaryStateTest {
    private val counts = LibrarySyncSummary(209, 115, 20_182, 6)

    @Test
    fun `refresh keeps visible counts for the same catalogue until the replacement arrives`() {
        val visible = SyncLibrarySummaryState(counts, loading = false, generation = 3)
        visible.refreshing(3, available = true) shouldBe visible.copy(loading = true)
    }

    @Test
    fun `a new profile generation and privacy both discard the previous catalogue immediately`() {
        val visible = SyncLibrarySummaryState(counts, loading = false, generation = 3)
        visible.refreshing(4, available = true) shouldBe SyncLibrarySummaryState(generation = 4)
        visible.refreshing(3, available = false) shouldBe SyncLibrarySummaryState(generation = 3)
    }
}
