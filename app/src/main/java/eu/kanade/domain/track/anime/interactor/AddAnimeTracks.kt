package eu.kanade.domain.track.anime.interactor

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.TrackerIncomingInbox
import eu.kanade.domain.sync.TrackerIncomingPolicy
import eu.kanade.domain.sync.incoming
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showTrackerIncomingAccountContextBlocked
import eu.kanade.domain.track.anime.model.toDbTrack
import eu.kanade.domain.track.anime.model.toDomainTrack
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.data.database.models.anime.AnimeTrack
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.EnhancedAnimeTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CancellationException
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.history.anime.interactor.GetAnimeHistory
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Suppress("UNUSED_PARAMETER")
class AddAnimeTracks(
    insertTrack: InsertAnimeTrack,
    syncChapterProgressWithTrack: SyncEpisodeProgressWithTrack,
    getEpisodesByAnimeId: GetEpisodesByAnimeId,
    private val trackerManager: TrackerManager,
    getHistory: GetAnimeHistory = Injekt.get(),
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    private val onImportBlocked: () -> Unit = ::showSecondaryRouteBlocked,
    private val onAccountContextBlocked: () -> Unit = ::showTrackerIncomingAccountContextBlocked,
) {
    suspend fun bind(tracker: AnimeTracker, item: AnimeTrack, animeId: Long) {
        if (getIncognitoState.await(null)) {
            onImportBlocked()
            return
        }
        if (!allowAccount(tracker)) return
        val service = tracker as? Tracker ?: error("Tracker has no account context")
        val frozen = requireNotNull(item.toDomainTrack(idRequired = false)).toDbTrack()
        val observed = TrackerIncomingInbox.observe(Stack.ANIME, animeId, service)
        bindObserved(tracker, frozen, animeId, observed)
    }

    suspend fun bindObserved(
        tracker: AnimeTracker,
        item: AnimeTrack,
        animeId: Long,
        observed: aniyomi.domain.sync.causal.TrackerIncomingObservation,
    ) {
        if (!allowAccount(tracker)) return
        val service = tracker as? Tracker ?: error("Tracker has no account context")
        require(observed.local.parent.editionId == animeId && observed.local.trackerId == service.id)
        val frozen = requireNotNull(item.toDomainTrack(idRequired = false))
        val requested = frozen.incoming()
        require(requested.parentId == animeId && requested.trackerId == service.id)
        require(
            observed.local.track == null ||
                observed.local.track?.identity == requested.identity.copy(trackId = observed.local.track!!.id),
        ) {
            "Review removal of the existing tracker association first"
        }
        TrackerIncomingInbox.validate(observed)
        val response = tracker.bind(frozen.toDbTrack(), false).toDomainTrack(idRequired = false)
            ?: error("Invalid tracker association response")
        val remote = response.incoming().copy(id = observed.local.track?.id ?: response.id)
        require(requested.identity.copy(trackId = remote.id).acceptsLibraryResolution(remote.identity)) {
            "Tracker bind response changed its target"
        }
        TrackerIncomingInbox.validate(observed)
        TrackerIncomingInbox.offer(observed.preview(remote))
    }

    private fun allowAccount(tracker: AnimeTracker): Boolean {
        val service = tracker as? Tracker ?: error("Tracker has no account context")
        if (TrackerIncomingPolicy.permits(service.id)) return true
        onAccountContextBlocked()
        return false
    }

    suspend fun bindEnhancedTrackers(
        anime: Anime,
        source: AnimeSource,
        isCurrent: suspend () -> Boolean = { true },
        onlyTrackerId: Long? = null,
        entry: eu.kanade.domain.sync.TrackerIncomingEntry? = null,
    ) {
        val trackers = trackerManager.loggedInTrackers()
            .filterIsInstance<EnhancedAnimeTracker>()
            .filter { tracker ->
                tracker.accept(source) && (onlyTrackerId == null || (tracker as Tracker).id == onlyTrackerId)
            }
        if (trackers.isEmpty()) return
        if (getIncognitoState.await(anime.source) || !isCurrent()) {
            onImportBlocked()
            return
        }
        for (tracker in trackers) {
            val service = tracker as Tracker
            if (!TrackerIncomingPolicy.permits(service.id)) {
                onAccountContextBlocked()
                continue
            }
            val observed = TrackerIncomingInbox.observe(Stack.ANIME, anime.id, service, entry)
            matchObserved(anime, tracker, observed, isCurrent)
        }
    }

    suspend fun matchObserved(
        anime: Anime,
        tracker: EnhancedAnimeTracker,
        observed: aniyomi.domain.sync.causal.TrackerIncomingObservation,
        isCurrent: suspend () -> Boolean = { true },
    ) {
        if (!TrackerIncomingPolicy.permits((tracker as Tracker).id)) {
            onAccountContextBlocked()
            return
        }
        try {
            require(
                anime.id == observed.local.parent.editionId &&
                    anime.source == observed.local.parent.sourceId &&
                    anime.url == observed.local.parent.url &&
                    anime.title == observed.local.title &&
                    (tracker as Tracker).id == observed.local.trackerId,
            ) { "Tracker match intent changed" }
            TrackerIncomingInbox.validate(observed)
            val match = tracker.match(anime) ?: return
            if (!isCurrent()) {
                observed.close()
                return
            }
            match.anime_id = anime.id
            val frozen = requireNotNull(match.toDomainTrack(idRequired = false))
            val requested = frozen.incoming()
            require(
                observed.local.track == null ||
                    observed.local.track?.identity == requested.identity.copy(trackId = observed.local.track!!.id),
            ) {
                "Existing tracker association requires review"
            }
            TrackerIncomingInbox.validate(observed)
            val response =
                (tracker as Tracker).animeService.bind(frozen.toDbTrack(), false).toDomainTrack(idRequired = false)
                    ?: error("Invalid tracker response")
            if (!isCurrent()) {
                observed.close()
                return
            }
            val remote = response.incoming().copy(id = observed.local.track?.id ?: response.id)
            require(requested.identity.copy(trackId = remote.id).acceptsLibraryResolution(remote.identity))
            TrackerIncomingInbox.validate(observed)
            TrackerIncomingInbox.offer(observed.preview(remote))
        } catch (e: CancellationException) {
            observed.close()
            throw e
        } catch (e: Exception) {
            observed.close()
            onImportBlocked()
        }
    }
}
