package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SecondaryContentIdentity
import tachiyomi.data.Database

fun Database.catalogEditionIdentity(id: Long, source: Long, url: String): SecondaryContentIdentity =
    SecondaryContentIdentity(
        id,
        source,
        url,
        editionGeneration = checkNotNull(syncIncorporationQueries.generation("edition", id).executeAsOneOrNull()),
        editionBindings = syncQueries.getBindingSnapshotsForLocal("edition", id).map { it.toString() }.toSet(),
    )

fun Database.catalogItemIdentities(edition: SecondaryContentIdentity): List<SecondaryContentIdentity> =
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

fun Database.catalogEligibility(
    titleId: Long,
    favorite: Boolean,
    dateAdded: Long,
): CatalogLibraryEligibility = CatalogLibraryEligibility(
    favorite,
    dateAdded,
    null,
    null,
    catalogCategories(titleId),
)

private fun Database.catalogCategories(titleId: Long): Map<Long, String> {
    val rows = categoryQueries.getCategoriesByMangaId(titleId).executeAsList()
    return rows.map { it.id }.ifEmpty { listOf(0L) }.associateWith(::secondaryCategoryLifetime)
}

fun Database.validateCatalogRefreshEdition(observation: CatalogRefreshObservation) {
    validateSecondaryPhysicalObservation(listOf(observation.edition), checkLegacyIdentity = false)
    val eligibility = observation.libraryEligibility ?: return
    val title = checkNotNull(mangaQueries.getMangaById(observation.edition.editionId).executeAsOneOrNull())
    check(title.favorite == eligibility.favorite && title.date_added == eligibility.dateAdded)
    check(eligibility.parent == null)
    check(catalogCategories(eligibility.parent?.editionId ?: title.id) == eligibility.categories)
}
