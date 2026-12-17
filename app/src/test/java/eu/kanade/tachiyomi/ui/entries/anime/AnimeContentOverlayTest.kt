package eu.kanade.tachiyomi.ui.entries.anime

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode

class AnimeContentOverlayTest {
    @Test
    fun `private marks preserve concurrent public progress duration and metadata`() {
        val overlay = AnimeContentOverlay()
        overlay.bookmark(9, true)
        overlay.filler(9, false)
        val current = Episode.create().copy(
            id = 9,
            seen = true,
            fillermark = true,
            lastSecondSeen = 8765,
            totalSeconds = 10000,
            name = "Current source metadata",
        )
        overlay.apply(current) shouldBe current.copy(bookmark = true, fillermark = false)
        overlay.apply(current.copy(id = 10)) shouldBe current.copy(id = 10)
    }

    @Test
    fun `closing discards private decisions and ignores late callbacks across every field`() {
        val overlay = AnimeContentOverlay()
        overlay.completion(9, false)
        overlay.bookmark(9, true)
        overlay.filler(9, true)
        overlay.close()
        overlay.completion(9, false)
        overlay.bookmark(9, true)
        overlay.filler(9, true)
        val currentAnime = Anime.create().copy(id = 7, favorite = false, title = "Public update after entry")
        val currentEpisode = Episode.create().copy(id = 9, seen = true, lastSecondSeen = 7000)
        overlay.apply(currentAnime) shouldBe currentAnime
        overlay.apply(currentEpisode) shouldBe currentEpisode
    }

    @Test
    fun `durable favorite and season metadata updates preserve active private episode overlay`() {
        val original = Anime.create().copy(id = 7, source = 3, url = "/anime", favorite = false, title = "Public")
        val episode = Episode.create().copy(id = 9, animeId = 7, url = "/ep1", lastSecondSeen = 1000)
        val overlay = AnimeContentOverlay()
        overlay.apply(original) shouldBe original
        overlay.apply(episode) shouldBe episode
        overlay.bookmark(9, true)
        overlay.filler(9, true)
        val updated = original.copy(favorite = true, seasonFlags = Anime.SEASON_SHOW_UNSEEN, title = "Updated")

        overlay.apply(updated) shouldBe updated
        overlay.isClosed shouldBe false
        overlay.apply(episode) shouldBe episode.copy(bookmark = true, fillermark = true)
    }

    @Test
    fun `private unmark resets only its item without changing the supplied public snapshot`() {
        val overlay = AnimeContentOverlay()
        val current = Episode.create().copy(id = 9, seen = true, lastSecondSeen = 5000, totalSeconds = 9000)
        overlay.completion(9, false)
        overlay.apply(current) shouldBe current.copy(seen = false, lastSecondSeen = 0)
        current.seen shouldBe true
        current.lastSecondSeen shouldBe 5000
        overlay.apply(current.copy(id = 10)) shouldBe current.copy(id = 10)
    }

    @Test
    fun `catalog replacement permanently closes every private field and rejects late old id callbacks`() {
        val overlay = AnimeContentOverlay()
        val originalTitle = Anime.create().copy(id = 31, source = 1, url = "/original")
        val originalItem = Episode.create().copy(id = 12, animeId = 31, url = "/item")
        val sibling = originalItem.copy(id = 13, url = "/sibling")
        overlay.apply(originalTitle)
        overlay.apply(originalItem)
        overlay.apply(sibling)
        overlay.bookmark(12, true)
        overlay.completion(13, false)
        val replacement = originalItem.copy(url = "/replacement", seen = true, lastSecondSeen = 77)

        overlay.apply(replacement) shouldBe replacement
        overlay.isClosed shouldBe true
        overlay.bookmark(12, true)
        overlay.completion(13, false)
        overlay.apply(originalTitle) shouldBe originalTitle
        overlay.apply(originalItem) shouldBe originalItem
        overlay.apply(sibling.copy(seen = true)) shouldBe sibling.copy(seen = true)
    }

    @Test
    fun `new catalog ids and metadata updates preserve the active overlay`() {
        val overlay = AnimeContentOverlay()
        val original = Episode.create().copy(id = 12, animeId = 31, url = "/item")
        overlay.apply(original)
        overlay.bookmark(12, true)
        val sibling = original.copy(id = 13, url = "/sibling")

        overlay.apply(sibling) shouldBe sibling
        overlay.apply(original.copy(name = "Refreshed", lastSecondSeen = 55)) shouldBe
            original.copy(name = "Refreshed", lastSecondSeen = 55, bookmark = true)
        overlay.isClosed shouldBe false
    }
}
