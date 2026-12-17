package eu.kanade.tachiyomi.data.backup.create.creators

import aniyomi.data.sync.causal.detachedCausalCatalogContent
import aniyomi.domain.sync.causal.ItemKey
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.backupAnimeTrackMapper
import eu.kanade.tachiyomi.data.backup.models.backupEpisodeMapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.items.episode.model.Episode
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AnimeBackupCreator(
    private val handler: AnimeDatabaseHandler = Injekt.get(),
    private val repository: AnimeRepository = Injekt.get(),
) {

    operator fun invoke(options: BackupOptions): Flow<BackupAnime> = flow {
        if (!options.libraryEntries) return@flow

        val upToId = repository.getMaxAnimeId()
        var afterId = 0L
        while (true) {
            val batch = repository.getBackupAnimeBatch(afterId, upToId, CHUNK_SIZE, options.readEntries)
            if (batch.isEmpty()) break
            backupAnimes(batch, options).forEach { emit(it) }
            afterId = batch.last().id
        }
    }

    internal suspend fun captureMatches(entries: List<BackupAnime>, options: BackupOptions): List<BackupAnime> {
        return entries.distinctBy { it.source to it.url }.chunked(CHUNK_SIZE.toInt()).flatMap { batch ->
            val matches = batch.mapNotNull { repository.getAnimeByUrlAndSourceId(it.url, it.source) }
            if (matches.isEmpty()) emptyList() else backupAnimes(matches, options)
        }
    }

    internal suspend fun captureCurrent(
        title: Anime,
        children: List<Episode>,
        includeCategories: Boolean,
    ): BackupAnime {
        val knownChildren = children.map {
            backupEpisodeMapper(
                it.id, it.animeId, it.url, it.name, it.scanlator, it.seen, it.bookmark, it.lastSecondSeen,
                it.totalSeconds, it.episodeNumber, it.sourceOrder, it.dateFetch, it.dateUpload,
                it.lastModifiedAt, it.version, 0L, it.summary, it.previewUrl, it.fillermark,
            )
        }
        return backupAnimes(
            listOf(title),
            BackupOptions(categories = includeCategories),
            mapOf(title.id to knownChildren),
        ).single()
    }

    private suspend fun backupAnimes(
        animes: List<Anime>,
        options: BackupOptions,
        observedChildren: Map<Long, List<BackupEpisode>>? = null,
    ): List<BackupAnime> {
        val ids = animes.map { it.id }
        val episodesById = observedChildren ?: if (options.chapters || options.history) {
            handler.awaitList { episodeQueries.getEpisodesByAnimeIds(ids) }.groupBy(keySelector = { it.anime_id }) {
                backupEpisodeMapper(
                    it.id,
                    it.anime_id,
                    it.remote_url,
                    it.remote_name,
                    it.remote_scanlator,
                    it.user_seen,
                    it.user_bookmark,
                    it.user_last_second_seen,
                    it.remote_total_seconds,
                    it.remote_episode_number,
                    it.remote_source_order,
                    it.state_date_fetch,
                    it.remote_date_upload,
                    it.last_modified_at,
                    it.version,
                    it.is_syncing,
                    it.remote_summary,
                    it.remote_preview,
                    it.user_fillermark,
                )
            }
        } else {
            emptyMap()
        }
        val categoriesById = if (options.categories) {
            handler.awaitList { categoryQueries.getCategoryIdsByAnimeIds(ids) }.groupBy { it.anime_id }
        } else {
            emptyMap()
        }
        val tracksById = if (options.tracking) {
            handler.awaitList { anime_trackQueries.getTracksByAnimeIds(ids) }.groupBy { it.anime_id }
        } else {
            emptyMap()
        }
        val historyById = if (options.history) {
            handler.awaitList { anime_historyQueries.getBackupHistoryByAnimeIds(ids) }.groupBy { it.anime_id }
        } else {
            emptyMap()
        }

        val detachedById = if (options.chapters || options.history) {
            handler.await {
                val causal = detachedCausalCatalogContent(ids).groupBy { it.editionLocalId }
                animes.associate { title ->
                    val titleHash = ItemKey("fingerprint", title.url).urlHash
                    val local = catalogPersonalStateQueries.forEdition(title.source, titleHash).executeAsList()
                        .filter { row ->
                            ItemKey("fingerprint", row.edition_url).urlHash == titleHash &&
                                ItemKey("fingerprint", row.item_url).urlHash == row.item_fingerprint
                        }.map { row ->
                            val child = BackupEpisode(
                                url = row.item_url,
                                name = row.item_name,
                                seen = row.completed,
                                bookmark = row.bookmark,
                                lastSecondSeen = row.position,
                                fillermark = row.filler,
                                catalogAvailable = false,
                            )
                            child to row.history_at?.let {
                                BackupAnimeHistory(
                                    url = row.item_url,
                                    lastRead = it,
                                    episode = child.historyMetadata(),
                                )
                            }
                        }
                    val remote = causal[title.id].orEmpty().map { row ->
                        val child = BackupEpisode(
                            url = row.itemUrl,
                            name = row.name,
                            seen = row.completed,
                            bookmark = row.bookmark,
                            lastSecondSeen = row.position,
                            fillermark = row.filler,
                            catalogAvailable = false,
                        )
                        child to row.historyAt?.let {
                            BackupAnimeHistory(row.itemUrl, it, episode = child.historyMetadata())
                        }
                    }
                    title.id to (remote + local).distinctBy { it.first.url }
                }
            }
        } else {
            emptyMap()
        }

        return animes.map { anime ->
            anime.toBackupAnime().apply {
                val activeChildren = episodesById[anime.id].orEmpty()
                val activeUrls = activeChildren.mapTo(HashSet()) { it.url }
                val detached = detachedById[anime.id].orEmpty().filter { it.first.url !in activeUrls }
                val backupChildren = activeChildren + detached.map { it.first }
                episodes = if (options.chapters) backupChildren else emptyList()
                val childrenByUrl = backupChildren.associateBy { it.url }
                categories = categoriesById[anime.id].orEmpty().map { it.category_id }
                tracking = tracksById[anime.id].orEmpty().map {
                    backupAnimeTrackMapper(
                        it.id,
                        it.anime_id,
                        it.sync_id,
                        it.remote_id,
                        it.library_id,
                        it.title,
                        it.last_episode_seen,
                        it.total_episodes,
                        it.status,
                        it.score,
                        it.remote_url,
                        it.start_date,
                        it.finish_date,
                        it.private_,
                    )
                }
                history = historyById[anime.id].orEmpty().map {
                    BackupAnimeHistory(
                        it.url,
                        it.last_seen?.time ?: 0L,
                        episode = childrenByUrl[it.url]?.historyMetadata(),
                    )
                } + if (options.history) detached.mapNotNull { it.second } else emptyList()
            }
        }
    }

    private companion object {
        const val CHUNK_SIZE = 100L
    }
}

private fun Anime.toBackupAnime() =
    BackupAnime(
        url = this.url,
        title = this.title,
        artist = this.artist,
        author = this.author,
        description = this.description,
        genre = this.genre.orEmpty(),
        status = this.status.toInt(),
        thumbnailUrl = this.thumbnailUrl,
        backgroundUrl = this.backgroundUrl,
        favorite = this.favorite,
        source = this.source,
        dateAdded = this.dateAdded,
        viewer_flags = this.viewerFlags.toInt(),
        episodeFlags = this.episodeFlags.toInt(),
        updateStrategy = this.updateStrategy,
        lastModifiedAt = this.lastModifiedAt,
        favoriteModifiedAt = this.favoriteModifiedAt,
        version = this.version,
        fetchType = this.fetchType,
        parentId = this.parentId,
        id = this.id,
        seasonFlags = this.seasonFlags,
        seasonNumber = this.seasonNumber,
        seasonSourceOrder = this.seasonSourceOrder,
    )
