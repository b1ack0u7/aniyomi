package eu.kanade.domain.track.manga.interactor

import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.tachiyomi.data.track.MangaTracker
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.interactor.UpdateChapter
import tachiyomi.domain.track.manga.interactor.InsertMangaTrack
import tachiyomi.domain.track.manga.model.MangaTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Suppress("UNUSED_PARAMETER")
class SyncChapterProgressWithTrack(
    updateChapter: UpdateChapter,
    insertTrack: InsertMangaTrack,
    getChaptersByMangaId: GetChaptersByMangaId,
    getIncognitoState: GetMangaIncognitoState = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    private val onImportBlocked: () -> Unit = ::showSecondaryRouteBlocked,
) {
    // A DTO without its pre-request observation cannot authorize an incoming progress decision.
    suspend fun await(mangaId: Long, remoteTrack: MangaTrack, tracker: MangaTracker) {
        onImportBlocked()
    }
}
