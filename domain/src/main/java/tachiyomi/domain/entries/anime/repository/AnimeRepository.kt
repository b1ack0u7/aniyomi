package tachiyomi.domain.entries.anime.repository

import aniyomi.domain.anime.SeasonAnime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeUpdate
import tachiyomi.domain.entries.anime.model.ObservedAnime
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.source.anime.model.DeletableAnime

interface AnimeRepository {

    suspend fun getAnimeById(id: Long): Anime

    suspend fun getAnimeByIdAsFlow(id: Long): Flow<Anime>

    suspend fun getObservedAnimeById(id: Long): ObservedAnime

    fun getObservedAnimeByIdAsFlow(id: Long): Flow<ObservedAnime>

    suspend fun getAnimeByUrlAndSourceId(url: String, sourceId: Long): Anime?

    fun getAnimeByUrlAndSourceIdAsFlow(url: String, sourceId: Long): Flow<Anime?>

    suspend fun getAnimeFavorites(): List<Anime>

    suspend fun getMaxAnimeId(): Long

    suspend fun getBackupAnimeBatch(
        afterId: Long,
        upToId: Long,
        limit: Long,
        includeReadEntries: Boolean,
    ): List<Anime>

    suspend fun getWatchedAnimeNotInLibrary(): List<Anime>

    suspend fun getLibraryAnime(): List<LibraryAnime>

    fun getLibraryAnimeAsFlow(): Flow<List<LibraryAnime>>

    fun getLibraryAnimeChanges(): Flow<Unit> = getLibraryAnimeAsFlow().map { }

    fun getAnimeFavoritesBySourceId(sourceId: Long): Flow<List<Anime>>

    suspend fun getDuplicateLibraryAnime(id: Long, title: String): List<Anime>

    suspend fun getUpcomingAnime(statuses: Set<Long>): Flow<List<Anime>>

    suspend fun resetAnimeViewerFlags(): Boolean

    suspend fun setAnimeCategories(animeId: Long, categoryIds: List<Long>)

    suspend fun setAnimeCategories(
        animeId: Long,
        categoryIds: List<Long>,
        isCurrent: () -> Boolean,
    ): Unit = error("Guarded category assignment is unavailable")

    suspend fun insertAnime(anime: Anime): Long?

    suspend fun insertAnime(anime: Anime, isCurrent: () -> Boolean): Long? =
        error("Guarded catalog insertion is unavailable")

    suspend fun updateAnime(update: AnimeUpdate): Boolean

    suspend fun updateAllAnime(animeUpdates: List<AnimeUpdate>): Boolean

    suspend fun getAnimeSeasonsById(parentId: Long): List<SeasonAnime>

    fun getAnimeSeasonsByIdAsFlow(parentId: Long): Flow<List<SeasonAnime>>

    suspend fun removeParentIdByIds(animeIds: List<Long>)

    suspend fun getManagedSeasonLocalIds(animeIds: List<Long>): Set<Long> = emptySet()

    fun getDeletableParentAnime(): Flow<List<DeletableAnime>>

    suspend fun getChildrenByParentId(parentId: Long): List<Anime>
}
