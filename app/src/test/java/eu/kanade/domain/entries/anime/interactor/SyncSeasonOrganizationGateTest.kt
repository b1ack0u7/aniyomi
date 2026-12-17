package eu.kanade.domain.entries.anime.interactor

import aniyomi.domain.anime.SeasonAnime
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.SAnime
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.interactor.NetworkToLocalAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeUpdate
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.items.season.interactor.GetAnimeSeasonsByParentId
import tachiyomi.domain.items.season.interactor.ShouldUpdateDbSeason

class SyncSeasonOrganizationGateTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `active sync allows catalog season discovery for unmanaged seasons without legacy personal inheritance`() =
        runTest {
            val repository = mockk<AnimeRepository>()
            val insertion = mockk<NetworkToLocalAnime>()
            val update = mockk<UpdateAnime>()
            val getSeasons = mockk<GetAnimeSeasonsByParentId>()
            val shouldUpdate = mockk<ShouldUpdateDbSeason>()
            val source = mockk<AnimeSource> { every { id } returns 42L }
            val sync = SyncSeasonsWithSource(update, repository, insertion, shouldUpdate, getSeasons)
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("No personal enrollment from catalog") }

            val season = SAnime.create().apply {
                url = "/season-1"
                title = "Season 1"
                season_number = 1.0
            }
            val inserted = Anime.create().copy(id = 10L, source = 42L, url = "/season-1", title = "Season 1")
            coEvery { insertion.await(any()) } returns inserted
            coEvery { getSeasons.await(1L) } returns emptyList()
            coEvery { repository.getManagedSeasonLocalIds(any()) } returns emptySet()
            val updatesSlot = slot<List<AnimeUpdate>>()
            coEvery { update.awaitAll(capture(updatesSlot)) } returns true
            coEvery { update.awaitUpdateLastUpdate(1L) } returns true

            val result = sync.await(listOf(season), Anime.create().copy(id = 1L, title = "Root"), source)

            result shouldHaveSize 1
            updatesSlot.captured shouldHaveSize 1
            updatesSlot.captured.single().id shouldBe 10L
            updatesSlot.captured.single().parentId shouldBe 1L
            updatesSlot.captured.single().favorite shouldBe false
            coVerify(exactly = 0) { repository.removeParentIdByIds(any()) }
        }

    @Test
    fun `active sync preserves managed causal season links and never removes parent ids on refresh`() = runTest {
        val repository = mockk<AnimeRepository>()
        val insertion = mockk<NetworkToLocalAnime>()
        val update = mockk<UpdateAnime>()
        val getSeasons = mockk<GetAnimeSeasonsByParentId>()
        val shouldUpdate = mockk<ShouldUpdateDbSeason>()
        val source = mockk<AnimeSource> { every { id } returns 42L }
        val sync = SyncSeasonsWithSource(update, repository, insertion, shouldUpdate, getSeasons)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("No personal enrollment from catalog") }

        val managedChild = Anime.create().copy(
            id = 10L,
            source = 42L,
            url = "/season-x",
            title = "Season X",
            parentId = 20L,
            seasonNumber = 2.0,
            seasonSourceOrder = 5L,
        )
        val removedFromCatalog = Anime.create().copy(
            id = 11L,
            source = 42L,
            url = "/season-old",
            title = "Season Old",
            parentId = 1L,
        )
        val seasonX = SAnime.create().apply {
            url = "/season-x"
            title = "Season X"
            season_number = 1.0
        }
        coEvery { insertion.await(any()) } returns managedChild
        coEvery { getSeasons.await(1L) } returns listOf(
            SeasonAnime(removedFromCatalog, 0L, 0L, 0L, 0L, 0L, 0L, 0L),
        )
        coEvery { repository.getManagedSeasonLocalIds(any()) } returns setOf(10L, 11L)
        coEvery { update.awaitUpdateFetchInterval(any(), any(), any()) } returns true

        sync.await(listOf(seasonX), Anime.create().copy(id = 1L, title = "Root"), source)

        coVerify(exactly = 0) { repository.removeParentIdByIds(any()) }
        coVerify(exactly = 0) { update.awaitAll(any()) }
    }

    @Test
    fun `provider change during season sync fails closed before writing`() = runTest {
        val repository = mockk<AnimeRepository>()
        val insertion = mockk<NetworkToLocalAnime>()
        val update = mockk<UpdateAnime>()
        val getSeasons = mockk<GetAnimeSeasonsByParentId>()
        val shouldUpdate = mockk<ShouldUpdateDbSeason>()
        val source = mockk<AnimeSource> { every { id } returns 42L }
        val sync = SyncSeasonsWithSource(update, repository, insertion, shouldUpdate, getSeasons)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("provider 1") }

        val season = SAnime.create().apply {
            url = "/season-1"
            title = "Season 1"
        }
        coEvery { insertion.await(any()) } answers {
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("provider 2") }
            Anime.create().copy(id = 10L, source = 42L, url = "/season-1", title = "Season 1")
        }
        coEvery { getSeasons.await(1L) } returns emptyList()
        coEvery { repository.getManagedSeasonLocalIds(any()) } returns emptySet()

        runCatching {
            sync.await(listOf(season), Anime.create().copy(id = 1L, title = "Root"), source)
        }.isFailure shouldBe true

        coVerify(exactly = 0) { update.awaitAll(any()) }
        coVerify(exactly = 0) { repository.removeParentIdByIds(any()) }
    }
}
