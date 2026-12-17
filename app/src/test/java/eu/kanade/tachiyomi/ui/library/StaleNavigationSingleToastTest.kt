package eu.kanade.tachiyomi.ui.library

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.PrivateProgressLaunchPendingException
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.anime.getNameForAnimeInfo
import eu.kanade.tachiyomi.source.manga.getNameForMangaInfo
import eu.kanade.tachiyomi.ui.library.anime.AnimeLibraryScreenModel
import eu.kanade.tachiyomi.ui.library.manga.MangaLibraryScreenModel
import eu.kanade.tachiyomi.ui.updates.anime.AnimeUpdatesScreenModel
import eu.kanade.tachiyomi.ui.updates.manga.MangaUpdatesScreenModel
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.anime.interactor.GetVisibleAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetVisibleMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.interactor.GetLibraryAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.asAnimeCover
import tachiyomi.domain.entries.manga.interactor.GetLibraryManga
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.model.asMangaCover
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.library.manga.LibraryManga
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.updates.anime.interactor.GetAnimeUpdates
import tachiyomi.domain.updates.anime.model.AnimeUpdatesWithRelations
import tachiyomi.domain.updates.manga.interactor.GetMangaUpdates
import tachiyomi.domain.updates.manga.model.MangaUpdatesWithRelations
import java.util.UUID

@OptIn(InternalVoyagerApi::class)
class StaleNavigationSingleToastTest {

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `secondary context navigation probes with reportBlocked false do not emit blocked callback`(stack: Stack) =
        runTest {
            var blockedCount = 0
            val context = SecondaryContentContext(
                stack = stack,
                scope = backgroundScope,
                privateNow = { false },
                privateChanges = { emptyFlow() },
                onBlocked = { blockedCount++ },
            )
            val identity = SecondaryContentIdentity(10L, 1L, "/title")
            context.observe(listOf(identity)) shouldBe true
            val selection = requireNotNull(context.capture(listOf(identity), reportBlocked = false))

            context.reject(selection, reportBlocked = false)
            context.combineSelections(listOf(selection), reportBlocked = false) shouldBe null
            blockedCount shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale library navigation and private probe do not trigger showSecondaryRouteBlocked`(stack: Stack) =
        runBlocking<Unit> {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            ContentSessions.provider = null
            mockkObject(SecondaryContentRows)
            mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
            justRun { showSecondaryRouteBlocked() }
            justRun { showIncognitoBlocked() }
            justRun { showSyncRouteBlocked() }
            justRun { showStaleViewBlocked() }
            mockkStatic("eu.kanade.tachiyomi.source.manga.MangaSourceExtensionsKt")
            mockkStatic("eu.kanade.tachiyomi.source.anime.AnimeSourceExtensionsKt")
            every { any<MangaSource>().getNameForMangaInfo() } returns "Source"
            every { any<AnimeSource>().getNameForAnimeInfo() } returns "Source"
            val holder = "StaleLibraryNav-$stack-${UUID.randomUUID()}"
            try {
                coEvery { SecondaryContentRows.identities(any(), any()) } answers {
                    secondArg<List<SecondaryContentIdentity>>().map { it.copy(editionGeneration = 1L) }
                }
                coEvery { SecondaryContentRows.childSetProofs(any(), any()) } returns mapOf(30L to "proof")
                coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns emptyMap()
                coEvery { SecondaryContentRows.current(any(), any()) } returns true
                val store = FlowPreferences()
                val privacyFlow = MutableStateFlow(false)

                if (stack == Stack.MANGA) {
                    val parent = Manga.create().copy(
                        id = 30,
                        source = 1,
                        url = "/parent",
                        title = "Title",
                        favorite = true,
                    )
                    val getLibrary = mockk<GetLibraryManga>()
                    every { getLibrary.changes() } returns flowOf(Unit)
                    coEvery { getLibrary.await() } returns listOf(LibraryManga(parent, listOf(0), 1, 0, 0, 0, 0, 0))
                    val categories = mockk<GetVisibleMangaCategories>()
                    every { categories.subscribe() } returns flowOf(listOf(Category(0, "", -1, 0, false)))
                    val privacy = mockk<GetMangaIncognitoState>()
                    every { privacy.await(any()) } answers { privacyFlow.value }
                    every { privacy.subscribe(any()) } returns privacyFlow
                    val source = mockk<MangaSource>(relaxed = true)
                    val sources = mockk<MangaSourceManager>()
                    every { sources.isInitialized } returns MutableStateFlow(true)
                    every { sources.getOrStub(any()) } returns source
                    val cache = mockk<MangaDownloadCache>()
                    every { cache.changes } returns MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
                    val downloads = mockk<MangaDownloadManager>()
                    every { downloads.getDownloadCount(any()) } returns 0
                    val trackers = mockk<TrackerManager>()
                    every { trackers.loggedInTrackersFlow() } returns flowOf(emptyList())
                    val getChapters = mockk<GetChaptersByMangaId>()
                    coEvery { getChapters.await(any(), any()) } returns emptyList()
                    val model = ScreenModelStore.getOrPut<MangaLibraryScreenModel>(holder, "manga") {
                        MangaLibraryScreenModel(
                            getLibraryManga = getLibrary,
                            getManga = mockk(relaxed = true),
                            getIncognitoState = privacy,
                            getCategories = categories,
                            getTracksPerManga = mockk(relaxed = true),
                            getNextChapters = mockk(relaxed = true),
                            getChaptersByMangaId = getChapters,
                            setReadStatus = mockk(relaxed = true),
                            preferences = BasePreferences(mockk(), store),
                            libraryPreferences = LibraryPreferences(store),
                            coverCache = mockk(relaxed = true),
                            sourceManager = sources,
                            downloadManager = downloads,
                            downloadCache = cache,
                            trackerManager = trackers,
                        )
                    }
                    val rendered = withTimeout(5_000) {
                        model.state.first { !it.isLoading }
                    }.library.values.flatten().single().libraryManga.manga

                    privacyFlow.value = true
                    model.navigation(rendered) shouldBe null
                    model.isPrivateNavigation(rendered) shouldBe null
                } else {
                    val parent = Anime.create().copy(
                        id = 30,
                        source = 1,
                        url = "/parent",
                        title = "Title",
                        favorite = true,
                    )
                    val getLibrary = mockk<GetLibraryAnime>()
                    every { getLibrary.changes() } returns flowOf(Unit)
                    coEvery { getLibrary.await() } returns listOf(LibraryAnime(parent, listOf(0), 1, 0, 0, 0, 0, 0, 0))
                    val categories = mockk<GetVisibleAnimeCategories>()
                    every { categories.subscribe() } returns flowOf(listOf(Category(0, "", -1, 0, false)))
                    val privacy = mockk<GetAnimeIncognitoState>()
                    every { privacy.await(any()) } answers { privacyFlow.value }
                    every { privacy.subscribe(any()) } returns privacyFlow
                    val source = mockk<AnimeSource>(relaxed = true)
                    val sources = mockk<AnimeSourceManager>()
                    every { sources.isInitialized } returns MutableStateFlow(true)
                    every { sources.getOrStub(any()) } returns source
                    val cache = mockk<AnimeDownloadCache>()
                    every { cache.changes } returns MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
                    val downloads = mockk<AnimeDownloadManager>()
                    every { downloads.getDownloadCount(any()) } returns 0
                    val trackers = mockk<TrackerManager>()
                    every { trackers.loggedInTrackersFlow() } returns flowOf(emptyList())
                    val getEpisodes = mockk<GetEpisodesByAnimeId>()
                    coEvery { getEpisodes.await(any()) } returns emptyList()
                    val model = ScreenModelStore.getOrPut<AnimeLibraryScreenModel>(holder, "anime") {
                        AnimeLibraryScreenModel(
                            getLibraryAnime = getLibrary,
                            getAnime = mockk(relaxed = true),
                            getIncognitoState = privacy,
                            getCategories = categories,
                            getTracksPerAnime = mockk(relaxed = true),
                            getNextEpisodes = mockk(relaxed = true),
                            getEpisodesByAnimeId = getEpisodes,
                            setSeenStatus = mockk(relaxed = true),
                            preferences = BasePreferences(mockk(), store),
                            libraryPreferences = LibraryPreferences(store),
                            coverCache = mockk(relaxed = true),
                            backgroundCache = mockk(relaxed = true),
                            sourceManager = sources,
                            downloadManager = downloads,
                            downloadCache = cache,
                            trackerManager = trackers,
                        )
                    }
                    val rendered = withTimeout(5_000) {
                        model.state.first { !it.isLoading }
                    }.library.values.flatten().single().libraryAnime.anime

                    privacyFlow.value = true
                    model.navigation(rendered) shouldBe null
                    model.isPrivateNavigation(rendered) shouldBe null
                }

                verify(exactly = 0) { showSecondaryRouteBlocked() }
            } finally {
                disposeAndJoinScreenModels(holder)
                unmockkObject(SecondaryContentRows)
                unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
                unmockkStatic("eu.kanade.tachiyomi.source.manga.MangaSourceExtensionsKt")
                unmockkStatic("eu.kanade.tachiyomi.source.anime.AnimeSourceExtensionsKt")
                ContentSessions.provider = null
                Dispatchers.resetMain()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale updates navigation and pending private launch debounce do not trigger showSecondaryRouteBlocked`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        mockkObject(SecondaryContentRows)
        mockkObject(PrivateProgressLaunches)
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        justRun { showSecondaryRouteBlocked() }
        justRun { showIncognitoBlocked() }
        justRun { showSyncRouteBlocked() }
        justRun { showStaleViewBlocked() }
        val holder = "StaleUpdatesNav-$stack-${UUID.randomUUID()}"
        try {
            coEvery { SecondaryContentRows.identity(any(), any(), any(), any(), any(), any()) } answers {
                SecondaryContentIdentity(arg(1), arg(2), arg(3), arg(4), arg(5), 1L, 1L)
            }
            coEvery { SecondaryContentRows.identities(any(), any()) } answers {
                secondArg<List<SecondaryContentIdentity>>().map { value ->
                    value.copy(editionGeneration = 1L, itemGeneration = if (value.itemId == -1L) null else 1L)
                }
            }
            coEvery { SecondaryContentRows.current(any(), any()) } returns true
            coEvery { SecondaryContentRows.titleChildren(any(), any()) } returns emptyList()
            every { PrivateProgressLaunches.offer(any(), any()) } throws PrivateProgressLaunchPendingException()
            val privacyFlow = MutableStateFlow(true)
            val store = FlowPreferences()

            if (stack == Stack.MANGA) {
                val parent = Manga.create().copy(id = 10, source = 1, url = "/title", title = "Title", favorite = true)
                val chapter = Chapter.create().copy(id = 18, mangaId = 10, url = "/chapter", name = "Ch 1")
                val row = MangaUpdatesWithRelations(
                    mangaId = 10,
                    mangaTitle = "Title",
                    chapterId = 18,
                    chapterName = "Ch 1",
                    scanlator = null,
                    read = false,
                    bookmark = false,
                    lastPageRead = 0,
                    sourceId = 1,
                    dateFetch = 1,
                    coverData = parent.asMangaCover(),
                )
                val getUpdates = mockk<GetMangaUpdates>()
                every { getUpdates.subscribe(any()) } returns flowOf(listOf(row))
                val getManga = mockk<GetManga>()
                coEvery { getManga.await(10) } returns parent
                val getChapter = mockk<GetChapter>()
                coEvery { getChapter.await(18) } returns chapter
                val privacy = mockk<GetMangaIncognitoState>()
                every { privacy.await(any()) } answers { privacyFlow.value }
                every { privacy.subscribe(any()) } returns privacyFlow
                val cache = mockk<MangaDownloadCache>()
                every { cache.changes } returns MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
                val downloads = mockk<MangaDownloadManager>()
                every { downloads.queueState } returns MutableStateFlow<List<MangaDownload>>(emptyList())
                every { downloads.getQueuedDownloadsByChapterId() } returns emptyMap()
                every { downloads.statusFlow() } returns emptyFlow()
                every { downloads.progressFlow() } returns emptyFlow()
                every { downloads.isChapterDownloaded(any(), any(), any(), any()) } returns false
                val model = ScreenModelStore.getOrPut<MangaUpdatesScreenModel>(holder, "manga") {
                    MangaUpdatesScreenModel(
                        sourceManager = mockk(relaxed = true),
                        getIncognitoState = privacy,
                        downloadManager = downloads,
                        downloadCache = cache,
                        setReadStatus = mockk(relaxed = true),
                        getUpdates = getUpdates,
                        getManga = getManga,
                        getChapter = getChapter,
                        libraryPreferences = LibraryPreferences(store),
                    )
                }
                val item = withTimeout(5_000) {
                    model.state.first { it.items.isNotEmpty() && it.items.first().contentSelection != null }
                }.items.first()

                var staleCalls = 0
                model.progressLaunch(item) { staleCalls++ } shouldBe null
                staleCalls shouldBe 0

                privacyFlow.value = false
                model.navigation(item) shouldBe null
                model.isPrivateNavigation(item) shouldBe null
            } else {
                val parent = Anime.create().copy(id = 10, source = 1, url = "/title", title = "Title", favorite = true)
                val episode = Episode.create().copy(id = 18, animeId = 10, url = "/episode", name = "Ep 1")
                val row = AnimeUpdatesWithRelations(
                    animeId = 10,
                    animeTitle = "Title",
                    episodeId = 18,
                    episodeName = "Ep 1",
                    scanlator = null,
                    seen = false,
                    bookmark = false,
                    fillermark = false,
                    lastSecondSeen = 0,
                    totalSeconds = 0,
                    sourceId = 1,
                    dateFetch = 1,
                    coverData = parent.asAnimeCover(),
                )
                val getUpdates = mockk<GetAnimeUpdates>()
                every { getUpdates.subscribe(any()) } returns flowOf(listOf(row))
                val getAnime = mockk<GetAnime>()
                coEvery { getAnime.await(10) } returns parent
                val getEpisode = mockk<GetEpisode>()
                coEvery { getEpisode.await(18) } returns episode
                val privacy = mockk<GetAnimeIncognitoState>()
                every { privacy.await(any()) } answers { privacyFlow.value }
                every { privacy.subscribe(any()) } returns privacyFlow
                val cache = mockk<AnimeDownloadCache>()
                every { cache.changes } returns MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
                val downloads = mockk<AnimeDownloadManager>()
                every { downloads.queueState } returns MutableStateFlow<List<AnimeDownload>>(emptyList())
                every { downloads.getQueuedDownloadsByEpisodeId() } returns emptyMap()
                every { downloads.statusFlow() } returns emptyFlow()
                every { downloads.progressFlow() } returns emptyFlow()
                every { downloads.isEpisodeDownloaded(any(), any(), any(), any()) } returns false
                val model = ScreenModelStore.getOrPut<AnimeUpdatesScreenModel>(holder, "anime") {
                    AnimeUpdatesScreenModel(
                        sourceManager = mockk(relaxed = true),
                        getIncognitoState = privacy,
                        downloadManager = downloads,
                        downloadCache = cache,
                        setSeenStatus = mockk(relaxed = true),
                        getUpdates = getUpdates,
                        getAnime = getAnime,
                        getEpisode = getEpisode,
                        libraryPreferences = LibraryPreferences(store),
                        downloadPreferences = DownloadPreferences(store),
                    )
                }
                val item = withTimeout(5_000) {
                    model.state.first { it.items.isNotEmpty() && it.items.first().contentSelection != null }
                }.items.first()

                var staleCalls = 0
                model.progressLaunch(item) { staleCalls++ } shouldBe null
                staleCalls shouldBe 0

                privacyFlow.value = false
                model.navigation(item) shouldBe null
                model.isPrivateNavigation(item) shouldBe null
            }

            verify(exactly = 0) { showSecondaryRouteBlocked() }
        } finally {
            disposeAndJoinScreenModels(holder)
            unmockkObject(PrivateProgressLaunches)
            unmockkObject(SecondaryContentRows)
            unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
            ContentSessions.provider = null
            Dispatchers.resetMain()
        }
    }

    private class FlowPreferences : PreferenceStore {
        private val entries = mutableMapOf<String, Preference<*>>()

        @Suppress("UNCHECKED_CAST")
        @Synchronized
        private fun <T> preference(key: String, default: T): Preference<T> = entries.getOrPut(key) {
            val backing = InMemoryPreference(key, null, default)
            val values = MutableStateFlow(default)
            object : Preference<T> by backing {
                override fun changes() = values
                override fun set(value: T) {
                    backing.set(value)
                    values.value = value
                }
            }
        } as Preference<T>

        override fun getString(key: String, defaultValue: String) = preference(key, defaultValue)
        override fun getLong(key: String, defaultValue: Long) = preference(key, defaultValue)
        override fun getInt(key: String, defaultValue: Int) = preference(key, defaultValue)
        override fun getFloat(key: String, defaultValue: Float) = preference(key, defaultValue)
        override fun getBoolean(key: String, defaultValue: Boolean) = preference(key, defaultValue)
        override fun getStringSet(key: String, defaultValue: Set<String>) = preference(key, defaultValue)
        override fun <T> getObject(
            key: String,
            defaultValue: T,
            serializer: (T) -> String,
            deserializer: (String) -> T,
        ) = preference(key, defaultValue)
        override fun getAll(): Map<String, *> = emptyMap<String, Any>()
    }
}
