package tachiyomi.domain.category.manga.repository

import aniyomi.domain.sync.causal.AssociationCategory
import kotlinx.coroutines.flow.Flow
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryUpdate

interface MangaCategoryRepository {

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

    suspend fun getMangaCategory(id: Long): Category?

    suspend fun getAllMangaCategories(): List<Category>

    suspend fun getAllVisibleMangaCategories(): List<Category>

    fun getAllMangaCategoriesAsFlow(): Flow<List<Category>>

    fun getAllVisibleMangaCategoriesAsFlow(): Flow<List<Category>>

    suspend fun getCategoriesByMangaId(mangaId: Long): List<Category>

    suspend fun getVisibleCategoriesByMangaId(mangaId: Long): List<Category>

    fun getCategoriesByMangaIdAsFlow(mangaId: Long): Flow<List<Category>>

    fun getVisibleCategoriesByMangaIdAsFlow(mangaId: Long): Flow<List<Category>>

    suspend fun insertMangaCategory(category: Category)

    suspend fun updatePartialMangaCategory(update: CategoryUpdate)

    suspend fun updatePartialMangaCategories(updates: List<CategoryUpdate>)

    suspend fun updateAllMangaCategoryFlags(flags: Long?)

    suspend fun deleteMangaCategory(categoryId: Long)
}
