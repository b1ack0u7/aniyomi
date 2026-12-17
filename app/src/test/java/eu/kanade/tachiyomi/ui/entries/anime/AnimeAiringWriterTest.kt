package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import eu.kanade.domain.entries.anime.interactor.SetAnimeViewerFlags
import eu.kanade.domain.sync.SecondaryRouteGate
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository

class AnimeAiringWriterTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @Test
    fun `actual airing writer cannot update after privacy ABA inside its additional repository read`() =
        runBlocking<Unit> {
            val repository = mockk<AnimeRepository>(relaxed = true)
            val anime = Anime.create().copy(id = 7, source = 1, url = "/anime")
            var reads = 0
            coEvery { repository.getAnimeById(7) } coAnswers {
                if (++reads == 2) ContentPrivacyBoundary.change { Unit }
                anime
            }
            val flags = SetAnimeViewerFlags(repository)
            val adapter = AnimeAiringMetadata(
                gate = SecondaryRouteGate({ false }, allowScoped = true, onBlocked = {}),
                isPrivate = { false },
                read = repository::getAnimeById,
                load = { _, _, _ -> 2 to 120L },
                write = { expected, airing, current ->
                    flags.awaitSetNextEpisodeAiring(expected.id, airing, expected, current)
                },
            )
            adapter.update(anime, emptyList(), manual = true)
            reads shouldBe 2
            coVerify(exactly = 0) { repository.updateAnime(any()) }
        }

    @Test
    fun `actual airing writer cannot update a replacement identity read after outer adapter validation`() =
        runBlocking<Unit> {
            val repository = mockk<AnimeRepository>(relaxed = true)
            val anime = Anime.create().copy(id = 7, source = 1, url = "/anime")
            var reads = 0
            var replacement = true
            coEvery { repository.getAnimeById(7) } coAnswers {
                if (++reads == 1 || !replacement) anime else anime.copy(url = "/replacement", source = 2)
            }
            val flags = SetAnimeViewerFlags(repository)
            val adapter = AnimeAiringMetadata(
                gate = SecondaryRouteGate({ false }, allowScoped = true, onBlocked = {}),
                isPrivate = { false },
                read = repository::getAnimeById,
                load = { _, _, _ -> 2 to 120L },
                write = { expected, airing, current ->
                    flags.awaitSetNextEpisodeAiring(expected.id, airing, expected, current)
                },
            )
            adapter.update(anime, emptyList(), manual = true)
            reads shouldBe 2
            replacement = false
            adapter.update(anime, emptyList(), manual = true)
            reads shouldBe 2
            coVerify(exactly = 0) { repository.updateAnime(any()) }
        }
}
