package tachiyomi.data.history.anime

import aniyomi.data.sync.causal.getBindingSnapshotsForLocal
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.domain.history.anime.model.AnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryUpdate
import tachiyomi.domain.history.anime.model.AnimeHistoryWithRelations
import tachiyomi.domain.history.anime.repository.AnimeHistoryRepository
import tachiyomi.domain.history.model.HistoryEntryIdentity

class AnimeHistoryRepositoryImpl(
    private val handler: AnimeDatabaseHandler,
) : AnimeHistoryRepository {

    override fun getAnimeHistory(query: String): Flow<List<AnimeHistoryWithRelations>> {
        return handler.subscribeToList {
            animehistoryViewQueries.animehistory(query, AnimeHistoryMapper::mapAnimeHistoryWithRelations)
        }.combine(handler.subscribeToList { syncQueries.historyEditionBindings() }) { _, _ ->
            handler.await(inTransaction = true) {
                animehistoryViewQueries.animehistory(query, AnimeHistoryMapper::mapAnimeHistoryWithRelations)
                    .executeAsList().map { row -> observeContentIdentity(row) }
            }
        }
    }

    override suspend fun getLastAnimeHistory(): AnimeHistoryWithRelations? {
        return handler.await(inTransaction = true) {
            animehistoryViewQueries.getLatestAnimeHistory(AnimeHistoryMapper::mapAnimeHistoryWithRelations)
                .executeAsOneOrNull()?.let { observeContentIdentity(it) }
        }
    }

    private fun tachiyomi.mi.data.AnimeDatabase.observeContentIdentity(
        row: AnimeHistoryWithRelations,
    ): AnimeHistoryWithRelations {
        val observed = requireNotNull(row.identity)
        return row.copy(
            contentIdentity = SecondaryContentIdentity(
                editionId = row.animeId,
                sourceId = observed.sourceId,
                url = observed.editionUrl,
                editionGeneration = requireNotNull(
                    syncIncorporationQueries.generation("edition", row.animeId).executeAsOneOrNull(),
                ),
                editionBindings = syncQueries.getBindingSnapshotsForLocal("edition", row.animeId)
                    .map { it.toString() }.toSet(),
            ),
        )
    }

    override suspend fun getHistoryByAnimeId(animeId: Long): List<AnimeHistory> {
        return handler.awaitList {
            anime_historyQueries.getHistoryByAnimeId(
                animeId,
                AnimeHistoryMapper::mapAnimeHistory,
            )
        }
    }

    override suspend fun resetAnimeHistory(historyId: Long) {
        try {
            handler.await { anime_historyQueries.resetAnimeHistoryById(historyId) }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    override suspend fun resetHistoryByAnimeId(animeId: Long) {
        try {
            handler.await { anime_historyQueries.resetHistoryByAnimeId(animeId) }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    override suspend fun deleteHistoryByAnimeId(animeId: Long) {
        try {
            handler.await { anime_historyQueries.deleteHistoryByAnimeId(animeId) }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    override suspend fun clearLegacyHistory(
        editionId: Long?,
        historyId: Long?,
        itemId: Long?,
        deleteRows: Boolean,
        expectedIdentity: HistoryEntryIdentity?,
        isCurrent: () -> Boolean,
    ): Boolean = handler.await(inTransaction = true) {
        require((historyId == null) == (itemId == null) && (itemId == null || editionId != null))
        require(expectedIdentity == null || editionId != null)
        check(isCurrent()) { "Legacy history context changed" }
        if (editionId == null && itemId == null) {
            check(syncQueries.legacyRestoreBlocked().executeAsOne() == 0L) {
                "Persisted synchronization state requires an active history scope"
            }
        }
        check(syncQueries.legacyHistoryDeletionBlocked(editionId, itemId).executeAsOne() == 0L) {
            "Incorporated history requires an active sync scope"
        }
        val title = editionId?.let { requireNotNull(animeQueries.getAnimeById(it).executeAsOneOrNull()) }
        if (title != null) {
            expectedIdentity?.let {
                check(title.source_id == it.sourceId && title.remote_url == it.editionUrl) {
                    "Legacy history title identity changed"
                }
            }
            check(
                syncQueries.legacyHistoryIdentityBlocked(
                    title.source_id,
                    ItemKey("fingerprint", title.remote_url).urlHash,
                ).executeAsOne() == 0L,
            ) { "Known history identity requires an active sync scope" }
        }
        val item = itemId?.let { requireNotNull(episodeQueries.getEpisodeById(it).executeAsOneOrNull()) }
        if (historyId != null) {
            val row = anime_historyQueries.getHistoryByAnimeId(requireNotNull(editionId)).executeAsList()
                .singleOrNull { it.id == historyId }
            check(row?.episode_id == itemId) { "Legacy history identity changed" }
            expectedIdentity?.let {
                val child = requireNotNull(item)
                check(child.anime_id == editionId && it.itemUrl != null && child.remote_url == it.itemUrl) {
                    "Legacy history child identity changed"
                }
            }
        }
        anime_historyQueries.rememberLegacyHistoryClear(
            title?.source_id ?: 0,
            title?.let { ItemKey("fingerprint", it.remote_url).urlHash }.orEmpty(),
            item?.let { ItemKey("fingerprint", it.remote_url).urlHash }.orEmpty(),
        )
        catalogPersonalStateQueries.clearHistory(
            title?.source_id,
            title?.let { ItemKey("fingerprint", it.remote_url).urlHash },
            item?.let { ItemKey("fingerprint", it.remote_url).urlHash },
        )
        when {
            historyId != null -> anime_historyQueries.resetAnimeHistoryById(historyId)
            editionId != null && deleteRows -> anime_historyQueries.deleteHistoryByAnimeId(editionId)
            editionId != null -> anime_historyQueries.resetHistoryByAnimeId(editionId)
            else -> anime_historyQueries.removeAllHistory()
        }
        check(isCurrent()) { "Legacy history context changed" }
        true
    }

    override suspend fun deleteAllAnimeHistory(): Boolean {
        return try {
            handler.await(inTransaction = true) {
                anime_historyQueries.removeAllHistory()
                catalogPersonalStateQueries.clearHistory(null, null, null)
            }
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
            false
        }
    }

    override suspend fun upsertAnimeHistory(historyUpdate: AnimeHistoryUpdate) {
        try {
            handler.await(inTransaction = true) {
                if (syncQueries.legacyHistoryDeletionBlocked(null, historyUpdate.episodeId).executeAsOne() != 0L) {
                    return@await
                }
                val item = episodeQueries.getEpisodeById(historyUpdate.episodeId).executeAsOneOrNull()
                    ?: return@await
                val title = animeQueries.getAnimeById(item.anime_id).executeAsOneOrNull()
                    ?: return@await
                if (syncQueries.legacyHistoryIdentityBlocked(
                        title.source_id,
                        ItemKey("fingerprint", title.remote_url).urlHash,
                    ).executeAsOne() != 0L
                ) {
                    return@await
                }
                anime_historyQueries.upsert(
                    historyUpdate.episodeId,
                    historyUpdate.seenAt,
                )
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }
}
