package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingCommit
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingResult
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler

object TrackerIncomingRows {
    suspend fun observe(
        handler: MangaDatabaseHandler,
        parentId: Long,
        trackerId: Long,
        isAllowed: (Long) -> Boolean = { true },
    ): TrackerIncomingLocal = handler.await(inTransaction = true) {
        val observed = observeMangaTrackerIncoming(parentId, trackerId, isAllowed)
        validateSecondaryPhysicalObservation(listOf(observed.parent) + observed.children.map { it.identity })
        observed
    }

    suspend fun observe(
        handler: AnimeDatabaseHandler,
        parentId: Long,
        trackerId: Long,
        isAllowed: (Long) -> Boolean = { true },
    ): TrackerIncomingLocal = handler.await(inTransaction = true) {
        val observed = observeAnimeTrackerIncoming(parentId, trackerId, isAllowed)
        validateSecondaryPhysicalObservation(listOf(observed.parent) + observed.children.map { it.identity })
        observed
    }

    suspend fun commitLegacy(
        handler: MangaDatabaseHandler,
        request: TrackerIncomingCommit,
        isCurrent: () -> Boolean,
    ): TrackerIncomingResult = handler.await(inTransaction = true) {
        check(isCurrent()) { "Tracker context expired" }
        require(request.local.stack == Stack.MANGA && request.snapshot == null && request.commands.isEmpty())
        syncTrackerIncomingQueries.receipt(request.planId).executeAsOneOrNull()?.let {
            require(it.collection_id == null && it.fingerprint == request.fingerprint)
            return@await TrackerIncomingResult.ALREADY_APPLIED
        }
        validateMangaTrackerIncoming(request)
        require(request.local.parent.editionBindings.orEmpty().isEmpty()) { "Enrolled tracker target" }
        require(request.local.children.all { it.identity.itemBindings.orEmpty().isEmpty() }) {
            "Enrolled tracker child"
        }
        check(isCurrent()) { "Tracker context expired" }
        request.choices.forEach { (id, value) -> syncQueries.projectCompletion(value, id) }
        applyMangaTrackerIncomingAssociation(request)
        syncTrackerIncomingQueries.record(request.planId, null, null, null, request.fingerprint)
        check(isCurrent()) { "Tracker context expired" }
        TrackerIncomingResult.APPLIED
    }

    suspend fun commitLegacy(
        handler: AnimeDatabaseHandler,
        request: TrackerIncomingCommit,
        isCurrent: () -> Boolean,
    ): TrackerIncomingResult = handler.await(inTransaction = true) {
        check(isCurrent()) { "Tracker context expired" }
        require(request.local.stack == Stack.ANIME && request.snapshot == null && request.commands.isEmpty())
        syncTrackerIncomingQueries.receipt(request.planId).executeAsOneOrNull()?.let {
            require(it.collection_id == null && it.fingerprint == request.fingerprint)
            return@await TrackerIncomingResult.ALREADY_APPLIED
        }
        validateAnimeTrackerIncoming(request)
        require(request.local.parent.editionBindings.orEmpty().isEmpty()) { "Enrolled tracker target" }
        require(request.local.children.all { it.identity.itemBindings.orEmpty().isEmpty() }) {
            "Enrolled tracker child"
        }
        check(isCurrent()) { "Tracker context expired" }
        request.choices.forEach { (id, value) -> syncQueries.projectCompletion(value, id) }
        applyAnimeTrackerIncomingAssociation(request)
        syncTrackerIncomingQueries.record(request.planId, null, null, null, request.fingerprint)
        check(isCurrent()) { "Tracker context expired" }
        TrackerIncomingResult.APPLIED
    }
}
