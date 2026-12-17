package tachiyomi.domain.category

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.anime.interactor.CreateAnimeCategoryWithName
import tachiyomi.domain.category.anime.interactor.DeleteAnimeCategory
import tachiyomi.domain.category.anime.interactor.RenameAnimeCategory
import tachiyomi.domain.category.anime.interactor.ReorderAnimeCategory
import tachiyomi.domain.category.anime.repository.AnimeCategoryRepository
import tachiyomi.domain.category.manga.interactor.CreateMangaCategoryWithName
import tachiyomi.domain.category.manga.interactor.DeleteMangaCategory
import tachiyomi.domain.category.manga.interactor.RenameMangaCategory
import tachiyomi.domain.category.manga.interactor.ReorderMangaCategory
import tachiyomi.domain.category.manga.repository.MangaCategoryRepository
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryUpdate
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.anime.model.AnimeLibrarySort
import tachiyomi.domain.library.manga.model.MangaLibrarySort
import tachiyomi.domain.library.service.LibraryPreferences

class SecondaryCategoryInteractorTest {
    private val manga = mockk<MangaCategoryRepository>(relaxed = true)
    private val anime = mockk<AnimeCategoryRepository>(relaxed = true)
    private val preferences = mockk<LibraryPreferences>(relaxed = true)
    private val downloads = mockk<DownloadPreferences>(relaxed = true)
    private val first = Category(id = 1, name = "First", order = 0, flags = 0, hidden = false)
    private val second = first.copy(id = 2, name = "Second", order = 1)

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public legacy create preserves name next order and configured sorting flags`(
        stack: Stack,
    ) = runBlocking<Unit> {
        if (stack == Stack.MANGA) {
            val sort = MangaLibrarySort.default
            every { preferences.mangaSortingMode().get() } returns sort
            coEvery { manga.getAllMangaCategories() } returns listOf(first, second)
            CreateMangaCategoryWithName(manga, preferences).await("Third") shouldBe
                CreateMangaCategoryWithName.Result.Success
            coVerify(exactly = 1) {
                manga.insertMangaCategory(
                    Category(
                        id = 0,
                        name = "Third",
                        order = 2,
                        flags = sort.type.flag or sort.direction.flag,
                        hidden = false,
                    ),
                )
            }
        } else {
            val sort = AnimeLibrarySort.default
            every { preferences.animeSortingMode().get() } returns sort
            coEvery { anime.getAllAnimeCategories() } returns listOf(first, second)
            CreateAnimeCategoryWithName(anime, preferences).await("Third") shouldBe
                CreateAnimeCategoryWithName.Result.Success
            coVerify(exactly = 1) {
                anime.insertAnimeCategory(
                    Category(
                        id = 0,
                        name = "Third",
                        order = 2,
                        flags = sort.type.flag or sort.direction.flag,
                        hidden = false,
                    ),
                )
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public legacy reorder preserves its complete order update`(stack: Stack) = runBlocking<Unit> {
        val expected = listOf(CategoryUpdate(id = 2, order = 0), CategoryUpdate(id = 1, order = 1))
        if (stack == Stack.MANGA) {
            coEvery { manga.getAllMangaCategories() } returns listOf(first, second)
            ReorderMangaCategory(manga).await(first, 1) shouldBe ReorderMangaCategory.Result.Success
            coVerify(exactly = 1) { manga.updatePartialMangaCategories(expected) }
        } else {
            coEvery { anime.getAllAnimeCategories() } returns listOf(first, second)
            ReorderAnimeCategory(anime).await(first, 1) shouldBe ReorderAnimeCategory.Result.Success
            coVerify(exactly = 1) { anime.updatePartialAnimeCategories(expected) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired rename and delete do not dispatch their first writes`(stack: Stack) = runBlocking<Unit> {
        if (stack == Stack.MANGA) {
            RenameMangaCategory(manga).await(first, "Other", isCurrent = { false }) shouldBe
                RenameMangaCategory.Result.Expired
            DeleteMangaCategory(manga, preferences, downloads).await(1, isCurrent = { false }) shouldBe
                DeleteMangaCategory.Result.Expired
            confirmVerified(manga, preferences, downloads)
        } else {
            RenameAnimeCategory(anime).await(first, "Other", isCurrent = { false }) shouldBe
                RenameAnimeCategory.Result.Expired
            DeleteAnimeCategory(anime, preferences, downloads).await(1, isCurrent = { false }) shouldBe
                DeleteAnimeCategory.Result.Expired
            confirmVerified(anime, preferences, downloads)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public deletion completes its local cleanup after the first commit even if context then expires`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            var current = true
            if (stack == Stack.MANGA) {
                coEvery { manga.deleteMangaCategory(1) } answers { current = false }
                coEvery { manga.getAllMangaCategories() } returns listOf(second)
                every { preferences.defaultMangaCategory().get() } returns 0
                every { preferences.mangaUpdateCategories().get() } returns emptySet()
                every { preferences.mangaUpdateCategoriesExclude().get() } returns emptySet()
                every { downloads.removeExcludeCategories().get() } returns emptySet()
                every { downloads.downloadNewChapterCategories().get() } returns emptySet()
                every { downloads.downloadNewChapterCategoriesExclude().get() } returns emptySet()
                DeleteMangaCategory(manga, preferences, downloads).await(1, isCurrent = { current }) shouldBe
                    DeleteMangaCategory.Result.Success
                coVerify(exactly = 1) { manga.deleteMangaCategory(1) }
                coVerify(exactly = 1) { manga.updatePartialMangaCategories(listOf(CategoryUpdate(id = 2, order = 0))) }
            } else {
                coEvery { anime.deleteAnimeCategory(1) } answers { current = false }
                coEvery { anime.getAllAnimeCategories() } returns listOf(second)
                every { preferences.defaultAnimeCategory().get() } returns 0
                every { preferences.animeUpdateCategories().get() } returns emptySet()
                every { preferences.animeUpdateCategoriesExclude().get() } returns emptySet()
                every { downloads.removeExcludeAnimeCategories().get() } returns emptySet()
                every { downloads.downloadNewEpisodeCategories().get() } returns emptySet()
                every { downloads.downloadNewEpisodeCategoriesExclude().get() } returns emptySet()
                DeleteAnimeCategory(anime, preferences, downloads).await(1, isCurrent = { current }) shouldBe
                    DeleteAnimeCategory.Result.Success
                coVerify(exactly = 1) { anime.deleteAnimeCategory(1) }
                coVerify(exactly = 1) { anime.updatePartialAnimeCategories(listOf(CategoryUpdate(id = 2, order = 0))) }
            }
            current shouldBe false
        }
}
