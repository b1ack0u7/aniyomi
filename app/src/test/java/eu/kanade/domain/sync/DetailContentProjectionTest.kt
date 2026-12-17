package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ObservedContentValues
import aniyomi.domain.sync.causal.Position
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreenModel
import eu.kanade.tachiyomi.ui.entries.anime.EpisodeList
import eu.kanade.tachiyomi.ui.entries.manga.ChapterList
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreenModel
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class DetailContentProjectionTest {
    @Test
    fun `detail renders the causal observation even when the native query completed at a different revision`() {
        val chapter = Chapter.create().copy(read = false, bookmark = false, lastPageRead = 9)
        val mangaObservation = ObservedContentValues(true, true, null, Position.Pages(3))
        mangaObservation.projectChapter(chapter) shouldBe chapter.copy(read = true, bookmark = true, lastPageRead = 3)
        val episode = Episode.create().copy(seen = true, bookmark = true, fillermark = true, lastSecondSeen = 99)
        val animeObservation = ObservedContentValues(false, false, false, Position.Milliseconds(12345))
        animeObservation.projectEpisode(episode) shouldBe
            episode.copy(seen = false, bookmark = false, fillermark = false, lastSecondSeen = 12345)
    }

    @Test
    fun `nonunique and legacy observations keep native fields without fabricating a choice`() {
        val chapter = Chapter.create().copy(read = true, bookmark = true, lastPageRead = 7)
        val episode = Episode.create().copy(seen = true, bookmark = true, fillermark = true, lastSecondSeen = 99)
        val conflict = ObservedContentValues(null, null, null, null)
        conflict.projectChapter(chapter) shouldBe chapter
        conflict.projectEpisode(episode) shouldBe episode
        val legacy: ObservedContentValues? = null
        legacy.projectChapter(chapter) shouldBe chapter
        legacy.projectEpisode(episode) shouldBe episode
    }

    @Test
    fun `manga selection and download updates retain the rendered action token after a new view arrives`() {
        val rendered = mockk<ContentSession>()
        val later = mockk<ContentSession>()
        val row = ChapterList.Item(
            Chapter.create().copy(id = 1),
            MangaDownload.State.NOT_DOWNLOADED,
            0,
            contentSession = rendered,
        )
        val state = MangaScreenModel.State.Success(
            Manga.create(),
            mockk(),
            false,
            listOf(row),
            emptySet(),
            emptySet(),
        )
        val callback = state.contentSessions
        val updated = state.copy(chapters = listOf(row.copy(contentSession = later)))
        updated.contentSessions shouldBe mapOf(1L to later)
        callback shouldBe mapOf(1L to rendered)
        row.copy(selected = true, downloadProgress = 50).contentSessionMap() shouldBe callback
    }

    @Test
    fun `anime selection and download updates retain the rendered action token after a new view arrives`() {
        val rendered = mockk<ContentSession>()
        val later = mockk<ContentSession>()
        val row = EpisodeList.Item(
            Episode.create().copy(id = 1),
            AnimeDownload.State.NOT_DOWNLOADED,
            0,
            contentSession = rendered,
        )
        val state = AnimeScreenModel.State.Success(Anime.create(), mockk(), false, listOf(row), emptyList())
        val callback = state.contentSessions
        val updated = state.copy(episodes = listOf(row.copy(contentSession = later)))
        updated.contentSessions shouldBe mapOf(1L to later)
        callback shouldBe mapOf(1L to rendered)
        row.copy(selected = true, downloadProgress = 50).contentSessionMap() shouldBe callback
    }
}
