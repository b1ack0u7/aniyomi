package tachiyomi.domain.history.anime.interactor

import aniyomi.domain.sync.causal.HistoryDeletionDecision
import aniyomi.domain.sync.causal.Stack
import tachiyomi.domain.history.anime.model.AnimeHistoryWithRelations
import tachiyomi.domain.history.anime.repository.AnimeHistoryRepository
import tachiyomi.domain.history.model.HistoryEntryIdentity

class RemoveAnimeHistory(
    private val repository: AnimeHistoryRepository,
) {

    suspend fun preview(
        editionId: Long? = null,
        itemId: Long? = null,
        privateNow: () -> Boolean = { false },
    ): HistoryDeletionDecision = HistoryDeletionDecision.capture(Stack.ANIME, editionId, itemId, privateNow)

    suspend fun previewObserved(
        editionId: Long,
        itemId: Long?,
        identity: HistoryEntryIdentity,
        privateNow: () -> Boolean = { false },
    ): HistoryDeletionDecision = HistoryDeletionDecision.captureObserved(
        Stack.ANIME,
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
        require(observed.stack == Stack.ANIME && observed.editionLocalId == null)
        if (observed.confirm(privateNow)) return true
        return repository.clearLegacyHistory(null, null, null, true) { observed.isCurrent(privateNow) }
    }

    suspend fun await(
        history: AnimeHistoryWithRelations,
        decision: HistoryDeletionDecision? = null,
        privateNow: () -> Boolean = {
            false
        },
    ) {
        val identity = checkNotNull(history.identity) { "History identity must be observed" }
        val observed = decision ?: previewObserved(history.animeId, history.episodeId, identity, privateNow)
        check(observed.matchesIdentity(identity)) { "History confirmation belongs to another observation" }
        require(observed.stack == Stack.ANIME && observed.editionLocalId == history.animeId)
        require(observed.itemLocalId == history.episodeId)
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
        history: AnimeHistoryWithRelations,
        decision: HistoryDeletionDecision,
        privateNow: () -> Boolean = { false },
    ) {
        check(decision.itemLocalId == null && decision.matchesIdentity(history.identity)) {
            "History confirmation belongs to another observation"
        }
        await(history.animeId, decision, privateNow)
    }

    suspend fun await(animeId: Long, decision: HistoryDeletionDecision? = null, privateNow: () -> Boolean = { false }) {
        val observed = decision ?: preview(animeId, null, privateNow)
        require(observed.stack == Stack.ANIME && observed.editionLocalId == animeId)
        require(observed.itemLocalId == null)
        if (observed.confirm(privateNow)) return
        repository.clearLegacyHistory(observed.editionLocalId, null, null, false, observed.observedIdentity) {
            observed.isCurrent(privateNow)
        }
    }

    suspend fun awaitDelete(
        animeId: Long,
        decision: HistoryDeletionDecision? = null,
        privateNow: () -> Boolean = {
            false
        },
    ) {
        val observed = decision ?: preview(animeId, null, privateNow)
        require(observed.stack == Stack.ANIME && observed.editionLocalId == animeId)
        require(observed.itemLocalId == null)
        if (observed.confirm(privateNow)) return
        repository.clearLegacyHistory(observed.editionLocalId, null, null, true, observed.observedIdentity) {
            observed.isCurrent(privateNow)
        }
    }
}
