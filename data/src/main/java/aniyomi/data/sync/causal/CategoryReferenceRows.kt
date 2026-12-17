package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.AssociationMember
import tachiyomi.data.Database
import tachiyomi.mi.data.AnimeDatabase

internal fun Database.categoryDeletionSnapshot(localId: Long): AssociationCategory? {
    val row = syncOrganizationQueries.getCategoryRow(localId).executeAsOneOrNull() ?: return null
    val members = syncOrganizationQueries.categoryMembers(localId).executeAsList().map { id ->
        val title = requireNotNull(mangaQueries.getMangaById(id).executeAsOneOrNull())
        AssociationMember(id, title.source_id, title.remote_url, title.remote_title)
    }.toSet()
    return AssociationCategory(
        row.id,
        row.name,
        row.sort,
        row.flags,
        row.hidden != 0L,
        members,
        syncCategoryReferencesQueries.categoryReferenceIdentity(localId).executeAsOne().identity,
    )
}

internal fun AnimeDatabase.categoryDeletionSnapshot(localId: Long): AssociationCategory? {
    val row = syncOrganizationQueries.getCategoryRow(localId).executeAsOneOrNull() ?: return null
    val members = syncOrganizationQueries.categoryMembers(localId).executeAsList().map { id ->
        val title = requireNotNull(animeQueries.getAnimeById(id).executeAsOneOrNull())
        AssociationMember(id, title.source_id, title.remote_url, title.remote_title)
    }.toSet()
    return AssociationCategory(
        row.id,
        row.name,
        row.sort,
        row.flags,
        row.hidden != 0L,
        members,
        syncCategoryReferencesQueries.categoryReferenceIdentity(localId).executeAsOne().identity,
    )
}
