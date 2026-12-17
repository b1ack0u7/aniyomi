package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import eu.kanade.domain.entries.anime.interactor.SetAnimeViewerFlags
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository

class AiringDispatchBoundaryTest {
    @Test
    fun `invalidation after flag computation rejects the write before repository handoff`() = runBlocking<Unit> {
        val repository = mockk<AnimeRepository>()
        val anime = Anime.create().copy(id = 7, source = 1, url = "/anime")
        coEvery { repository.getAnimeById(7) } returns anime
        var validations = 0
        SetAnimeViewerFlags(repository).awaitSetNextEpisodeAiring(7, 2 to 120L, anime) {
            ++validations < 3
        } shouldBe false
        validations shouldBe 3
        coVerify(exactly = 0) { repository.updateAnime(any()) }
    }

    @Test
    fun `an already handed off public commit is preserved while later callbacks stay closed`() = runBlocking<Unit> {
        val repository = mockk<AnimeRepository>()
        val anime = Anime.create().copy(id = 7, source = 1, url = "/anime")
        coEvery { repository.getAnimeById(7) } returns anime
        coEvery { repository.updateAnime(any()) } coAnswers {
            ContentPrivacyBoundary.change { Unit }
            true
        }
        SetAnimeViewerFlags(repository).awaitSetNextEpisodeAiring(7, 2 to 120L, anime) shouldBe false
        coVerify(exactly = 1) { repository.updateAnime(any()) }
    }
}
