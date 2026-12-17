package mihon.domain.items

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import mihon.domain.items.chapter.interactor.FilterChaptersForDownload
import mihon.domain.items.episode.interactor.FilterEpisodesForDownload
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.model.Episode

class CategoryReferenceDownloadSafetyTest {
    @AfterEach
    fun reset() {
        ContentSessions.provider = null
        Stack.entries.forEach { CategoryReferenceSafety.invalidate(it) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending references block automatic downloads even without provider`(stack: Stack) = runBlocking<Unit> {
        ContentSessions.provider = null
        CategoryReferenceSafety.invalidate(stack)
        val fixture = Fixture(stack)
        fixture.await() shouldBe emptyList()
        coVerify(exactly = 0) { fixture.mangaCategories.await(any()) }
        coVerify(exactly = 0) { fixture.animeCategories.await(any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SQL or preference ABA during category lookup discards automatic downloads`(stack: Stack) = runBlocking<Unit> {
        for (preferences in listOf(false, true)) {
            ContentSessions.provider = null
            CategoryReferenceSafety.setAllowed(stack, true)
            val fixture = Fixture(stack)
            fun change() {
                if (preferences) {
                    CategoryReferenceSafety.invalidatePreferences(stack)
                } else {
                    CategoryReferenceSafety.invalidate(stack)
                }
                CategoryReferenceSafety.setAllowed(stack, true)
            }
            coEvery { fixture.mangaCategories.await(any()) } answers {
                change()
                emptyList()
            }
            coEvery { fixture.animeCategories.await(any()) } answers {
                change()
                emptyList()
            }
            fixture.await() shouldBe emptyList()
        }
    }

    private class Fixture(val stack: Stack) {
        val preferences = mockk<DownloadPreferences>(relaxed = true)
        val mangaCategories = mockk<GetMangaCategories>()
        val animeCategories = mockk<GetAnimeCategories>()
        val chapters = mockk<GetChaptersByMangaId>()
        val episodes = mockk<GetEpisodesByAnimeId>()

        init {
            every { preferences.downloadNewChapters().get() } returns true
            every { preferences.downloadNewEpisodes().get() } returns true
            every { preferences.downloadNewUnreadChaptersOnly().get() } returns false
            every { preferences.downloadNewUnseenEpisodesOnly().get() } returns false
            every { preferences.downloadNewChapterCategories().get() } returns emptySet()
            every { preferences.downloadNewChapterCategoriesExclude().get() } returns emptySet()
            every { preferences.downloadNewEpisodeCategories().get() } returns emptySet()
            every { preferences.downloadNewEpisodeCategoriesExclude().get() } returns emptySet()
        }

        suspend fun await(): List<Any> = if (stack == Stack.MANGA) {
            FilterChaptersForDownload(chapters, preferences, mangaCategories).await(
                Manga.create().copy(id = 1, favorite = true),
                listOf(Chapter.create().copy(id = 2, mangaId = 1)),
            )
        } else {
            FilterEpisodesForDownload(episodes, preferences, animeCategories).await(
                Anime.create().copy(id = 1, favorite = true),
                listOf(Episode.create().copy(id = 2, animeId = 1)),
            )
        }
    }
}
