package eu.kanade.tachiyomi.ui.entries.anime

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime

class SeasonPresentationTest {
    @Test
    fun `renamed parents and swapped season names require a fresh dialog presentation`() {
        val parent = Anime.create().copy(id = 1, source = 1, url = "/parent", title = "Parent")
        val first = Anime.create().copy(
            id = 2,
            source = 1,
            url = "/first",
            title = "First",
            parentId = 1,
            seasonSourceOrder = 0,
        )
        val second = first.copy(id = 3, url = "/second", title = "Second", seasonSourceOrder = 1)
        val decision = SeasonOrganizationDecision(
            mockk(),
            parent.seasonIdentity(),
            parent.title,
            emptyList(),
            listOf(first, second),
        )
        decision.matchesSeasonPresentation(parent, listOf(second, first)) shouldBe true
        decision.matchesSeasonPresentation(parent.copy(title = "Renamed"), listOf(first, second)) shouldBe false
        decision.matchesSeasonPresentation(
            parent,
            listOf(first.copy(title = second.title), second.copy(title = first.title)),
        ) shouldBe false
        decision.parentTitle shouldBe "Parent"
        decision.observation.map { it.title } shouldBe listOf("First", "Second")
    }
}
