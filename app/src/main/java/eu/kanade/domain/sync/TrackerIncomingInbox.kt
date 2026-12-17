package eu.kanade.domain.sync

import aniyomi.data.sync.causal.TrackerIncomingRows
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingPlan
import aniyomi.domain.sync.causal.TrackerIncomingResult
import aniyomi.domain.sync.causal.TrackerIncomingTrack
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Incoming reviews are public RAM capabilities; they are never serialized into navigation state. */
object TrackerIncomingInbox {
    private val claims = java.util.Collections.synchronizedMap(
        java.util.IdentityHashMap<TrackerIncomingObservation, () -> Boolean>(),
    )
    private val pending = MutableStateFlow<List<TrackerIncomingPlan>>(emptyList())
    val plans = pending.asStateFlow()

    fun offer(plan: TrackerIncomingPlan) {
        TrackerIncomingPolicy.requireAllowed(plan.local.trackerId)
        check(plan.isCurrent)
        pending.update { old ->
            if (!plan.isCurrent || old.any { it === plan }) {
                old
            } else {
                old.filterNot {
                    val same =
                        it.local.stack == plan.local.stack &&
                            it.local.parent.editionId == plan.local.parent.editionId &&
                            it.local.trackerId == plan.local.trackerId
                    if (same) it.close()
                    same || !it.isCurrent
                } + plan
            }
        }
    }

    fun dismiss(plan: TrackerIncomingPlan) {
        plan.close()
        pending.update { it.filterNot { value -> value === plan } }
    }

    suspend fun confirm(plan: TrackerIncomingPlan, selectedIds: Set<Long>): TrackerIncomingResult {
        TrackerIncomingPolicy.requireAllowed(plan.local.trackerId)
        val result = plan.confirm(selectedIds) { request, current ->
            when (request.local.stack) {
                Stack.MANGA -> TrackerIncomingRows.commitLegacy(Injekt.get<MangaDatabaseHandler>(), request, current)
                Stack.ANIME -> TrackerIncomingRows.commitLegacy(Injekt.get<AnimeDatabaseHandler>(), request, current)
            }
        }
        dismiss(plan)
        return result
    }

    fun discard(observed: TrackerIncomingObservation) {
        claims.remove(observed)
        observed.close()
    }

    suspend fun claim(observed: TrackerIncomingObservation) {
        TrackerIncomingPolicy.requireAllowed(observed.local.trackerId)
        validate(observed)
        val claim = claims.remove(observed) ?: error("Tracker request ownership already transferred")
        check(claim()) { "Tracker request was superseded" }
        observed.validate()
    }

    suspend fun validate(observed: TrackerIncomingObservation) {
        TrackerIncomingPolicy.requireAllowed(observed.local.trackerId)
        observed.validate()
        val expected = observed.local
        val actual = when (expected.stack) {
            Stack.MANGA -> TrackerIncomingRows.observe(
                Injekt.get<MangaDatabaseHandler>(),
                expected.parent.editionId,
                expected.trackerId,
            ) { observed.isCurrent }
            Stack.ANIME -> TrackerIncomingRows.observe(
                Injekt.get<AnimeDatabaseHandler>(),
                expected.parent.editionId,
                expected.trackerId,
            ) { observed.isCurrent }
        }
        require(actual == expected) { "Tracker physical observation changed" }
        observed.validate()
    }

    suspend fun observe(
        stack: Stack,
        parentId: Long,
        tracker: Tracker,
        entry: TrackerIncomingEntry? = null,
        activateOwner: Boolean = true,
    ): TrackerIncomingObservation {
        TrackerIncomingPolicy.requireAllowed(tracker.id)
        val owner = TrackerIncomingOwners.reserve(stack, parentId, tracker.id)
        val activated = java.util.concurrent.atomic.AtomicBoolean(false)
        entry?.validate()
        val providerGeneration = ContentSessions.providerGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        val account = TrackerIncomingAccounts.generation(tracker.id)
        val username = tracker.getUsername()
        val password = tracker.getPassword()
        val manager: TrackerManager = Injekt.get()
        fun accountCurrent() =
            (!activated.get() || owner.isCurrent) &&
                (entry == null || entry.isCurrent) &&
                ContentSessions.providerGeneration == providerGeneration &&
                ContentPrivacyBoundary.generation == privacyGeneration &&
                !ContentPrivacyBoundary.isChanging &&
                !TrackerIncomingAccounts.isChanging(tracker.id) &&
                TrackerIncomingAccounts.generation(tracker.id) == account &&
                tracker.isLoggedIn &&
                tracker.getUsername() == username &&
                tracker.getPassword() == password &&
                manager.get(tracker.id) === tracker
        fun private(sourceId: Long?): Boolean = when (stack) {
            Stack.MANGA -> Injekt.get<GetMangaIncognitoState>().await(sourceId)
            Stack.ANIME -> Injekt.get<GetAnimeIncognitoState>().await(sourceId)
        }
        check(!private(null) && accountCurrent()) { "Tracker is private or unavailable" }
        val local = when (stack) {
            Stack.MANGA -> TrackerIncomingRows.observe(Injekt.get<MangaDatabaseHandler>(), parentId, tracker.id) {
                accountCurrent() && !private(it)
            }
            Stack.ANIME -> TrackerIncomingRows.observe(Injekt.get<AnimeDatabaseHandler>(), parentId, tracker.id) {
                accountCurrent() && !private(it)
            }
        }
        require(entry == null || entry.identity == local.parent) { "Tracker entry was replaced" }
        val observed = TrackerIncomingObservation.open(local) { accountCurrent() && !private(local.parent.sourceId) }
        validate(observed)
        claims[observed] = {
            if (!accountCurrent() || private(local.parent.sourceId) || !owner.activate()) {
                false
            } else {
                activated.set(true)
                pending.update { old ->
                    if (!owner.isCurrent || !accountCurrent()) {
                        old
                    } else {
                        old.filterNot {
                            val same = it.local.stack == stack &&
                                it.local.parent.editionId == parentId &&
                                it.local.trackerId == tracker.id
                            if (same) it.close()
                            same
                        }
                    }
                }
                owner.isCurrent && accountCurrent()
            }
        }
        if (activateOwner) claim(observed)
        return observed
    }
}

fun tachiyomi.domain.track.manga.model.MangaTrack.incoming() = TrackerIncomingTrack(
    id, mangaId, trackerId, remoteId, libraryId, title, lastChapterRead, totalChapters, status,
    score, remoteUrl, startDate, finishDate, private,
)

fun tachiyomi.domain.track.anime.model.AnimeTrack.incoming() = TrackerIncomingTrack(
    id, animeId, trackerId, remoteId, libraryId, title, lastEpisodeSeen, totalEpisodes, status,
    score, remoteUrl, startDate, finishDate, private,
)
