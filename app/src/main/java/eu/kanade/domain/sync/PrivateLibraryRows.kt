package eu.kanade.domain.sync

import aniyomi.data.sync.causal.getBindingSnapshotsForLocal
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import eu.kanade.tachiyomi.animesource.model.FetchType
import tachiyomi.data.entries.anime.AnimeMapper
import tachiyomi.data.entries.manga.MangaMapper
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.library.manga.LibraryManga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Reloads public rows omitted by the favorite-only library query; never restores a cached public base. */
internal object PrivateLibraryRows {
    suspend fun manga(identities: List<SecondaryContentIdentity>): List<LibraryManga> {
        if (identities.isEmpty()) return emptyList()
        return Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
            identities.mapNotNull { identity ->
                val parent = mangaQueries.getMangaById(identity.editionId, MangaMapper::mapManga).executeAsOneOrNull()
                    ?: return@mapNotNull null
                if (parent.source != identity.sourceId ||
                    parent.url != identity.url ||
                    syncIncorporationQueries.generation("edition", parent.id).executeAsOneOrNull() !=
                    identity.editionGeneration ||
                    syncQueries.getBindingSnapshotsForLocal("edition", parent.id)
                        .map { it.toString() }.toSet() !=
                    identity.editionBindings
                ) {
                    return@mapNotNull null
                }
                val children = chapterQueries.getChaptersByMangaId(parent.id, 1L).executeAsList()
                val childIds = children.map { it.id }.toSet()
                LibraryManga(
                    manga = parent,
                    categories = categoryQueries.getCategoriesByMangaId(parent.id).executeAsList()
                        .sortedWith(compareBy({ it.order }, { it.id }))
                        .map { it.id }.ifEmpty { listOf(0L) },
                    totalChapters = children.size.toLong(),
                    readCount = children.count { it.user_read }.toLong(),
                    bookmarkCount = children.count { it.user_bookmark }.toLong(),
                    latestUpload = children.maxOfOrNull { it.remote_date_upload } ?: 0,
                    chapterFetchedAt = children.maxOfOrNull { it.state_date_fetch } ?: 0,
                    lastRead = historyQueries.getHistoryByMangaId(parent.id).executeAsList()
                        .filter { it.chapter_id in childIds }.maxOfOrNull { it.last_read?.time ?: 0 } ?: 0,
                )
            }
        }
    }

    suspend fun anime(identities: List<SecondaryContentIdentity>): List<LibraryAnime> {
        if (identities.isEmpty()) return emptyList()
        return Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
            identities.mapNotNull { identity ->
                val parent = animeQueries.getAnimeById(identity.editionId, AnimeMapper::mapAnime).executeAsOneOrNull()
                    ?: return@mapNotNull null
                if (parent.source != identity.sourceId ||
                    parent.url != identity.url ||
                    syncIncorporationQueries.generation("edition", parent.id).executeAsOneOrNull() !=
                    identity.editionGeneration ||
                    syncQueries.getBindingSnapshotsForLocal("edition", parent.id)
                        .map { it.toString() }.toSet() !=
                    identity.editionBindings
                ) {
                    return@mapNotNull null
                }
                val seasons = if (parent.fetchType == FetchType.Seasons) {
                    animeQueries.getChildrenByParentId(parent.id).executeAsList()
                } else {
                    null
                }
                val episodeParents = seasons?.map { it.id } ?: listOf(parent.id)
                val children = episodeParents.chunked(900).flatMap {
                    episodeQueries.getEpisodesByAnimeIds(it).executeAsList()
                }
                val byParent = children.groupBy { it.anime_id }
                LibraryAnime(
                    anime = parent,
                    categories = categoryQueries.getCategoriesByAnimeId(parent.id).executeAsList()
                        .sortedWith(compareBy({ it.order }, { it.id }))
                        .map { it.id }.ifEmpty { listOf(0L) },
                    totalCount = (seasons?.size ?: children.size).toLong(),
                    seenCount = if (seasons == null) {
                        children.count { it.user_seen }.toLong()
                    } else {
                        seasons.count {
                            it.remote_fetch_type == FetchType.Episodes &&
                                byParent[it.id].orEmpty().all { item -> item.user_seen }
                        }.toLong()
                    },
                    bookmarkCount = children.count { it.user_bookmark }.toLong(),
                    fillermarkCount = children.count { it.user_fillermark }.toLong(),
                    latestUpload = children.maxOfOrNull { it.remote_date_upload } ?: 0,
                    episodeFetchedAt = children.maxOfOrNull { it.state_date_fetch } ?: 0,
                    lastSeen = episodeParents.maxOfOrNull { id ->
                        anime_historyQueries.getHistoryByAnimeId(id).executeAsList()
                            .maxOfOrNull { it.last_seen?.time ?: 0 } ?: 0
                    } ?: 0,
                )
            }
        }
    }
}
