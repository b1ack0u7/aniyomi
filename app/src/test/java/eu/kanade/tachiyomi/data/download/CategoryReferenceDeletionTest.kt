package eu.kanade.tachiyomi.data.download

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadPendingDeleter
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadPendingDeleter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class CategoryReferenceDeletionTest {
    @BeforeEach
    fun installCheckedBridge() {
        mockkObject(LocalCategoryReferences)
        Stack.entries.forEach { CategoryReferenceSafety.setAllowed(it, true) }
        coEvery { LocalCategoryReferences.refresh(any()) } returns true
    }

    @AfterEach
    fun closeBridge() {
        unmockkObject(LocalCategoryReferences)
        Stack.entries.forEach { CategoryReferenceSafety.setAllowed(it, false) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `current local rule queues the eligible completed item`(stack: Stack) = runBlocking {
        exercise(stack, expected = true) {}
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SQL identity change while loading membership prevents a deletion order even after reopening`(stack: Stack) =
        runBlocking {
            exercise(stack, expected = false) {
                CategoryReferenceSafety.invalidate(stack)
                CategoryReferenceSafety.setAllowed(stack, true)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a later local preference decision cannot authorize the earlier deletion callback`(stack: Stack) =
        runBlocking {
            exercise(stack, expected = false) {
                CategoryReferenceSafety.invalidatePreferences(stack)
                CategoryReferenceSafety.setAllowed(stack, true)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `the other stack pending boundary does not suppress this stack local rule`(stack: Stack) = runBlocking {
        exercise(stack, expected = true) {
            CategoryReferenceSafety.invalidate(if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA)
        }
    }

    private suspend fun exercise(stack: Stack, expected: Boolean, duringMembershipRead: () -> Unit) {
        if (stack == Stack.MANGA) manga(expected, duringMembershipRead) else anime(expected, duringMembershipRead)
    }

    private suspend fun manga(expected: Boolean, duringMembershipRead: () -> Unit) {
        val categories = mockk<GetMangaCategories>()
        val preferences = mockk<DownloadPreferences>()
        val pending = mockk<MangaDownloadPendingDeleter>(relaxed = true)
        every { preferences.removeExcludeCategories().get() } returns emptySet()
        every { preferences.removeBookmarkedChapters().get() } returns false
        coEvery { categories.await(11) } coAnswers {
            duringMembershipRead()
            listOf(Category(7, "Personal", 0, 0, false))
        }
        val manager = MangaDownloadManager(
            context = mockk(),
            storageManager = mockk(),
            provider = mockk(),
            cache = mockk(),
            getCategories = categories,
            sourceManager = mockk(),
            downloadPreferences = preferences,
            downloader = mockk(),
            pendingDeleter = pending,
        )
        val parent = Manga.create().copy(id = 11)
        val item = Chapter.create().copy(id = 19, mangaId = 11, read = true)
        manager.enqueueChaptersToDelete(listOf(item), parent)
        coVerify(exactly = 1) { categories.await(11) }
        verify(exactly = if (expected) 1 else 0) { pending.addChapters(listOf(item), parent) }
    }

    private suspend fun anime(expected: Boolean, duringMembershipRead: () -> Unit) {
        val categories = mockk<GetAnimeCategories>()
        val preferences = mockk<DownloadPreferences>()
        val pending = mockk<AnimeDownloadPendingDeleter>(relaxed = true)
        every { preferences.removeExcludeAnimeCategories().get() } returns emptySet()
        every { preferences.removeBookmarkedChapters().get() } returns false
        coEvery { categories.await(11) } coAnswers {
            duringMembershipRead()
            listOf(Category(7, "Personal", 0, 0, false))
        }
        val manager = AnimeDownloadManager(
            context = mockk(),
            storageManager = mockk(),
            provider = mockk(),
            cache = mockk(),
            getCategories = categories,
            sourceManager = mockk(),
            downloadPreferences = preferences,
            downloader = mockk(),
            pendingDeleter = pending,
        )
        val parent = Anime.create().copy(id = 11)
        val item = Episode.create().copy(id = 19, animeId = 11, seen = true)
        manager.enqueueEpisodesToDelete(listOf(item), parent)
        coVerify(exactly = 1) { categories.await(11) }
        verify(exactly = if (expected) 1 else 0) { pending.addEpisodes(listOf(item), parent) }
    }
}
