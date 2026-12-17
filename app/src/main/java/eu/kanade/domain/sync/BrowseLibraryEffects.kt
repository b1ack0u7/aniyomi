package eu.kanade.domain.sync

import aniyomi.data.sync.causal.validateHistoryLibraryObservation
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentMutation
import eu.kanade.tachiyomi.data.cache.AnimeBackgroundCache
import eu.kanade.tachiyomi.data.cache.AnimeCoverCache
import eu.kanade.tachiyomi.data.cache.MangaCoverCache
import eu.kanade.tachiyomi.util.removeBackgrounds
import eu.kanade.tachiyomi.util.removeCovers
import tachiyomi.data.entries.anime.AnimeMapper
import tachiyomi.data.entries.manga.MangaMapper
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Local presentation effects retain the committed public decision and its physical row. */
object BrowseLibraryEffects {
    private fun observation(action: BrowseLibraryAction) = SecondaryContentMutation(
        action.identity,
        observedCategoryLifetimes = action.categoryLifetimes,
        observedCategories = action.categories,
    )

    suspend fun applyManga(action: BrowseLibraryAction, parent: Manga): Boolean {
        if (!action.allowsLegacyEffects || !action.context.validate(action.selection)) return false
        val preferences = Injekt.get<LibraryPreferences>()
        val flags = if (!action.favorite && parent.favorite) mangaFlags(preferences) else null
        val cache = Injekt.get<MangaCoverCache>()
        return Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
            if (!action.allowsLegacyEffects) return@await false
            validateHistoryLibraryObservation(observation(action))
            require(
                syncQueries.legacyHistoryIdentityBlocked(
                    action.identity.sourceId,
                    ItemKey("fingerprint", action.identity.url).urlHash,
                ).executeAsOne() == 0L,
            )
            val current = requireNotNull(
                mangaQueries.getMangaById(action.identity.editionId, MangaMapper::mapManga)
                    .executeAsOneOrNull(),
            )
            if (current.favorite != parent.favorite || !action.allowsLegacyEffects) return@await false
            val cover = if (action.favorite &&
                !current.favorite
            ) {
                current.removeCovers(cache).coverLastModified
            } else {
                null
            }
            if (!action.allowsLegacyEffects) return@await false
            if (flags != null || cover != null) {
                syncSecondaryQueries.updateBrowseLocalPresentation(flags, cover, current.id)
            }
            true
        }
    }

    suspend fun applyAnime(action: BrowseLibraryAction, parent: Anime): Boolean {
        if (!action.allowsLegacyEffects || !action.context.validate(action.selection)) return false
        val preferences = Injekt.get<LibraryPreferences>()
        val flags = if (!action.favorite && parent.favorite) animeFlags(preferences) else null
        val cache = Injekt.get<AnimeCoverCache>()
        val backgrounds = Injekt.get<AnimeBackgroundCache>()
        return Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
            if (!action.allowsLegacyEffects) return@await false
            validateHistoryLibraryObservation(observation(action))
            require(
                syncQueries.legacyHistoryIdentityBlocked(
                    action.identity.sourceId,
                    ItemKey("fingerprint", action.identity.url).urlHash,
                ).executeAsOne() == 0L,
            )
            val current = requireNotNull(
                animeQueries.getAnimeById(action.identity.editionId, AnimeMapper::mapAnime)
                    .executeAsOneOrNull(),
            )
            if (current.favorite != parent.favorite || !action.allowsLegacyEffects) return@await false
            val removed = if (action.favorite && !current.favorite) {
                current.removeCovers(cache).removeBackgrounds(backgrounds)
            } else {
                null
            }
            if (!action.allowsLegacyEffects) return@await false
            if (flags != null || removed != null) {
                syncSecondaryQueries.updateBrowseLocalPresentation(
                    flags,
                    removed?.coverLastModified,
                    removed?.backgroundLastModified,
                    current.id,
                )
            }
            true
        }
    }

    private fun mangaFlags(p: LibraryPreferences): Long = with(p) {
        (filterChapterByRead().get() and Manga.CHAPTER_UNREAD_MASK) or
            (filterChapterByDownloaded().get() and Manga.CHAPTER_DOWNLOADED_MASK) or
            (filterChapterByBookmarked().get() and Manga.CHAPTER_BOOKMARKED_MASK) or
            (sortChapterBySourceOrNumber().get() and Manga.CHAPTER_SORTING_MASK) or
            (sortChapterByAscendingOrDescending().get() and Manga.CHAPTER_SORT_DIR_MASK) or
            (displayChapterByNameOrNumber().get() and Manga.CHAPTER_DISPLAY_MASK)
    }

    private fun animeFlags(p: LibraryPreferences): Long = with(p) {
        (filterEpisodeBySeen().get() and Anime.EPISODE_UNSEEN_MASK) or
            (filterEpisodeByDownloaded().get() and Anime.EPISODE_DOWNLOADED_MASK) or
            (filterEpisodeByBookmarked().get() and Anime.EPISODE_BOOKMARKED_MASK) or
            (filterEpisodeByFillermarked().get() and Anime.EPISODE_FILLERMARKED_MASK) or
            (sortEpisodeBySourceOrNumber().get() and Anime.EPISODE_SORTING_MASK) or
            (sortEpisodeByAscendingOrDescending().get() and Anime.EPISODE_SORT_DIR_MASK) or
            (displayEpisodeByNameOrNumber().get() and Anime.EPISODE_DISPLAY_MASK) or
            (showEpisodeThumbnailPreviews().get() and Anime.EPISODE_PREVIEWS_MASK) or
            (showEpisodeSummaries().get() and Anime.EPISODE_SUMMARIES_MASK)
    }
}
