package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.SeasonCyclePreview
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class SeasonCycleCardTest {
    private fun card() = SeasonCycleCard(
        "a",
        "b",
        SeasonCyclePreview(
            SyncScope("collection", "epoch", "phone"),
            "a",
            Value.SeasonParentValue("b", "1"),
            setOf("a", "b"),
            setOf("observed-edge"),
            emptyList(),
            SyncReducer.reduce(emptyList()),
            emptyMap(),
        ),
    )

    @Test
    fun `an observed edge with distinguishable titles offers a cycle decision`() {
        card().hasVisibleEdge(mapOf("a" to "First season", "b" to "Second season")) shouldBe true
    }

    @Test
    fun `missing or indistinguishable participants cannot produce a visible cycle decision`() {
        val card = card()
        card.hasVisibleEdge(mapOf("a" to "First season")) shouldBe false
        card.hasVisibleEdge(mapOf("a" to "Same title", "b" to "Same title")) shouldBe false
        card.copy(preview = null).hasVisibleEdge(mapOf("a" to "First", "b" to "Second")) shouldBe false
    }
}
