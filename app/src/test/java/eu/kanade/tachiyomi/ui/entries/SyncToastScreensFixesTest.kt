package eu.kanade.tachiyomi.ui.entries

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import aniyomi.core.common.torrent.TorrentPreferences
import aniyomi.data.sync.causal.AnimeSecondaryContentWriter
import aniyomi.data.sync.causal.MangaSecondaryContentWriter
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.TrackerIncomingAccountContextException
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.domain.track.anime.interactor.RefreshAnimeTracks
import eu.kanade.domain.track.manga.interactor.RefreshMangaTracks
import eu.kanade.domain.track.model.AutoTrackState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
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
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnimeWithEpisodesAndSeasons
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.ObservedAnime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.UpdateChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.model.StubMangaSource
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(InternalVoyagerApi::class)
class SyncToastScreensFixesTest {

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `no-op mark read or seen with valid legacy session shows no toast and skips tracker prompt`(stack: Stack) =
        withHarness(stack) { harness ->
            val completed = CompletableDeferred<Unit>()
            coEvery {
                harness.fixture.readStatus.await(
                    read = true,
                    harness.fixture.chapter,
                    privateSession = null,
                    decision = null,
                    publicSession = any(),
                )
            } coAnswers {
                completed.complete(Unit)
                SetReadStatus.Result.NoChapters
            }
            coEvery {
                harness.fixture.seenStatus.await(
                    seen = true,
                    harness.fixture.episode,
                    privateSession = false,
                    decision = null,
                    publicSession = any(),
                )
            } coAnswers {
                completed.complete(Unit)
                SetSeenStatus.Result.NoEpisodes
            }

            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is MangaScreenModel.State.Success &&
                            it.contentSessions.isNotEmpty() &&
                            it.hasLoggedInTrackers
                    }
                } as MangaScreenModel.State.Success
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.autoTrackState = AutoTrackState.ALWAYS
                model.markChaptersRead(listOf(harness.fixture.chapter), true, shown.contentSessions)
            } else {
                val model = harness.fixture.anime(harness.holder)
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is AnimeScreenModel.State.Success &&
                            it.contentSessions.isNotEmpty() &&
                            it.hasLoggedInTrackers
                    }
                } as AnimeScreenModel.State.Success
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.autoTrackState = AutoTrackState.ALWAYS
                model.markEpisodesSeen(listOf(harness.fixture.episode), true, shown.contentSessions)
            }

            withTimeout(5_000) { completed.await() }
            delay(100)

            verify(exactly = 0) { showStaleViewBlocked(any()) }
            verify(exactly = 0) { showStaleViewBlocked() }
            verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
            verify(exactly = 0) { any<Context>().toast(any<String>(), any(), any()) }
            coVerify(exactly = 0) { harness.fixture.mangaTracks.await(any()) }
            coVerify(exactly = 0) { harness.fixture.animeTracks.await(any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `no-op mark read or seen when legacy writes are no longer permitted shows stale view toast`(stack: Stack) =
        withHarness(stack) { harness ->
            val staleBlocked = CompletableDeferred<Unit>()
            every { showStaleViewBlocked(any()) } answers {
                staleBlocked.complete(Unit)
            }
            coEvery {
                harness.fixture.readStatus.await(
                    read = true,
                    harness.fixture.chapter,
                    privateSession = null,
                    decision = null,
                    publicSession = any(),
                )
            } coAnswers {
                ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
                SetReadStatus.Result.NoChapters
            }
            coEvery {
                harness.fixture.seenStatus.await(
                    seen = true,
                    harness.fixture.episode,
                    privateSession = false,
                    decision = null,
                    publicSession = any(),
                )
            } coAnswers {
                ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
                SetSeenStatus.Result.NoEpisodes
            }

            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is MangaScreenModel.State.Success && it.contentSessions.isNotEmpty()
                    }
                } as MangaScreenModel.State.Success
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.markChaptersRead(listOf(harness.fixture.chapter), true, shown.contentSessions)
            } else {
                val model = harness.fixture.anime(harness.holder)
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is AnimeScreenModel.State.Success && it.contentSessions.isNotEmpty()
                    }
                } as AnimeScreenModel.State.Success
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.markEpisodesSeen(listOf(harness.fixture.episode), true, shown.contentSessions)
            }

            withTimeout(5_000) { staleBlocked.await() }
            delay(50)

            verify(exactly = 1) { showStaleViewBlocked(any()) }
            verify(exactly = 0) {
                any<Context>().toast(AYMR.strings.sync_secondary_action_unavailable, any(), any())
            }
            coVerify(exactly = 0) { harness.fixture.mangaTracks.await(any()) }
            coVerify(exactly = 0) { harness.fixture.animeTracks.await(any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `refreshTrackers after mark read or seen suppresses account context exception toast`(stack: Stack) =
        withHarness(stack) { harness ->
            val tracker = mockk<Tracker>(relaxed = true).apply {
                every { id } returns 1L
                every { name } returns "MAL"
            }
            val refreshed = CompletableDeferred<Unit>()
            val refreshManga = mockk<RefreshMangaTracks>()
            val refreshAnime = mockk<RefreshAnimeTracks>()
            coEvery { refreshManga.await(10L, null) } coAnswers {
                refreshed.complete(Unit)
                listOf(tracker to TrackerIncomingAccountContextException())
            }
            coEvery { refreshAnime.await(10L, null) } coAnswers {
                refreshed.complete(Unit)
                listOf(tracker to TrackerIncomingAccountContextException())
            }
            Injekt.addSingleton(refreshManga)
            Injekt.addSingleton(refreshAnime)
            coEvery {
                harness.fixture.readStatus.await(
                    read = true,
                    harness.fixture.chapter,
                    privateSession = null,
                    decision = null,
                    publicSession = any(),
                )
            } returns SetReadStatus.Result.Success
            coEvery {
                harness.fixture.seenStatus.await(
                    seen = true,
                    harness.fixture.episode,
                    privateSession = false,
                    decision = null,
                    publicSession = any(),
                )
            } returns SetSeenStatus.Result.Success

            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is MangaScreenModel.State.Success &&
                            it.contentSessions.isNotEmpty() &&
                            it.hasLoggedInTrackers
                    }
                } as MangaScreenModel.State.Success
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.autoTrackState = AutoTrackState.ASK
                model.markChaptersRead(listOf(harness.fixture.chapter), true, shown.contentSessions)
            } else {
                val model = harness.fixture.anime(harness.holder)
                val shown = withTimeout(5_000) {
                    model.state.first {
                        it is AnimeScreenModel.State.Success &&
                            it.contentSessions.isNotEmpty() &&
                            it.hasLoggedInTrackers
                    }
                } as AnimeScreenModel.State.Success
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }
                model.autoTrackState = AutoTrackState.ASK
                model.markEpisodesSeen(listOf(harness.fixture.episode), true, shown.contentSessions)
            }

            withTimeout(5_000) { refreshed.await() }
            delay(100)

            verify(exactly = 0) {
                any<Context>().stringResource(MR.strings.track_error, any(), any())
            }
            verify(exactly = 0) { any<Context>().toast(any<String>(), any(), any()) }
            verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incognito toggle invalidates detail screen silently and toasts only on subsequent action`(stack: Stack) =
        withHarness(stack) { harness ->
            val reopenToast = CompletableDeferred<Unit>()
            every { any<Context>().toast(AYMR.strings.content_session_reopen_required, any(), any()) } answers {
                reopenToast.complete(Unit)
                mockk()
            }
            if (stack == Stack.MANGA) {
                val model = harness.fixture.manga(harness.holder)
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }

                harness.fixture.incognitoFlow.value = true
                withTimeout(5_000) {
                    while (model.permitsContentDecision() || !model.isPrivacyContextError()) delay(10)
                }
                delay(100)

                verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
                verify(exactly = 0) { any<Context>().toast(any<String>(), any(), any()) }

                model.markChaptersRead(listOf(harness.fixture.chapter), true)
            } else {
                val model = harness.fixture.anime(harness.holder)
                withTimeout(5_000) { while (!model.permitsContentDecision()) delay(10) }

                harness.fixture.incognitoFlow.value = true
                withTimeout(5_000) {
                    while (model.permitsContentDecision() || !model.isPrivacyContextError()) delay(10)
                }
                delay(100)

                verify(exactly = 0) { any<Context>().toast(any<StringResource>(), any(), any()) }
                verify(exactly = 0) { any<Context>().toast(any<String>(), any(), any()) }

                model.markEpisodesSeen(listOf(harness.fixture.episode), true)
            }

            withTimeout(5_000) { reopenToast.await() }
            verify(exactly = 1) {
                any<Context>().toast(AYMR.strings.content_session_reopen_required, any(), any())
            }
        }

    @Test
    fun `anime seasonMutationGate stays durable under per-extension incognito without blocking`() =
        withHarness(Stack.ANIME) { harness ->
            harness.fixture.perExtensionIncognitoSources.add(1L)

            val model = harness.fixture.anime(
                holder = harness.holder,
                fetchType = FetchType.Seasons,
            )
            withTimeout(5_000) {
                model.state.first { it is AnimeScreenModel.State.Success && !it.isRefreshingData }
            }
            delay(50)

            verify(exactly = 0) { showIncognitoBlocked() }
            verify(exactly = 0) { showIncognitoBlocked(any()) }
            verify(exactly = 0) { showStaleViewBlocked() }
            verify(exactly = 0) { showStaleViewBlocked(any()) }
        }

    private class Harness(val holder: String, val fixture: Fixture)

    private fun withHarness(stack: Stack, block: suspend (Harness) -> Unit) = runBlocking<Unit> {
        val mainExecutor = Executors.newSingleThreadExecutor()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        every { any<Context>().stringResource(any<StringResource>()) } returns "toast"
        every { any<Context>().stringResource(any<StringResource>(), *anyVararg()) } returns "toast"
        every { any<Context>().toast(any<StringResource>(), any(), any()) } returns mockk()
        every { any<Context>().toast(any<String>(), any(), any()) } returns mockk()
        justRun { showSecondaryRouteBlocked() }
        justRun { showIncognitoBlocked() }
        justRun { showIncognitoBlocked(any()) }
        justRun { showSyncRouteBlocked() }
        justRun { showSyncRouteBlocked(any()) }
        justRun { showStaleViewBlocked() }
        justRun { showStaleViewBlocked(any()) }
        val previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar())
        val previous = ContentSessions.provider
        ContentSessions.provider = null
        val holder = "SyncToastScreensFixes-$stack-${UUID.randomUUID()}"
        var fixtureToClose: Fixture? = null
        try {
            val fixture = withContext(Dispatchers.Main) { Fixture() }
            fixtureToClose = fixture
            block(Harness(holder, fixture))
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
                Injekt = previousInjekt
                unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
                unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
                unmockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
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

        init {
            Injekt.addSingleton(BasePreferences(context, preferences))
        }

        val incognitoFlow = MutableStateFlow(false)
        val perExtensionIncognitoSources = mutableSetOf<Long>()
        val chapter = Chapter.create().copy(id = 20, mangaId = 10, url = "/chapter", name = "Chapter 1", read = true)
        val episode = Episode.create().copy(id = 20, animeId = 10, url = "/episode", name = "Episode 1", seen = true)
        val readStatus = mockk<SetReadStatus>()
        val seenStatus = mockk<SetSeenStatus>()
        val updateChapter = mockk<UpdateChapter>(relaxed = true)
        val updateEpisode = mockk<UpdateEpisode>(relaxed = true)
        val mangaCategories = mockk<GetMangaCategories>(relaxed = true)
        val animeCategories = mockk<GetAnimeCategories>(relaxed = true)
        val mangaTracks = mockk<GetMangaTracks>()
        val animeTracks = mockk<GetAnimeTracks>()
        private val downloadChanges = MutableSharedFlow<Unit>()
        private val loggedInTracker = mockk<BaseTracker>(relaxed = true).apply {
            every { id } returns 1L
            every { isLoggedIn } returns true
        }
        private val trackers = mockk<TrackerManager>().also {
            every { it.loggedInTrackersFlow() } returns flowOf(listOf(loggedInTracker))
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
            coEvery { rows.subscribe(10, any()) } returns MutableStateFlow(title to listOf(chapter))
            val privacy = mockk<GetMangaIncognitoState>()
            every { privacy.await(any()) } answers {
                incognitoFlow.value || firstArg<Long?>()?.let { it in perExtensionIncognitoSources } == true
            }
            every { privacy.subscribe(any()) } answers {
                val sourceId = firstArg<Long?>()
                if (sourceId != null && sourceId in perExtensionIncognitoSources) flowOf(true) else incognitoFlow
            }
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
            every { downloads.getDownloadCount(any()) } returns 0
            val scanlators = mockk<eu.kanade.domain.items.chapter.interactor.GetAvailableScanlators>()
            every { scanlators.subscribe(10) } returns emptyFlow()
            coEvery { scanlators.await(10) } returns emptySet()
            val excluded = mockk<eu.kanade.domain.entries.manga.interactor.GetExcludedScanlators>()
            every { excluded.subscribe(10) } returns emptyFlow()
            coEvery { excluded.await(10) } returns emptySet()
            val requests = mockk<SourceRequestCoordinator>()
            every { requests.mangaRestriction(1) } returns null
            every { requests.observeMangaRestriction(1) } returns emptyFlow()
            every { mangaTracks.subscribe(10) } returns flowOf(emptyList())
            coEvery { mangaTracks.await(10) } returns emptyList()
            return ScreenModelStore.getOrPut<MangaScreenModel>(holder, "manga") {
                MangaScreenModel(
                    context, lifecycle, 10, false,
                    libraryPreferences = LibraryPreferences(preferences),
                    trackPreferences = TrackPreferences(preferences),
                    readerPreferences = ReaderPreferences(preferences),
                    trackerManager = trackers, trackChapter = mockk(relaxed = true),
                    downloadManager = downloads, downloadCache = cache,
                    getMangaAndChapters = rows, getDuplicateLibraryManga = mockk(relaxed = true),
                    getAvailableScanlators = scanlators, getExcludedScanlators = excluded,
                    setExcludedScanlators = mockk(relaxed = true), setMangaChapterFlags = mockk(relaxed = true),
                    setMangaDefaultChapterFlags = mockk(relaxed = true), setReadStatus = readStatus,
                    updateChapter = updateChapter, updateManga = mockk(relaxed = true),
                    syncChaptersWithSource = mockk(relaxed = true),
                    getCategories = mangaCategories, getTracks = mangaTracks, addTracks = mockk(relaxed = true),
                    setMangaCategories = mockk(relaxed = true), mangaRepository = mockk(relaxed = true),
                    filterChaptersForDownload = mockk(relaxed = true),
                    sourcePreferences = mockk(relaxed = true), suggestionCoordinator = mockk(relaxed = true),
                    searchFallbackEngine = mockk(relaxed = true),
                    sourceRequests = requests, getIncognitoState = privacy, sourceManager = sources,
                    membershipWriter = { MangaSecondaryContentWriter(Injekt.get()) },
                )
            }.also { modelJobs += requireNotNull(it.screenModelScope.coroutineContext[Job]) }
        }

        fun anime(
            holder: String,
            fetchType: FetchType = FetchType.Episodes,
            initialized: Boolean = true,
        ): AnimeScreenModel {
            val title = Anime.create().copy(
                id = 10,
                source = 1,
                url = "/title",
                title = "Local title",
                favorite = true,
                initialized = initialized,
                fetchType = fetchType,
            )
            val rowsFlow = MutableStateFlow(
                Triple(ObservedAnime(title, 1), listOf(episode), emptyList<aniyomi.domain.anime.SeasonAnime>()),
            )
            val repository = mockk<AnimeRepository>()
            coEvery { repository.getObservedAnimeById(10) } answers { rowsFlow.value.first }
            coEvery { repository.getAnimeById(10) } answers { rowsFlow.value.first.anime }
            val rows = mockk<GetAnimeWithEpisodesAndSeasons>()
            coEvery { rows.awaitEpisodes(10) } answers { rowsFlow.value.second }
            coEvery { rows.awaitSeasons(10) } answers { rowsFlow.value.third }
            coEvery { rows.subscribe(10) } returns rowsFlow
            val getEpisodes = mockk<tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId>()
            coEvery { getEpisodes.await(10) } answers { rowsFlow.value.second }
            val privacy = mockk<GetAnimeIncognitoState>()
            every { privacy.await(any()) } answers {
                incognitoFlow.value || firstArg<Long?>()?.let { it in perExtensionIncognitoSources } == true
            }
            every { privacy.subscribe(any()) } answers {
                val sourceId = firstArg<Long?>()
                if (sourceId != null && sourceId in perExtensionIncognitoSources) flowOf(true) else incognitoFlow
            }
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
            every { downloads.getDownloadCount(any()) } returns 0
            val torrentPreferences = mockk<TorrentPreferences>()
            every { torrentPreferences.torrServerEnable().get() } returns false
            every { animeTracks.subscribe(10) } returns flowOf(emptyList())
            coEvery { animeTracks.await(10) } returns emptyList()
            return ScreenModelStore.getOrPut<AnimeScreenModel>(holder, "anime") {
                AnimeScreenModel(
                    context, lifecycle, 10, false,
                    downloadPreferences = DownloadPreferences(preferences),
                    libraryPreferences = LibraryPreferences(preferences),
                    trackPreferences = TrackPreferences(preferences),
                    playerPreferences = PlayerPreferences(preferences),
                    gesturePreferences = mockk(relaxed = true), torrentPreferences = torrentPreferences,
                    trackerManager = trackers, trackEpisode = mockk(relaxed = true), sourceManager = sources,
                    downloadManager = downloads, downloadCache = cache, getAnimeAndEpisodesAndSeasons = rows,
                    getDuplicateLibraryAnime = mockk(relaxed = true), setAnimeEpisodeFlags = mockk(relaxed = true),
                    setAnimeDefaultEpisodeFlags = mockk(relaxed = true), setSeenStatus = seenStatus,
                    updateEpisode = updateEpisode, updateAnime = mockk(relaxed = true),
                    syncEpisodesWithSource = mockk(relaxed = true),
                    syncSeasonsWithSource = mockk(relaxed = true),
                    getCategories = animeCategories, getTracks = animeTracks,
                    addTracks = mockk(relaxed = true), setAnimeCategories = mockk(relaxed = true),
                    animeRepository = repository,
                    getEpisodesByAnimeId = getEpisodes, filterEpisodesForDownload = mockk(relaxed = true),
                    torrentServerUtils = mockk(relaxed = true), sourcePreferences = mockk(relaxed = true),
                    getIncognitoState = privacy,
                    suggestionCoordinator = mockk(relaxed = true), searchFallbackEngine = mockk(relaxed = true),
                    setAnimeViewerFlags = mockk(relaxed = true),
                    membershipWriter = { AnimeSecondaryContentWriter(Injekt.get()) },
                )
            }.also { modelJobs += requireNotNull(it.screenModelScope.coroutineContext[Job]) }
        }
    }
}
