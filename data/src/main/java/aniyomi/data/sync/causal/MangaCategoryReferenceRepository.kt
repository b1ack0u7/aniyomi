package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CategoryReferenceBoundary
import aniyomi.domain.sync.causal.CategoryReferencePersistence
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.CategoryReferenceSnapshot
import aniyomi.domain.sync.causal.Stack
import app.cash.sqldelight.Query
import tachiyomi.data.handlers.manga.MangaDatabaseHandler

class MangaCategoryReferenceRepository(
    private val handler: MangaDatabaseHandler,
) : CategoryReferencePersistence {
    private val invalidation = Query.Listener { CategoryReferenceSafety.invalidate(Stack.MANGA) }
    private var observing = false

    override suspend fun categoryReferenceSnapshot(): CategoryReferenceSnapshot = handler.await(inTransaction = true) {
        if (!observing) {
            syncCategoryReferencesQueries.categoryReferenceIdentities().addListener(invalidation)
            syncCategoryReferencesQueries.categoryReferenceBoundaries().addListener(invalidation)
            observing = true
        }
        CategoryReferenceSnapshot(
            syncCategoryReferencesQueries.categoryReferenceIdentities().executeAsList()
                .associate { it.local_id to it.identity },
            syncCategoryReferencesQueries.categoryReferenceBoundaries().executeAsList().map {
                CategoryReferenceBoundary(it.id, it.local_id, it.previous_identity, it.reason)
            },
        )
    }

    override suspend fun acknowledgeCategoryReferences(boundaryIds: Set<Long>, isCurrent: () -> Boolean) {
        handler.await(inTransaction = true) {
            check(isCurrent()) { "Category reference context expired" }
            boundaryIds.forEach {
                check(isCurrent()) { "Category reference context expired" }
                syncCategoryReferencesQueries.acknowledgeCategoryReferenceBoundary(it)
            }
            check(isCurrent()) { "Category reference context expired" }
        }
    }
}
