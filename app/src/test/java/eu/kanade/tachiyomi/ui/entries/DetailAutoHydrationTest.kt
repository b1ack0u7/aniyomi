package eu.kanade.tachiyomi.ui.entries

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import aniyomi.core.common.torrent.TorrentPreferences
import aniyomi.domain.anime.SeasonAnime
import aniyomi.domain.sync.causal.ContentSessions
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.entries.anime.interactor.SyncSeasonsWithSource
import eu.kanade.domain.entries.anime.interactor.UpdateAnime
import eu.kanade.domain.entries.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.domain.items.chapter.interactor.GetAvailableScanlators
import eu.kanade.domain.items.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.items.episode.interactor.SyncEpisodesWithSource
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.cache.AnimeBackgroundCache
import eu.kanade.tachiyomi.data.cache.AnimeCoverCache
import eu.kanade.tachiyomi.data.cache.MangaCoverCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreenModel
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreenModel
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnimeWithEpisodesAndSeasons
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.ObservedAnime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.model.StubMangaSource
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(InternalVoyagerApi::class)
class DetailAutoHydrationTest {
    private val previousInjekt = Injekt
    private val previousProvider = ContentSessions.provider

    @BeforeEach
    fun prepare() {
        Injekt = InjektScope(DefaultRegistrar())
        ContentSessions.provider = null
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = previousProvider
        Injekt = previousInjekt
    }

    @Test
    fun `opening an uninitialized manga stub with sparse chapters hydrates details and full chapter list`() =
        withScreenModelHarness { holder, fixture ->
            val model = fixture.manga(holder)
            withTimeout(5000) {
                model.state.first { it is MangaScreenModel.State.Success && !it.isRefreshingData }
            }

            coVerify(exactly = 1) {
                fixture.mangaSource.getMangaUpdate(any(), any(), fetchDetails = true, fetchChapters = true)
            }
            coVerify(exactly = 1) {
                fixture.updateManga.awaitUpdateFromSource(any(), any(), false, any())
            }
            coVerify(exactly = 1) {
                fixture.syncChapters.await(
                    any(),
                    any(),
                    fixture.mangaSource,
                    manualFetch = false,
                    fetchWindow = any(),
                    initialHydration = true,
                )
            }
        }

    @Test
    fun `opening an uninitialized episode anime stub with sparse episodes hydrates details and full episode list`() =
        withScreenModelHarness { holder, fixture ->
            val model = fixture.anime(holder, FetchType.Episodes)
            withTimeout(5000) {
                model.state.first { it is AnimeScreenModel.State.Success && !it.isRefreshingData }
            }

            coVerify(exactly = 1) {
                fixture.animeSource.getAnimeUpdate(any(), any(), fetchDetails = true, fetchEpisodes = true)
            }
            coVerify(exactly = 1) {
                fixture.updateAnime.awaitUpdateFromSource(any(), any(), false, any(), any())
            }
            coVerify(exactly = 1) {
                fixture.syncEpisodes.await(
                    any(),
                    any(),
                    fixture.animeSource,
                    manualFetch = false,
                    fetchWindow = any(),
                    initialHydration = true,
                )
            }
        }

    @Test
    fun `opening an uninitialized season anime stub with sparse seasons fetches details before seasons`() =
        withScreenModelHarness { holder, fixture ->
            val order = mutableListOf<String>()
            val seasonsDone = CompletableDeferred<Unit>()
            coEvery {
                fixture.animeSource.getAnimeUpdate(any(), any(), fetchDetails = true, fetchEpisodes = false)
            } coAnswers {
                order += "details"
                SAnimeUpdate(SAnime.create().apply { description = "Hydrated" }, emptyList())
            }
            coEvery { fixture.animeSource.getSeasonList(any()) } coAnswers {
                order += "seasons"
                listOf(SAnime.create().apply { url = "/season-1" })
            }
            coEvery { fixture.syncSeasons.await(any(), any(), any(), any(), any()) } coAnswers {
                seasonsDone.complete(Unit)
                emptyList()
            }

            val model = fixture.anime(holder, FetchType.Seasons)
            withTimeout(5000) {
                seasonsDone.await()
                model.state.first { it is AnimeScreenModel.State.Success && !it.isRefreshingData }
            }

            order shouldBe listOf("details", "seasons")
            coVerify(exactly = 1) {
                fixture.updateAnime.awaitUpdateFromSource(any(), any(), false, any(), any())
            }
            coVerify(exactly = 1) {
                fixture.syncSeasons.await(any(), any(), fixture.animeSource, any(), any())
            }
        }

    private fun withScreenModelHarness(block: suspend (String, Fixture) -> Unit) = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val holder = "DetailAutoHydration-${UUID.randomUUID()}"
        var fixtureToClose: Fixture? = null
        try {
            val fixture = withContext(Dispatchers.Main) { Fixture() }
            fixtureToClose = fixture
            block(holder, fixture)
        } finally {
            try {
                withContext(NonCancellable) {
                    withContext(Dispatchers.Main) { fixtureToClose?.close() }
                    try {
                        disposeAndJoinScreenModels(holder)
                    } finally {
                        fixtureToClose?.awaitClosed()
                    }
                }
            } finally {
                Dispatchers.resetMain()
                mainDispatcher.close()
                check(mainExecutor.awaitTermination(5, TimeUnit.SECONDS)) { "Test main thread did not stop" }
            }
        }
    }

    private class Fixture {
        private val modelJobs = mutableListOf<Job>()
        private val context = mockk<Context>(relaxed = true)
        private val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply {
                currentState = Lifecycle.State.STARTED
            }
        }
        private val lifecycle get() = owner.lifecycle
        private val preferences = object : PreferenceStore by InMemoryPreferenceStore() {
            override fun getStringSet(key: String, defaultValue: Set<String>) =
                InMemoryPreference(key, null, defaultValue)
        }
        private val downloadChanges = MutableSharedFlow<Unit>()
        private val trackers = mockk<TrackerManager>().also {
            every { it.loggedInTrackersFlow() } returns emptyFlow()
        }

        val mangaSource = mockk<MangaSource>()
        val animeSource = mockk<AnimeSource>()
        val updateManga = mockk<UpdateManga>()
        val syncChapters = mockk<SyncChaptersWithSource>()
        val updateAnime = mockk<UpdateAnime>()
        val syncEpisodes = mockk<SyncEpisodesWithSource>()
        val syncSeasons = mockk<SyncSeasonsWithSource>()

        init {
            Injekt.addSingleton(BasePreferences(context, preferences))
            Injekt.addSingleton(mockk<MangaCoverCache>(relaxed = true))
            Injekt.addSingleton(mockk<AnimeCoverCache>(relaxed = true))
            Injekt.addSingleton(mockk<AnimeBackgroundCache>(relaxed = true))
        }

        fun close() {
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        }

        suspend fun awaitClosed() {
            modelJobs.forEach { it.cancelAndJoin() }
            check(modelJobs.all { it.isCompleted }) { "Detail model scope did not stop" }
        }

        fun manga(holder: String): MangaScreenModel {
            val stub = Manga.create().copy(
                id = 10,
                source = 1,
                url = "/stub",
                title = "Synced Manga",
                favorite = true,
                initialized = false,
                dateAdded = 0L,
                lastUpdate = 0L,
            )
            val sparseChapter = Chapter.create().copy(
                id = 20,
                mangaId = 10,
                url = "/ch-1",
                name = "Chapter 1",
                read = true,
                dateFetch = 0L,
            )
            every { mangaSource.id } returns 1L
            coEvery {
                mangaSource.getMangaUpdate(any(), any(), fetchDetails = true, fetchChapters = true)
            } returns SMangaUpdate(
                SManga.create().apply { description = "Hydrated" },
                listOf(
                    SChapter.create().apply {
                        url = "/ch-2"
                        name = "Chapter 2"
                    },
                ),
            )
            coEvery { updateManga.awaitUpdateFromSource(any(), any(), any(), any()) } returns true
            coEvery { syncChapters.await(any(), any(), any(), any(), any(), any()) } returns emptyList()

            val rows = mockk<GetMangaWithChapters>()
            coEvery { rows.awaitManga(10) } returns stub
            coEvery { rows.awaitChapters(10, any()) } returns listOf(sparseChapter)
            coEvery { rows.subscribe(10, any()) } returns MutableStateFlow(stub to listOf(sparseChapter))

            val privacy = mockk<GetMangaIncognitoState>()
            every { privacy.await(any()) } returns false
            every { privacy.subscribe(any()) } returns emptyFlow()

            val sources = object : MangaSourceManager {
                override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
                override val catalogueSources: Flow<List<CatalogueSource>> = emptyFlow()
                override fun get(sourceKey: Long): MangaSource? = mangaSource.takeIf { sourceKey == 1L }
                override fun getOrStub(sourceKey: Long): MangaSource = mangaSource
                override fun getOnlineSources(): List<HttpSource> = emptyList()
                override fun getCatalogueSources(): List<CatalogueSource> = emptyList()
                override fun getStubSources(): List<StubMangaSource> = emptyList()
            }

            val cache = mockk<MangaDownloadCache>()
            every { cache.changes } returns downloadChanges
            val downloads = mockk<MangaDownloadManager>()
            every { downloads.statusFlow() } returns emptyFlow()
            every { downloads.progressFlow() } returns emptyFlow()
            every { downloads.queueState } returns MutableStateFlow(emptyList())
            every { downloads.getQueuedDownloadsByChapterId() } returns emptyMap()
            every { downloads.getDownloadedChapterIds(any(), any()) } returns emptySet()

            val scanlators = mockk<GetAvailableScanlators>()
            every { scanlators.subscribe(10) } returns emptyFlow()
            coEvery { scanlators.await(10) } returns emptySet()
            val excluded = mockk<GetExcludedScanlators>()
            every { excluded.subscribe(10) } returns emptyFlow()
            coEvery { excluded.await(10) } returns emptySet()

            val requests = mockk<SourceRequestCoordinator>()
            every { requests.mangaRestriction(1) } returns null
            every { requests.observeMangaRestriction(1) } returns emptyFlow()
            coEvery {
                requests.withRequest<SMangaUpdate>(LibraryUpdateType.MANGA, 1L, any())
            } coAnswers { arg<suspend () -> SMangaUpdate>(2)() }

            val tracks = mockk<GetMangaTracks>()
            every { tracks.subscribe(10) } returns emptyFlow()

            return ScreenModelStore.getOrPut<MangaScreenModel>(holder, "manga") {
                MangaScreenModel(
                    context,
                    lifecycle,
                    10,
                    false,
                    libraryPreferences = LibraryPreferences(preferences),
                    trackPreferences = TrackPreferences(preferences),
                    readerPreferences = ReaderPreferences(preferences),
                    trackerManager = trackers,
                    trackChapter = mockk(),
                    downloadManager = downloads,
                    downloadCache = cache,
                    getMangaAndChapters = rows,
                    getDuplicateLibraryManga = mockk(),
                    getAvailableScanlators = scanlators,
                    getExcludedScanlators = excluded,
                    setExcludedScanlators = mockk(),
                    setMangaChapterFlags = mockk(),
                    setMangaDefaultChapterFlags = mockk(),
                    setReadStatus = mockk(),
                    updateChapter = mockk(),
                    updateManga = updateManga,
                    syncChaptersWithSource = syncChapters,
                    getCategories = mockk(),
                    getTracks = tracks,
                    addTracks = mockk(),
                    setMangaCategories = mockk(),
                    mangaRepository = mockk(),
                    filterChaptersForDownload = mockk(),
                    sourcePreferences = mockk(),
                    suggestionCoordinator = mockk(),
                    searchFallbackEngine = mockk(),
                    sourceRequests = requests,
                    getIncognitoState = privacy,
                    sourceManager = sources,
                )
            }.also { modelJobs += requireNotNull(it.screenModelScope.coroutineContext[Job]) }
        }

        fun anime(holder: String, fetchType: FetchType): AnimeScreenModel {
            val stub = Anime.create().copy(
                id = 10,
                source = 1,
                url = "/stub",
                title = "Synced Anime",
                favorite = true,
                initialized = false,
                dateAdded = 0L,
                lastUpdate = 0L,
                fetchType = fetchType,
            )
            val sparseEpisodes = if (fetchType == FetchType.Episodes) {
                listOf(
                    Episode.create().copy(
                        id = 20,
                        animeId = 10,
                        url = "/ep-1",
                        name = "Episode 1",
                        seen = true,
                        dateFetch = 0L,
                    ),
                )
            } else {
                emptyList()
            }
            val sparseSeasons = if (fetchType == FetchType.Seasons) {
                listOf(
                    SeasonAnime(
                        anime = Anime.create().copy(id = 30, source = 1, url = "/s1", parentId = 10),
                        totalCount = 1,
                        seenCount = 1,
                        bookmarkCount = 0,
                        fillermarkCount = 0,
                        latestUpload = 0,
                        fetchedAt = 0,
                        lastSeen = 0,
                    ),
                )
            } else {
                emptyList()
            }
            every { animeSource.id } returns 1L
            every { animeSource.lang } returns "en"
            if (fetchType == FetchType.Episodes) {
                coEvery {
                    animeSource.getAnimeUpdate(any(), any(), fetchDetails = true, fetchEpisodes = true)
                } returns SAnimeUpdate(
                    SAnime.create().apply { description = "Hydrated" },
                    listOf(
                        SEpisode.create().apply {
                            url = "/ep-2"
                            name = "Episode 2"
                        },
                    ),
                )
            }
            coEvery { updateAnime.awaitUpdateFromSource(any(), any(), any(), any(), any()) } returns true
            coEvery { syncEpisodes.await(any(), any(), any(), any(), any(), any()) } returns emptyList()

            val animeRows = MutableStateFlow(Triple(ObservedAnime(stub, 1), sparseEpisodes, sparseSeasons))
            val repository = mockk<AnimeRepository>()
            coEvery { repository.getObservedAnimeById(10) } answers { animeRows.value.first }
            coEvery { repository.getAnimeById(10) } answers { animeRows.value.first.anime }

            val rows = mockk<GetAnimeWithEpisodesAndSeasons>()
            coEvery { rows.awaitEpisodes(10) } answers { animeRows.value.second }
            coEvery { rows.awaitSeasons(10) } answers { animeRows.value.third }
            coEvery { rows.subscribe(10) } returns animeRows

            val getEpisodes = mockk<GetEpisodesByAnimeId>()
            coEvery { getEpisodes.await(10) } answers { animeRows.value.second }

            val privacy = mockk<GetAnimeIncognitoState>()
            every { privacy.await(any()) } returns false
            every { privacy.subscribe(any()) } returns emptyFlow()
            every { privacy.sourceOwnershipChanges } returns emptyFlow()

            val sources = object : AnimeSourceManager {
                override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
                override val catalogueSources: Flow<List<AnimeCatalogueSource>> = emptyFlow()
                override fun get(sourceKey: Long): AnimeSource? = animeSource.takeIf { sourceKey == 1L }
                override fun getOrStub(sourceKey: Long): AnimeSource = animeSource
                override fun getOnlineSources(): List<AnimeHttpSource> = emptyList()
                override fun getCatalogueSources(): List<AnimeCatalogueSource> = emptyList()
                override fun getStubSources(): List<StubAnimeSource> = emptyList()
            }

            val cache = mockk<AnimeDownloadCache>()
            every { cache.changes } returns downloadChanges
            val downloads = mockk<AnimeDownloadManager>()
            every { downloads.statusFlow() } returns emptyFlow()
            every { downloads.progressFlow() } returns emptyFlow()
            every { downloads.queueState } returns MutableStateFlow(emptyList())
            every { downloads.getQueuedDownloadsByEpisodeId() } returns emptyMap()
            every { downloads.getDownloadedEpisodeIds(any(), any()) } returns emptySet()
            every { downloads.getDownloadCount(any()) } returns 0

            val torrentPreferences = mockk<TorrentPreferences>()
            every { torrentPreferences.torrServerEnable().get() } returns false

            val tracks = mockk<GetAnimeTracks>()
            every { tracks.subscribe(10) } returns emptyFlow()

            return ScreenModelStore.getOrPut<AnimeScreenModel>(holder, "anime-$fetchType") {
                AnimeScreenModel(
                    context,
                    lifecycle,
                    10,
                    false,
                    downloadPreferences = DownloadPreferences(preferences),
                    libraryPreferences = LibraryPreferences(preferences),
                    trackPreferences = TrackPreferences(preferences),
                    playerPreferences = PlayerPreferences(preferences),
                    gesturePreferences = mockk(),
                    torrentPreferences = torrentPreferences,
                    trackerManager = trackers,
                    trackEpisode = mockk(),
                    sourceManager = sources,
                    downloadManager = downloads,
                    downloadCache = cache,
                    getAnimeAndEpisodesAndSeasons = rows,
                    getDuplicateLibraryAnime = mockk(),
                    setAnimeEpisodeFlags = mockk(),
                    setAnimeDefaultEpisodeFlags = mockk(),
                    setSeenStatus = mockk(),
                    updateEpisode = mockk(),
                    updateAnime = updateAnime,
                    syncEpisodesWithSource = syncEpisodes,
                    syncSeasonsWithSource = syncSeasons,
                    getCategories = mockk(),
                    getTracks = tracks,
                    addTracks = mockk(),
                    setAnimeCategories = mockk(),
                    animeRepository = repository,
                    getEpisodesByAnimeId = getEpisodes,
                    filterEpisodesForDownload = mockk(),
                    torrentServerUtils = mockk(),
                    sourcePreferences = mockk(),
                    getIncognitoState = privacy,
                    suggestionCoordinator = mockk(),
                    searchFallbackEngine = mockk(),
                    setAnimeViewerFlags = mockk(),
                )
            }.also { modelJobs += requireNotNull(it.screenModelScope.coroutineContext[Job]) }
        }
    }
}
