package tachiyomi.domain.history.manga.interactor

import aniyomi.domain.sync.causal.HistoryDeletionDecision
import aniyomi.domain.sync.causal.Stack
import tachiyomi.domain.history.manga.model.MangaHistoryWithRelations
import tachiyomi.domain.history.manga.repository.MangaHistoryRepository
import tachiyomi.domain.history.model.HistoryEntryIdentity

class RemoveMangaHistory(
    private val repository: MangaHistoryRepository,
) {

    suspend fun preview(
        editionId: Long? = null,
        itemId: Long? = null,
        privateNow: () -> Boolean = { false },
    ): HistoryDeletionDecision = HistoryDeletionDecision.capture(Stack.MANGA, editionId, itemId, privateNow)

    suspend fun previewObserved(
        editionId: Long,
        itemId: Long?,
        identity: HistoryEntryIdentity,
        privateNow: () -> Boolean = { false },
    ): HistoryDeletionDecision = HistoryDeletionDecision.captureObserved(
        Stack.MANGA,
        editionId,
        itemId,
        identity,
        privateNow,
    )

    suspend fun awaitAll(
        decision: HistoryDeletionDecision? = null,
        privateNow: () -> Boolean = { false },
    ): Boolean {
        val observed = decision ?: preview(privateNow = privateNow)
        require(observed.stack == Stack.MANGA && observed.editionLocalId == null)
        if (observed.confirm(privateNow)) return true
        return repository.clearLegacyHistory(null, null, null, true) { observed.isCurrent(privateNow) }
    }

    suspend fun await(
        history: MangaHistoryWithRelations,
        decision: HistoryDeletionDecision? = null,
        privateNow: () -> Boolean = {
            false
        },
    ) {
        val identity = checkNotNull(history.identity) { "History identity must be observed" }
        val observed = decision ?: previewObserved(history.mangaId, history.chapterId, identity, privateNow)
        check(observed.matchesIdentity(identity)) { "History confirmation belongs to another observation" }
        require(observed.stack == Stack.MANGA && observed.editionLocalId == history.mangaId)
        require(observed.itemLocalId == history.chapterId)
        if (observed.confirm(privateNow)) return
        repository.clearLegacyHistory(
            observed.editionLocalId,
            history.id,
            observed.itemLocalId,
            false,
            observed.observedIdentity,
        ) {
            observed.isCurrent(privateNow)
        }
    }

    suspend fun awaitTitle(
        history: MangaHistoryWithRelations,
        decision: HistoryDeletionDecision,
        privateNow: () -> Boolean = { false },
    ) {
        check(decision.itemLocalId == null && decision.matchesIdentity(history.identity)) {
            "History confirmation belongs to another observation"
        }
        await(history.mangaId, decision, privateNow)
    }

    suspend fun await(mangaId: Long, decision: HistoryDeletionDecision? = null, privateNow: () -> Boolean = { false }) {
        val observed = decision ?: preview(mangaId, null, privateNow)
        require(observed.stack == Stack.MANGA && observed.editionLocalId == mangaId)
        require(observed.itemLocalId == null)
        if (observed.confirm(privateNow)) return
        repository.clearLegacyHistory(observed.editionLocalId, null, null, false, observed.observedIdentity) {
            observed.isCurrent(privateNow)
        }
    }

    suspend fun awaitDelete(
        mangaId: Long,
        decision: HistoryDeletionDecision? = null,
        privateNow: () -> Boolean = {
            false
        },
    ) {
        val observed = decision ?: preview(mangaId, null, privateNow)
        require(observed.stack == Stack.MANGA && observed.editionLocalId == mangaId)
        require(observed.itemLocalId == null)
        if (observed.confirm(privateNow)) return
        repository.clearLegacyHistory(observed.editionLocalId, null, null, true, observed.observedIdentity) {
            observed.isCurrent(privateNow)
        }
    }
}
