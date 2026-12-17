package tachiyomi.domain.category.anime.repository

import aniyomi.domain.sync.causal.AssociationCategory
import kotlinx.coroutines.flow.Flow
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryUpdate

interface AnimeCategoryRepository {

    suspend fun updateUnboundCategories(updates: List<CategoryUpdate>, isCurrent: () -> Boolean): Unit =
        error("Guarded category writer is unavailable")

    suspend fun previewCategoryDeletion(categoryId: Long): AssociationCategory? =
        error("Category deletion preview is unavailable")

    suspend fun deleteUnboundCategory(preview: AssociationCategory, isCurrent: () -> Boolean): Unit =
        error("Category deletion preview is unavailable")

    suspend fun deleteUnboundCategory(categoryId: Long, isCurrent: () -> Boolean): Unit =
        error("Guarded category deletion is unavailable")

    suspend fun toggleUnboundCategoryHidden(categoryId: Long, isCurrent: () -> Boolean): Unit =
        error("Guarded category presentation is unavailable")

    suspend fun getAnimeCategory(id: Long): Category?

    suspend fun getAllAnimeCategories(): List<Category>

    suspend fun getAllVisibleAnimeCategories(): List<Category>

    fun getAllAnimeCategoriesAsFlow(): Flow<List<Category>>

    fun getAllVisibleAnimeCategoriesAsFlow(): Flow<List<Category>>

    suspend fun getCategoriesByAnimeId(animeId: Long): List<Category>

    suspend fun getVisibleCategoriesByAnimeId(animeId: Long): List<Category>

    fun getCategoriesByAnimeIdAsFlow(animeId: Long): Flow<List<Category>>

    fun getVisibleCategoriesByAnimeIdAsFlow(animeId: Long): Flow<List<Category>>

    suspend fun insertAnimeCategory(category: Category)

    suspend fun updatePartialAnimeCategory(update: CategoryUpdate)

    suspend fun updatePartialAnimeCategories(updates: List<CategoryUpdate>)

    suspend fun updateAllAnimeCategoryFlags(flags: Long?)

    suspend fun deleteAnimeCategory(categoryId: Long)
}
