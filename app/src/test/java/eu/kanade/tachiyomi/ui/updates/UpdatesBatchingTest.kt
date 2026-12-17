package eu.kanade.tachiyomi.ui.updates

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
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
import eu.kanade.tachiyomi.ui.updates.anime.AnimeUpdatesScreenModel
import eu.kanade.tachiyomi.ui.updates.manga.MangaUpdatesScreenModel
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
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
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.model.asMangaCover
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.updates.anime.interactor.GetAnimeUpdates
import tachiyomi.domain.updates.anime.model.AnimeUpdatesWithRelations
import tachiyomi.domain.updates.manga.interactor.GetMangaUpdates
import tachiyomi.domain.updates.manga.model.MangaUpdatesWithRelations
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class, InternalVoyagerApi::class)
class UpdatesBatchingTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ContentSessions.provider = null
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        justRun { showSecondaryRouteBlocked() }
        justRun { showIncognitoBlocked() }
        justRun { showSyncRouteBlocked() }
        justRun { showStaleViewBlocked() }
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.identities(any(), any()) } answers {
            secondArg<List<SecondaryContentIdentity>>().map {
                it.copy(
                    editionGeneration = 1L,
                    itemGeneration = 1L,
                    editionBindings = emptySet(),
                    itemBindings = emptySet(),
                )
            }
        }
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        unmockkObject(SecondaryContentRows)
        unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        Dispatchers.resetMain()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `updates screen uses batch row loader once instead of per-row parent and child queries`(stack: Stack) =
        runBlocking<Unit> {
            val holder = "UpdatesBatching-${UUID.randomUUID()}"
            val cache = MutableSharedFlow<Unit>(replay = 1).apply { tryEmit(Unit) }
            val library = mockk<LibraryPreferences>()
            every { library.mangaLastUpdatedTimestamp().get() } returns 0L
            every { library.mangaLastUpdatedTimestamp().changes() } returns flowOf(0L)
            every { library.animeLastUpdatedTimestamp().get() } returns 0L
            every { library.animeLastUpdatedTimestamp().changes() } returns flowOf(0L)
            val batchCalls = AtomicInteger(0)
            try {
                if (stack == Stack.MANGA) {
                    val parent = Manga.create().copy(id = 7, source = 1, url = "/title", favorite = true)
                    val chapters = listOf(
                        Chapter.create().copy(id = 11, mangaId = 7, url = "/c1"),
                        Chapter.create().copy(id = 12, mangaId = 7, url = "/c2"),
                        Chapter.create().copy(id = 13, mangaId = 7, url = "/c3"),
                    )
                    val getParent = mockk<GetManga>()
                    val getChild = mockk<GetChapter>()
                    val privacy = mockk<GetMangaIncognitoState>()
                    every { privacy.await(any()) } returns false
                    every { privacy.subscribe(any()) } returns MutableStateFlow(false)
                    val downloads = mockk<MangaDownloadManager>()
                    every { downloads.queueState } returns MutableStateFlow<List<MangaDownload>>(emptyList())
                    every { downloads.getQueuedDownloadsByChapterId() } returns emptyMap()
                    every { downloads.isChapterDownloaded(any(), any(), any(), any()) } returns false
                    every { downloads.statusFlow() } returns emptyFlow()
                    every { downloads.progressFlow() } returns emptyFlow()
                    val downloadCache = mockk<MangaDownloadCache>()
                    every { downloadCache.changes } returns cache
                    val updates = mockk<GetMangaUpdates>()
                    every { updates.subscribe(any()) } returns flowOf(
                        chapters.map { chapter ->
                            MangaUpdatesWithRelations(
                                parent.id, "Title", chapter.id, "Ch", null, false, false, 0,
                                parent.source, 1, parent.asMangaCover(),
                            )
                        },
                    )
                    val model = ScreenModelStore.getOrPut<MangaUpdatesScreenModel>(holder, "manga") {
                        MangaUpdatesScreenModel(
                            sourceManager = mockk(),
                            getIncognitoState = privacy,
                            downloadManager = downloads,
                            downloadCache = downloadCache,
                            setReadStatus = mockk(),
                            getUpdates = updates,
                            getManga = getParent,
                            getChapter = getChild,
                            libraryPreferences = library,
                            loadUpdateRows = { parentIds, chapterIds ->
                                batchCalls.incrementAndGet()
                                parentIds shouldBe listOf(7L, 7L, 7L)
                                chapterIds shouldBe listOf(11L, 12L, 13L)
                                mapOf(7L to SecondaryContentRows.UpdateParent(7L, 1L, "/title")) to
                                    chapters.associateBy { it.id }
                            },
                        )
                    }
                    val rendered = withTimeout(5_000) { model.state.first { !it.isLoading } }
                    rendered.items.size shouldBe 3
                    batchCalls.get() shouldBe 1
                    coVerify(exactly = 0) { getParent.await(any()) }
                    coVerify(exactly = 0) { getChild.await(any()) }
                } else {
                    val parent = Anime.create().copy(id = 7, source = 1, url = "/title", favorite = true)
                    val episodes = listOf(
                        Episode.create().copy(id = 11, animeId = 7, url = "/e1"),
                        Episode.create().copy(id = 12, animeId = 7, url = "/e2"),
                        Episode.create().copy(id = 13, animeId = 7, url = "/e3"),
                    )
                    val getParent = mockk<GetAnime>()
                    val getChild = mockk<GetEpisode>()
                    val privacy = mockk<GetAnimeIncognitoState>()
                    every { privacy.await(any()) } returns false
                    every { privacy.subscribe(any()) } returns MutableStateFlow(false)
                    val downloads = mockk<AnimeDownloadManager>()
                    every { downloads.queueState } returns MutableStateFlow<List<AnimeDownload>>(emptyList())
                    every { downloads.getQueuedDownloadsByEpisodeId() } returns emptyMap()
                    every { downloads.isEpisodeDownloaded(any(), any(), any(), any()) } returns false
                    every { downloads.statusFlow() } returns emptyFlow()
                    every { downloads.progressFlow() } returns emptyFlow()
                    val downloadCache = mockk<AnimeDownloadCache>()
                    every { downloadCache.changes } returns cache
                    val updates = mockk<GetAnimeUpdates>()
                    every { updates.subscribe(any()) } returns flowOf(
                        episodes.map { episode ->
                            AnimeUpdatesWithRelations(
                                parent.id, "Title", episode.id, "Ep", null, false, false, false,
                                0, 0, parent.source, 1, parent.asAnimeCover(),
                            )
                        },
                    )
                    val downloadPrefs = mockk<DownloadPreferences>()
                    every { downloadPrefs.useExternalDownloader().get() } returns false
                    val model = ScreenModelStore.getOrPut<AnimeUpdatesScreenModel>(holder, "anime") {
                        AnimeUpdatesScreenModel(
                            sourceManager = mockk(),
                            getIncognitoState = privacy,
                            downloadManager = downloads,
                            downloadCache = downloadCache,
                            setSeenStatus = mockk(),
                            getUpdates = updates,
                            getAnime = getParent,
                            getEpisode = getChild,
                            libraryPreferences = library,
                            downloadPreferences = downloadPrefs,
                            loadUpdateRows = { parentIds, episodeIds ->
                                batchCalls.incrementAndGet()
                                parentIds shouldBe listOf(7L, 7L, 7L)
                                episodeIds shouldBe listOf(11L, 12L, 13L)
                                mapOf(7L to SecondaryContentRows.UpdateParent(7L, 1L, "/title")) to
                                    episodes.associateBy { it.id }
                            },
                        )
                    }
                    val rendered = withTimeout(5_000) { model.state.first { !it.isLoading } }
                    rendered.items.size shouldBe 3
                    batchCalls.get() shouldBe 1
                    coVerify(exactly = 0) { getParent.await(any()) }
                    coVerify(exactly = 0) { getChild.await(any()) }
                }
            } finally {
                disposeAndJoinScreenModels(holder)
            }
        }
}
