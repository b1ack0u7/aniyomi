package eu.kanade.tachiyomi.data.backup.restore.restorers

import aniyomi.domain.sync.causal.ItemKey
import eu.kanade.domain.entries.anime.interactor.UpdateAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeTracking
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import tachiyomi.data.AnimeUpdateStrategyColumnAdapter
import tachiyomi.data.FetchTypeColumnAdapter
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.entries.anime.interactor.AnimeFetchInterval
import tachiyomi.domain.entries.anime.interactor.GetAnimeByUrlAndSourceId
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack
import tachiyomi.domain.track.anime.model.AnimeTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.ZonedDateTime
import java.util.Date
import kotlin.math.max

class AnimeRestorer(
    private val handler: AnimeDatabaseHandler = Injekt.get(),
    private val getCategories: GetAnimeCategories = Injekt.get(),
    private val getAnimeByUrlAndSourceId: GetAnimeByUrlAndSourceId = Injekt.get(),
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId = Injekt.get(),
    private val updateAnime: UpdateAnime = Injekt.get(),
    private val getTracks: GetAnimeTracks = Injekt.get(),
    private val insertTrack: InsertAnimeTrack = Injekt.get(),
    fetchInterval: AnimeFetchInterval = Injekt.get(),
) {

    private var now = ZonedDateTime.now()
    private var currentFetchWindow = fetchInterval.getWindow(now)

    init {
        now = ZonedDateTime.now()
        currentFetchWindow = fetchInterval.getWindow(now)
    }

    suspend fun requireLegacyState() {
        handler.await {
            check(syncQueries.legacyRestoreBlocked().executeAsOne() == 0L) {
                "Persisted synchronization state requires a reviewed backup import"
            }
        }
    }

    suspend fun getExistingMatcher(): (Long, String) -> Boolean {
        val urlsBySource = handler.awaitList { animeQueries.getAllAnimeSourceAndUrl() }
            .groupBy({ it.source }, { it.url })
            .mapValues { (_, urls) -> urls.toHashSet() }
        return { source, url -> urlsBySource[source]?.contains(url) == true }
    }

    suspend fun restore(
        backupAnime: BackupAnime,
        backupCategories: List<BackupCategory>,
        parentId: Long?,
        onWarning: (String) -> Unit = {},
    ): Long = restore(backupAnime, backupCategories, parentId, null, {}, null, onWarning)

    internal suspend fun restoreReviewed(
        backupAnime: BackupAnime,
        backupCategories: List<BackupCategory>,
        parentId: Long?,
        choice: ReviewedBackupChoice,
        guard: () -> Unit,
        revalidate: suspend (Anime?, List<Episode>) -> Unit,
        onWarning: (String) -> Unit,
        preserveParent: Boolean = false,
        syncWrite: (suspend (Long, Map<String, Long>) -> Unit)? = null,
        preserveExistingProgressOnly: Boolean = false,
    ): Long = restore(
        backupAnime,
        backupCategories,
        parentId,
        choice,
        guard,
        revalidate,
        onWarning,
        syncWrite,
        preserveParent,
        preserveExistingProgressOnly,
    )

    private suspend fun restore(
        backupAnime: BackupAnime,
        backupCategories: List<BackupCategory>,
        parentId: Long?,
        choice: ReviewedBackupChoice?,
        guard: () -> Unit,
        revalidate: (suspend (Anime?, List<Episode>) -> Unit)?,
        onWarning: (String) -> Unit,
        syncWrite: (suspend (Long, Map<String, Long>) -> Unit)? = null,
        preserveParent: Boolean = false,
        preserveExistingProgressOnly: Boolean = false,
    ): Long {
        require(choice != ReviewedBackupChoice.SKIP)
        val keepDevice = choice == ReviewedBackupChoice.KEEP_DEVICE
        val reviewed = choice != null
        val (id, skippedHistory) = handler.await(inTransaction = true) {
            guard()
            check(syncWrite != null || syncQueries.legacyRestoreBlocked().executeAsOne() == 0L) {
                "Persisted synchronization state requires a reviewed backup import"
            }
            val dbAnime = findExistingAnime(backupAnime)
            val existingEpisodes = if (revalidate == null) {
                null
            } else {
                dbAnime?.let { getEpisodesByAnimeId.await(it.id) }.orEmpty()
            }
            if (revalidate != null) {
                revalidate(dbAnime, existingEpisodes.orEmpty())
            }
            guard()
            if (reviewed && !keepDevice && parentId != null) verifyParent(parentId, dbAnime?.id)
            val restoredParent = if (preserveParent) dbAnime?.parentId else parentId
            val anime = backupAnime.getAnimeImpl().copy(parentId = restoredParent).let {
                if (syncWrite == null || it.source == 0L) it else it.copy(favorite = dbAnime?.favorite ?: false)
            }
            val restoredAnime = when {
                keepDevice -> checkNotNull(dbAnime)
                dbAnime == null -> restoreNewAnime(anime)
                else -> restoreExistingAnime(anime, dbAnime, reviewed)
            }

            val (skippedHistory, ids) = restoreAnimeDetails(
                anime = restoredAnime,
                episodes = when {
                    preserveExistingProgressOnly ->
                        backupAnime.episodes
                            .filter { it.catalogAvailable }
                            .map {
                                it.copy(
                                    seen = false,
                                    bookmark = false,
                                    lastSecondSeen = 0,
                                    totalSeconds = 0,
                                    fillermark = false,
                                )
                            }
                    syncWrite == null || anime.source == 0L -> backupAnime.episodes
                    else -> {
                        backupAnime.episodes.map {
                            it.copy(seen = false, bookmark = false, lastSecondSeen = 0, fillermark = false)
                        } +
                            backupAnime.history.mapNotNull { it.episode?.historyMetadata() }
                                .filter { metadata -> backupAnime.episodes.none { it.url == metadata.url } }
                                .distinctBy { it.url }
                    }
                },
                categories = backupAnime.categories,
                backupCategories = backupCategories,
                history = backupAnime.history
                    .takeIf { !preserveExistingProgressOnly && (syncWrite == null || anime.source == 0L) }
                    .orEmpty(),
                tracks = backupAnime.tracking,
                reviewed = reviewed,
                keepDevice = keepDevice,
                existingEpisodes = existingEpisodes,
                collectIds = !preserveExistingProgressOnly && syncWrite != null && anime.source != 0L,
                preserveExistingProgressOnly = preserveExistingProgressOnly,
            )
            if (!preserveExistingProgressOnly && (syncWrite == null || anime.source == 0L)) {
                restoreDetachedCatalogState(restoredAnime, backupAnime.episodes, backupAnime.history, keepDevice)
            }
            if (syncWrite != null) syncWrite(restoredAnime.id, ids)
            guard()
            restoredAnime.id to skippedHistory
        }
        if (skippedHistory > 0) {
            onWarning("$skippedHistory history entries could not be restored because their episode metadata is missing")
        }
        return id
    }

    internal suspend fun findLocalId(source: Long, url: String): Long? {
        return getAnimeByUrlAndSourceId.await(url, source)?.id
    }

    private suspend fun verifyParent(parentId: Long, childId: Long?) {
        val visited = mutableSetOf<Long>()
        var current: Long? = parentId
        while (current != null) {
            val id = current
            check(id != childId && visited.add(id)) { "Cyclic anime season relationship" }
            current = handler.awaitOneOrNull { animeQueries.getAnimeById(id) }?.parent_id
        }
    }

    private suspend fun findExistingAnime(backupAnime: BackupAnime): Anime? {
        return getAnimeByUrlAndSourceId.await(backupAnime.url, backupAnime.source)
    }

    private suspend fun restoreExistingAnime(anime: Anime, dbAnime: Anime, reviewed: Boolean): Anime {
        if (reviewed) {
            return updateAnime(
                anime.copy(
                    id = dbAnime.id,
                    initialized = dbAnime.initialized || anime.description != null,
                    lastUpdate = dbAnime.lastUpdate,
                    coverLastModified = dbAnime.coverLastModified,
                    version = max(anime.version, dbAnime.version),
                    backgroundLastModified = dbAnime.backgroundLastModified,
                ),
            )
        }
        return if (anime.version > dbAnime.version) {
            updateAnime(dbAnime.copyFrom(anime).copy(id = dbAnime.id, parentId = anime.parentId))
        } else {
            updateAnime(anime.copyFrom(dbAnime).copy(id = dbAnime.id, parentId = anime.parentId))
        }
    }

    private fun Anime.copyFrom(newer: Anime): Anime {
        return this.copy(
            favorite = this.favorite || newer.favorite,
            author = newer.author,
            artist = newer.artist,
            description = newer.description,
            genre = newer.genre,
            thumbnailUrl = newer.thumbnailUrl,
            status = newer.status,
            initialized = this.initialized || newer.initialized,
            version = newer.version,
            fetchType = newer.fetchType,
            parentId = newer.parentId,
        )
    }

    private suspend fun updateAnime(anime: Anime): Anime {
        handler.await(true) {
            animeQueries.update(
                source = anime.source,
                url = anime.url,
                artist = anime.artist,
                author = anime.author,
                description = anime.description,
                genre = anime.genre?.joinToString(separator = ", "),
                title = anime.title,
                status = anime.status,
                thumbnailUrl = anime.thumbnailUrl,
                favorite = anime.favorite,
                lastUpdate = anime.lastUpdate,
                nextUpdate = null,
                calculateInterval = null,
                initialized = anime.initialized,
                viewer = anime.viewerFlags,
                episodeFlags = anime.episodeFlags,
                coverLastModified = anime.coverLastModified,
                dateAdded = anime.dateAdded,
                animeId = anime.id,
                updateStrategy = anime.updateStrategy.let(AnimeUpdateStrategyColumnAdapter::encode),
                version = anime.version,
                isSyncing = 1,
                fetchType = anime.fetchType.let(FetchTypeColumnAdapter::encode),
                parentId = anime.parentId,
                seasonFlags = anime.seasonFlags,
                seasonNumber = anime.seasonNumber,
                seasonSourceOrder = anime.seasonSourceOrder,
                backgroundUrl = anime.backgroundUrl,
                backgroundLastModified = anime.backgroundLastModified,
            )
        }
        return anime
    }

    private suspend fun restoreNewAnime(
        anime: Anime,
    ): Anime {
        val restored = anime.copy(initialized = anime.description != null)
        return restored.copy(id = insertAnime(restored))
    }

    private suspend fun restoreDetachedCatalogState(
        anime: Anime,
        children: List<BackupEpisode>,
        history: List<BackupAnimeHistory>,
        keepDevice: Boolean,
    ) = handler.await(inTransaction = true) {
        val editionHash = ItemKey("fingerprint", anime.url).urlHash
        val metadata = children + history.mapNotNull { it.episode }
        val active = metadata.filter { it.catalogAvailable }.mapTo(HashSet()) { it.url }
        metadata.filter { !it.catalogAvailable && it.url !in active }.distinctBy { it.url }.forEach { child ->
            if (episodeQueries.getEpisodeByUrlAndAnimeId(child.url, anime.id).executeAsOneOrNull() != null) {
                return@forEach
            }
            val itemHash = ItemKey("fingerprint", child.url).urlHash
            val saved = catalogPersonalStateQueries.get("", "", anime.source, editionHash, itemHash)
                .executeAsOneOrNull()
            if (keepDevice && saved != null) return@forEach
            val matchingHistory = history.filter { it.url == child.url }
            val blocked = anime_historyQueries.legacyRestoreHistoryBlocked(anime.source, editionHash, itemHash)
                .executeAsOne()
            val historyAt = if (blocked) {
                null
            } else {
                (matchingHistory.map { it.lastRead } + listOfNotNull(saved?.history_at))
                    .filter { it > 0 }.maxOrNull()
            }
            catalogPersonalStateQueries.remember(
                "",
                "",
                anime.source,
                editionHash,
                itemHash,
                anime.url,
                child.url,
                child.name,
                child.seen || saved?.completed == true,
                child.bookmark || saved?.bookmark == true,
                max(child.lastSecondSeen, saved?.position ?: 0),
                child.fillermark || saved?.filler == true,
                historyAt,
                0,
            )
        }
    }

    private suspend fun restoreEpisodes(
        anime: Anime,
        backupEpisodes: List<BackupEpisode>,
        reviewed: Boolean,
        keepDevice: Boolean,
        existingEpisodes: List<Episode>?,
        collectIds: Boolean,
        preserveExistingProgressOnly: Boolean = false,
    ): Map<String, Long> {
        val dbEpisodesByUrl = (existingEpisodes ?: getEpisodesByAnimeId.await(anime.id))
            .associateBy { it.url }

        val (updatedEpisodes, newEpisodes) = backupEpisodes
            .filter { it.catalogAvailable || it.url in dbEpisodesByUrl }
            .map { it.toEpisodeImpl() }
            .groupingBy { it.url }
            .reduce { _, kept, other ->
                kept.copy(
                    seen = kept.seen || other.seen,
                    bookmark = kept.bookmark || other.bookmark,
                    fillermark = kept.fillermark || other.fillermark,
                    lastSecondSeen = max(kept.lastSecondSeen, other.lastSecondSeen),
                    totalSeconds = max(kept.totalSeconds, other.totalSeconds),
                    scanlator = kept.scanlator?.takeUnless { it.isBlank() } ?: other.scanlator,
                    summary = kept.summary?.takeUnless { it.isBlank() } ?: other.summary,
                    previewUrl = kept.previewUrl?.takeUnless { it.isBlank() } ?: other.previewUrl,
                    dateFetch = listOf(kept.dateFetch, other.dateFetch).filter { it > 0 }.minOrNull() ?: 0,
                    dateUpload = max(kept.dateUpload, other.dateUpload),
                    lastModifiedAt = max(kept.lastModifiedAt, other.lastModifiedAt),
                )
            }
            .values
            .mapNotNull {
                val episode = it.copy(animeId = anime.id)

                val dbEpisode = dbEpisodesByUrl[episode.url]
                    ?: // New episode
                    return@mapNotNull episode

                if (keepDevice) return@mapNotNull null

                val effective = if (preserveExistingProgressOnly) {
                    episode.copy(
                        seen = dbEpisode.seen,
                        bookmark = dbEpisode.bookmark,
                        fillermark = dbEpisode.fillermark,
                        lastSecondSeen = dbEpisode.lastSecondSeen,
                        totalSeconds = dbEpisode.totalSeconds,
                    )
                } else {
                    episode
                }

                if (effective.forComparison(reviewed) == dbEpisode.forComparison(reviewed)) {
                    // Same state; skip
                    return@mapNotNull null
                }

                // Update to an existing episode
                val metadata = if (reviewed) effective else effective.copyFrom(dbEpisode)
                metadata.copy(
                    id = dbEpisode.id,
                    scanlator = if (reviewed) {
                        effective.scanlator ?: dbEpisode.scanlator
                    } else {
                        dbEpisode.scanlator?.takeUnless { it.isBlank() } ?: effective.scanlator
                    },
                    summary = if (reviewed) {
                        effective.summary ?: dbEpisode.summary
                    } else {
                        dbEpisode.summary?.takeUnless { it.isBlank() } ?: effective.summary
                    },
                    previewUrl = if (reviewed) {
                        effective.previewUrl ?: dbEpisode.previewUrl
                    } else {
                        dbEpisode.previewUrl?.takeUnless { it.isBlank() } ?: effective.previewUrl
                    },
                    seen = if (preserveExistingProgressOnly) {
                        dbEpisode.seen
                    } else {
                        effective.seen || dbEpisode.seen
                    },
                    bookmark = if (preserveExistingProgressOnly) {
                        dbEpisode.bookmark
                    } else {
                        effective.bookmark || dbEpisode.bookmark
                    },
                    fillermark = if (preserveExistingProgressOnly) {
                        dbEpisode.fillermark
                    } else {
                        effective.fillermark || dbEpisode.fillermark
                    },
                    lastSecondSeen = if (preserveExistingProgressOnly) {
                        dbEpisode.lastSecondSeen
                    } else {
                        max(effective.lastSecondSeen, dbEpisode.lastSecondSeen)
                    },
                    totalSeconds = if (preserveExistingProgressOnly) {
                        dbEpisode.totalSeconds
                    } else {
                        max(effective.totalSeconds, dbEpisode.totalSeconds)
                    },
                )
            }
            .partition { it.id > 0 }

        val newIds = insertNewEpisodes(newEpisodes, collectIds)
        updateExistingEpisodes(updatedEpisodes, reviewed)
        return if (collectIds) dbEpisodesByUrl.mapValues { it.value.id } + newIds else emptyMap()
    }

    private fun Episode.forComparison(reviewed: Boolean) = copy(
        id = 0L,
        animeId = 0L,
        dateFetch = 0L,
        dateUpload = if (reviewed) dateUpload else 0L,
        lastModifiedAt = 0L,
        version = 0L,
    )

    private suspend fun insertNewEpisodes(
        episodes: List<Episode>,
        collectIds: Boolean = false,
    ): Map<String, Long> = handler.await(true) {
        buildMap {
            episodes.forEach { episode ->
                episodeQueries.insert(
                    episode.animeId,
                    episode.url,
                    episode.name,
                    episode.scanlator,
                    episode.seen,
                    episode.bookmark,
                    episode.lastSecondSeen,
                    episode.totalSeconds,
                    episode.episodeNumber,
                    episode.sourceOrder,
                    episode.dateFetch,
                    episode.dateUpload,
                    episode.version,
                    episode.summary,
                    episode.previewUrl,
                    episode.fillermark,
                )
                if (collectIds) {
                    put(episode.url, episodeQueries.getExistingId(episode.animeId, episode.url).executeAsOne())
                }
            }
        }
    }

    private suspend fun updateExistingEpisodes(episodes: List<Episode>, reviewed: Boolean) {
        handler.await(true) {
            episodes.forEach { episode ->
                episodeQueries.update(
                    animeId = null,
                    url = null,
                    name = episode.name.takeIf { reviewed },
                    scanlator = episode.scanlator,
                    summary = episode.summary,
                    previewUrl = episode.previewUrl,
                    seen = episode.seen,
                    bookmark = episode.bookmark,
                    fillermark = episode.fillermark,
                    lastSecondSeen = episode.lastSecondSeen,
                    totalSeconds = episode.totalSeconds,
                    episodeNumber = episode.episodeNumber.takeIf { reviewed },
                    sourceOrder = episode.sourceOrder.takeIf { reviewed },
                    dateFetch = null,
                    dateUpload = episode.dateUpload.takeIf { reviewed },
                    episodeId = episode.id,
                    version = episode.version,
                    isSyncing = 0,
                )
            }
        }
    }

    /**
     * Inserts anime and returns id
     *
     * @return id of [Anime], null if not found
     */
    private suspend fun insertAnime(anime: Anime): Long {
        return handler.awaitOneExecutable(true) {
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
                favorite = anime.favorite,
                lastUpdate = anime.lastUpdate,
                nextUpdate = 0L,
                calculateInterval = 0L,
                initialized = anime.initialized,
                viewerFlags = anime.viewerFlags,
                episodeFlags = anime.episodeFlags,
                coverLastModified = anime.coverLastModified,
                dateAdded = anime.dateAdded,
                updateStrategy = anime.updateStrategy,
                version = anime.version,
                fetchType = anime.fetchType,
                parentId = anime.parentId,
                seasonFlags = anime.seasonFlags,
                seasonNumber = anime.seasonNumber,
                seasonSourceOrder = anime.seasonSourceOrder,
                backgroundUrl = anime.backgroundUrl,
                backgroundLastModified = anime.backgroundLastModified,
            )
            animeQueries.getExistingId(anime.source, anime.url)
        }
    }

    private suspend fun restoreAnimeDetails(
        anime: Anime,
        episodes: List<BackupEpisode>,
        categories: List<Long>,
        backupCategories: List<BackupCategory>,
        history: List<BackupAnimeHistory>,
        tracks: List<BackupAnimeTracking>,
        reviewed: Boolean,
        keepDevice: Boolean,
        existingEpisodes: List<Episode>?,
        collectIds: Boolean,
        preserveExistingProgressOnly: Boolean = false,
    ): Pair<Int, Map<String, Long>> {
        restoreCategories(anime, categories, backupCategories, reviewed)
        val ids = restoreEpisodes(
            anime,
            episodes,
            reviewed,
            keepDevice,
            existingEpisodes,
            collectIds,
            preserveExistingProgressOnly,
        )
        restoreTracking(anime, tracks, reviewed, keepDevice)
        val skippedHistory = restoreHistory(anime, history, reviewed, keepDevice)
        updateAnime.awaitUpdateFetchInterval(anime, now, currentFetchWindow)
        return skippedHistory to ids
    }

    /**
     * Restores the categories a anime is in.
     *
     * @param anime the anime whose categories have to be restored.
     * @param categories the categories to restore.
     */
    private suspend fun restoreCategories(
        anime: Anime,
        categories: List<Long>,
        backupCategories: List<BackupCategory>,
        reviewed: Boolean,
    ) {
        val dbCategories = getCategories.await()
        val dbCategoriesByName = dbCategories.associateBy { it.name }

        val backupCategoriesByOrder = if (reviewed) {
            backupCategories.groupBy { it.order }.mapNotNull { (order, candidates) ->
                candidates.singleOrNull()?.let { order to it }
            }.toMap()
        } else {
            backupCategories.associateBy { it.order }
        }

        val animeCategoriesToUpdate = categories.mapNotNull { backupCategoryOrder ->
            backupCategoriesByOrder[backupCategoryOrder]?.let { backupCategory ->
                dbCategoriesByName[backupCategory.name]?.let { dbCategory ->
                    Pair(anime.id, dbCategory.id)
                }
            }
        }

        if (animeCategoriesToUpdate.isNotEmpty()) {
            handler.await(true) {
                if (!reviewed) anime_categoryQueries.deleteAnimeCategoryByAnimeId(anime.id)
                animeCategoriesToUpdate.forEach { (animeId, categoryId) ->
                    anime_categoryQueries.insert(animeId, categoryId)
                }
            }
        }
    }

    private suspend fun restoreHistory(
        anime: Anime,
        backupHistory: List<BackupAnimeHistory>,
        reviewed: Boolean,
        keepDevice: Boolean,
    ): Int {
        val animeId = anime.id
        val editionHash = ItemKey("fingerprint", anime.url).urlHash
        var skippedHistory = 0
        val mergedHistory = backupHistory.groupingBy { it.url }.reduce { _, kept, other ->
            kept.copy(
                lastRead = max(kept.lastRead, other.lastRead),
                episode = kept.episode?.takeIf { it.url == kept.url }
                    ?: other.episode?.takeIf { it.url == other.url },
            )
        }
        val toUpdate = mergedHistory.values.mapNotNull { history ->
            if (history.episode?.catalogAvailable == false &&
                handler.awaitOneOrNull { episodeQueries.getEpisodeByUrlAndAnimeId(history.url, animeId) } == null
            ) {
                return@mapNotNull null
            }
            val suppressed = handler.awaitOne {
                anime_historyQueries.legacyRestoreHistoryBlocked(
                    anime.source,
                    editionHash,
                    ItemKey("fingerprint", history.url).urlHash,
                )
            }
            if (suppressed) return@mapNotNull null
            val dbHistory = handler.awaitOneOrNull { anime_historyQueries.getHistoryByEpisodeUrl(animeId, history.url) }
            val item = history.getHistoryImpl()
            if (keepDevice && dbHistory != null) return@mapNotNull null
            // A reset row keeps its local history deletion even when the file has an older date.
            if (reviewed && dbHistory?.last_seen?.time == 0L) return@mapNotNull null

            if (dbHistory == null) {
                var episode = handler.awaitOneOrNull { episodeQueries.getEpisodeByUrlAndAnimeId(history.url, animeId) }
                if (episode == null) {
                    history.episode?.takeIf { it.url == history.url }?.let { metadata ->
                        insertNewEpisodes(
                            listOf(metadata.historyMetadata().toEpisodeImpl().copy(animeId = animeId)),
                        )
                        episode = handler.awaitOneOrNull {
                            episodeQueries.getEpisodeByUrlAndAnimeId(history.url, animeId)
                        }
                    }
                }
                return@mapNotNull if (episode == null) {
                    skippedHistory++
                    null
                } else {
                    // New history entry
                    item.copy(episodeId = episode!!.id)
                }
            }

            // Update history entry
            item.copy(
                id = dbHistory.id,
                episodeId = dbHistory.episode_id,
                seenAt = max(item.seenAt?.time ?: 0L, dbHistory.last_seen?.time ?: 0L)
                    .takeIf { it > 0L }
                    ?.let { Date(it) },
            )
        }

        if (toUpdate.isNotEmpty()) {
            handler.await(true) {
                toUpdate.forEach {
                    anime_historyQueries.upsert(
                        it.episodeId,
                        it.seenAt,
                    )
                }
            }
        }
        return skippedHistory
    }

    private suspend fun restoreTracking(
        anime: Anime,
        backupTracks: List<BackupAnimeTracking>,
        reviewed: Boolean,
        keepDevice: Boolean,
    ) {
        val dbTrackByTrackerId = getTracks.await(anime.id).associateBy { it.trackerId }

        val (existingTracks, newTracks) = backupTracks
            .mapNotNull {
                val track = it.getTrackImpl()
                val dbTrack = dbTrackByTrackerId[track.trackerId]
                    ?: // New track
                    return@mapNotNull track.copy(
                        id = 0, // Let DB assign new ID
                        animeId = anime.id,
                    )

                if (keepDevice) return@mapNotNull null

                if (track.forComparison() == dbTrack.forComparison()) {
                    // Same state; skip
                    return@mapNotNull null
                }

                // Update to an existing track
                val metadata = if (reviewed) track else dbTrack
                metadata.copy(
                    id = dbTrack.id,
                    animeId = dbTrack.animeId,
                    remoteId = track.remoteId,
                    libraryId = track.libraryId,
                    lastEpisodeSeen = max(dbTrack.lastEpisodeSeen, track.lastEpisodeSeen),
                )
            }
            .partition { it.id > 0 }

        if (newTracks.isNotEmpty()) {
            insertTrack.awaitAll(newTracks)
        }
        if (existingTracks.isNotEmpty()) {
            handler.await(true) {
                existingTracks.forEach { track ->
                    anime_trackQueries.update(
                        track.animeId,
                        track.trackerId,
                        track.remoteId,
                        track.libraryId,
                        track.title,
                        track.lastEpisodeSeen,
                        track.totalEpisodes,
                        track.status,
                        track.score,
                        track.remoteUrl,
                        track.startDate,
                        track.finishDate,
                        track.private,
                        track.id,
                    )
                }
            }
        }
    }

    private fun AnimeTrack.forComparison() = this.copy(id = 0L, animeId = 0L)
}
