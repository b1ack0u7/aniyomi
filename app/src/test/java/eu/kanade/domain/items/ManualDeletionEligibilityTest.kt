package eu.kanade.domain.items

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.download.anime.interactor.DeleteEpisodeDownload
import eu.kanade.domain.download.manga.interactor.DeleteChapterDownload
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadProvider
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadProvider
import eu.kanade.tachiyomi.source.MangaSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.model.ChapterUpdate
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager

class ManualDeletionEligibilityTest {
    @AfterEach
    fun detach() {
        unmockkStatic("tachiyomi.core.common.util.lang.CoroutinesExtensionsKt")
        ContentSessions.provider = null
    }

    private fun dispatchOn(scope: CoroutineScope, jobs: MutableList<Job>) {
        mockkStatic("tachiyomi.core.common.util.lang.CoroutinesExtensionsKt")
        every { launchIO(any()) } answers {
            scope.launch(start = CoroutineStart.UNDISPATCHED, block = firstArg()).also { jobs += it }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manual completion cannot delete a bookmark already public before its commit despite a stale view snapshot`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ContentSessions.provider = null
        val jobs = mutableListOf<Job>()
        dispatchOn(this, jobs)
        val preferences = mockk<DownloadPreferences>()
        every { preferences.removeAfterMarkedAsRead().get() } returns true
        every { preferences.removeBookmarkedChapters().get() } returns false
        every { preferences.removeExcludeCategories().get() } returns emptySet()
        every { preferences.removeExcludeAnimeCategories().get() } returns emptySet()
        if (stack == Stack.MANGA) {
            val parent = Manga.create().copy(id = 7, source = 1, url = "/title")
            val old = Chapter.create().copy(id = 8, mangaId = 7, url = "/item", name = "Old")
            var current = old.copy(bookmark = true, lastPageRead = 70, name = "Current")
            val parents = mockk<MangaRepository>()
            val children = mockk<ChapterRepository>()
            coEvery { parents.getMangaById(7) } returns parent
            coEvery { children.getChapterById(8) } answers { current }
            coEvery { children.updateAllChapters(any()) } coAnswers {
                val update = firstArg<List<ChapterUpdate>>().single()
                current = current.copy(
                    read = update.read ?: current.read,
                    lastPageRead = update.lastPageRead ?: current.lastPageRead,
                )
                Unit
            }
            val sources = mockk<MangaSourceManager>()
            val source = mockk<MangaSource>()
            every { sources.get(1) } returns source
            val categories = mockk<GetMangaCategories>()
            coEvery { categories.await(7) } returns emptyList()
            val provider = mockk<MangaDownloadProvider>()
            every { provider.findChapterDirs(any(), any(), any()) } returns (null to emptyList())
            val manager = MangaDownloadManager(
                context = mockk(), storageManager = mockk(), provider = provider, cache = mockk(relaxed = true),
                getCategories = categories, sourceManager = sources, downloadPreferences = preferences,
                downloader = mockk(relaxed = true), pendingDeleter = mockk(),
            )
            val producer = SetReadStatus(
                preferences,
                DeleteChapterDownload(sources, manager),
                parents,
                children,
                getIncognitoState = { false },
            )
            current.bookmark shouldBe true
            producer.await(true, old) shouldBe SetReadStatus.Result.Success
            jobs.toList().forEach { it.join() }
            current.read shouldBe true
            current.bookmark shouldBe true
            coVerify(exactly = 1) { children.updateAllChapters(any()) }
            verify(exactly = 0) { provider.findChapterDirs(any(), any(), any()) }
        } else {
            val parent = Anime.create().copy(id = 7, source = 1, url = "/title")
            val old = Episode.create().copy(id = 8, animeId = 7, url = "/item", name = "Old")
            var current = old.copy(bookmark = true, lastSecondSeen = 70000, name = "Current")
            val parents = mockk<AnimeRepository>()
            val children = mockk<EpisodeRepository>()
            coEvery { parents.getAnimeById(7) } returns parent
            coEvery { children.getEpisodeById(8) } answers { current }
            coEvery { children.updateAllEpisodes(any()) } coAnswers {
                val update = firstArg<List<EpisodeUpdate>>().single()
                current = current.copy(
                    seen = update.seen ?: current.seen,
                    lastSecondSeen = update.lastSecondSeen ?: current.lastSecondSeen,
                )
                Unit
            }
            val sources = mockk<AnimeSourceManager>()
            val source = mockk<AnimeSource>()
            every { sources.get(1) } returns source
            val categories = mockk<GetAnimeCategories>()
            coEvery { categories.await(7) } returns emptyList()
            val provider = mockk<AnimeDownloadProvider>()
            every { provider.findEpisodeDirs(any(), any(), any()) } returns (null to emptyList())
            val manager = AnimeDownloadManager(
                context = mockk(), storageManager = mockk(), provider = provider, cache = mockk(relaxed = true),
                getCategories = categories, sourceManager = sources, downloadPreferences = preferences,
                downloader = mockk(relaxed = true), pendingDeleter = mockk(),
            )
            val privacy = mockk<GetAnimeIncognitoState>()
            every { privacy.await(any()) } returns false
            val producer =
                SetSeenStatus(preferences, DeleteEpisodeDownload(sources, manager), parents, children, privacy)
            current.bookmark shouldBe true
            producer.await(true, old) shouldBe SetSeenStatus.Result.Success
            jobs.toList().forEach { it.join() }
            current.seen shouldBe true
            current.bookmark shouldBe true
            coVerify(exactly = 1) { children.updateAllEpisodes(any()) }
            verify(exactly = 0) { provider.findEpisodeDirs(any(), any(), any()) }
        }
    }
}
