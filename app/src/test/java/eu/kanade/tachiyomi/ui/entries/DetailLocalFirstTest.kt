package eu.kanade.tachiyomi.ui.entries

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessionBatchTarget
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreenModel
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreenModel
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.core.common.i18n.stringResource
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
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.model.StubMangaSource
import tachiyomi.domain.source.manga.service.MangaSourceManager
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(InternalVoyagerApi::class)
class DetailLocalFirstTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local title and children render without waiting for sync capture or permitting legacy writes`(stack: Stack) =
        runBlocking<Unit> {
            val mainExecutor = Executors.newSingleThreadExecutor()
            val mainDispatcher = mainExecutor.asCoroutineDispatcher()
            Dispatchers.setMain(mainDispatcher)
            mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
            val mutationRejected = CompletableDeferred<Unit>()
            every { any<Context>().toast(any<StringResource>(), any(), any()) } answers {
                mutationRejected.complete(Unit)
                mockk()
            }
            val captureStarted = CompletableDeferred<Unit>()
            val previous = ContentSessions.provider
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ): ContentSessionBatchTarget? {
                    captureStarted.complete(Unit)
                    awaitCancellation()
                }
            }
            val holder = "DetailLocalFirst-${UUID.randomUUID()}"
            var fixtureToClose: Fixture? = null
            try {
                val fixture = withContext(Dispatchers.Main) { Fixture() }
                fixtureToClose = fixture
                if (stack == Stack.MANGA) {
                    val model = fixture.manga(holder)
                    val shown = withTimeout(5000) { model.state.first { it is MangaScreenModel.State.Success } }
                        as MangaScreenModel.State.Success
                    shown.manga.title shouldBe "Local title"
                    shown.chapters.single().chapter shouldBe fixture.chapter
                    shown.contentSessions shouldBe emptyMap()
                    withTimeout(5000) { captureStarted.await() }
                    fixture.mangaRows.value = fixture.mangaRows.value.let { (title, children) ->
                        title.copy(title = "Updated locally") to children.map { it.copy(name = "Updated chapter") }
                    }
                    val updated = withTimeout(5000) {
                        model.state.first {
                            it is MangaScreenModel.State.Success && it.manga.title == "Updated locally"
                        }
                    } as MangaScreenModel.State.Success
                    updated.chapters.single().chapter.name shouldBe "Updated chapter"
                    fixture.downloadChanges.emit(Unit)
                    model.permitsContentDecision() shouldBe false
                    model.markChaptersRead(listOf(fixture.chapter), true, shown.contentSessions)
                    withTimeout(5000) { mutationRejected.await() }
                    coVerify { fixture.readStatus wasNot Called }
                    (model.state.value as MangaScreenModel.State.Success).manga.title shouldBe "Updated locally"
                } else {
                    val model = fixture.anime(holder)
                    val shown = withTimeout(5000) { model.state.first { it is AnimeScreenModel.State.Success } }
                        as AnimeScreenModel.State.Success
                    shown.anime.title shouldBe "Local title"
                    shown.episodes.single().episode shouldBe fixture.episode
                    shown.contentSessions shouldBe emptyMap()
                    withTimeout(5000) { captureStarted.await() }
                    fixture.animeRows.value = fixture.animeRows.value.let { (title, children, seasons) ->
                        Triple(
                            title.copy(anime = title.anime.copy(title = "Updated locally")),
                            children.map { it.copy(name = "Updated episode") },
                            seasons,
                        )
                    }
                    val updated = withTimeout(5000) {
                        model.state.first {
                            it is AnimeScreenModel.State.Success && it.anime.title == "Updated locally"
                        }
                    } as AnimeScreenModel.State.Success
                    updated.episodes.single().episode.name shouldBe "Updated episode"
                    fixture.downloadChanges.emit(Unit)
                    model.permitsContentDecision() shouldBe false
                    model.markEpisodesSeen(listOf(fixture.episode), true, shown.contentSessions)
                    withTimeout(5000) { mutationRejected.await() }
                    coVerify { fixture.seenStatus wasNot Called }
                    (model.state.value as AnimeScreenModel.State.Success).anime.title shouldBe "Updated locally"
                }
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
                    ContentSessions.provider = previous
                    unmockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
                    Dispatchers.resetMain()
                    mainDispatcher.close()
                    check(mainExecutor.awaitTermination(5, TimeUnit.SECONDS)) { "Test main thread did not stop" }
                }
            }
        }

    @ParameterizedTest
    @MethodSource("batchCases")
    fun `selection survives its own refresh while revalidating every child`(
        stack: Stack,
        mutation: String,
        interruption: String,
    ) = runBlocking<Unit> {
        val mainExecutor = Executors.newSingleThreadExecutor()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        val rejected = CompletableDeferred<Unit>()
        every { any<Context>().stringResource(any<StringResource>()) } returns "blocked"
        every { any<Context>().toast(any<StringResource>(), any(), any()) } answers {
            rejected.complete(Unit)
            mockk()
        }
        every { any<Context>().toast(any<String>(), any(), any()) } answers {
            rejected.complete(Unit)
            mockk()
        }
        val previous = ContentSessions.provider
        ContentSessions.provider = null
        val holder = "DetailContentBatch-${UUID.randomUUID()}"
        var fixtureToClose: Fixture? = null
        try {
            val fixture = withContext(Dispatchers.Main) { Fixture() }
            fixtureToClose = fixture
            val model = if (stack == Stack.MANGA) fixture.manga(holder) else fixture.anime(holder)
            fun ready() = when (model) {
                is MangaScreenModel -> model.permitsContentDecision()
                is AnimeScreenModel -> model.permitsContentDecision()
                else -> error("Unknown detail model")
            }
            withTimeout(5000) { while (!ready()) delay(1) }
            fun set(name: String, value: Any?) {
                model.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(model, value)
            }
            val secondCommitted = CompletableDeferred<Unit>()
            val first = mockk<ContentSession>(relaxed = true)
            val second = mockk<ContentSession>(relaxed = true)
            val generation = ContentSessions.providerGeneration
            for (session in listOf(first, second)) {
                every { session.isPrivate } returns false
                every { session.isCurrentContext } answers {
                    generation == ContentSessions.providerGeneration && !(interruption == "stale" && session === second)
                }
            }
            suspend fun firstCommit(): Boolean {
                set("contentContextReady", false)
                when (interruption) {
                    "owner" -> ContentSessions.provider = ContentSessions.provider
                    "privacy" -> fixture.privateNow = true
                }
                return true
            }
            coEvery { first.completion(true, any(), any()) } coAnswers { firstCommit() }
            coEvery { first.bookmark(true) } coAnswers { firstCommit() }
            coEvery { first.filler(true) } coAnswers { firstCommit() }
            suspend fun secondCommit(): Boolean {
                secondCommitted.complete(Unit)
                return true
            }
            coEvery { second.completion(true, any(), any()) } coAnswers { secondCommit() }
            coEvery { second.bookmark(true) } coAnswers { secondCommit() }
            coEvery { second.filler(true) } coAnswers { secondCommit() }
            val sessions = if (interruption == "missing") mapOf(20L to first) else mapOf(20L to first, 21L to second)
            if (model is MangaScreenModel) {
                val children = listOf(fixture.chapter, fixture.chapter.copy(id = 21, url = "/second"))
                if (mutation == "completion") {
                    model.markChaptersRead(children, true, sessions)
                } else {
                    model.bookmarkChapters(children, true, sessions)
                }
            } else {
                model as AnimeScreenModel
                val children = listOf(fixture.episode, fixture.episode.copy(id = 21, url = "/second"))
                when (mutation) {
                    "completion" -> model.markEpisodesSeen(children, true, sessions)
                    "bookmark" -> model.bookmarkEpisodes(children, true, sessions)
                    "filler" -> model.fillermarkEpisodes(children, true, sessions)
                }
            }
            withTimeout(5000) {
                if (interruption == "refresh") secondCommitted.await() else rejected.await()
            }
            if (interruption != "refresh") {
                coVerify(exactly = 0) { second.completion(any(), any(), any()) }
                coVerify(exactly = 0) { second.bookmark(any()) }
                coVerify(exactly = 0) { second.filler(any()) }
            }
            if (interruption == "missing" || interruption == "stale") {
                coVerify(exactly = 0) { first.completion(any(), any(), any()) }
                coVerify(exactly = 0) { first.bookmark(any()) }
                coVerify(exactly = 0) { first.filler(any()) }
            }
            coVerify { fixture.readStatus wasNot Called }
            coVerify { fixture.seenStatus wasNot Called }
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
                ContentSessions.provider = previous
                unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
                unmockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
                Dispatchers.resetMain()
                mainDispatcher.close()
                check(mainExecutor.awaitTermination(5, TimeUnit.SECONDS)) { "Test main thread did not stop" }
            }
        }
    }

    companion object {
        @JvmStatic
        fun batchCases() = Stack.entries.flatMap { stack ->
            val mutations = if (stack == Stack.MANGA) {
                listOf("completion", "bookmark")
            } else {
                listOf("completion", "bookmark", "filler")
            }
            mutations.flatMap { mutation ->
                listOf("refresh", "owner", "privacy", "missing", "stale").map { Arguments.of(stack, mutation, it) }
            }
        }
    }

    private class Fixture {
        private val modelJobs = mutableListOf<Job>()
        var privateNow = false
        private val context = mockk<Context>(relaxed = true)
        private val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply {
                currentState = Lifecycle.State.STARTED
            }
        }
        private val lifecycle get() = owner.lifecycle

        fun close() {
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        }

        suspend fun awaitClosed() {
            modelJobs.forEach { it.cancelAndJoin() }
            check(modelJobs.all { it.isCompleted }) { "Detail model scope did not stop" }
        }
        private val preferences = object : PreferenceStore by InMemoryPreferenceStore() {
            override fun getStringSet(key: String, defaultValue: Set<String>) =
                InMemoryPreference(key, null, defaultValue)
        }
        val chapter = Chapter.create().copy(id = 20, mangaId = 10, url = "/chapter", name = "Local chapter")
        val episode = Episode.create().copy(id = 20, animeId = 10, url = "/episode", name = "Local episode")
        val readStatus = mockk<SetReadStatus>()
        val seenStatus = mockk<SetSeenStatus>()
        lateinit var mangaRows: MutableStateFlow<Pair<Manga, List<Chapter>>>
        lateinit var animeRows:
            MutableStateFlow<Triple<ObservedAnime, List<Episode>, List<aniyomi.domain.anime.SeasonAnime>>>
        val downloadChanges = MutableSharedFlow<Unit>()
        private val trackers = mockk<eu.kanade.tachiyomi.data.track.TrackerManager>().also {
            every { it.loggedInTrackersFlow() } returns emptyFlow()
        }

        fun manga(holder: String): MangaScreenModel {
            val title = Manga.create().copy(
                id = 10,
                source = 1,
                url = "/title",
                title = "Local title",
                favorite = true,
                initialized = true,
            )
            val rows = mockk<GetMangaWithChapters>()
            coEvery { rows.awaitManga(10) } returns title
            coEvery { rows.awaitChapters(10, any()) } returns listOf(chapter)
            mangaRows = MutableStateFlow(title to listOf(chapter))
            coEvery { rows.subscribe(10, any()) } returns mangaRows
            val privacy = mockk<GetMangaIncognitoState>()
            every { privacy.await(any()) } answers { privateNow }
            every { privacy.subscribe(any()) } returns emptyFlow()
            val stubSource = mockk<MangaSource>(relaxed = true)
            val sources = object : MangaSourceManager {
                override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
                override val catalogueSources: Flow<List<CatalogueSource>> = emptyFlow()
                override fun get(sourceKey: Long): MangaSource? = stubSource.takeIf { sourceKey == 1L }
                override fun getOrStub(sourceKey: Long): MangaSource = stubSource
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
            val scanlators = mockk<eu.kanade.domain.items.chapter.interactor.GetAvailableScanlators>()
            every { scanlators.subscribe(10) } returns emptyFlow()
            coEvery { scanlators.await(10) } returns emptySet()
            val excluded = mockk<eu.kanade.domain.entries.manga.interactor.GetExcludedScanlators>()
            every { excluded.subscribe(10) } returns emptyFlow()
            coEvery { excluded.await(10) } returns emptySet()
            val requests = mockk<SourceRequestCoordinator>()
            every { requests.mangaRestriction(1) } returns null
            every { requests.observeMangaRestriction(1) } returns emptyFlow()
            val tracks = mockk<tachiyomi.domain.track.manga.interactor.GetMangaTracks>()
            every { tracks.subscribe(10) } returns emptyFlow()
            return ScreenModelStore.getOrPut<MangaScreenModel>(holder, "manga") {
                MangaScreenModel(
                    context, lifecycle, 10, false,
                    libraryPreferences = LibraryPreferences(preferences),
                    trackPreferences = TrackPreferences(preferences),
                    readerPreferences = ReaderPreferences(preferences),
                    trackerManager = trackers, trackChapter = mockk(),
                    downloadManager = downloads, downloadCache = cache,
                    getMangaAndChapters = rows, getDuplicateLibraryManga = mockk(),
                    getAvailableScanlators = scanlators, getExcludedScanlators = excluded,
                    setExcludedScanlators = mockk(), setMangaChapterFlags = mockk(),
                    setMangaDefaultChapterFlags = mockk(), setReadStatus = readStatus,
                    updateChapter = mockk(), updateManga = mockk(), syncChaptersWithSource = mockk(),
                    getCategories = mockk(), getTracks = tracks, addTracks = mockk(),
                    setMangaCategories = mockk(), mangaRepository = mockk(), filterChaptersForDownload = mockk(),
                    sourcePreferences = mockk(), suggestionCoordinator = mockk(), searchFallbackEngine = mockk(),
                    sourceRequests = requests, getIncognitoState = privacy, sourceManager = sources,
                )
            }.also { modelJobs += requireNotNull(it.screenModelScope.coroutineContext[Job]) }
        }

        fun anime(holder: String): AnimeScreenModel {
            val title = Anime.create().copy(
                id = 10,
                source = 1,
                url = "/title",
                title = "Local title",
                favorite = true,
                initialized = true,
            )
            animeRows = MutableStateFlow(Triple(ObservedAnime(title, 1), listOf(episode), emptyList()))
            val repository = mockk<AnimeRepository>()
            coEvery { repository.getObservedAnimeById(10) } answers { animeRows.value.first }
            coEvery { repository.getAnimeById(10) } answers { animeRows.value.first.anime }
            val rows = mockk<GetAnimeWithEpisodesAndSeasons>()
            coEvery { rows.awaitEpisodes(10) } answers { animeRows.value.second }
            coEvery { rows.awaitSeasons(10) } answers { animeRows.value.third }
            coEvery { rows.subscribe(10) } returns animeRows
            val getEpisodes = mockk<tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId>()
            coEvery { getEpisodes.await(10) } answers { animeRows.value.second }
            val privacy = mockk<GetAnimeIncognitoState>()
            every { privacy.await(any()) } answers { privateNow }
            every { privacy.subscribe(any()) } returns emptyFlow()
            every { privacy.sourceOwnershipChanges } returns emptyFlow()
            val stubSource = mockk<AnimeSource>(relaxed = true)
            val sources = object : AnimeSourceManager {
                override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
                override val catalogueSources: Flow<List<AnimeCatalogueSource>> = emptyFlow()
                override fun get(sourceKey: Long): AnimeSource? = stubSource.takeIf { sourceKey == 1L }
                override fun getOrStub(sourceKey: Long): AnimeSource = stubSource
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
            val tracks = mockk<tachiyomi.domain.track.anime.interactor.GetAnimeTracks>()
            every { tracks.subscribe(10) } returns emptyFlow()
            return ScreenModelStore.getOrPut<AnimeScreenModel>(holder, "anime") {
                AnimeScreenModel(
                    context, lifecycle, 10, false,
                    downloadPreferences = DownloadPreferences(preferences),
                    libraryPreferences = LibraryPreferences(preferences),
                    trackPreferences = TrackPreferences(
                        preferences,
                    ),
                    playerPreferences = PlayerPreferences(preferences),
                    gesturePreferences = mockk(), torrentPreferences = mockk(),
                    trackerManager = trackers, trackEpisode = mockk(), sourceManager = sources,
                    downloadManager = downloads, downloadCache = cache, getAnimeAndEpisodesAndSeasons = rows,
                    getDuplicateLibraryAnime = mockk(), setAnimeEpisodeFlags = mockk(),
                    setAnimeDefaultEpisodeFlags = mockk(), setSeenStatus = seenStatus,
                    updateEpisode = mockk(), updateAnime = mockk(), syncEpisodesWithSource = mockk(),
                    syncSeasonsWithSource = mockk(), getCategories = mockk(), getTracks = tracks, addTracks = mockk(),
                    setAnimeCategories = mockk(), animeRepository = repository, getEpisodesByAnimeId = getEpisodes,
                    filterEpisodesForDownload = mockk(), torrentServerUtils = mockk(), sourcePreferences = mockk(),
                    getIncognitoState = privacy, suggestionCoordinator = mockk(), searchFallbackEngine = mockk(),
                    setAnimeViewerFlags = mockk(),
                )
            }.also { modelJobs += requireNotNull(it.screenModelScope.coroutineContext[Job]) }
        }
    }
}
