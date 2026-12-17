package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import eu.kanade.domain.sync.SecondaryRouteGate
import io.kotest.assertions.throwables.shouldThrowAny
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.interactor.NetworkToLocalAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository

class SeasonCatalogueBoundaryTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `privacy ABA during catalogue lookup prevents the later insertion`() = runBlocking<Unit> {
        val repository = mockk<AnimeRepository>()
        val incoming = Anime.create().copy(source = 1, url = "/catalogue", title = "Public")
        val gate = SecondaryRouteGate({ false }, onBlocked = {})
        coEvery { repository.getAnimeByUrlAndSourceId(incoming.url, incoming.source) } coAnswers {
            ContentPrivacyBoundary.invalidate()
            ContentPrivacyBoundary.invalidate()
            null
        }
        shouldThrowAny {
            NetworkToLocalAnime(repository, mockk()).await(incoming) { gate.allow() }
        }
        coVerify(exactly = 0) { repository.insertAnime(any()) }
        coVerify(exactly = 0) { repository.insertAnime(any(), any()) }
    }

    @Test
    fun `provider generation change during lookup prevents insertion even when provider returns to null`() =
        runBlocking<Unit> {
            ContentSessions.provider = null
            val repository = mockk<AnimeRepository>()
            val incoming = Anime.create().copy(source = 1, url = "/catalogue", title = "Public")
            val gate = SecondaryRouteGate({ false }, onBlocked = {})
            coEvery { repository.getAnimeByUrlAndSourceId(incoming.url, incoming.source) } coAnswers {
                ContentSessions.provider = ContentSessions.provider
                null
            }
            shouldThrowAny {
                NetworkToLocalAnime(repository, mockk()).await(incoming) { gate.allow() }
            }
            coVerify(exactly = 0) { repository.insertAnime(any()) }
            coVerify(exactly = 0) { repository.insertAnime(any(), any()) }
        }

    @Test
    fun `stale lookup of existing catalogue does not hand off a row after privacy changes`() = runBlocking<Unit> {
        val repository = mockk<AnimeRepository>()
        val incoming = Anime.create().copy(source = 1, url = "/catalogue", title = "Public")
        val gate = SecondaryRouteGate({ false }, onBlocked = {})
        coEvery { repository.getAnimeByUrlAndSourceId(incoming.url, incoming.source) } coAnswers {
            ContentPrivacyBoundary.invalidate()
            incoming.copy(id = 42)
        }
        shouldThrowAny {
            NetworkToLocalAnime(repository, mockk()).await(incoming) { gate.allow() }
        }
        coVerify(exactly = 0) { repository.insertAnime(any(), any()) }
    }
}
