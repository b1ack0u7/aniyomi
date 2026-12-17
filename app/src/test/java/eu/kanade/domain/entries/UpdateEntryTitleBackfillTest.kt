package eu.kanade.domain.entries

import eu.kanade.domain.entries.anime.interactor.UpdateAnime
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.data.cache.AnimeBackgroundCache
import eu.kanade.tachiyomi.data.cache.AnimeCoverCache
import eu.kanade.tachiyomi.data.cache.MangaCoverCache
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.interactor.AnimeFetchInterval
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeUpdate
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.interactor.MangaFetchInterval
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.model.MangaUpdate
import tachiyomi.domain.entries.manga.repository.MangaRepository

class UpdateEntryTitleBackfillTest {

    @Test
    fun `UpdateManga backfills blank favorite title and preserves non-blank favorite title`() = runTest {
        val repository = mockk<MangaRepository>()
        val updates = mutableListOf<MangaUpdate>()
        val updateSlot = slot<MangaUpdate>()
        coEvery { repository.updateManga(capture(updateSlot)) } answers {
            updates += updateSlot.captured
            true
        }
        val coverCache = mockk<MangaCoverCache>(relaxed = true)
        val interactor = UpdateManga(repository, mockk<MangaFetchInterval>(relaxed = true))

        val blankFavorite = Manga.create().copy(id = 1L, source = 7L, url = "/baker", title = "", favorite = true)
        val whitespaceFavorite = Manga.create().copy(id = 2L, source = 7L, url = "/ws", title = "   ", favorite = true)
        val namedFavorite = Manga.create().copy(
            id = 3L,
            source = 7L,
            url = "/named",
            title = "Custom Favorite",
            favorite = true,
        )
        val nonFavorite = Manga.create().copy(id = 4L, source = 7L, url = "/browse", title = "Old", favorite = false)

        val remoteNamed = SManga.create().apply { title = "Baker" }
        val remoteBlank = SManga.create().apply { title = "   " }

        interactor.awaitUpdateFromSource(blankFavorite, remoteNamed, manualFetch = false, coverCache = coverCache)
        interactor.awaitUpdateFromSource(whitespaceFavorite, remoteNamed, manualFetch = false, coverCache = coverCache)
        interactor.awaitUpdateFromSource(namedFavorite, remoteNamed, manualFetch = false, coverCache = coverCache)
        interactor.awaitUpdateFromSource(blankFavorite, remoteBlank, manualFetch = false, coverCache = coverCache)
        interactor.awaitUpdateFromSource(nonFavorite, remoteNamed, manualFetch = false, coverCache = coverCache)

        updates[0].title shouldBe "Baker"
        updates[1].title shouldBe "Baker"
        updates[2].title shouldBe null
        updates[3].title shouldBe null
        updates[4].title shouldBe "Baker"
    }

    @Test
    fun `UpdateAnime backfills blank favorite title and preserves non-blank favorite title`() = runTest {
        val repository = mockk<AnimeRepository>()
        val updates = mutableListOf<AnimeUpdate>()
        val updateSlot = slot<AnimeUpdate>()
        coEvery { repository.updateAnime(capture(updateSlot)) } answers {
            updates += updateSlot.captured
            true
        }
        val coverCache = mockk<AnimeCoverCache>(relaxed = true)
        val backgroundCache = mockk<AnimeBackgroundCache>(relaxed = true)
        val interactor = UpdateAnime(repository, mockk<AnimeFetchInterval>(relaxed = true))

        val blankFavorite = Anime.create().copy(id = 1L, source = 7L, url = "/baker", title = "", favorite = true)
        val whitespaceFavorite = Anime.create().copy(id = 2L, source = 7L, url = "/ws", title = "   ", favorite = true)
        val namedFavorite = Anime.create().copy(
            id = 3L,
            source = 7L,
            url = "/named",
            title = "Custom Anime",
            favorite = true,
        )
        val nonFavorite = Anime.create().copy(id = 4L, source = 7L, url = "/browse", title = "Old", favorite = false)

        val remoteNamed = SAnime.create().apply { title = "Baker Anime" }
        val remoteBlank = SAnime.create().apply { title = "   " }

        interactor.awaitUpdateFromSource(
            blankFavorite,
            remoteNamed,
            manualFetch = false,
            coverCache = coverCache,
            backgroundCache = backgroundCache,
        )
        interactor.awaitUpdateFromSource(
            whitespaceFavorite,
            remoteNamed,
            manualFetch = false,
            coverCache = coverCache,
            backgroundCache = backgroundCache,
        )
        interactor.awaitUpdateFromSource(
            namedFavorite,
            remoteNamed,
            manualFetch = false,
            coverCache = coverCache,
            backgroundCache = backgroundCache,
        )
        interactor.awaitUpdateFromSource(
            blankFavorite,
            remoteBlank,
            manualFetch = false,
            coverCache = coverCache,
            backgroundCache = backgroundCache,
        )
        interactor.awaitUpdateFromSource(
            nonFavorite,
            remoteNamed,
            manualFetch = false,
            coverCache = coverCache,
            backgroundCache = backgroundCache,
        )

        updates[0].title shouldBe "Baker Anime"
        updates[1].title shouldBe "Baker Anime"
        updates[2].title shouldBe null
        updates[3].title shouldBe null
        updates[4].title shouldBe "Baker Anime"
    }
}
