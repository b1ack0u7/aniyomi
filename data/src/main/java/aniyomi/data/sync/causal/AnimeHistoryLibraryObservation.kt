package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import tachiyomi.domain.category.model.Category
import tachiyomi.mi.data.AnimeDatabase

fun AnimeDatabase.validateHistoryLibraryObservation(mutation: SecondaryContentMutation) {
    mutation.observedNotificationSelection?.let { selected ->
        require(selected.isNotEmpty() && mutation.identity in selected && selected.all { it.itemId != -1L })
        validateSecondaryPhysicalObservation(selected)
    }
    val expected = mutation.observedCategoryLifetimes ?: return
    val identity = mutation.identity
    require(identity.itemId == -1L && identity.editionGeneration != null && identity.editionBindings != null)
    val parent = requireNotNull(animeQueries.getAnimeById(identity.editionId).executeAsOneOrNull())
    require(parent.source_id == identity.sourceId && parent.remote_url == identity.url)
    require(
        syncIncorporationQueries.generation("edition", identity.editionId).executeAsOneOrNull() ==
            identity.editionGeneration,
    )
    require(
        syncQueries.getBindingSnapshotsForLocal("edition", identity.editionId)
            .map { it.toString() }.toSet() == identity.editionBindings,
    )
    val rows = categoryQueries.getCategories().executeAsList()
    val lifetimes = secondaryCategoryLifetimes()
    require(lifetimes == expected) { "Observed history categories changed" }
    val values = rows.filter { it.id != 0L }.map { Category(it.id, it.name, it.order, it.flags, it.hidden == 1L) }
    require(values == requireNotNull(mutation.observedCategories).map { it.copy(referenceIdentity = null) }) {
        "Displayed history categories changed"
    }
}

fun AnimeDatabase.validateSecondaryPhysicalObservation(
    selected: List<SecondaryContentIdentity>,
    checkLegacyIdentity: Boolean = true,
) {
    require(selected.isNotEmpty())
    selected.forEach { identity ->
        require(identity.editionGeneration != null && identity.editionBindings != null)
        val parent = requireNotNull(animeQueries.getAnimeById(identity.editionId).executeAsOneOrNull())
        require(parent.source_id == identity.sourceId && parent.remote_url == identity.url)
        require(
            syncIncorporationQueries.generation("edition", identity.editionId).executeAsOneOrNull() ==
                identity.editionGeneration,
        )
        require(
            syncQueries.getBindingSnapshotsForLocal("edition", identity.editionId)
                .map { it.toString() }.toSet() == identity.editionBindings,
        )
        if (identity.itemId == -1L) {
            require(identity.itemUrl == null && identity.itemGeneration == null && identity.itemBindings == null)
        } else {
            require(identity.itemUrl != null && identity.itemGeneration != null && identity.itemBindings != null)
            val child = requireNotNull(episodeQueries.getEpisodeById(identity.itemId).executeAsOneOrNull())
            require(child.anime_id == identity.editionId && child.remote_url == identity.itemUrl)
            require(
                syncIncorporationQueries.generation("item", identity.itemId).executeAsOneOrNull() ==
                    identity.itemGeneration,
            )
            require(
                syncQueries.getBindingSnapshotsForLocal("item", identity.itemId)
                    .map { it.toString() }.toSet() == identity.itemBindings,
            )
        }
        if (checkLegacyIdentity && requireNotNull(identity.editionBindings).isEmpty()) {
            require(
                syncQueries.legacyHistoryIdentityBlocked(
                    identity.sourceId,
                    ItemKey("fingerprint", identity.url).urlHash,
                ).executeAsOne() == 0L,
            )
        }
    }
}

fun AnimeDatabase.secondaryCategoryLifetimes(): Map<Long, String> =
    categoryQueries.getCategories().executeAsList().associate { it.id to secondaryCategoryLifetime(it.id) }

fun AnimeDatabase.secondaryCategoryLifetime(categoryId: Long): String {
    val generation = requireNotNull(
        syncIncorporationQueries.generation("category", categoryId).executeAsOneOrNull(),
    )
    val owners = syncOrganizationQueries.getCategoryOwners(categoryId).executeAsList().map {
        listOf(it.collection_id, it.data_epoch, it.stable_id).joinToString("") { field ->
            "${field.length}:$field"
        }
    }.sorted()
    val reference = syncCategoryReferencesQueries.categoryReferenceIdentity(categoryId)
        .executeAsOneOrNull()?.identity.orEmpty()
    return "$generation:${reference.length}:$reference" + owners.joinToString("") { "${it.length}:$it" }
}
