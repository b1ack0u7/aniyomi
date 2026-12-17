package eu.kanade.domain.track.anime.interactor

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.TrackerIncomingInbox
import eu.kanade.domain.sync.incoming
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.track.anime.model.toDbTrack
import eu.kanade.domain.track.anime.model.toDomainTrack
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CancellationException
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Suppress("UNUSED_PARAMETER")
class RefreshAnimeTracks(
    private val getTracks: GetAnimeTracks,
    private val trackerManager: TrackerManager,
    insertTrack: InsertAnimeTrack,
    syncEpisodeProgressWithTrack: SyncEpisodeProgressWithTrack,
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    private val onImportBlocked: () -> Unit = ::showSecondaryRouteBlocked,
) {
    suspend fun await(
        animeId: Long,
        entry: eu.kanade.domain.sync.TrackerIncomingEntry? = null,
    ): List<Pair<Tracker?, Throwable>> {
        if (getIncognitoState.await(null)) {
            onImportBlocked()
            return listOf(null to IllegalStateException("Tracker import is private"))
        }
        val failures = mutableListOf<Pair<Tracker?, Throwable>>()
        for (track in getTracks.await(animeId)) {
            val service = trackerManager.get(track.trackerId)?.takeIf { it.isLoggedIn } ?: continue
            try {
                val observed = TrackerIncomingInbox.observe(Stack.ANIME, animeId, service, entry)
                require(observed.local.track == track.incoming()) { "Tracker association changed before fetch" }
                TrackerIncomingInbox.validate(observed)
                val response = service.animeService.refresh(track.toDbTrack()).toDomainTrack()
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
