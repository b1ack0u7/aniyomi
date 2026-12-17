package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.anime.SeasonAnime
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime

class AnimeSeasonOrganizationOverlayTest {
    @Test
    fun `private attributes preserve latest public metadata and untouched presentation bits`() {
        val overlay = AnimeSeasonOrganizationOverlay()
        val parent = anime(1)
        val child = anime(2).copy(parentId = 1, seasonFlags = 240)
        overlay.relation(child.seasonIdentity(), parent.seasonIdentity(), "Special A")
        overlay.presentation(parent.seasonIdentity(), 3, 15)
        val current = child.copy(title = "Remote latest", favorite = true, episodeFlags = 97)
        overlay.apply(current) shouldBe current.copy(seasonNumber = -1.0)
        overlay.descriptiveNumber(child.seasonIdentity()) shouldBe "Special A"
        overlay.apply(parent.copy(seasonFlags = 240)).seasonFlags shouldBe 243
        current.seasonNumber shouldBe -1.0
    }

    @Test
    fun `private manual order and detach project over current rows without resurrecting removed rows`() {
        val overlay = AnimeSeasonOrganizationOverlay()
        val parent = anime(1)
        val first = anime(2).copy(parentId = 1)
        val second = anime(3).copy(parentId = 1)
        overlay.order(parent.seasonIdentity(), listOf(second.seasonIdentity(), first.seasonIdentity()))
        overlay.apply(parent, listOf(season(first), season(second))).map {
            it.anime.seasonSourceOrder
        } shouldBe listOf(1L, 0L)
        overlay.apply(parent, listOf(season(second))).map { it.id } shouldBe listOf(3L)
        overlay.relation(first.seasonIdentity(), null, "2")
        overlay.apply(parent, listOf(season(first), season(second))).map { it.id } shouldBe listOf(3L)
        overlay.close()
        overlay.apply(first) shouldBe first
    }

    @Test
    fun `reused parent identity closes every temporary decision permanently`() {
        val overlay = AnimeSeasonOrganizationOverlay()
        val parent = anime(1)
        val child = anime(2).copy(parentId = 1)
        overlay.relation(child.seasonIdentity(), parent.seasonIdentity(), "2.25")
        overlay.apply(parent.copy(url = "/replacement")) shouldBe parent.copy(url = "/replacement")
        overlay.apply(child) shouldBe child
        overlay.relation(child.seasonIdentity(), parent.seasonIdentity(), "3")
        overlay.apply(child) shouldBe child
    }

    @Test
    fun `privacy ABA and provider generation close overlays before late callbacks`() {
        listOf(false, true).forEach { provider ->
            val overlay = AnimeSeasonOrganizationOverlay()
            val child = anime(2)
            overlay.presentation(child.seasonIdentity(), 3, 15)
            if (provider) ContentSessions.provider = ContentSessions.provider else ContentPrivacyBoundary.invalidate()
            overlay.presentation(child.seasonIdentity(), 7, 15)
            overlay.apply(child) shouldBe child
        }
    }

    private fun anime(id: Long) = Anime.create().copy(id = id, source = 1, url = "/$id")

    private fun season(anime: Anime) = SeasonAnime(anime, 1, 0, 0, 0, 0, 0, 0)
}
