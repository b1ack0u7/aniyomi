package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import tachiyomi.data.Database
import tachiyomi.mi.data.AnimeDatabase

internal fun Database.catalogAdmissionRows(scope: SyncScope, identity: SecondaryContentIdentity): CatalogAdmissionRows {
    val q = syncIncorporationQueries
    val (collection, epoch, writer) = scope
    require(q.latestJobStatus(collection, epoch, writer).executeAsOneOrNull() == LocalIncorporationStatus.COMPLETE.name)
    val row = requireNotNull(mangaQueries.getMangaById(identity.editionId).executeAsOneOrNull())
    require(row.source_id == identity.sourceId && row.remote_url == identity.url)
    val key = EditionKey(collection, Stack.MANGA, row.source_id, row.remote_url)
    val old = syncQueries.getBindingSnapshotsForLocal("edition", row.id).singleOrNull()
    if (old == null) {
        require(q.titles().executeAsList().none { it.id == row.id }) { "Title has personal state to review" }
    } else {
        require(old.collectionId == collection && old.dataEpoch == epoch && old.stableId == key.id)
        require(old.sourceId == key.sourceId && old.urlFingerprint == ItemKey(key.id, key.url).urlHash)
    }
    val child = if (identity.itemId == -1L) {
        null
    } else {
        val local = q.items(row.id).executeAsList().single { it.id == identity.itemId }
        require(local.remote_url == identity.itemUrl)
        require(!local.user_read && !local.user_bookmark && local.user_last_page_read == 0L)
        require(local.last_read?.time?.let { it > 0L } != true) { "Chapter has history to review" }
        require(syncQueries.getBindingSnapshotsForLocal("item", local.id).isEmpty())
        DeclareItem(ItemKey(key.id, local.remote_url), local.remote_name)
    }
    val editionGeneration = q.generation("edition", row.id).executeAsOne()
    val itemGeneration = child?.let { q.generation("item", identity.itemId).executeAsOne() }
    return admissionRows(
        identity,
        DeclareEdition(key, row.remote_title, sourceQueries.findOne(row.source_id).executeAsOneOrNull()?.name ?: ""),
        child,
        editionGeneration,
        itemGeneration,
        old != null,
    )
}

internal fun AnimeDatabase.catalogAdmissionRows(
    scope: SyncScope,
    identity: SecondaryContentIdentity,
): CatalogAdmissionRows {
    val q = syncIncorporationQueries
    val (collection, epoch, writer) = scope
    require(q.latestJobStatus(collection, epoch, writer).executeAsOneOrNull() == LocalIncorporationStatus.COMPLETE.name)
    val row = requireNotNull(animeQueries.getAnimeById(identity.editionId).executeAsOneOrNull())
    require(row.source_id == identity.sourceId && row.remote_url == identity.url)
    val key = EditionKey(collection, Stack.ANIME, row.source_id, row.remote_url)
    val old = syncQueries.getBindingSnapshotsForLocal("edition", row.id).singleOrNull()
    if (old == null) {
        val hasPersonalState = row.favorite ||
            q.memberships(row.id).executeAsList().isNotEmpty() ||
            q.items(row.id).executeAsList().any {
                it.user_seen ||
                    it.user_bookmark ||
                    it.user_fillermark ||
                    it.user_last_second_seen > 0L ||
                    (it.last_seen?.time ?: 0L) > 0L
            } ||
            sync_seasonQueries.getManagedSeasonLocalIds(listOf(row.id)).executeAsList().isNotEmpty()
        require(!hasPersonalState) { "Title has personal state to review" }
    } else {
        require(old.collectionId == collection && old.dataEpoch == epoch && old.stableId == key.id)
        require(old.sourceId == key.sourceId && old.urlFingerprint == ItemKey(key.id, key.url).urlHash)
    }
    val child = if (identity.itemId == -1L) {
        null
    } else {
        val local = q.items(row.id).executeAsList().single { it.id == identity.itemId }
        require(local.remote_url == identity.itemUrl)
        require(!local.user_seen && !local.user_bookmark && !local.user_fillermark && local.user_last_second_seen == 0L)
        require(local.last_seen?.time?.let { it > 0L } != true) { "Episode has history to review" }
        require(syncQueries.getBindingSnapshotsForLocal("item", local.id).isEmpty())
        DeclareItem(ItemKey(key.id, local.remote_url), local.remote_name)
    }
    val editionGeneration = q.generation("edition", row.id).executeAsOne()
    val itemGeneration = child?.let { q.generation("item", identity.itemId).executeAsOne() }
    return admissionRows(
        identity,
        DeclareEdition(key, row.remote_title, sourceQueries.findOne(row.source_id).executeAsOneOrNull()?.name ?: ""),
        child,
        editionGeneration,
        itemGeneration,
        old != null,
    )
}

private fun admissionRows(
    identity: SecondaryContentIdentity,
    edition: DeclareEdition,
    item: DeclareItem?,
    editionGeneration: Long,
    itemGeneration: Long?,
    bound: Boolean,
): CatalogAdmissionRows {
    require(identity.editionGeneration?.let { it == editionGeneration } != false)
    require(identity.itemGeneration?.let { it == itemGeneration } != false)
    return CatalogAdmissionRows(edition, item, editionGeneration, itemGeneration, bound)
}
