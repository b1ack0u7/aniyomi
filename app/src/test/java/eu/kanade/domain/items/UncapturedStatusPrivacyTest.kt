package eu.kanade.domain.items

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.download.anime.interactor.DeleteEpisodeDownload
import eu.kanade.domain.download.manga.interactor.DeleteChapterDownload
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.repository.EpisodeRepository

class UncapturedStatusPrivacyTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `uncaptured central completion cannot write after privacy ABA during awaited parent lookup`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ContentSessions.provider = null
        val preferences = mockk<DownloadPreferences>()
        every { preferences.removeAfterMarkedAsRead().get() } returns true
        val chapters = mockk<ChapterRepository>(relaxed = true)
        val episodes = mockk<EpisodeRepository>(relaxed = true)
        val manga = mockk<MangaRepository>()
        val anime = mockk<AnimeRepository>()
        val mangaDeletion = mockk<DeleteChapterDownload>(relaxed = true)
        val animeDeletion = mockk<DeleteEpisodeDownload>(relaxed = true)
        val privacy = mockk<GetAnimeIncognitoState>()
        every { privacy.await(any()) } returns false
        coEvery { manga.getMangaById(7) } coAnswers {
            ContentPrivacyBoundary.change { Unit }
            Manga.create().copy(id = 7, source = 1, url = "/title")
        }
        coEvery { anime.getAnimeById(7) } coAnswers {
            ContentPrivacyBoundary.change { Unit }
            Anime.create().copy(id = 7, source = 1, url = "/title")
        }
        if (stack == Stack.MANGA) {
            SetReadStatus(preferences, mangaDeletion, manga, chapters, getIncognitoState = { false })
                .await(true, Chapter.create().copy(id = 8, mangaId = 7, url = "/item"))
        } else {
            SetSeenStatus(preferences, animeDeletion, anime, episodes, privacy)
                .await(true, Episode.create().copy(id = 8, animeId = 7, url = "/item"))
        }
        coVerify(exactly = 0) { chapters.updateAllChapters(any()) }
        coVerify(exactly = 0) { episodes.updateAllEpisodes(any()) }
        coVerify(exactly = 0) { mangaDeletion.awaitAll(any(), any()) }
        coVerify(exactly = 0) { animeDeletion.awaitAll(any(), any()) }
    }
}
