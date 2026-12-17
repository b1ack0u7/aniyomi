package tachiyomi.data.items.episode

import aniyomi.data.sync.causal.reattachSparseCatalogItems
import aniyomi.data.sync.causal.reconcileLegacyMigrationContinuity
import aniyomi.data.sync.causal.recordLegacyMigrationIntents
import aniyomi.domain.sync.causal.CatalogProjectionChanges
import aniyomi.domain.sync.causal.CatalogSessionRetention
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import kotlinx.coroutines.flow.Flow
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.mi.data.AnimeDatabase
import java.util.Date

class EpisodeRepositoryImpl(
    private val handler: AnimeDatabaseHandler,
) : EpisodeRepository {

    override suspend fun isLegacyCatalogProtected(editionId: Long): Boolean =
        handler.await(inTransaction = true) { legacyCatalogProtected(editionId) }

    private fun AnimeDatabase.legacyCatalogProtected(editionId: Long): Boolean {
        val edition = animeQueries.getAnimeById(editionId).executeAsOneOrNull() ?: return true
        return syncQueries.legacyHistoryDeletionBlocked(editionId, null).executeAsOne() != 0L ||
            syncQueries.legacyHistoryIdentityBlocked(
                edition.source_id,
                ItemKey("fingerprint", edition.remote_url).urlHash,
            ).executeAsOne() != 0L
    }

    override suspend fun addAllEpisodes(episodes: List<Episode>): List<Episode> {
        return handler.await(inTransaction = true) { insertEpisodes(episodes) }
    }

    override suspend fun syncEpisodes(
        episodesToAdd: List<Episode>,
        episodesToUpdate: List<EpisodeUpdate>,
        episodeIdsToDelete: List<Long>,
    ): List<Episode> {
        val (result, affectedParents) = handler.await(inTransaction = true) {
            val affected = episodesToAdd.mapTo(mutableSetOf()) { it.animeId }
            (episodeIdsToDelete + episodesToUpdate.map { it.id }).distinct().chunked(900).forEach { ids ->
                syncSecondaryQueries.bindingItems(ids).executeAsList().forEach { affected += it.parent_id }
            }
            val legacyPersonalDestinations = buildSet {
                episodesToAdd.filter { it.seen || it.bookmark }.map { it.animeId }.let(::addAll)
                episodesToUpdate.filter { it.fillermark != null }.mapNotNull { update ->
                    episodeQueries.getEpisodeById(update.id).executeAsOneOrNull()?.anime_id
                }.let(::addAll)
            }
            check(legacyPersonalDestinations.none { legacyCatalogProtected(it) }) {
                "Durable catalog history or inheritance requires incorporation review"
            }
            val removable = episodeIdsToDelete.chunked(900).flatMap {
                syncSecondaryQueries.bindingItems(it).executeAsList()
            }.filterNot { CatalogSessionRetention.isInUse(Stack.ANIME, it.parent_id, it.id) }.map { it.id }
            if (removable.isNotEmpty()) {
                removable.forEach { archiveCatalogState(it) }
                catalogPersonalStateQueries.detachItems(removable)
                episodeQueries.removeEpisodesWithIds(removable)
            }
            val addedEpisodes = insertEpisodes(episodesToAdd, restoreCatalogState = true)
            updateEpisodes(episodesToUpdate)
            addedEpisodes to affected.toSet()
        }
        if (affectedParents.isNotEmpty()) CatalogProjectionChanges.changed(Stack.ANIME, affectedParents)
        return result
    }

    private fun AnimeDatabase.insertEpisodes(
        episodes: List<Episode>,
        restoreCatalogState: Boolean = false,
    ): List<Episode> {
        val stored = episodes.map { episode ->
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
            val storedId = episodeQueries.getExistingId(episode.animeId, episode.url).executeAsOne()
            if (restoreCatalogState) {
                restoreArchivedCatalogState(storedId)
            }
            episodeQueries.getEpisodeById(storedId, ::mapEpisode).executeAsOne()
        }
        if (restoreCatalogState) {
            reattachSparseCatalogItems(stored.map { it.id })
            return stored.map { episodeQueries.getEpisodeById(it.id, ::mapEpisode).executeAsOne() }
        }
        return stored
    }

    private fun AnimeDatabase.archiveCatalogState(itemId: Long) {
        val item = episodeQueries.getEpisodeById(itemId).executeAsOneOrNull() ?: return
        val parent = animeQueries.getAnimeById(item.anime_id).executeAsOne()
        val owners = catalogPersonalStateQueries.ownersForItem(parent.id, item.id).executeAsList()
        check(owners.size <= 1) { "Catalog item belongs to multiple profiles" }
        if (owners.isNotEmpty() || legacyCatalogProtected(parent.id)) return
        val history = anime_historyQueries.getHistoryByEpisodeUrl(animeId = parent.id, episodeUrl = item.remote_url)
            .executeAsOneOrNull()
        val historyAt = history?.last_seen?.time?.takeIf { it > 0 }
        if (!item.user_seen &&
            !item.user_bookmark &&
            item.user_last_second_seen == 0L &&
            !item.user_fillermark &&
            historyAt == null
        ) {
            return
        }
        catalogPersonalStateQueries.remember(
            "",
            "",
            parent.source_id,
            ItemKey("fingerprint", parent.remote_url).urlHash,
            ItemKey("fingerprint", item.remote_url).urlHash,
            parent.remote_url,
            item.remote_url,
            item.remote_name,
            item.user_seen,
            item.user_bookmark,
            item.user_last_second_seen,
            item.user_fillermark,
            historyAt,
            0L,
        )
    }

    private fun AnimeDatabase.restoreArchivedCatalogState(itemId: Long) {
        val item = episodeQueries.getEpisodeById(itemId).executeAsOne()
        val parent = animeQueries.getAnimeById(item.anime_id).executeAsOne()
        if (legacyCatalogProtected(parent.id)) return
        val editionHash = ItemKey("fingerprint", parent.remote_url).urlHash
        val itemHash = ItemKey("fingerprint", item.remote_url).urlHash
        val saved = catalogPersonalStateQueries.get("", "", parent.source_id, editionHash, itemHash)
            .executeAsOneOrNull() ?: return
        if (ItemKey("fingerprint", saved.edition_url).urlHash != editionHash ||
            ItemKey("fingerprint", saved.item_url).urlHash != itemHash
        ) {
            return
        }
        syncQueries.projectCompletion(saved.completed, itemId)
        syncQueries.projectBookmark(saved.bookmark, itemId)
        syncQueries.projectPosition(saved.position, itemId)
        syncQueries.projectFiller(saved.filler, itemId)
        if (saved.history_at != null) {
            anime_historyQueries.upsert(itemId, Date(saved.history_at))
        }
        catalogPersonalStateQueries.forget("", "", parent.source_id, editionHash, itemHash)
    }

    override suspend fun updateEpisode(episodeUpdate: EpisodeUpdate) {
        partialUpdate(episodeUpdate)
    }

    override suspend fun updateAllEpisodes(episodeUpdates: List<EpisodeUpdate>) {
        partialUpdate(*episodeUpdates.toTypedArray())
    }

    private suspend fun partialUpdate(vararg episodeUpdates: EpisodeUpdate) {
        handler.await(inTransaction = true) {
            val personal = episodeUpdates.groupBy { it.id }.mapValues { (_, updates) ->
                buildSet {
                    updates.forEach { update ->
                        if (update.seen != null) add(Field.COMPLETION)
                        if (update.bookmark != null) add(Field.BOOKMARK)
                        if (update.lastSecondSeen != null) add(Field.POSITION)
                        if (update.fillermark != null) add(Field.FILLER)
                    }
                }
            }
            val affected = recordLegacyMigrationIntents(personal)
            updateEpisodes(episodeUpdates.toList())
            reconcileLegacyMigrationContinuity(affected)
        }
    }

    private fun AnimeDatabase.updateEpisodes(episodeUpdates: List<EpisodeUpdate>) {
        episodeUpdates.forEach { episodeUpdate ->
            episodeQueries.update(
                animeId = episodeUpdate.animeId,
                url = episodeUpdate.url,
                name = episodeUpdate.name,
                scanlator = episodeUpdate.scanlator,
                seen = episodeUpdate.seen,
                bookmark = episodeUpdate.bookmark,
                lastSecondSeen = episodeUpdate.lastSecondSeen,
                totalSeconds = episodeUpdate.totalSeconds,
                episodeNumber = episodeUpdate.episodeNumber,
                sourceOrder = episodeUpdate.sourceOrder,
                dateFetch = episodeUpdate.dateFetch,
                dateUpload = episodeUpdate.dateUpload,
                episodeId = episodeUpdate.id,
                version = episodeUpdate.version,
                isSyncing = 0,
                summary = episodeUpdate.summary,
                previewUrl = episodeUpdate.previewUrl,
                fillermark = episodeUpdate.fillermark,
            )
        }
    }

    override suspend fun removeEpisodesWithIds(episodeIds: List<Long>) {
        handler.await { episodeQueries.removeEpisodesWithIds(episodeIds) }
    }

    override suspend fun getEpisodeByAnimeId(animeId: Long): List<Episode> {
        return handler.awaitList { episodeQueries.getEpisodesByAnimeId(animeId, ::mapEpisode) }
    }

    override suspend fun getBookmarkedEpisodesByAnimeId(animeId: Long): List<Episode> {
        return handler.awaitList {
            episodeQueries.getBookmarkedEpisodesByAnimeId(
                animeId,
                ::mapEpisode,
            )
        }
    }

    override suspend fun getEpisodeById(id: Long): Episode? {
        return handler.awaitOneOrNull { episodeQueries.getEpisodeById(id, ::mapEpisode) }
    }

    override suspend fun getEpisodeByAnimeIdAsFlow(animeId: Long): Flow<List<Episode>> {
        return handler.subscribeToList {
            episodeQueries.getEpisodesByAnimeId(
                animeId,
                ::mapEpisode,
            )
        }
    }

    override suspend fun getEpisodeByUrlAndAnimeId(url: String, animeId: Long): Episode? {
        return handler.awaitOneOrNull {
            episodeQueries.getEpisodeByUrlAndAnimeId(
                url,
                animeId,
                ::mapEpisode,
            )
        }
    }

    private fun mapEpisode(
        id: Long,
        animeId: Long,
        url: String,
        name: String,
        scanlator: String?,
        seen: Boolean,
        bookmark: Boolean,
        lastSecondSeen: Long,
        totalSeconds: Long,
        episodeNumber: Double,
        sourceOrder: Long,
        dateFetch: Long,
        dateUpload: Long,
        lastModifiedAt: Long,
        version: Long,
        @Suppress("UNUSED_PARAMETER")
        isSyncing: Long,
        summary: String?,
        previewUrl: String?,
        fillermark: Boolean,
    ): Episode = Episode(
        id = id,
        animeId = animeId,
        seen = seen,
        bookmark = bookmark,
        fillermark = fillermark,
        lastSecondSeen = lastSecondSeen,
        totalSeconds = totalSeconds,
        dateFetch = dateFetch,
        sourceOrder = sourceOrder,
        url = url,
        name = name,
        dateUpload = dateUpload,
        episodeNumber = episodeNumber,
        scanlator = scanlator,
        summary = summary,
        previewUrl = previewUrl,
        lastModifiedAt = lastModifiedAt,
        version = version,
    )
}
