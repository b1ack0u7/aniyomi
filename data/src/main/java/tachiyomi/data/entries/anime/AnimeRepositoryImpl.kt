package tachiyomi.data.entries.anime

import aniyomi.domain.anime.SeasonAnime
import kotlinx.coroutines.flow.Flow
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.AnimeUpdateStrategyColumnAdapter
import tachiyomi.data.FetchTypeColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeUpdate
import tachiyomi.domain.entries.anime.model.ObservedAnime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.source.anime.model.DeletableAnime
import java.time.LocalDate
import java.time.ZoneId

class AnimeRepositoryImpl(
    private val handler: AnimeDatabaseHandler,
) : AnimeRepository {

    override suspend fun getAnimeById(id: Long): Anime {
        return handler.awaitOne { animeQueries.getAnimeById(id, AnimeMapper::mapAnime) }
    }

    override suspend fun getAnimeByIdAsFlow(id: Long): Flow<Anime> {
        return handler.subscribeToOne { animeQueries.getAnimeById(id, AnimeMapper::mapAnime) }
    }

    override suspend fun getObservedAnimeById(id: Long): ObservedAnime {
        return handler.awaitOne { animeQueries.getObservedAnimeById(id, AnimeMapper::mapObservedAnime) }
    }

    override fun getObservedAnimeByIdAsFlow(id: Long): Flow<ObservedAnime> {
        return handler.subscribeToOne { animeQueries.getObservedAnimeById(id, AnimeMapper::mapObservedAnime) }
    }

    override suspend fun getAnimeByUrlAndSourceId(url: String, sourceId: Long): Anime? {
        return handler.awaitOneOrNull {
            animeQueries.getAnimeByUrlAndSource(
                url,
                sourceId,
                AnimeMapper::mapAnime,
            )
        }
    }

    override fun getAnimeByUrlAndSourceIdAsFlow(url: String, sourceId: Long): Flow<Anime?> {
        return handler.subscribeToOneOrNull {
            animeQueries.getAnimeByUrlAndSource(
                url,
                sourceId,
                AnimeMapper::mapAnime,
            )
        }
    }

    override suspend fun getAnimeFavorites(): List<Anime> {
        return handler.awaitList { animeQueries.getFavorites(AnimeMapper::mapAnime) }
    }

    override suspend fun getWatchedAnimeNotInLibrary(): List<Anime> {
        return handler.awaitList { animeQueries.getWatchedAnimeNotInLibrary(AnimeMapper::mapAnime) }
    }

    override suspend fun getMaxAnimeId(): Long {
        return handler.awaitOne { animeQueries.getMaxAnimeId() }
    }

    override suspend fun getBackupAnimeBatch(
        afterId: Long,
        upToId: Long,
        limit: Long,
        includeReadEntries: Boolean,
    ): List<Anime> {
        return handler.awaitList {
            animeQueries.getBackupAnimeBatch(
                afterId = afterId,
                upToId = upToId,
                includeReadEntries = if (includeReadEntries) 1 else 0,
                projectionVersion = aniyomi.data.sync.causal.ReviewedProjectionIndex.VERSION,
                limit = limit,
                mapper = AnimeMapper::mapAnime,
            )
        }
    }

    override suspend fun getLibraryAnime(): List<LibraryAnime> {
        return handler.awaitList { animelibViewQueries.animelib(AnimeMapper::mapLibraryAnime) }
    }

    override fun getLibraryAnimeChanges(): Flow<Unit> =
        handler.subscribeToChanges { animelibViewQueries.animelib(AnimeMapper::mapLibraryAnime) }

    override fun getLibraryAnimeAsFlow(): Flow<List<LibraryAnime>> {
        return handler.subscribeToList { animelibViewQueries.animelib(AnimeMapper::mapLibraryAnime) }
    }

    override fun getAnimeFavoritesBySourceId(sourceId: Long): Flow<List<Anime>> {
        return handler.subscribeToList { animeQueries.getFavoriteBySourceId(sourceId, AnimeMapper::mapAnime) }
    }

    override suspend fun getDuplicateLibraryAnime(id: Long, title: String): List<Anime> {
        return handler.awaitList {
            animeQueries.getDuplicateLibraryAnime(title, id, AnimeMapper::mapAnime)
        }
    }

    override suspend fun getUpcomingAnime(statuses: Set<Long>): Flow<List<Anime>> {
        val epochMillis = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toEpochSecond() * 1000
        return handler.subscribeToList {
            animeQueries.getUpcomingAnime(epochMillis, statuses, AnimeMapper::mapAnime)
        }
    }

    override suspend fun resetAnimeViewerFlags(): Boolean {
        return try {
            handler.await { animeQueries.resetViewerFlags() }
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            false
        }
    }

    override suspend fun setAnimeCategories(animeId: Long, categoryIds: List<Long>) =
        setAnimeCategories(animeId, categoryIds) { true }

    override suspend fun setAnimeCategories(
        animeId: Long,
        categoryIds: List<Long>,
        isCurrent: () -> Boolean,
    ) {
        handler.await(inTransaction = true) {
            check(isCurrent()) { "Category assignment context expired" }
            anime_categoryQueries.deleteAnimeCategoryByAnimeId(animeId)
            categoryIds.forEach { categoryId ->
                check(isCurrent()) { "Category assignment context expired" }
                anime_categoryQueries.insert(animeId, categoryId)
            }
            check(isCurrent()) { "Category assignment context expired" }
        }
    }

    override suspend fun insertAnime(anime: Anime): Long? = insertAnime(anime) { true }

    override suspend fun insertAnime(anime: Anime, isCurrent: () -> Boolean): Long? {
        return handler.awaitOneOrNullExecutable(inTransaction = true) {
            check(isCurrent()) { "Season catalog context expired" }
            animeQueries.insert(
                source = anime.source,
                url = anime.url,
                artist = anime.artist,
                author = anime.author,
                description = anime.description,
                genre = anime.genre,
                title = anime.title,
                status = anime.status,
                thumbnailUrl = anime.thumbnailUrl,
                backgroundUrl = anime.backgroundUrl,
                favorite = anime.favorite,
                lastUpdate = anime.lastUpdate,
                nextUpdate = anime.nextUpdate,
                calculateInterval = anime.fetchInterval.toLong(),
                initialized = anime.initialized,
                viewerFlags = anime.viewerFlags,
                episodeFlags = anime.episodeFlags,
                coverLastModified = anime.coverLastModified,
                backgroundLastModified = anime.backgroundLastModified,
                dateAdded = anime.dateAdded,
                updateStrategy = anime.updateStrategy,
                version = anime.version,
                fetchType = anime.fetchType,
                parentId = anime.parentId,
                seasonFlags = anime.seasonFlags,
                seasonNumber = anime.seasonNumber,
                seasonSourceOrder = anime.seasonSourceOrder,
            )
            check(isCurrent()) { "Season catalog context expired" }
            animeQueries.getExistingId(anime.source, anime.url)
        }
    }

    override suspend fun updateAnime(update: AnimeUpdate): Boolean {
        return try {
            partialUpdateAnime(update)
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            false
        }
    }

    override suspend fun updateAllAnime(animeUpdates: List<AnimeUpdate>): Boolean {
        return try {
            partialUpdateAnime(*animeUpdates.toTypedArray())
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            false
        }
    }

    override suspend fun getAnimeSeasonsById(parentId: Long): List<SeasonAnime> {
        return handler.awaitList { animeseasonsViewQueries.getAnimeSeasonsById(parentId, AnimeMapper::mapSeasonAnime) }
    }

    override fun getAnimeSeasonsByIdAsFlow(parentId: Long): Flow<List<SeasonAnime>> {
        return handler.subscribeToList {
            animeseasonsViewQueries.getAnimeSeasonsById(parentId, AnimeMapper::mapSeasonAnime)
        }
    }

    override suspend fun removeParentIdByIds(animeIds: List<Long>) {
        try {
            handler.await { animeQueries.removeParentIdByIds(animeIds) }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
        }
    }

    override suspend fun getManagedSeasonLocalIds(animeIds: List<Long>): Set<Long> {
        if (animeIds.isEmpty()) return emptySet()
        return handler.await {
            animeIds.distinct().chunked(900).flatMapTo(mutableSetOf()) { ids ->
                sync_seasonQueries.getManagedSeasonLocalIds(ids).executeAsList()
            }
        }
    }

    override fun getDeletableParentAnime(): Flow<List<DeletableAnime>> {
        return handler.subscribeToList {
            animedeletableViewQueries.getDeletableParentAnime(AnimeMapper::mapDeletableAnime)
        }
    }

    override suspend fun getChildrenByParentId(parentId: Long): List<Anime> {
        return handler.awaitList { animeQueries.getChildrenByParentId(parentId, AnimeMapper::mapAnime) }
    }

    private suspend fun partialUpdateAnime(vararg animeUpdates: AnimeUpdate) {
        handler.await(inTransaction = true) {
            animeUpdates.forEach { value ->
                animeQueries.update(
                    source = value.source,
                    url = value.url,
                    artist = value.artist,
                    author = value.author,
                    description = value.description,
                    genre = value.genre?.let(StringListColumnAdapter::encode),
                    title = value.title,
                    status = value.status,
                    thumbnailUrl = value.thumbnailUrl,
                    backgroundUrl = value.backgroundUrl,
                    favorite = value.favorite,
                    lastUpdate = value.lastUpdate,
                    nextUpdate = value.nextUpdate,
                    calculateInterval = value.fetchInterval?.toLong(),
                    initialized = value.initialized,
                    viewer = value.viewerFlags,
                    episodeFlags = value.episodeFlags,
                    coverLastModified = value.coverLastModified,
                    backgroundLastModified = value.backgroundLastModified,
                    dateAdded = value.dateAdded,
                    animeId = value.id,
                    updateStrategy = value.updateStrategy?.let(AnimeUpdateStrategyColumnAdapter::encode),
                    version = value.version,
                    isSyncing = 0,
                    fetchType = value.fetchType?.let(FetchTypeColumnAdapter::encode),
                    parentId = value.parentId,
                    seasonFlags = value.seasonFlags,
                    seasonNumber = value.seasonNumber,
                    seasonSourceOrder = value.seasonSourceOrder,
                )
            }
        }
    }
}
