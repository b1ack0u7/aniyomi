package tachiyomi.data.items.chapter

import aniyomi.data.sync.causal.reattachSparseCatalogItems
import aniyomi.data.sync.causal.reconcileLegacyMigrationContinuity
import aniyomi.data.sync.causal.recordLegacyMigrationIntents
import aniyomi.domain.sync.causal.CatalogProjectionChanges
import aniyomi.domain.sync.causal.CatalogSessionRetention
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import tachiyomi.core.common.util.lang.toLong
import tachiyomi.data.Database
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.model.ChapterUpdate
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import java.util.Date

class ChapterRepositoryImpl(
    private val handler: MangaDatabaseHandler,
) : ChapterRepository {

    override suspend fun isLegacyCatalogProtected(editionId: Long): Boolean =
        handler.await(inTransaction = true) { legacyCatalogProtected(editionId) }

    private fun Database.legacyCatalogProtected(editionId: Long): Boolean {
        val edition = mangaQueries.getMangaById(editionId).executeAsOneOrNull() ?: return true
        return syncQueries.legacyHistoryDeletionBlocked(editionId, null).executeAsOne() != 0L ||
            syncQueries.legacyHistoryIdentityBlocked(
                edition.source_id,
                ItemKey("fingerprint", edition.remote_url).urlHash,
            ).executeAsOne() != 0L
    }

    override suspend fun addAllChapters(chapters: List<Chapter>): List<Chapter> {
        return handler.await(inTransaction = true) { insertChapters(chapters) }
    }

    override suspend fun syncChapters(
        chaptersToAdd: List<Chapter>,
        chaptersToUpdate: List<ChapterUpdate>,
        chapterIdsToDelete: List<Long>,
    ): List<Chapter> {
        val (result, affectedParents) = handler.await(inTransaction = true) {
            val affected = chaptersToAdd.mapTo(mutableSetOf()) { it.mangaId }
            (chapterIdsToDelete + chaptersToUpdate.map { it.id }).distinct().chunked(900).forEach { ids ->
                syncSecondaryQueries.bindingItems(ids).executeAsList().forEach { affected += it.parent_id }
            }
            val legacyPersonalDestinations = buildSet {
                chaptersToAdd.filter { it.read || it.bookmark }.map { it.mangaId }.let(::addAll)
            }
            check(legacyPersonalDestinations.none { legacyCatalogProtected(it) }) {
                "Durable catalog history or inheritance requires incorporation review"
            }
            val removable = chapterIdsToDelete.chunked(900).flatMap {
                syncSecondaryQueries.bindingItems(it).executeAsList()
            }.filterNot { CatalogSessionRetention.isInUse(Stack.MANGA, it.parent_id, it.id) }.map { it.id }
            if (removable.isNotEmpty()) {
                removable.forEach { archiveCatalogState(it) }
                catalogPersonalStateQueries.detachItems(removable)
                chapterQueries.removeChaptersWithIds(removable)
            }
            val addedChapters = insertChapters(chaptersToAdd, restoreCatalogState = true)
            updateChapters(chaptersToUpdate)
            addedChapters to affected.toSet()
        }
        if (affectedParents.isNotEmpty()) CatalogProjectionChanges.changed(Stack.MANGA, affectedParents)
        return result
    }

    private fun Database.insertChapters(
        chapters: List<Chapter>,
        restoreCatalogState: Boolean = false,
    ): List<Chapter> {
        val stored = chapters.map { chapter ->
            chapterQueries.insert(
                chapter.mangaId,
                chapter.url,
                chapter.name,
                chapter.scanlator,
                chapter.read,
                chapter.bookmark,
                chapter.lastPageRead,
                chapter.chapterNumber,
                chapter.sourceOrder,
                chapter.dateFetch,
                chapter.dateUpload,
                chapter.version,
                chapter.memo,
            )
            val storedId = chapterQueries.getExistingId(chapter.mangaId, chapter.url).executeAsOne()
            if (restoreCatalogState) {
                restoreArchivedCatalogState(storedId)
            }
            chapterQueries.getChapterById(storedId, ::mapChapter).executeAsOne()
        }
        if (restoreCatalogState) {
            reattachSparseCatalogItems(stored.map { it.id })
            return stored.map { chapterQueries.getChapterById(it.id, ::mapChapter).executeAsOne() }
        }
        return stored
    }

    private fun Database.archiveCatalogState(itemId: Long) {
        val item = chapterQueries.getChapterById(itemId).executeAsOneOrNull() ?: return
        val parent = mangaQueries.getMangaById(item.manga_id).executeAsOne()
        val owners = catalogPersonalStateQueries.ownersForItem(parent.id, item.id).executeAsList()
        check(owners.size <= 1) { "Catalog item belongs to multiple profiles" }
        if (owners.isNotEmpty() || legacyCatalogProtected(parent.id)) return
        val history = historyQueries.getHistoryByChapterUrl(mangaId = parent.id, chapterUrl = item.remote_url)
            .executeAsOneOrNull()
        val historyAt = history?.last_read?.time?.takeIf { it > 0 }
        if (!item.user_read && !item.user_bookmark && item.user_last_page_read == 0L && historyAt == null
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
            item.user_read,
            item.user_bookmark,
            item.user_last_page_read,
            false,
            historyAt,
            history?.time_read ?: 0,
        )
    }

    private fun Database.restoreArchivedCatalogState(itemId: Long) {
        val item = chapterQueries.getChapterById(itemId).executeAsOne()
        val parent = mangaQueries.getMangaById(item.manga_id).executeAsOne()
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
        if (saved.history_at != null) {
            historyQueries.upsert(itemId, Date(saved.history_at), saved.history_duration)
        }
        catalogPersonalStateQueries.forget("", "", parent.source_id, editionHash, itemHash)
    }

    override suspend fun updateChapter(chapterUpdate: ChapterUpdate) {
        partialUpdate(chapterUpdate)
    }

    override suspend fun updateAllChapters(chapterUpdates: List<ChapterUpdate>) {
        partialUpdate(*chapterUpdates.toTypedArray())
    }

    private suspend fun partialUpdate(vararg chapterUpdates: ChapterUpdate) {
        handler.await(inTransaction = true) {
            val personal = chapterUpdates.groupBy { it.id }.mapValues { (_, updates) ->
                buildSet {
                    updates.forEach { update ->
                        if (update.read != null) add(Field.COMPLETION)
                        if (update.bookmark != null) add(Field.BOOKMARK)
                        if (update.lastPageRead != null) add(Field.POSITION)
                    }
                }
            }
            val affected = recordLegacyMigrationIntents(personal)
            updateChapters(chapterUpdates.toList())
            reconcileLegacyMigrationContinuity(affected)
        }
    }

    private fun Database.updateChapters(chapterUpdates: List<ChapterUpdate>) {
        chapterUpdates.forEach { chapterUpdate ->
            chapterQueries.update(
                mangaId = chapterUpdate.mangaId,
                url = chapterUpdate.url,
                name = chapterUpdate.name,
                scanlator = chapterUpdate.scanlator,
                read = chapterUpdate.read,
                bookmark = chapterUpdate.bookmark,
                lastPageRead = chapterUpdate.lastPageRead,
                chapterNumber = chapterUpdate.chapterNumber,
                sourceOrder = chapterUpdate.sourceOrder,
                dateFetch = chapterUpdate.dateFetch,
                dateUpload = chapterUpdate.dateUpload,
                chapterId = chapterUpdate.id,
                version = chapterUpdate.version,
                isSyncing = 0,
                memo = chapterUpdate.memo?.let(MemoColumnAdapter::encode),
            )
        }
    }

    override suspend fun removeChaptersWithIds(chapterIds: List<Long>) {
        handler.await { chapterQueries.removeChaptersWithIds(chapterIds) }
    }

    override suspend fun getChapterByMangaId(mangaId: Long, applyScanlatorFilter: Boolean): List<Chapter> {
        return handler.awaitList {
            chapterQueries.getChaptersByMangaId(mangaId, applyScanlatorFilter.toLong(), ::mapChapter)
        }
    }

    override suspend fun getScanlatorsByMangaId(mangaId: Long): List<String> {
        return handler.awaitList {
            chapterQueries.getScanlatorsByMangaId(mangaId) { it.orEmpty() }
        }
    }

    override fun getScanlatorsByMangaIdAsFlow(mangaId: Long): Flow<List<String>> {
        return handler.subscribeToList {
            chapterQueries.getScanlatorsByMangaId(mangaId) { it.orEmpty() }
        }
    }

    override suspend fun getBookmarkedChaptersByMangaId(mangaId: Long): List<Chapter> {
        return handler.awaitList {
            chapterQueries.getBookmarkedChaptersByMangaId(
                mangaId,
                ::mapChapter,
            )
        }
    }

    override suspend fun getChapterById(id: Long): Chapter? {
        return handler.awaitOneOrNull { chapterQueries.getChapterById(id, ::mapChapter) }
    }

    override suspend fun getChapterByMangaIdAsFlow(mangaId: Long, applyScanlatorFilter: Boolean): Flow<List<Chapter>> {
        return handler.subscribeToList {
            chapterQueries.getChaptersByMangaId(mangaId, applyScanlatorFilter.toLong(), ::mapChapter)
        }
    }

    override suspend fun getChapterByUrlAndMangaId(url: String, mangaId: Long): Chapter? {
        return handler.awaitOneOrNull {
            chapterQueries.getChapterByUrlAndMangaId(
                url,
                mangaId,
                ::mapChapter,
            )
        }
    }

    private fun mapChapter(
        id: Long,
        mangaId: Long,
        url: String,
        name: String,
        scanlator: String?,
        read: Boolean,
        bookmark: Boolean,
        lastPageRead: Long,
        chapterNumber: Double,
        sourceOrder: Long,
        dateFetch: Long,
        dateUpload: Long,
        lastModifiedAt: Long,
        version: Long,
        @Suppress("UNUSED_PARAMETER")
        isSyncing: Long,
        memo: JsonObject,
    ): Chapter = Chapter(
        id = id,
        mangaId = mangaId,
        read = read,
        bookmark = bookmark,
        lastPageRead = lastPageRead,
        dateFetch = dateFetch,
        sourceOrder = sourceOrder,
        url = url,
        name = name,
        dateUpload = dateUpload,
        chapterNumber = chapterNumber,
        scanlator = scanlator,
        lastModifiedAt = lastModifiedAt,
        version = version,
        memo = memo,
    )
}
