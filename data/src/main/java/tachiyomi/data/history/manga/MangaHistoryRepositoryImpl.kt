package tachiyomi.data.history.manga

import aniyomi.data.sync.causal.getBindingSnapshotsForLocal
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.history.manga.model.MangaHistory
import tachiyomi.domain.history.manga.model.MangaHistoryUpdate
import tachiyomi.domain.history.manga.model.MangaHistoryWithRelations
import tachiyomi.domain.history.manga.repository.MangaHistoryRepository
import tachiyomi.domain.history.model.HistoryEntryIdentity

class MangaHistoryRepositoryImpl(
    private val handler: MangaDatabaseHandler,
) : MangaHistoryRepository {

    override fun getMangaHistory(query: String): Flow<List<MangaHistoryWithRelations>> {
        return handler.subscribeToList {
            historyViewQueries.history(query, MangaHistoryMapper::mapMangaHistoryWithRelations)
        }.combine(handler.subscribeToList { syncQueries.historyEditionBindings() }) { _, _ ->
            handler.await(inTransaction = true) {
                historyViewQueries.history(query, MangaHistoryMapper::mapMangaHistoryWithRelations)
                    .executeAsList().map { row -> observeContentIdentity(row) }
            }
        }
    }

    override suspend fun getLastMangaHistory(): MangaHistoryWithRelations? {
        return handler.await(inTransaction = true) {
            historyViewQueries.getLatestHistory(MangaHistoryMapper::mapMangaHistoryWithRelations)
                .executeAsOneOrNull()?.let { observeContentIdentity(it) }
        }
    }

    override suspend fun getTotalReadDuration(): Long {
        return handler.awaitOne { historyQueries.getReadDuration() }
    }

    private fun tachiyomi.data.Database.observeContentIdentity(
        row: MangaHistoryWithRelations,
    ): MangaHistoryWithRelations {
        val observed = requireNotNull(row.identity)
        return row.copy(
            contentIdentity = SecondaryContentIdentity(
                editionId = row.mangaId,
                sourceId = observed.sourceId,
                url = observed.editionUrl,
                editionGeneration = requireNotNull(
                    syncIncorporationQueries.generation("edition", row.mangaId).executeAsOneOrNull(),
                ),
                editionBindings = syncQueries.getBindingSnapshotsForLocal("edition", row.mangaId)
                    .map { it.toString() }.toSet(),
            ),
        )
    }

    override suspend fun getHistoryByMangaId(mangaId: Long): List<MangaHistory> {
        return handler.awaitList { historyQueries.getHistoryByMangaId(mangaId, MangaHistoryMapper::mapMangaHistory) }
    }

    override suspend fun resetMangaHistory(historyId: Long) {
        try {
            handler.await { historyQueries.resetHistoryById(historyId) }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    override suspend fun resetHistoryByMangaId(mangaId: Long) {
        try {
            handler.await { historyQueries.resetHistoryByMangaId(mangaId) }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }

    override suspend fun deleteHistoryByMangaId(mangaId: Long) {
        try {
            handler.await { historyQueries.deleteHistoryByMangaId(mangaId) }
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
        val title = editionId?.let { requireNotNull(mangaQueries.getMangaById(it).executeAsOneOrNull()) }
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
        val item = itemId?.let { requireNotNull(chapterQueries.getChapterById(it).executeAsOneOrNull()) }
        if (historyId != null) {
            val row = historyQueries.getHistoryByMangaId(requireNotNull(editionId)).executeAsList()
                .singleOrNull { it.id == historyId }
            check(row?.chapter_id == itemId) { "Legacy history identity changed" }
            expectedIdentity?.let {
                val child = requireNotNull(item)
                check(child.manga_id == editionId && it.itemUrl != null && child.remote_url == it.itemUrl) {
                    "Legacy history child identity changed"
                }
            }
        }
        historyQueries.rememberLegacyHistoryClear(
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
            historyId != null -> historyQueries.resetHistoryById(historyId)
            editionId != null && deleteRows -> historyQueries.deleteHistoryByMangaId(editionId)
            editionId != null -> historyQueries.resetHistoryByMangaId(editionId)
            else -> historyQueries.removeAllHistory()
        }
        check(isCurrent()) { "Legacy history context changed" }
        true
    }

    override suspend fun deleteAllMangaHistory(): Boolean {
        return try {
            handler.await(inTransaction = true) {
                historyQueries.removeAllHistory()
                catalogPersonalStateQueries.clearHistory(null, null, null)
            }
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
            false
        }
    }

    override suspend fun upsertMangaHistory(historyUpdate: MangaHistoryUpdate) {
        try {
            handler.await(inTransaction = true) {
                if (syncQueries.legacyHistoryDeletionBlocked(null, historyUpdate.chapterId).executeAsOne() != 0L) {
                    return@await
                }
                val item = chapterQueries.getChapterById(historyUpdate.chapterId).executeAsOneOrNull()
                    ?: return@await
                val title = mangaQueries.getMangaById(item.manga_id).executeAsOneOrNull()
                    ?: return@await
                if (syncQueries.legacyHistoryIdentityBlocked(
                        title.source_id,
                        ItemKey("fingerprint", title.remote_url).urlHash,
                    ).executeAsOne() != 0L
                ) {
                    return@await
                }
                historyQueries.upsert(
                    historyUpdate.chapterId,
                    historyUpdate.readAt,
                    historyUpdate.sessionReadDuration,
                )
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e)
        }
    }
}
