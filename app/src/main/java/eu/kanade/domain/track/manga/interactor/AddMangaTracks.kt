package eu.kanade.domain.track.manga.interactor

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.TrackerIncomingInbox
import eu.kanade.domain.sync.TrackerIncomingPolicy
import eu.kanade.domain.sync.incoming
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.sync.showTrackerIncomingAccountContextBlocked
import eu.kanade.domain.track.manga.model.toDbTrack
import eu.kanade.domain.track.manga.model.toDomainTrack
import eu.kanade.tachiyomi.data.database.models.manga.MangaTrack
import eu.kanade.tachiyomi.data.track.EnhancedMangaTracker
import eu.kanade.tachiyomi.data.track.MangaTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.MangaSource
import kotlinx.coroutines.CancellationException
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.history.manga.interactor.GetMangaHistory
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.track.manga.interactor.InsertMangaTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Suppress("UNUSED_PARAMETER")
class AddMangaTracks(
    insertTrack: InsertMangaTrack,
    syncChapterProgressWithTrack: SyncChapterProgressWithTrack,
    getChaptersByMangaId: GetChaptersByMangaId,
    private val trackerManager: TrackerManager,
    getHistory: GetMangaHistory = Injekt.get(),
    private val getIncognitoState: GetMangaIncognitoState = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    private val onImportBlocked: () -> Unit = ::showSecondaryRouteBlocked,
    private val onAccountContextBlocked: () -> Unit = ::showTrackerIncomingAccountContextBlocked,
) {
    suspend fun bind(tracker: MangaTracker, item: MangaTrack, mangaId: Long) {
        if (getIncognitoState.await(null)) {
            onImportBlocked()
            return
        }
        if (!allowAccount(tracker)) return
        val service = tracker as? Tracker ?: error("Tracker has no account context")
        val frozen = requireNotNull(item.toDomainTrack(idRequired = false)).toDbTrack()
        val observed = TrackerIncomingInbox.observe(Stack.MANGA, mangaId, service)
        bindObserved(tracker, frozen, mangaId, observed)
    }

    suspend fun bindObserved(
        tracker: MangaTracker,
        item: MangaTrack,
        mangaId: Long,
        observed: aniyomi.domain.sync.causal.TrackerIncomingObservation,
    ) {
        if (!allowAccount(tracker)) return
        val service = tracker as? Tracker ?: error("Tracker has no account context")
        require(observed.local.parent.editionId == mangaId && observed.local.trackerId == service.id)
        val frozen = requireNotNull(item.toDomainTrack(idRequired = false))
        val requested = frozen.incoming()
        require(requested.parentId == mangaId && requested.trackerId == service.id)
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

    private fun allowAccount(tracker: MangaTracker): Boolean {
        val service = tracker as? Tracker ?: error("Tracker has no account context")
        if (TrackerIncomingPolicy.permits(service.id)) return true
        onAccountContextBlocked()
        return false
    }

    suspend fun bindEnhancedTrackers(
        manga: Manga,
        source: MangaSource,
        isCurrent: suspend () -> Boolean = { true },
        onlyTrackerId: Long? = null,
        entry: eu.kanade.domain.sync.TrackerIncomingEntry? = null,
    ) {
        val trackers = trackerManager.loggedInTrackers()
            .filterIsInstance<EnhancedMangaTracker>()
            .filter { tracker ->
                tracker.accept(source) && (onlyTrackerId == null || (tracker as Tracker).id == onlyTrackerId)
            }
        if (trackers.isEmpty()) return
        if (getIncognitoState.await(manga.source) || !isCurrent()) {
            onImportBlocked()
            return
        }
        for (tracker in trackers) {
            val service = tracker as Tracker
            if (!TrackerIncomingPolicy.permits(service.id)) {
                onAccountContextBlocked()
                continue
            }
            val observed = TrackerIncomingInbox.observe(Stack.MANGA, manga.id, service, entry)
            matchObserved(manga, tracker, observed, isCurrent)
        }
    }

    suspend fun matchObserved(
        manga: Manga,
        tracker: EnhancedMangaTracker,
        observed: aniyomi.domain.sync.causal.TrackerIncomingObservation,
        isCurrent: suspend () -> Boolean = { true },
    ) {
        if (!TrackerIncomingPolicy.permits((tracker as Tracker).id)) {
            onAccountContextBlocked()
            return
        }
        try {
            require(
                manga.id == observed.local.parent.editionId &&
                    manga.source == observed.local.parent.sourceId &&
                    manga.url == observed.local.parent.url &&
                    manga.title == observed.local.title &&
                    (tracker as Tracker).id == observed.local.trackerId,
            ) { "Tracker match intent changed" }
            TrackerIncomingInbox.validate(observed)
            val match = tracker.match(manga) ?: return
            if (!isCurrent()) {
                observed.close()
                return
            }
            match.manga_id = manga.id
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
                (tracker as Tracker).mangaService.bind(frozen.toDbTrack(), false).toDomainTrack(idRequired = false)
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
