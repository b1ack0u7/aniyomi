package eu.kanade.domain.track.anime.interactor

import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.tachiyomi.data.track.AnimeTracker
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack
import tachiyomi.domain.track.anime.model.AnimeTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Suppress("UNUSED_PARAMETER")
class SyncEpisodeProgressWithTrack(
    updateEpisode: UpdateEpisode,
    insertTrack: InsertAnimeTrack,
    getEpisodesByAnimeId: GetEpisodesByAnimeId,
    getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    private val onImportBlocked: () -> Unit = ::showSecondaryRouteBlocked,
) {
    // A DTO without its pre-request observation cannot authorize an incoming progress decision.
    suspend fun await(animeId: Long, remoteTrack: AnimeTrack, service: AnimeTracker) {
        onImportBlocked()
    }
}
