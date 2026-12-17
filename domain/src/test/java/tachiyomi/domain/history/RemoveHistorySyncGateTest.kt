package tachiyomi.domain.history

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.history.anime.interactor.RemoveAnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryWithRelations
import tachiyomi.domain.history.anime.repository.AnimeHistoryRepository
import tachiyomi.domain.history.manga.interactor.RemoveMangaHistory
import tachiyomi.domain.history.manga.model.MangaHistoryWithRelations
import tachiyomi.domain.history.manga.repository.MangaHistoryRepository

class RemoveHistorySyncGateTest {
    private val manga = mockk<MangaHistoryRepository>()
    private val anime = mockk<AnimeHistoryRepository>()

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    private fun installPendingScope() {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
    }

    @Test
    fun `manga global deletion cannot bypass pending barriers`() = runBlocking<Unit> {
        installPendingScope()
        shouldThrow<IllegalStateException> { RemoveMangaHistory(manga).awaitAll() }
        confirmVerified(manga)
    }

    @Test
    fun `anime global deletion cannot bypass pending barriers`() = runBlocking<Unit> {
        installPendingScope()
        shouldThrow<IllegalStateException> { RemoveAnimeHistory(anime).awaitAll() }
        confirmVerified(anime)
    }

    @Test
    fun `manga item deletion cannot be a checkpoint fallback`() = runBlocking<Unit> {
        installPendingScope()
        shouldThrow<IllegalStateException> {
            RemoveMangaHistory(manga).await(
                mockk<MangaHistoryWithRelations> {
                    every { mangaId } returns 7L
                    every { chapterId } returns 8L
                    every { identity } returns null
                },
            )
        }
        confirmVerified(manga)
    }

    @Test
    fun `anime item deletion cannot be a checkpoint fallback`() = runBlocking<Unit> {
        installPendingScope()
        shouldThrow<IllegalStateException> {
            RemoveAnimeHistory(anime).await(
                mockk<AnimeHistoryWithRelations> {
                    every { animeId } returns 7L
                    every { episodeId } returns 8L
                    every { identity } returns null
                },
            )
        }
        confirmVerified(anime)
    }

    @Test
    fun `manga parent reset and migration deletion both require sync barrier context`() = runBlocking<Unit> {
        installPendingScope()
        val remove = RemoveMangaHistory(manga)
        shouldThrow<IllegalStateException> { remove.await(7) }
        shouldThrow<IllegalStateException> { remove.awaitDelete(7) }
        confirmVerified(manga)
    }

    @Test
    fun `anime parent reset and migration deletion both require sync barrier context`() = runBlocking<Unit> {
        installPendingScope()
        val remove = RemoveAnimeHistory(anime)
        shouldThrow<IllegalStateException> { remove.await(7) }
        shouldThrow<IllegalStateException> { remove.awaitDelete(7) }
        confirmVerified(anime)
    }

    @Test
    fun `public legacy manga history deletion preserves repository result`() = runBlocking<Unit> {
        coEvery { manga.clearLegacyHistory(null, null, null, true, null, any()) } returns true
        RemoveMangaHistory(manga).awaitAll() shouldBe true
        coVerify(exactly = 1) { manga.clearLegacyHistory(null, null, null, true, null, any()) }
        confirmVerified(manga)
    }

    @Test
    fun `public legacy anime history deletion preserves repository result`() = runBlocking<Unit> {
        coEvery { anime.clearLegacyHistory(null, null, null, true, null, any()) } returns false
        RemoveAnimeHistory(anime).awaitAll() shouldBe false
        coVerify(exactly = 1) { anime.clearLegacyHistory(null, null, null, true, null, any()) }
        confirmVerified(anime)
    }
}
