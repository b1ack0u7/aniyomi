package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.anime.interactor.HideAnimeCategory
import tachiyomi.domain.category.anime.repository.AnimeCategoryRepository
import tachiyomi.domain.category.manga.interactor.HideMangaCategory
import tachiyomi.domain.category.manga.repository.MangaCategoryRepository
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryUpdate

class CategoryPresentationTest {
    private val stale = Category(1, "Old", 0, 0, false)

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `hidden toggle uses current value and updates no shared fields`(stack: Stack) = runTest {
        val updates = mutableListOf<CategoryUpdate>()
        if (stack == Stack.MANGA) {
            val repository = mockk<MangaCategoryRepository>(relaxed = true)
            coEvery { repository.getAllMangaCategories() } returns listOf(stale.copy(hidden = true, flags = 83))
            coEvery { repository.updatePartialMangaCategory(any()) } coAnswers { updates += firstArg<CategoryUpdate>() }
            HideMangaCategory(repository).await(stale)
        } else {
            val repository = mockk<AnimeCategoryRepository>(relaxed = true)
            coEvery { repository.getAllAnimeCategories() } returns listOf(stale.copy(hidden = true, flags = 83))
            coEvery { repository.updatePartialAnimeCategory(any()) } coAnswers { updates += firstArg<CategoryUpdate>() }
            HideAnimeCategory(repository).await(stale)
        }
        updates shouldBe listOf(CategoryUpdate(id = stale.id, hidden = false))
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `hidden toggle revalidates after internal lookup`(stack: Stack) = runTest {
        var current = true
        if (stack == Stack.MANGA) {
            val repository = mockk<MangaCategoryRepository>(relaxed = true)
            coEvery { repository.getAllMangaCategories() } coAnswers {
                current = false
                listOf(stale)
            }
            HideMangaCategory(repository).await(stale) { current }
            coVerify(exactly = 0) { repository.updatePartialMangaCategory(any()) }
        } else {
            val repository = mockk<AnimeCategoryRepository>(relaxed = true)
            coEvery { repository.getAllAnimeCategories() } coAnswers {
                current = false
                listOf(stale)
            }
            HideAnimeCategory(repository).await(stale) { current }
            coVerify(exactly = 0) { repository.updatePartialAnimeCategory(any()) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `system category never reaches hidden repository`(stack: Stack) = runTest {
        if (stack == Stack.MANGA) {
            val repository = mockk<MangaCategoryRepository>(relaxed = true)
            HideMangaCategory(repository).await(stale.copy(id = 0))
            coVerify(exactly = 0) { repository.getAllMangaCategories() }
        } else {
            val repository = mockk<AnimeCategoryRepository>(relaxed = true)
            HideAnimeCategory(repository).await(stale.copy(id = 0))
            coVerify(exactly = 0) { repository.getAllAnimeCategories() }
        }
    }
}
