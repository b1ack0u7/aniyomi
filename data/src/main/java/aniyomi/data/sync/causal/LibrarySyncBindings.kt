package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import tachiyomi.data.Database
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.mi.data.AnimeDatabase

data class LibrarySyncBinding(val edition: EditionKey, val item: ItemKey?)

private data class ParentIdentityRow(val id: Long, val sourceId: Long, val remoteUrl: String)
private data class ItemIdentityRow(val id: Long, val parentId: Long, val remoteUrl: String)
private data class SyncBindingRow(
    val collectionId: String,
    val dataEpoch: String,
    val stableId: String,
    val localId: Long?,
    val sourceId: Long?,
    val parentStableId: String?,
    val urlFingerprint: String,
)

private interface BindingDbSession {
    fun edition(id: Long): ParentIdentityRow?
    fun item(id: Long): ItemIdentityRow?
    fun bindingsForLocal(kind: String, localId: Long): List<SyncBindingRow>
    fun legacyHistoryIdentityBlocked(sourceId: Long, urlHash: String): Long
    fun latestJobStatus(collection: String, epoch: String, writer: String): String?
    fun hasForeignContentOwners(collection: String, epoch: String): Boolean
    fun hasForeignCategoryOwners(collection: String, epoch: String): Boolean
    fun bindingParents(ids: List<Long>): List<ParentIdentityRow>
    fun bindingItems(ids: List<Long>): List<ItemIdentityRow>
    fun rowBindings(kind: String, ids: List<Long>): List<SyncBindingRow>
}

private class MangaBindingSession(private val db: Database) : BindingDbSession {
    override fun edition(id: Long) = db.mangaQueries.getMangaById(id).executeAsOneOrNull()?.let {
        ParentIdentityRow(it.id, it.source_id, it.remote_url)
    }
    override fun item(id: Long) = db.chapterQueries.getChapterById(id).executeAsOneOrNull()?.let {
        ItemIdentityRow(it.id, it.manga_id, it.remote_url)
    }
    override fun bindingsForLocal(kind: String, localId: Long) =
        db.syncQueries.getBindingSnapshotsForLocal(kind, localId).map {
            SyncBindingRow(
                it.collectionId,
                it.dataEpoch,
                it.stableId,
                it.localId,
                it.sourceId,
                it.parentStableId,
                it.urlFingerprint,
            )
        }
    override fun legacyHistoryIdentityBlocked(sourceId: Long, urlHash: String) =
        db.syncQueries.legacyHistoryIdentityBlocked(sourceId, urlHash).executeAsOne()
    override fun latestJobStatus(collection: String, epoch: String, writer: String) =
        db.syncIncorporationQueries.latestJobStatus(collection, epoch, writer).executeAsOneOrNull()
    override fun hasForeignContentOwners(collection: String, epoch: String) =
        db.syncIncorporationQueries.foreignContentOwners(collection, epoch).executeAsList().isNotEmpty()
    override fun hasForeignCategoryOwners(collection: String, epoch: String) =
        db.syncIncorporationQueries.foreignCategoryOwners(collection, epoch).executeAsList().isNotEmpty()
    override fun bindingParents(ids: List<Long>) =
        db.syncSecondaryQueries.bindingParents(ids).executeAsList().map {
            ParentIdentityRow(it.id, it.source_id, it.remote_url)
        }
    override fun bindingItems(ids: List<Long>) =
        db.syncSecondaryQueries.bindingItems(ids).executeAsList().map {
            ItemIdentityRow(it.id, it.parent_id, it.remote_url)
        }
    override fun rowBindings(kind: String, ids: List<Long>) =
        db.syncSecondaryQueries.rowBindingSnapshots(kind, ids).map {
            SyncBindingRow(
                it.collectionId,
                it.dataEpoch,
                it.stableId,
                it.localId,
                it.sourceId,
                it.parentStableId,
                it.urlFingerprint,
            )
        }
}

private class AnimeBindingSession(private val db: AnimeDatabase) : BindingDbSession {
    override fun edition(id: Long) = db.animeQueries.getAnimeById(id).executeAsOneOrNull()?.let {
        ParentIdentityRow(it.id, it.source_id, it.remote_url)
    }
    override fun item(id: Long) = db.episodeQueries.getEpisodeById(id).executeAsOneOrNull()?.let {
        ItemIdentityRow(it.id, it.anime_id, it.remote_url)
    }
    override fun bindingsForLocal(kind: String, localId: Long) =
        db.syncQueries.getBindingSnapshotsForLocal(kind, localId).map {
            SyncBindingRow(
                it.collectionId,
                it.dataEpoch,
                it.stableId,
                it.localId,
                it.sourceId,
                it.parentStableId,
                it.urlFingerprint,
            )
        }
    override fun legacyHistoryIdentityBlocked(sourceId: Long, urlHash: String) =
        db.syncQueries.legacyHistoryIdentityBlocked(sourceId, urlHash).executeAsOne()
    override fun latestJobStatus(collection: String, epoch: String, writer: String) =
        db.syncIncorporationQueries.latestJobStatus(collection, epoch, writer).executeAsOneOrNull()
    override fun hasForeignContentOwners(collection: String, epoch: String) =
        db.syncIncorporationQueries.foreignContentOwners(collection, epoch).executeAsList().isNotEmpty()
    override fun hasForeignCategoryOwners(collection: String, epoch: String) =
        db.syncIncorporationQueries.foreignCategoryOwners(collection, epoch).executeAsList().isNotEmpty()
    override fun bindingParents(ids: List<Long>) =
        db.syncSecondaryQueries.bindingParents(ids).executeAsList().map {
            ParentIdentityRow(it.id, it.source_id, it.remote_url)
        }
    override fun bindingItems(ids: List<Long>) =
        db.syncSecondaryQueries.bindingItems(ids).executeAsList().map {
            ItemIdentityRow(it.id, it.parent_id, it.remote_url)
        }
    override fun rowBindings(kind: String, ids: List<Long>) =
        db.syncSecondaryQueries.rowBindingSnapshots(kind, ids).map {
            SyncBindingRow(
                it.collectionId,
                it.dataEpoch,
                it.stableId,
                it.localId,
                it.sourceId,
                it.parentStableId,
                it.urlFingerprint,
            )
        }
}

class LibrarySyncBindings(
    private val manga: MangaDatabaseHandler,
    private val anime: AnimeDatabaseHandler,
) {
    private suspend fun <T> withDb(stack: Stack, block: (BindingDbSession) -> T): T = when (stack) {
        Stack.MANGA -> manga.await(inTransaction = true) { block(MangaBindingSession(this)) }
        Stack.ANIME -> anime.await(inTransaction = true) { block(AnimeBindingSession(this)) }
    }

    suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long): Boolean = withDb(stack) { db ->
        val row = db.edition(editionId) ?: return@withDb false
        if (row.sourceId != 0L ||
            db.bindingsForLocal("edition", editionId).isNotEmpty() ||
            db.legacyHistoryIdentityBlocked(0, ItemKey("fingerprint", row.remoteUrl).urlHash) != 0L
        ) {
            return@withDb false
        }
        if (itemId == -1L) return@withDb true
        val child = db.item(itemId) ?: return@withDb false
        child.parentId == editionId && db.bindingsForLocal("item", itemId).isEmpty()
    }

    suspend fun hasApprovedIncorporation(stack: Stack, scope: SyncScope): Boolean {
        val (collection, epoch, writer) = scope
        val status = when (stack) {
            Stack.MANGA -> manga.awaitOneOrNull { syncIncorporationQueries.latestJobStatus(collection, epoch, writer) }
            Stack.ANIME -> anime.awaitOneOrNull { syncIncorporationQueries.latestJobStatus(collection, epoch, writer) }
        }
        return status == LocalIncorporationStatus.COMPLETE.name
    }

    suspend fun hasForeignProjection(stack: Stack, scope: SyncScope): Boolean = withDb(stack) { db ->
        db.hasForeignContentOwners(scope.collectionId, scope.dataEpoch) ||
            db.hasForeignCategoryOwners(scope.collectionId, scope.dataEpoch)
    }

    suspend fun findAll(
        stack: Stack,
        scope: SyncScope,
        identities: List<SecondaryContentIdentity>,
    ): List<LibrarySyncBinding?> {
        if (identities.isEmpty()) return emptyList()
        return withDb(stack) { db ->
            val parentIds = identities.map { it.editionId }.distinct()
            val itemIds = identities.map { it.itemId }.filter { it != -1L }.distinct()
            val parents = parentIds.chunked(900).flatMap(db::bindingParents).associateBy { it.id }
            val items = itemIds.chunked(900).flatMap(db::bindingItems).associateBy { it.id }
            val parentBindings = parentIds.chunked(900).flatMap { db.rowBindings("edition", it) }
                .groupBy { it.localId }
            val itemBindings = itemIds.chunked(900).flatMap { db.rowBindings("item", it) }
                .groupBy { it.localId }
            identities.map select@{ identity ->
                val row = parents[identity.editionId] ?: return@select null
                val edition = EditionKey(scope.collectionId, stack, row.sourceId, row.remoteUrl)
                val candidates = parentBindings[identity.editionId].orEmpty()
                check(candidates.size <= 1) { "Ambiguous edition binding" }
                val parent = candidates.singleOrNull() ?: return@select null
                if (parent.collectionId != scope.collectionId ||
                    parent.dataEpoch != scope.dataEpoch ||
                    parent.stableId != edition.id ||
                    parent.sourceId != edition.sourceId ||
                    parent.urlFingerprint != ItemKey(edition.id, edition.url).urlHash
                ) {
                    return@select null
                }
                if (identity.itemId == -1L) return@select LibrarySyncBinding(edition, null)
                val child = items[identity.itemId] ?: return@select null
                if (child.parentId != identity.editionId) return@select null
                val item = ItemKey(edition.id, child.remoteUrl)
                val childCandidates = itemBindings[identity.itemId].orEmpty()
                check(childCandidates.size <= 1) { "Ambiguous item binding" }
                val bound = childCandidates.singleOrNull() ?: return@select null
                if (bound.collectionId != scope.collectionId ||
                    bound.dataEpoch != scope.dataEpoch ||
                    bound.stableId != item.id ||
                    bound.parentStableId != edition.id ||
                    bound.urlFingerprint != item.urlHash
                ) {
                    return@select null
                }
                LibrarySyncBinding(edition, item)
            }
        }
    }

    suspend fun find(stack: Stack, scope: SyncScope, editionId: Long, itemId: Long): LibrarySyncBinding? =
        withDb(stack) { db ->
            val row = db.edition(editionId) ?: return@withDb null
            val edition = EditionKey(scope.collectionId, stack, row.sourceId, row.remoteUrl)
            val parent = db.bindingsForLocal("edition", editionId).singleOrNull() ?: return@withDb null
            if (parent.collectionId != scope.collectionId ||
                parent.dataEpoch != scope.dataEpoch ||
                parent.stableId != edition.id ||
                parent.sourceId != edition.sourceId ||
                parent.urlFingerprint != ItemKey(edition.id, edition.url).urlHash
            ) {
                return@withDb null
            }
            if (itemId == -1L) return@withDb LibrarySyncBinding(edition, null)
            val child = db.item(itemId) ?: return@withDb null
            if (child.parentId != editionId) return@withDb null
            val item = ItemKey(edition.id, child.remoteUrl)
            val bound = db.bindingsForLocal("item", itemId).singleOrNull() ?: return@withDb null
            if (bound.collectionId != scope.collectionId ||
                bound.dataEpoch != scope.dataEpoch ||
                bound.stableId != item.id ||
                bound.parentStableId != edition.id ||
                bound.urlFingerprint != item.urlHash
            ) {
                return@withDb null
            }
            LibrarySyncBinding(edition, item)
        }
}
