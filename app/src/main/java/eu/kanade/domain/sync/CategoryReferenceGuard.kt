package eu.kanade.domain.sync

import android.app.Application
import android.os.Handler
import android.os.Looper
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

fun categoryHasLocalReferences(
    stack: Stack,
    categoryId: Long,
    libraryPreferences: LibraryPreferences,
    downloadPreferences: DownloadPreferences,
): Boolean {
    val default = when (stack) {
        Stack.MANGA -> libraryPreferences.defaultMangaCategory().get()
        Stack.ANIME -> libraryPreferences.defaultAnimeCategory().get()
    }
    if (default.toLong() == categoryId) return true
    val references = when (stack) {
        Stack.MANGA -> listOf(
            libraryPreferences.mangaUpdateCategories(),
            libraryPreferences.mangaUpdateCategoriesExclude(),
            downloadPreferences.removeExcludeCategories(),
            downloadPreferences.downloadNewChapterCategories(),
            downloadPreferences.downloadNewChapterCategoriesExclude(),
        )
        Stack.ANIME -> listOf(
            libraryPreferences.animeUpdateCategories(),
            libraryPreferences.animeUpdateCategoriesExclude(),
            downloadPreferences.removeExcludeAnimeCategories(),
            downloadPreferences.downloadNewEpisodeCategories(),
            downloadPreferences.downloadNewEpisodeCategoriesExclude(),
        )
    }
    val localId = categoryId.toString()
    return references.any { localId in it.get() }
}

fun showCategoryReferencesBlocked() {
    val application = Injekt.get<Application>()
    Handler(Looper.getMainLooper()).post {
        application.toast(AYMR.strings.sync_category_local_references)
    }
}
