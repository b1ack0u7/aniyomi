package eu.kanade.domain.items.episode.interactor

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import eu.kanade.domain.download.anime.interactor.DeleteEpisodeDownload
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.repository.EpisodeRepository

class SetSeenStatusPrivacyTest {
    private val preferences = mockk<DownloadPreferences>()
    private val deletion = mockk<DeleteEpisodeDownload>(relaxed = true)
    private val animeRepository = mockk<AnimeRepository>()
    private val episodes = mockk<EpisodeRepository>(relaxed = true)
    private val privacy = mockk<GetAnimeIncognitoState>()
    private val anime = Anime.create().copy(id = 7, source = 123)
    private val episode = Episode.create().copy(id = 8, animeId = 7, lastSecondSeen = 9000)
    private val interactor = SetSeenStatus(preferences, deletion, animeRepository, episodes, privacy)

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `private mark with configured deletion cannot touch repository or download queue`() = runTest {
        coEvery { animeRepository.getAnimeById(7) } returns anime
        every { privacy.await(123) } returns true
        every { preferences.removeAfterMarkedAsRead().get() } returns true
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("private target leaked to provider") }
        interactor.await(true, episode) shouldBe SetSeenStatus.Result.Success
        coVerify(exactly = 0) { episodes.updateAllEpisodes(any()) }
        coVerify(exactly = 0) { deletion.awaitAll(any(), any()) }
    }

    @Test
    fun `public unmark without scope retains legacy reset and does not delete files`() = runTest {
        coEvery { animeRepository.getAnimeById(7) } returns anime
        every { privacy.await(123) } returns false
        interactor.await(false, episode.copy(seen = true)) shouldBe SetSeenStatus.Result.Success
        coVerify(exactly = 1) {
            episodes.updateAllEpisodes(listOf(EpisodeUpdate(id = 8, seen = false, lastSecondSeen = 0)))
        }
        coVerify(exactly = 0) { deletion.awaitAll(any(), any()) }
    }

    @Test
    fun `private origin remains private when global preference changes during the action`() = runTest {
        coEvery { animeRepository.getAnimeById(7) } returns anime
        every { privacy.await(123) } returnsMany listOf(true, false)
        every { preferences.removeAfterMarkedAsRead().get() } returns true
        interactor.await(true, episode) shouldBe SetSeenStatus.Result.Success
        coVerify(exactly = 0) { episodes.updateAllEpisodes(any()) }
        coVerify(exactly = 0) { deletion.awaitAll(any(), any()) }
    }
}
