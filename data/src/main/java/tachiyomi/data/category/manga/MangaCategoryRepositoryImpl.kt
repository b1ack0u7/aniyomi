package tachiyomi.data.category.manga

import aniyomi.data.sync.causal.categoryDeletionSnapshot
import aniyomi.domain.sync.causal.AssociationCategory
import kotlinx.coroutines.flow.Flow
import tachiyomi.data.Database
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.category.manga.repository.MangaCategoryRepository
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryContextRequiredException
import tachiyomi.domain.category.model.CategoryUpdate

class MangaCategoryRepositoryImpl(
    private val handler: MangaDatabaseHandler,
) : MangaCategoryRepository {

    override suspend fun updateUnboundCategories(updates: List<CategoryUpdate>, isCurrent: () -> Boolean) {
        handler.await(inTransaction = true) {
            check(isCurrent()) { "Category context expired" }
            updates.forEach { update ->
                require(update.id > 0)
                if (syncOrganizationQueries.getCategoryOwners(update.id).executeAsList().isNotEmpty()) {
                    throw CategoryContextRequiredException()
                }
            }
            updates.forEach { update ->
                check(isCurrent()) { "Category context expired" }
                updatePartialBlocking(update)
            }
            check(isCurrent()) { "Category context expired" }
        }
    }

    override suspend fun previewCategoryDeletion(categoryId: Long): AssociationCategory? =
        handler.await(inTransaction = true) { categoryDeletionSnapshot(categoryId) }

    override suspend fun deleteUnboundCategory(preview: AssociationCategory, isCurrent: () -> Boolean) {
        handler.await(inTransaction = true) {
            check(isCurrent()) { "Category context expired" }
            require(preview.localId > 0 && preview == categoryDeletionSnapshot(preview.localId)) {
                "Category deletion preview changed"
            }
            if (syncOrganizationQueries.getBoundCategoryCount().executeAsOne() != 0L) {
                throw CategoryContextRequiredException()
            }
            categoryQueries.delete(preview.localId)
            categoryQueries.getCategories().executeAsList().filter { it.id > 0 }.forEachIndexed { index, row ->
                check(isCurrent()) { "Category context expired" }
                syncOrganizationQueries.orderCategory(index.toLong(), row.id)
            }
            check(isCurrent()) { "Category context expired" }
        }
    }

    override suspend fun deleteUnboundCategory(categoryId: Long, isCurrent: () -> Boolean) {
        handler.await(inTransaction = true) {
            check(isCurrent()) { "Category context expired" }
            require(categoryId > 0)
            if (syncOrganizationQueries.getBoundCategoryCount().executeAsOne() != 0L) {
                throw CategoryContextRequiredException()
            }
            categoryQueries.delete(categoryId)
            categoryQueries.getCategories().executeAsList().filter { it.id > 0 }.forEachIndexed { index, row ->
                check(isCurrent()) { "Category context expired" }
                syncOrganizationQueries.orderCategory(index.toLong(), row.id)
            }
            check(isCurrent()) { "Category context expired" }
        }
    }

    override suspend fun toggleUnboundCategoryHidden(categoryId: Long, isCurrent: () -> Boolean) {
        handler.await(inTransaction = true) {
            check(isCurrent()) { "Category context expired" }
            require(categoryId > 0)
            if (syncOrganizationQueries.getCategoryOwners(categoryId).executeAsList().isNotEmpty()) {
                throw CategoryContextRequiredException()
            }
            syncOrganizationQueries.toggleCategoryHidden(categoryId)
            check(isCurrent()) { "Category context expired" }
        }
    }

    override suspend fun getMangaCategory(id: Long): Category? {
        return handler.awaitOneOrNull {
            syncCategoryReferencesQueries.categoryWithReference(id, ::mapCategoryWithReference)
        }
    }

    override suspend fun getAllMangaCategories(): List<Category> {
        return handler.awaitList { syncCategoryReferencesQueries.categoriesWithReference(::mapCategoryWithReference) }
    }

    override suspend fun getAllVisibleMangaCategories(): List<Category> {
        return handler.awaitList {
            syncCategoryReferencesQueries.visibleCategoriesWithReference(::mapCategoryWithReference)
        }
    }

    override fun getAllMangaCategoriesAsFlow(): Flow<List<Category>> {
        return handler.subscribeToList {
            syncCategoryReferencesQueries.categoriesWithReference(::mapCategoryWithReference)
        }
    }

    override fun getAllVisibleMangaCategoriesAsFlow(): Flow<List<Category>> {
        return handler.subscribeToList {
            syncCategoryReferencesQueries.visibleCategoriesWithReference(::mapCategoryWithReference)
        }
    }

    override suspend fun getCategoriesByMangaId(mangaId: Long): List<Category> {
        return handler.awaitList {
            categoryQueries.getCategoriesByMangaId(mangaId, ::mapCategory)
        }
    }

    override suspend fun getVisibleCategoriesByMangaId(mangaId: Long): List<Category> {
        return handler.awaitList {
            categoryQueries.getVisibleCategoriesByMangaId(mangaId, ::mapCategory)
        }
    }

    override fun getCategoriesByMangaIdAsFlow(mangaId: Long): Flow<List<Category>> {
        return handler.subscribeToList {
            categoryQueries.getCategoriesByMangaId(mangaId, ::mapCategory)
        }
    }

    override fun getVisibleCategoriesByMangaIdAsFlow(mangaId: Long): Flow<List<Category>> {
        return handler.subscribeToList {
            categoryQueries.getVisibleCategoriesByMangaId(mangaId, ::mapCategory)
        }
    }

    override suspend fun insertMangaCategory(category: Category) {
        handler.await {
            categoryQueries.insert(
                name = category.name,
                order = category.order,
                flags = category.flags,
            )
        }
    }

    override suspend fun updatePartialMangaCategory(update: CategoryUpdate) {
        handler.await {
            updatePartialBlocking(update)
        }
    }

    override suspend fun updatePartialMangaCategories(updates: List<CategoryUpdate>) {
        handler.await(inTransaction = true) {
            for (update in updates) {
                updatePartialBlocking(update)
            }
        }
    }

    private fun Database.updatePartialBlocking(update: CategoryUpdate) {
        categoryQueries.update(
            name = update.name,
            order = update.order,
            flags = update.flags,
            hidden = update.hidden?.let { if (it) 1L else 0L },
            categoryId = update.id,
        )
    }

    override suspend fun updateAllMangaCategoryFlags(flags: Long?) {
        handler.await {
            categoryQueries.updateAllFlags(flags)
        }
    }

    override suspend fun deleteMangaCategory(categoryId: Long) {
        handler.await {
            categoryQueries.delete(
                categoryId = categoryId,
            )
        }
    }

    private fun mapCategoryWithReference(
        id: Long,
        name: String,
        order: Long,
        flags: Long,
        hidden: Long,
        referenceIdentity: String?,
    ): Category = mapCategory(id, name, order, flags, hidden).copy(referenceIdentity = referenceIdentity)

    private fun mapCategory(
        id: Long,
        name: String,
        order: Long,
        flags: Long,
        hidden: Long,
    ): Category {
        return Category(
            id = id,
            name = name,
            order = order,
            flags = flags,
            hidden = hidden == 1L,
        )
    }
}
