package eu.kanade.tachiyomi.ui.entries

import eu.kanade.tachiyomi.ui.entries.anime.AnimeContentOverlay
import eu.kanade.tachiyomi.ui.entries.manga.MangaContentOverlay
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class ContentOverlayIdentityAdversarialTest {
    @Test
    fun `private manga marks cannot transfer to a replacement chapter with reused id`() {
        val original = Chapter.create().copy(id = 12, mangaId = 31, url = "/original")
        val overlay = MangaContentOverlay()
        overlay.apply(original)
        overlay.bookmark(original.id, true)
        overlay.completion(original.id, false)
        overlay.apply(original.copy(read = true)).bookmark shouldBe true

        val replacement = original.copy(url = "/replacement", read = true, lastPageRead = 77)
        overlay.apply(replacement) shouldBe replacement
        val reparented = original.copy(mangaId = 32, read = true, lastPageRead = 88)
        overlay.apply(reparented) shouldBe reparented
    }

    @Test
    fun `private anime marks cannot transfer to a replacement episode with reused id`() {
        val original = Episode.create().copy(id = 12, animeId = 31, url = "/original")
        val overlay = AnimeContentOverlay()
        overlay.apply(original)
        overlay.bookmark(original.id, true)
        overlay.filler(original.id, true)
        overlay.completion(original.id, false)
        overlay.apply(original.copy(seen = true)).bookmark shouldBe true

        val replacement = original.copy(url = "/replacement", seen = true, lastSecondSeen = 77000)
        overlay.apply(replacement) shouldBe replacement
        val reparented = original.copy(animeId = 32, seen = true, lastSecondSeen = 88000)
        overlay.apply(reparented) shouldBe reparented
    }

    @Test
    fun `private chapter marks cannot transfer after a different manga identity reuses the local id`() {
        val original = Manga.create().copy(id = 31, source = 1, url = "/original")
        val chapter = Chapter.create().copy(id = 12, mangaId = 31, url = "/ch1")
        val overlay = MangaContentOverlay()
        overlay.apply(original)
        overlay.apply(chapter)
        overlay.bookmark(chapter.id, true)
        overlay.apply(original.copy(favorite = true))
        overlay.apply(chapter).bookmark shouldBe true

        val replacement = original.copy(source = 2, url = "/replacement")
        overlay.apply(replacement) shouldBe replacement
        overlay.isClosed shouldBe true
        overlay.apply(chapter) shouldBe chapter
    }

    @Test
    fun `private episode marks cannot transfer after a different anime identity reuses the local id`() {
        val original = Anime.create().copy(id = 31, source = 1, url = "/original")
        val episode = Episode.create().copy(id = 12, animeId = 31, url = "/ep1")
        val overlay = AnimeContentOverlay()
        overlay.apply(original)
        overlay.apply(episode)
        overlay.bookmark(episode.id, true)
        overlay.filler(episode.id, true)
        overlay.apply(original.copy(favorite = true))
        overlay.apply(episode).bookmark shouldBe true

        val replacement = original.copy(source = 2, url = "/replacement")
        overlay.apply(replacement) shouldBe replacement
        overlay.isClosed shouldBe true
        overlay.apply(episode) shouldBe episode
    }
}
