package tachiyomi.domain.category.manga.interactor

import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.manga.repository.MangaCategoryRepository
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryUpdate

class HideMangaCategory(
    private val categoryRepository: MangaCategoryRepository,
    private val requireUnbound: Boolean = false,
) {

    suspend fun await(category: Category, isCurrent: () -> Boolean = { true }) = withNonCancellableContext {
        if (category.isSystemCategory || !isCurrent()) return@withNonCancellableContext Result.Expired
        if (requireUnbound) {
            return@withNonCancellableContext try {
                categoryRepository.toggleUnboundCategoryHidden(category.id, isCurrent)
                Result.Success
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
                Result.InternalError(e)
            }
        }
        val current = categoryRepository.getAllMangaCategories().firstOrNull { it.id == category.id }
            ?: return@withNonCancellableContext Result.Expired
        if (!isCurrent()) return@withNonCancellableContext Result.Expired
        val update = CategoryUpdate(
            id = category.id,
            hidden = !current.hidden,
        )

        try {
            if (!isCurrent()) return@withNonCancellableContext Result.Expired
            categoryRepository.updatePartialMangaCategory(update)
            Result.Success
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            Result.InternalError(e)
        }
    }

    sealed class Result {
        data object Expired : Result()
        data object Success : Result()
        data class InternalError(val error: Throwable) : Result()
    }
}
