package eu.kanade.tachiyomi.ui.entries.anime

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class SeasonConflictDecisionTest {
    @Test
    fun `buildSeasonCycleLoopChain formats exact loop across cycle members`() {
        val cycles = listOf(
            SeasonCycleCard("ed-a", "ed-b", null),
            SeasonCycleCard("ed-b", "ed-a", null),
        )
        val names = mapOf(
            "ed-a" to "Season 1",
            "ed-b" to "Season 2",
        )
        buildSeasonCycleLoopChain(cycles, names) shouldBe "Season 1 → Season 2 → Season 1"
        buildSeasonCycleLoopChain(emptyList(), names) shouldBe null
    }
}
