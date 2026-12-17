package tachiyomi.domain.items.season.interactor

import tachiyomi.domain.entries.anime.model.Anime

data class SeasonPresentation private constructor(val bits: Long, val mask: Long) {
    companion object {
        const val ALL_MASK = Anime.SEASON_DOWNLOADED_MASK or Anime.SEASON_UNSEEN_MASK or
            Anime.SEASON_STARTED_MASK or Anime.SEASON_COMPLETED_MASK or Anime.SEASON_BOOKMARKED_MASK or
            Anime.SEASON_FILLERMARKED_MASK or Anime.SEASON_SORT_MASK or Anime.SEASON_SORT_DIR_MASK or
            Anime.SEASON_GRID_DISPLAY_MODE_MASK or Anime.SEASON_GRID_DISPLAY_SIZE_MASK or
            Anime.SEASON_OVERLAY_DOWNLOADED_MASK or Anime.SEASON_OVERLAY_UNSEEN_MASK or
            Anime.SEASON_OVERLAY_LOCAL_MASK or Anime.SEASON_OVERLAY_LANG_MASK or Anime.SEASON_OVERLAY_CONT_MASK or
            Anime.SEASON_DISPLAY_MODE_MASK

        fun fromDisplayed(flags: Long, downloadedOnly: Boolean): SeasonPresentation {
            val mask = if (downloadedOnly) ALL_MASK and Anime.SEASON_DOWNLOADED_MASK.inv() else ALL_MASK
            val filters = listOf(
                Anime.SEASON_DOWNLOADED_MASK,
                Anime.SEASON_UNSEEN_MASK,
                Anime.SEASON_STARTED_MASK,
                Anime.SEASON_COMPLETED_MASK,
                Anime.SEASON_BOOKMARKED_MASK,
                Anime.SEASON_FILLERMARKED_MASK,
            )
            val invalidFilters = filters.filter { flags and it == it }.fold(0L, Long::or)
            val transferable = flags and mask and (invalidFilters or Anime.SEASON_SORT_MASK).inv()
            return SeasonPresentation(transferable or Anime.seasonSortMode(flags), mask)
        }
    }
}
