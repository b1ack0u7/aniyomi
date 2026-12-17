package eu.kanade.tachiyomi.data.library

import android.content.Context
import androidx.work.NetworkType
import aniyomi.domain.anime.SeasonAnime
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mihon.core.database.DatabaseInitializer
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.interactor.GetLibraryAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.interactor.GetLibraryManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.season.interactor.GetAnimeSeasonsByParentId
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.library.manga.LibraryManga
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_CHARGING
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_NETWORK_NOT_METERED
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.model.StubMangaSource
import tachiyomi.domain.source.manga.service.MangaSourceManager

class SyncCatalogHydrationTest {

    @Test
    fun `selectHydrationBatch filters eligible entries, round-robins sources, and flags remaining`() {
        val candidates = listOf(
            Candidate(1, source = 10, title = "A1", eligible = true),
            Candidate(2, source = 10, title = "A2", eligible = true),
            Candidate(3, source = 10, title = "A3", eligible = true),
            Candidate(4, source = 20, title = "B1", eligible = true),
            Candidate(5, source = 20, title = "B2", eligible = false),
            Candidate(6, source = 30, title = "C1", eligible = true),
        )

        val selection = selectHydrationBatch(
            candidates = candidates,
            limit = 4,
            idOf = { it.id },
            sourceIdOf = { it.source },
            titleOf = { it.title },
            isEligible = { it.eligible },
        )

        selection.batch.map { it.id } shouldBe listOf(1L, 4L, 6L, 2L)
        selection.hasMore shouldBe true

        val all = selectHydrationBatch(
            candidates = candidates,
            limit = 10,
            idOf = { it.id },
            sourceIdOf = { it.source },
            titleOf = { it.title },
            isEligible = { it.eligible },
        )
        all.batch.map { it.id } shouldBe listOf(1L, 4L, 6L, 2L, 3L)
        all.hasMore shouldBe false
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `observer coalesces rapid extension installs into one hydration run per stack`() = runTest {
        val dbInit = mockk<DatabaseInitializer>()
        coEvery { dbInit.awaitReadyOrFailure() } returns true

        val mangaSourcesFlow = MutableStateFlow<List<CatalogueSource>>(emptyList())
        val animeSourcesFlow = MutableStateFlow<List<AnimeCatalogueSource>>(emptyList())
        val materializations = MutableSharedFlow<Stack>(extraBufferCapacity = 4)

        val source1 = mockk<CatalogueSource> { every { id } returns 101L }
        val source2 = mockk<CatalogueSource> { every { id } returns 102L }
        val animeSource1 = mockk<AnimeCatalogueSource> { every { id } returns 201L }

        val mangaSourceManager = object : MangaSourceManager {
            override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
            override val catalogueSources: Flow<List<CatalogueSource>> = mangaSourcesFlow
            override fun get(sourceKey: Long): MangaSource? = when (sourceKey) {
                101L -> source1
                102L -> source2
                else -> null
            }
            override fun getOrStub(sourceKey: Long): MangaSource = get(sourceKey) ?: StubMangaSource.from(source1)
            override fun getOnlineSources(): List<HttpSource> = emptyList()
            override fun getCatalogueSources(): List<CatalogueSource> = mangaSourcesFlow.value
            override fun getStubSources(): List<StubMangaSource> = emptyList()
        }

        val animeSourceManager = object : AnimeSourceManager {
            override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
            override val catalogueSources: Flow<List<AnimeCatalogueSource>> = animeSourcesFlow
            override fun get(sourceKey: Long): AnimeSource? = if (sourceKey == 201L) animeSource1 else null
            override fun getOrStub(sourceKey: Long): AnimeSource = get(sourceKey) ?: StubAnimeSource.from(animeSource1)
            override fun getOnlineSources(): List<AnimeHttpSource> = emptyList()
            override fun getCatalogueSources(): List<AnimeCatalogueSource> = animeSourcesFlow.value
            override fun getStubSources(): List<StubAnimeSource> = emptyList()
        }

        val uninitializedManga = LibraryManga(
            manga = Manga.create().copy(
                id = 1L,
                source = 102L,
                favorite = true,
                initialized = false,
                dateAdded = 0L,
                lastUpdate = 0L,
            ),
            categories = listOf(1L),
            totalChapters = 0L,
            readCount = 0L,
            bookmarkCount = 0L,
            latestUpload = 0L,
            chapterFetchedAt = 0L,
            lastRead = 0L,
        )
        val stubOnlyManga = uninitializedManga.copy(
            manga = uninitializedManga.manga.copy(id = 2L, source = 999L),
        )
        val getLibraryManga = mockk<GetLibraryManga>()
        coEvery { getLibraryManga.await() } returns listOf(uninitializedManga, stubOnlyManga)

        val seasonParent = LibraryAnime(
            anime = Anime.create().copy(
                id = 10L,
                source = 201L,
                favorite = true,
                initialized = true,
                fetchType = FetchType.Seasons,
            ),
            categories = listOf(1L),
            totalCount = 0L,
            seenCount = 0L,
            bookmarkCount = 0L,
            fillermarkCount = 0L,
            latestUpload = 0L,
            episodeFetchedAt = 0L,
            lastSeen = 0L,
        )
        val uninitializedChildSeason = SeasonAnime(
            anime = Anime.create().copy(
                id = 11L,
                source = 201L,
                parentId = 10L,
                favorite = false,
                initialized = false,
                dateAdded = 0L,
                lastUpdate = 0L,
                fetchType = FetchType.Episodes,
            ),
            totalCount = 0L,
            seenCount = 0L,
            bookmarkCount = 0L,
            fillermarkCount = 0L,
            latestUpload = 0L,
            fetchedAt = 0L,
            lastSeen = 0L,
        )
        val getLibraryAnime = mockk<GetLibraryAnime>()
        coEvery { getLibraryAnime.await() } returns listOf(seasonParent)
        val getSeasons = mockk<GetAnimeSeasonsByParentId>()
        coEvery { getSeasons.await(10L) } returns listOf(uninitializedChildSeason)

        var mangaEnqueued = 0
        var animeEnqueued = 0
        val observer = SyncCatalogHydrationObserver(
            context = mockk<Context>(relaxed = true),
            databaseInitializer = dbInit,
            mangaSourceManager = mangaSourceManager,
            animeSourceManager = animeSourceManager,
            getLibraryManga = getLibraryManga,
            getLibraryAnime = getLibraryAnime,
            getAnimeSeasonsByParentId = getSeasons,
            remoteMaterializations = materializations,
            enqueueManga = { mangaEnqueued++ },
            enqueueAnime = { animeEnqueued++ },
            isMangaIncognito = { false },
            isAnimeIncognito = { false },
            sourceDebounceMs = 300L,
            syncDebounceMs = 200L,
        )

        observer.start(backgroundScope)
        runCurrent()

        // Rapid burst of installs coalesces into a single manga hydration enqueue.
        mangaSourcesFlow.value = listOf(source1)
        advanceTimeBy(100L)
        mangaSourcesFlow.value = listOf(source1, source2)
        advanceTimeBy(400L)
        runCurrent()

        mangaEnqueued shouldBe 1
        animeEnqueued shouldBe 0

        // Post-sync materialization triggers Anime hydration including uninitialized child seasons.
        materializations.tryEmit(Stack.ANIME)
        advanceTimeBy(300L)
        runCurrent()

        animeEnqueued shouldBe 1
    }

    @Test
    fun `hydration constraints strip charging while preserving network and battery protections`() {
        val constraints = hydrationLibraryUpdateConstraints(
            setOf(DEVICE_CHARGING, DEVICE_NETWORK_NOT_METERED),
        )

        constraints.requiresCharging() shouldBe false
        constraints.requiredNetworkType shouldBe NetworkType.UNMETERED
        constraints.requiresBatteryNotLow() shouldBe true
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `observer skips hydration enqueue when WorkManager hydration work is already active`() = runTest {
        val dbInit = mockk<DatabaseInitializer>()
        coEvery { dbInit.awaitReadyOrFailure() } returns true
        val materializations = MutableSharedFlow<Stack>(extraBufferCapacity = 4)
        val mangaSourceManager = object : MangaSourceManager {
            override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
            override val catalogueSources: Flow<List<CatalogueSource>> = MutableStateFlow(emptyList())
            override fun get(sourceKey: Long): MangaSource? = null
            override fun getOrStub(sourceKey: Long): MangaSource = error("unused")
            override fun getOnlineSources(): List<HttpSource> = emptyList()
            override fun getCatalogueSources(): List<CatalogueSource> = emptyList()
            override fun getStubSources(): List<StubMangaSource> = emptyList()
        }
        val animeSourceManager = object : AnimeSourceManager {
            override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
            override val catalogueSources: Flow<List<AnimeCatalogueSource>> = MutableStateFlow(emptyList())
            override fun get(sourceKey: Long): AnimeSource? = null
            override fun getOrStub(sourceKey: Long): AnimeSource = error("unused")
            override fun getOnlineSources(): List<AnimeHttpSource> = emptyList()
            override fun getCatalogueSources(): List<AnimeCatalogueSource> = emptyList()
            override fun getStubSources(): List<StubAnimeSource> = emptyList()
        }
        val getLibraryManga = mockk<GetLibraryManga>()
        val getLibraryAnime = mockk<GetLibraryAnime>()
        val getSeasons = mockk<GetAnimeSeasonsByParentId>()
        var mangaEnqueued = 0
        var animeEnqueued = 0

        val observer = SyncCatalogHydrationObserver(
            context = mockk<Context>(relaxed = true),
            databaseInitializer = dbInit,
            mangaSourceManager = mangaSourceManager,
            animeSourceManager = animeSourceManager,
            getLibraryManga = getLibraryManga,
            getLibraryAnime = getLibraryAnime,
            getAnimeSeasonsByParentId = getSeasons,
            remoteMaterializations = materializations,
            enqueueManga = { mangaEnqueued++ },
            enqueueAnime = { animeEnqueued++ },
            isHydrationActive = { true },
            isMangaIncognito = { false },
            isAnimeIncognito = { false },
            sourceDebounceMs = 100L,
            syncDebounceMs = 100L,
        )

        observer.start(backgroundScope)
        runCurrent()

        materializations.tryEmit(Stack.MANGA)
        materializations.tryEmit(Stack.ANIME)
        advanceTimeBy(300L)
        runCurrent()

        mangaEnqueued shouldBe 0
        animeEnqueued shouldBe 0
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `observer excludes incognito manga and anime sources from background hydration`() = runTest {
        val dbInit = mockk<DatabaseInitializer>()
        coEvery { dbInit.awaitReadyOrFailure() } returns true

        val mangaSource = mockk<CatalogueSource> { every { id } returns 101L }
        val animeSource = mockk<AnimeCatalogueSource> { every { id } returns 201L }
        val mangaSourcesFlow = MutableStateFlow(listOf(mangaSource))
        val animeSourcesFlow = MutableStateFlow(listOf(animeSource))
        val materializations = MutableSharedFlow<Stack>(extraBufferCapacity = 4)

        val mangaSourceManager = object : MangaSourceManager {
            override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
            override val catalogueSources: Flow<List<CatalogueSource>> = mangaSourcesFlow
            override fun get(sourceKey: Long): MangaSource? = if (sourceKey == 101L) mangaSource else null
            override fun getOrStub(sourceKey: Long): MangaSource = mangaSource
            override fun getOnlineSources(): List<HttpSource> = emptyList()
            override fun getCatalogueSources(): List<CatalogueSource> = mangaSourcesFlow.value
            override fun getStubSources(): List<StubMangaSource> = emptyList()
        }
        val animeSourceManager = object : AnimeSourceManager {
            override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
            override val catalogueSources: Flow<List<AnimeCatalogueSource>> = animeSourcesFlow
            override fun get(sourceKey: Long): AnimeSource? = if (sourceKey == 201L) animeSource else null
            override fun getOrStub(sourceKey: Long): AnimeSource = animeSource
            override fun getOnlineSources(): List<AnimeHttpSource> = emptyList()
            override fun getCatalogueSources(): List<AnimeCatalogueSource> = animeSourcesFlow.value
            override fun getStubSources(): List<StubAnimeSource> = emptyList()
        }

        val incognitoManga = LibraryManga(
            manga = Manga.create().copy(id = 1L, source = 101L, favorite = true, initialized = false),
            categories = listOf(1L),
            totalChapters = 0L,
            readCount = 0L,
            bookmarkCount = 0L,
            latestUpload = 0L,
            chapterFetchedAt = 0L,
            lastRead = 0L,
        )
        val incognitoAnime = LibraryAnime(
            anime = Anime.create().copy(id = 10L, source = 201L, favorite = true, initialized = false),
            categories = listOf(1L),
            totalCount = 0L,
            seenCount = 0L,
            bookmarkCount = 0L,
            fillermarkCount = 0L,
            latestUpload = 0L,
            episodeFetchedAt = 0L,
            lastSeen = 0L,
        )
        val getLibraryManga = mockk<GetLibraryManga>()
        coEvery { getLibraryManga.await() } returns listOf(incognitoManga)
        val getLibraryAnime = mockk<GetLibraryAnime>()
        coEvery { getLibraryAnime.await() } returns listOf(incognitoAnime)
        val getSeasons = mockk<GetAnimeSeasonsByParentId>()
        coEvery { getSeasons.await(any()) } returns emptyList()

        var mangaEnqueued = 0
        var animeEnqueued = 0
        val observer = SyncCatalogHydrationObserver(
            context = mockk<Context>(relaxed = true),
            databaseInitializer = dbInit,
            mangaSourceManager = mangaSourceManager,
            animeSourceManager = animeSourceManager,
            getLibraryManga = getLibraryManga,
            getLibraryAnime = getLibraryAnime,
            getAnimeSeasonsByParentId = getSeasons,
            remoteMaterializations = materializations,
            enqueueManga = { mangaEnqueued++ },
            enqueueAnime = { animeEnqueued++ },
            isMangaIncognito = { it == 101L },
            isAnimeIncognito = { it == 201L },
            sourceDebounceMs = 100L,
            syncDebounceMs = 100L,
        )

        observer.start(backgroundScope)
        runCurrent()

        materializations.tryEmit(Stack.MANGA)
        materializations.tryEmit(Stack.ANIME)
        advanceTimeBy(300L)
        runCurrent()

        mangaEnqueued shouldBe 0
        animeEnqueued shouldBe 0
    }

    @Test
    fun `filterPublicLibraryItems excludes incognito sources and memoizes per sourceId`() {
        val candidates = listOf(
            Candidate(1L, source = 10L, title = "Public A1", eligible = true),
            Candidate(2L, source = 10L, title = "Public A2", eligible = true),
            Candidate(3L, source = 20L, title = "Incognito B1", eligible = true),
            Candidate(4L, source = 20L, title = "Incognito B2", eligible = true),
            Candidate(5L, source = 30L, title = "Public C1", eligible = true),
        )
        var lookups = 0

        val publicOnly = filterPublicLibraryItems(
            items = candidates,
            sourceIdOf = { it.source },
            isIncognito = {
                lookups++
                it == 20L
            },
        )

        publicOnly.map { it.id } shouldBe listOf(1L, 2L, 5L)
        lookups shouldBe 3
    }

    @Test
    fun `PublicLibraryUpdateTracker suppresses all OS progress notifications and counts for incognito-only updates`() {
        val incognitoOnly = listOf(
            Candidate(1L, source = 20L, title = "Secret 1", eligible = true),
            Candidate(2L, source = 20L, title = "Secret 2", eligible = true),
        )
        val tracker = PublicLibraryUpdateTracker(
            items = incognitoOnly,
            hydrationOnly = false,
            sourceIdOf = { it.source },
            titleOf = { it.title },
            isIncognito = { it == 20L },
        )
        val progressEvents = mutableListOf<Triple<Int, Int, String?>>()
        val notificationEvents = mutableListOf<Triple<List<String>, Int, Int>>()

        tracker.hasPublicWork shouldBe false
        tracker.publicTotal shouldBe 0
        incognitoOnly.forEach { item ->
            val visible = tracker.onStart(
                item,
                onProgress = { c, t, title -> progressEvents += Triple(c, t, title) },
                onNotify = { items, c, t -> notificationEvents += Triple(items.map { it.title }, c, t) },
            )
            visible shouldBe false
            tracker.onFinish(
                item,
                visible,
                onProgress = { c, t, title -> progressEvents += Triple(c, t, title) },
                onNotify = { items, c, t -> notificationEvents += Triple(items.map { it.title }, c, t) },
            )
        }

        progressEvents shouldBe emptyList()
        notificationEvents shouldBe emptyList()
    }

    @Test
    fun `PublicLibraryUpdateTracker reports only public counts and titles in mixed public and incognito updates`() {
        val mixed = listOf(
            Candidate(1L, source = 10L, title = "Public 1", eligible = true),
            Candidate(2L, source = 20L, title = "Secret", eligible = true),
            Candidate(3L, source = 30L, title = "Public 2", eligible = true),
        )
        val tracker = PublicLibraryUpdateTracker(
            items = mixed,
            hydrationOnly = false,
            sourceIdOf = { it.source },
            titleOf = { it.title },
            isIncognito = { it == 20L },
        )
        val progressEvents = mutableListOf<Triple<Int, Int, String?>>()
        val notificationEvents = mutableListOf<Triple<List<String>, Int, Int>>()

        tracker.hasPublicWork shouldBe true
        tracker.publicTotal shouldBe 2

        mixed.forEach { item ->
            val visible = tracker.onStart(
                item,
                onProgress = { c, t, title -> progressEvents += Triple(c, t, title) },
                onNotify = { items, c, t -> notificationEvents += Triple(items.map { it.title }, c, t) },
            )
            tracker.onFinish(
                item,
                visible,
                onProgress = { c, t, title -> progressEvents += Triple(c, t, title) },
                onNotify = { items, c, t -> notificationEvents += Triple(items.map { it.title }, c, t) },
            )
        }

        progressEvents shouldBe listOf(
            Triple(0, 2, "Public 1"),
            Triple(1, 2, null),
            Triple(1, 2, "Public 2"),
            Triple(2, 2, null),
        )
        notificationEvents shouldBe listOf(
            Triple(listOf("Public 1"), 0, 2),
            Triple(emptyList(), 1, 2),
            Triple(listOf("Public 2"), 1, 2),
            Triple(emptyList(), 2, 2),
        )
    }

    private data class Candidate(
        val id: Long,
        val source: Long,
        val title: String,
        val eligible: Boolean,
    )
}
