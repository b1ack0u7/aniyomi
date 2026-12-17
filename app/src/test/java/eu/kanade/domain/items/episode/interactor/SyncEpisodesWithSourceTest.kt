package eu.kanade.domain.items.episode.interactor

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import eu.kanade.domain.entries.anime.interactor.UpdateAnime
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadProvider
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.ShouldUpdateDbEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.library.service.LibraryPreferences

class SyncEpisodesWithSourceTest {

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `source changes persist before updating the fetch interval`() = runTest {
        val fixture = Fixture()

        val added = fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source)

        added.single().id shouldBe 10L
        coVerifyOrder {
            fixture.repository.syncEpisodes(any(), any(), listOf(5L))
            fixture.updateEntry.awaitUpdateFetchIntervalAndLastUpdate(fixture.entry, any(), any())
        }
    }

    @Test
    fun `persistence failures propagate without advancing the fetch interval`() = runTest {
        val fixture = Fixture()
        val failure = IllegalStateException("write failed")
        coEvery { fixture.repository.syncEpisodes(any(), any(), any()) } throws failure

        val result = runCatching { fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source) }

        result.exceptionOrNull() shouldBe failure
        coVerify(exactly = 0) { fixture.updateEntry.awaitUpdateFetchIntervalAndLastUpdate(any(), any(), any()) }
    }

    @Test
    fun `persistence cancellation propagates without advancing the fetch interval`() = runTest {
        val fixture = Fixture()
        val cancellation = CancellationException("cancelled during write")
        coEvery { fixture.repository.syncEpisodes(any(), any(), any()) } throws cancellation

        val result = runCatching { fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source) }

        result.exceptionOrNull() shouldBe cancellation
        coVerify(exactly = 0) { fixture.updateEntry.awaitUpdateFetchIntervalAndLastUpdate(any(), any(), any()) }
    }

    @Test
    fun `installed integration permits local catalog retirement without resolving sync targets`() = runTest {
        val fixture = Fixture()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }

        fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source).single().id shouldBe 10L

        coVerify(exactly = 1) { fixture.repository.syncEpisodes(any(), any(), listOf(5L)) }
        coVerify(exactly = 1) { fixture.updateEntry.awaitUpdateFetchIntervalAndLastUpdate(any(), any(), any()) }
    }

    @Test
    fun `provider transition during catalog lookup cannot publish a legacy source decision`() = runTest {
        val fixture = Fixture()
        coEvery { fixture.getItems.await(1) } answers {
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            emptyList()
        }

        runCatching { fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source) }
            .isFailure shouldBe true

        coVerify(exactly = 0) { fixture.repository.syncEpisodes(any(), any(), any()) }
    }

    @Test
    fun `new source identity does not inherit projected completion under an integration`() = runTest {
        val fixture = Fixture()
        val existing = Episode.create().copy(
            id = 5,
            animeId = 1,
            url = "/old",
            name = "Episode 2",
            episodeNumber = 2.0,
            seen = true,
            bookmark = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(existing)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns false
        every { fixture.preferences.markDuplicateSeenEpisodeAsSeen().get() } returns
            setOf(LibraryPreferences.MARK_DUPLICATE_EPISODE_SEEN_NEW)
        val oldSource = SEpisode.create().apply {
            url = "/old"
            name = "Episode 2"
            episode_number = 2f
        }
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }

        val result = fixture.sync.await(listOf(fixture.remote, oldSource), fixture.entry, fixture.source)

        result.single().seen shouldBe false
        result.single().bookmark shouldBe false
        coVerify(exactly = 1) { fixture.repository.syncEpisodes(any(), emptyList(), emptyList()) }
    }

    @Test
    fun `catalog filler cannot overwrite existing personal filler under an installed integration`() = runTest {
        val fixture = Fixture()
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns true
        val metadata = SEpisode.create().apply {
            url = "/old"
            name = "Episode 1"
            fillermark = true
        }
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }

        fixture.sync.await(listOf(metadata), fixture.entry, fixture.source)

        coVerify(exactly = 1) {
            fixture.repository.syncEpisodes(
                emptyList(),
                match {
                    it.single().let { update ->
                        update.animeId == null &&
                            update.url == null &&
                            update.fillermark == null &&
                            update.seen == null &&
                            update.bookmark == null &&
                            update.lastSecondSeen == null &&
                            update.totalSeconds == null &&
                            update.version == null
                    }
                },
                emptyList(),
            )
        }
    }

    @Test
    fun `legacy catalog keeps its source filler metadata behavior`() = runTest {
        val fixture = Fixture()
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns true
        val metadata = SEpisode.create().apply {
            url = "/old"
            name = "Episode 1"
            fillermark = true
        }

        fixture.sync.await(listOf(metadata), fixture.entry, fixture.source)

        coVerify(exactly = 1) {
            fixture.repository.syncEpisodes(emptyList(), match { it.single().fillermark == true }, emptyList())
        }
    }

    @Test
    fun `retired item with a matching number cannot transfer personal state to another URL under sync`() = runTest {
        val fixture = Fixture()
        val previous = Episode.create().copy(
            id = 5,
            animeId = 1,
            url = "/old",
            name = "Episode 2",
            episodeNumber = 2.0,
            seen = true,
            bookmark = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(previous)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }

        val added = fixture.sync.await(listOf(fixture.remote), fixture.entry, fixture.source).single()

        added.seen shouldBe false
        added.bookmark shouldBe false
        coVerify(exactly = 1) { fixture.repository.syncEpisodes(any(), emptyList(), listOf(5L)) }
    }

    @Test
    fun `initial hydration of an uninitialized synced favorite writes zero fetch dates`() = runTest {
        val fixture = Fixture()
        val stub = fixture.entry.copy(favorite = true, initialized = false, dateAdded = 0L, lastUpdate = 0L)

        val added = fixture.sync.await(listOf(fixture.remote), stub, fixture.source)

        added.single().dateFetch shouldBe 0L
        coVerify(exactly = 1) {
            fixture.repository.syncEpisodes(match { it.single().dateFetch == 0L }, any(), any())
        }
    }

    @Test
    fun `subsequent refresh after hydration assigns positive fetch dates`() = runTest {
        val fixture = Fixture()
        val hydrated = fixture.entry.copy(favorite = true, initialized = true, dateAdded = 0L, lastUpdate = 1000L)

        val added = fixture.sync.await(listOf(fixture.remote), hydrated, fixture.source)

        (added.single().dateFetch > 0L) shouldBe true
    }

    @Test
    fun `explicit initial hydration flag suppresses fetch dates even after details mark initialized`() = runTest {
        val fixture = Fixture()
        val justInitialized = fixture.entry.copy(favorite = true, initialized = true, dateAdded = 0L, lastUpdate = 0L)

        val added = fixture.sync.await(
            listOf(fixture.remote),
            justInitialized,
            fixture.source,
            initialHydration = true,
        )

        added.single().dateFetch shouldBe 0L
    }

    @Test
    fun `trailing slash removal on source preserves existing episode row url and personal state`() = runTest {
        val fixture = Fixture()
        val existing = Episode.create().copy(
            id = 5,
            animeId = 1,
            url = "/anime/1/",
            name = "Episode 1",
            episodeNumber = 1.0,
            seen = true,
            bookmark = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(existing)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns true
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }
        val sourceWithoutSlash = SEpisode.create().apply {
            url = "/anime/1"
            name = "Episode 1 Updated"
            episode_number = 1f
        }

        val added = fixture.sync.await(listOf(sourceWithoutSlash), fixture.entry, fixture.source)

        added shouldBe emptyList()
        coVerify(exactly = 1) {
            fixture.repository.syncEpisodes(
                emptyList(),
                match { updates ->
                    updates.single().let { update ->
                        update.id == 5L &&
                            update.url == null &&
                            update.seen == null &&
                            update.bookmark == null &&
                            update.name == "Episode 1 Updated"
                    }
                },
                emptyList(),
            )
        }
    }

    @Test
    fun `trailing slash addition on source preserves existing episode row url and personal state`() = runTest {
        val fixture = Fixture()
        val existing = Episode.create().copy(
            id = 5,
            animeId = 1,
            url = "/anime/1",
            name = "Episode 1",
            episodeNumber = 1.0,
            seen = true,
            bookmark = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(existing)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns false
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }
        val sourceWithSlash = SEpisode.create().apply {
            url = "/anime/1/"
            name = "Episode 1"
            episode_number = 1f
        }

        val added = fixture.sync.await(listOf(sourceWithSlash), fixture.entry, fixture.source)

        added shouldBe emptyList()
        coVerify(exactly = 0) { fixture.repository.syncEpisodes(any(), any(), any()) }
    }

    @Test
    fun `source emitting both trailing slash variants matches exact row without colliding on alternate`() = runTest {
        val fixture = Fixture()
        val existing = Episode.create().copy(
            id = 5,
            animeId = 1,
            url = "/anime/1/",
            name = "Episode 1",
            episodeNumber = 1.0,
            seen = true,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(existing)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns false
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must remain local") }
        val variantWithoutSlash = SEpisode.create().apply {
            url = "/anime/1"
            name = "Episode 1 Alt"
            episode_number = 1f
        }
        val variantWithSlash = SEpisode.create().apply {
            url = "/anime/1/"
            name = "Episode 1"
            episode_number = 1f
        }

        val added = fixture.sync.await(listOf(variantWithoutSlash, variantWithSlash), fixture.entry, fixture.source)

        added.single().url shouldBe "/anime/1"
        coVerify(exactly = 1) {
            fixture.repository.syncEpisodes(
                match { it.single().url == "/anime/1" },
                emptyList(),
                emptyList(),
            )
        }
    }

    @Test
    fun `exact url match takes precedence when db already contains both trailing slash variants`() = runTest {
        val fixture = Fixture()
        val withoutSlash = Episode.create().copy(
            id = 5,
            animeId = 1,
            url = "/anime/1",
            name = "Episode 1",
            episodeNumber = 1.0,
        )
        val withSlash = Episode.create().copy(
            id = 6,
            animeId = 1,
            url = "/anime/1/",
            name = "Episode 1",
            episodeNumber = 1.0,
        )
        coEvery { fixture.getItems.await(1) } returns listOf(withoutSlash, withSlash)
        coEvery { fixture.shouldUpdate.await(any(), any()) } returns false
        val sourceWithoutSlash = SEpisode.create().apply {
            url = "/anime/1"
            name = "Episode 1"
            episode_number = 1f
        }

        val added = fixture.sync.await(listOf(sourceWithoutSlash), fixture.entry, fixture.source)

        added shouldBe emptyList()
        coVerify(exactly = 1) {
            fixture.repository.syncEpisodes(emptyList(), emptyList(), listOf(6L))
        }
    }

    private class Fixture {
        val repository = mockk<EpisodeRepository>()
        val updateEntry = mockk<UpdateAnime>(relaxed = true)
        val entry = Anime.create().copy(id = 1, title = "Entry", source = 1)
        val source = mockk<AnimeSource>()
        val remote = SEpisode.create().apply {
            url = "/new"
            name = "Episode 2"
            episode_number = 2f
        }
        val getItems = mockk<GetEpisodesByAnimeId>()
        val preferences = mockk<LibraryPreferences>(relaxed = true)
        val shouldUpdate = mockk<ShouldUpdateDbEpisode>()
        val sync = SyncEpisodesWithSource(
            downloadManager = mockk(),
            downloadProvider = mockk<AnimeDownloadProvider>(relaxed = true),
            episodeRepository = repository,
            shouldUpdateDbEpisode = shouldUpdate,
            updateAnime = updateEntry,
            getEpisodesByAnimeId = getItems,
            libraryPreferences = preferences,
        )

        init {
            every { source.id } returns 1
            coEvery { repository.isLegacyCatalogProtected(1) } returns false
            every { preferences.markDuplicateSeenEpisodeAsSeen().get() } returns emptySet()
            coEvery { getItems.await(1) } returns listOf(
                Episode.create().copy(id = 5, animeId = 1, url = "/old", name = "Episode 1", episodeNumber = 1.0),
            )
            coEvery { repository.syncEpisodes(any(), any(), any()) } answers {
                firstArg<List<Episode>>().map { it.copy(id = 10) }
            }
        }
    }
}
