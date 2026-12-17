package tachiyomi.domain.category.anime.interactor

import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.repository.AnimeCategoryRepository
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryUpdate

class HideAnimeCategory(
    private val categoryRepository: AnimeCategoryRepository,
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
        val current = categoryRepository.getAllAnimeCategories().firstOrNull { it.id == category.id }
            ?: return@withNonCancellableContext Result.Expired
        if (!isCurrent()) return@withNonCancellableContext Result.Expired
        val update = CategoryUpdate(
            id = category.id,
            hidden = !current.hidden,
        )

        try {
            if (!isCurrent()) return@withNonCancellableContext Result.Expired
            categoryRepository.updatePartialAnimeCategory(update)
            RenameAnimeCategory.Result.Success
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
