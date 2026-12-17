package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SecondaryContentIdentity
import eu.kanade.tachiyomi.animesource.model.FetchType
import tachiyomi.mi.data.AnimeDatabase

fun AnimeDatabase.catalogEditionIdentity(id: Long, source: Long, url: String): SecondaryContentIdentity =
    SecondaryContentIdentity(
        id,
        source,
        url,
        editionGeneration = checkNotNull(syncIncorporationQueries.generation("edition", id).executeAsOneOrNull()),
        editionBindings = syncQueries.getBindingSnapshotsForLocal("edition", id).map { it.toString() }.toSet(),
    )

fun AnimeDatabase.catalogItemIdentities(edition: SecondaryContentIdentity): List<SecondaryContentIdentity> =
    syncSecondaryQueries.childSetProofRows(listOf(edition.editionId)).executeAsList()
        .groupBy { it.item_id }.map { (_, rows) ->
            val item = rows.first()
            edition.copy(
                itemId = item.item_id,
                itemUrl = item.item_url,
                itemGeneration = checkNotNull(item.row_generation),
                itemBindings = rows.mapNotNull { row ->
                    row.binding_collection?.let {
                        SyncBindingSnapshot(
                            collectionId = it,
                            dataEpoch = checkNotNull(row.binding_epoch),
                            entityKind = "item",
                            stableId = checkNotNull(row.binding_id),
                            localId = row.item_id,
                            sourceId = row.binding_source,
                            parentStableId = row.binding_parent,
                            urlFingerprint = checkNotNull(row.binding_url),
                        ).toString()
                    }
                }.toSet(),
            )
        }

fun AnimeDatabase.catalogEligibility(
    titleId: Long,
    parentId: Long?,
    favorite: Boolean,
    dateAdded: Long,
): CatalogLibraryEligibility = CatalogLibraryEligibility(
    favorite,
    dateAdded,
    parentId,
    parentId?.takeUnless { favorite }?.let { id ->
        val parent = checkNotNull(animeQueries.getAnimeById(id).executeAsOneOrNull())
        catalogEditionIdentity(id, parent.source_id, parent.remote_url)
    },
    catalogCategories(if (favorite) titleId else parentId ?: titleId),
)

private fun AnimeDatabase.catalogCategories(titleId: Long): Map<Long, String> {
    val rows = categoryQueries.getCategoriesByAnimeId(titleId).executeAsList()
    return rows.map { it.id }.ifEmpty { listOf(0L) }.associateWith(::secondaryCategoryLifetime)
}

fun AnimeDatabase.validateCatalogRefreshEdition(observation: CatalogRefreshObservation) {
    validateSecondaryPhysicalObservation(listOf(observation.edition), checkLegacyIdentity = false)
    val eligibility = observation.libraryEligibility ?: return
    val title = checkNotNull(animeQueries.getAnimeById(observation.edition.editionId).executeAsOneOrNull())
    check(title.favorite == eligibility.favorite && title.date_added == eligibility.dateAdded)
    check(title.parent_id == eligibility.parentId)
    eligibility.parent?.let {
        validateSecondaryPhysicalObservation(listOf(it), checkLegacyIdentity = false)
        val parent = checkNotNull(animeQueries.getAnimeById(it.editionId).executeAsOneOrNull())
        check(parent.favorite && parent.remote_fetch_type == FetchType.Seasons)
    }
    check(title.remote_fetch_type == FetchType.Episodes)
    check(catalogCategories(eligibility.parent?.editionId ?: title.id) == eligibility.categories)
}
