package eu.kanade.tachiyomi.ui.updates

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showSyncRouteBlocked
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.ui.updates.anime.AnimeUpdatesItem
import eu.kanade.tachiyomi.ui.updates.anime.AnimeUpdatesScreenModel
import eu.kanade.tachiyomi.ui.updates.manga.MangaUpdatesItem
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.asAnimeCover
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.model.asMangaCover
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.updates.anime.interactor.GetAnimeUpdates
import tachiyomi.domain.updates.anime.model.AnimeUpdatesWithRelations
import tachiyomi.domain.updates.manga.interactor.GetMangaUpdates
import tachiyomi.domain.updates.manga.model.MangaUpdatesWithRelations
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@OptIn(InternalVoyagerApi::class)
class UpdatesSourcePrivacyTest {
    @BeforeEach
    fun mainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        justRun { showSecondaryRouteBlocked() }
        justRun { showIncognitoBlocked() }
        justRun { showSyncRouteBlocked() }
        justRun { showStaleViewBlocked() }
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.identity(any(), any(), any(), any(), any(), any()) } answers {
            SecondaryContentIdentity(arg(1), arg(2), arg(3), arg(4), arg(5))
        }
        coEvery { SecondaryContentRows.identities(any(), any()) } answers {
            secondArg<List<SecondaryContentIdentity>>()
        }
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        unmockkObject(SecondaryContentRows)
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `real updates cannot publish while private extension package is unresolved at startup`(stack: Stack) =
        runBlocking<Unit> { checkRoute(stack, initialized = false) }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `real updates cannot publish when extension initialization finished without resolving package`(stack: Stack) =
        runBlocking<Unit> { checkRoute(stack, initialized = true) }

    private suspend fun checkRoute(stack: Stack, initialized: Boolean) = coroutineScope {
        val holderKey = "UpdatesSourcePrivacy2b14-${UUID.randomUUID()}"
        val base = mockk<BasePreferences>()
        val sources = mockk<SourcePreferences>()
        val library = mockk<LibraryPreferences>()
        val downloads = mockk<DownloadPreferences>()
        val writes = AtomicInteger()
        val readyConsulted = CompletableDeferred<Unit>()
        every { base.incognitoMode().get() } returns false
        every { base.incognitoMode().changes() } returns MutableStateFlow(false)
        every { sources.incognitoMangaExtensions().get() } returns setOf("private.extension")
        every { sources.incognitoAnimeExtensions().get() } returns setOf("private.extension")
        every { sources.incognitoMangaExtensions().changes() } returns MutableStateFlow(setOf("private.extension"))
        every { sources.incognitoAnimeExtensions().changes() } returns MutableStateFlow(setOf("private.extension"))
        every { library.mangaLastUpdatedTimestamp().get() } returns 0L
        every { library.mangaLastUpdatedTimestamp().changes() } returns flowOf(0L)
        every { library.animeLastUpdatedTimestamp().get() } returns 0L
        every { library.animeLastUpdatedTimestamp().changes() } returns flowOf(0L)
        every { downloads.removeAfterMarkedAsRead().get() } returns false
        every { downloads.useExternalDownloader().get() } returns false
        val writer = SecondaryContentWriter { _, current ->
            check(current())
            writes.incrementAndGet()
        }
        if (stack == Stack.MANGA) {
            val manager = mockk<MangaSourceManager>()
            every { manager.isInitialized } answers {
                readyConsulted.complete(Unit)
                MutableStateFlow(initialized)
            }
            val extensions = mockk<MangaExtensionManager>()
            every { extensions.getExtensionPackage(1) } returns null
            every { extensions.getExtensionPackageAsFlow(1) } returns MutableStateFlow<String?>(null)
            every { extensions.isInitialized } returns MutableStateFlow(initialized)
            val privacy = GetMangaIncognitoState(base, sources, extensions)
            val parent = Manga.create().copy(id = 7, source = 1, url = "/title", favorite = true)
            val child = Chapter.create().copy(id = 8, mangaId = 7, url = "/item")
            val getParent = mockk<GetManga>()
            val getChild = mockk<GetChapter>()
            val parents = mockk<MangaRepository>()
            val children = mockk<ChapterRepository>(relaxed = true)
            coEvery { getParent.await(7) } returns parent
            coEvery { getChild.await(8) } returns child
            coEvery { parents.getMangaById(7) } returns parent
            coEvery { children.getChapterById(8) } returns child
            val downloadManager = mockk<MangaDownloadManager>()
            val cache = mockk<MangaDownloadCache>()
            every { cache.changes } returns MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
            every { downloadManager.queueState } returns MutableStateFlow<List<MangaDownload>>(emptyList())
            every { downloadManager.getQueuedDownloadsByChapterId() } returns emptyMap()
            every { downloadManager.isChapterDownloaded(any(), any(), any(), any()) } returns false
            every { downloadManager.statusFlow() } returns emptyFlow()
            every { downloadManager.progressFlow() } returns emptyFlow()
            val updates = mockk<GetMangaUpdates>()
            every { updates.subscribe(any()) } returns flowOf(
                listOf(
                    MangaUpdatesWithRelations(
                        7, "Title", 8, "Item", null, false, false, 0, 1, 1,
                        parent.asMangaCover(),
                    ),
                ),
            )
            val status = SetReadStatus(downloads, mockk(), parents, children, { writer }, privacy::await)
            val model = ScreenModelStore.getOrPut<MangaUpdatesScreenModel>(holderKey, "manga") {
                MangaUpdatesScreenModel(
                    manager, privacy, downloadManager, cache, status, updates,
                    getParent, getChild, library,
                )
            }
            try {
                val displayed = async { model.state.first { !it.isLoading }.items }
                val items = withTimeout(5000) {
                    if (initialized) {
                        displayed.await()
                    } else {
                        select<List<MangaUpdatesItem>?> {
                            displayed.onAwait { it }
                            readyConsulted.onAwait { null }
                        }
                    }
                }
                if (items != null) {
                    model.markUpdatesRead(items, true)
                    withTimeout(5000) {
                        model.state.first { state -> state.items.any { it.update.chapterId == 8L && it.update.read } }
                    }
                }
                displayed.cancel()
                writes.get() shouldBe 0
            } finally {
                disposeAndJoinScreenModels(holderKey)
            }
        } else {
            val manager = mockk<AnimeSourceManager>()
            every { manager.isInitialized } answers {
                readyConsulted.complete(Unit)
                MutableStateFlow(initialized)
            }
            val extensions = mockk<AnimeExtensionManager>()
            every { extensions.getExtensionPackage(1) } returns null
            every { extensions.getExtensionPackageAsFlow(1) } returns MutableStateFlow<String?>(null)
            every { extensions.isInitialized } returns MutableStateFlow(initialized)
            val privacy = GetAnimeIncognitoState(base, sources, extensions)
            val parent = Anime.create().copy(id = 7, source = 1, url = "/title", favorite = true)
            val child = Episode.create().copy(id = 8, animeId = 7, url = "/item")
            val getParent = mockk<GetAnime>()
            val getChild = mockk<GetEpisode>()
            val parents = mockk<AnimeRepository>()
            val children = mockk<EpisodeRepository>(relaxed = true)
            coEvery { getParent.await(7) } returns parent
            coEvery { getChild.await(8) } returns child
            coEvery { parents.getAnimeById(7) } returns parent
            coEvery { children.getEpisodeById(8) } returns child
            val downloadManager = mockk<AnimeDownloadManager>()
            val cache = mockk<AnimeDownloadCache>()
            every { cache.changes } returns MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
            every { downloadManager.queueState } returns MutableStateFlow<List<AnimeDownload>>(emptyList())
            every { downloadManager.getQueuedDownloadsByEpisodeId() } returns emptyMap()
            every { downloadManager.isEpisodeDownloaded(any(), any(), any(), any()) } returns false
            every { downloadManager.statusFlow() } returns emptyFlow()
            every { downloadManager.progressFlow() } returns emptyFlow()
            val updates = mockk<GetAnimeUpdates>()
            every { updates.subscribe(any()) } returns flowOf(
                listOf(
                    AnimeUpdatesWithRelations(
                        7, "Title", 8, "Item", null, false, false, false, 0, 0, 1, 1,
                        parent.asAnimeCover(),
                    ),
                ),
            )
            val status = SetSeenStatus(downloads, mockk(), parents, children, privacy, { writer })
            val model = ScreenModelStore.getOrPut<AnimeUpdatesScreenModel>(holderKey, "anime") {
                AnimeUpdatesScreenModel(
                    manager, privacy, downloadManager, cache, status, updates,
                    getParent, getChild, library, downloadPreferences = downloads,
                )
            }
            try {
                val displayed = async { model.state.first { !it.isLoading }.items }
                val items = withTimeout(5000) {
                    if (initialized) {
                        displayed.await()
                    } else {
                        select<List<AnimeUpdatesItem>?> {
                            displayed.onAwait { it }
                            readyConsulted.onAwait { null }
                        }
                    }
                }
                if (items != null) {
                    model.markUpdatesSeen(items, true)
                    withTimeout(5000) {
                        model.state.first { state -> state.items.any { it.update.episodeId == 8L && it.update.seen } }
                    }
                }
                displayed.cancel()
                writes.get() shouldBe 0
            } finally {
                disposeAndJoinScreenModels(holderKey)
            }
        }
    }
}
