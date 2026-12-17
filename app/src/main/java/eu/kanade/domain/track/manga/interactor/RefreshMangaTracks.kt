package eu.kanade.domain.track.manga.interactor

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.TrackerIncomingInbox
import eu.kanade.domain.sync.incoming
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.track.manga.model.toDbTrack
import eu.kanade.domain.track.manga.model.toDomainTrack
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CancellationException
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import tachiyomi.domain.track.manga.interactor.InsertMangaTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Suppress("UNUSED_PARAMETER")
class RefreshMangaTracks(
    private val getTracks: GetMangaTracks,
    private val trackerManager: TrackerManager,
    insertTrack: InsertMangaTrack,
    syncChapterProgressWithTrack: SyncChapterProgressWithTrack,
    private val getIncognitoState: GetMangaIncognitoState = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    private val onImportBlocked: () -> Unit = ::showSecondaryRouteBlocked,
) {
    suspend fun await(
        mangaId: Long,
        entry: eu.kanade.domain.sync.TrackerIncomingEntry? = null,
    ): List<Pair<Tracker?, Throwable>> {
        if (getIncognitoState.await(null)) {
            onImportBlocked()
            return listOf(null to IllegalStateException("Tracker import is private"))
        }
        val failures = mutableListOf<Pair<Tracker?, Throwable>>()
        for (track in getTracks.await(mangaId)) {
            val service = trackerManager.get(track.trackerId)?.takeIf { it.isLoggedIn } ?: continue
            try {
                val observed = TrackerIncomingInbox.observe(Stack.MANGA, mangaId, service, entry)
                require(observed.local.track == track.incoming()) { "Tracker association changed before fetch" }
                TrackerIncomingInbox.validate(observed)
                val response = service.mangaService.refresh(track.toDbTrack()).toDomainTrack()
                    ?: error("Invalid tracker response")
                TrackerIncomingInbox.validate(observed)
                val plan = observed.preview(response.incoming())
                TrackerIncomingInbox.offer(plan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += service to e
            }
        }
        return failures
    }
}
