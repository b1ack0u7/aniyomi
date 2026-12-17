package tachiyomi.domain.category.manga.interactor

import aniyomi.domain.sync.causal.AssociationCategory
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.manga.repository.MangaCategoryRepository
import tachiyomi.domain.category.model.CategoryUpdate
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences

class DeleteMangaCategory(
    private val categoryRepository: MangaCategoryRepository,
    private val libraryPreferences: LibraryPreferences,
    private val downloadPreferences: DownloadPreferences,
    private val requireUnbound: Boolean = false,
) {

    suspend fun preview(categoryId: Long): AssociationCategory {
        require(categoryId > 0) { "System category is not editable" }
        return requireNotNull(categoryRepository.previewCategoryDeletion(categoryId))
    }

    suspend fun await(categoryId: Long, isCurrent: () -> Boolean = { true }) =
        awaitInternal(categoryId, null, isCurrent)

    suspend fun await(preview: AssociationCategory, isCurrent: () -> Boolean = { true }) =
        awaitInternal(preview.localId, preview, isCurrent)

    private suspend fun awaitInternal(
        categoryId: Long,
        preview: AssociationCategory?,
        isCurrent: () -> Boolean,
    ) = withNonCancellableContext {
        if (!isCurrent()) return@withNonCancellableContext Result.Expired
        try {
            if (!isCurrent()) return@withNonCancellableContext Result.Expired
            if (preview != null) {
                categoryRepository.deleteUnboundCategory(preview, isCurrent)
            } else if (requireUnbound) {
                error("Category deletion requires an observed preview")
            } else {
                categoryRepository.deleteMangaCategory(categoryId)
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            return@withNonCancellableContext Result.InternalError(e)
        }

        val categories = if (requireUnbound) emptyList() else categoryRepository.getAllMangaCategories()
        val updates = categories.mapIndexed { index, category ->
            CategoryUpdate(
                id = category.id,
                order = index.toLong(),
            )
        }

        val localReferencesRemain = libraryPreferences.defaultMangaCategory().get().toLong() == categoryId ||
            listOf(
                libraryPreferences.mangaUpdateCategories(),
                libraryPreferences.mangaUpdateCategoriesExclude(),
                downloadPreferences.removeExcludeCategories(),
                downloadPreferences.downloadNewChapterCategories(),
                downloadPreferences.downloadNewChapterCategoriesExclude(),
            ).any { categoryId.toString() in it.get() }

        try {
            if (!requireUnbound) categoryRepository.updatePartialMangaCategories(updates)
            if (localReferencesRemain) Result.LocalReferencesPending else Result.Success
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            Result.InternalError(e)
        }
    }

    sealed interface Result {
        data object Expired : Result
        data object Success : Result
        data object LocalReferencesPending : Result
        data class InternalError(val error: Throwable) : Result
    }
}
