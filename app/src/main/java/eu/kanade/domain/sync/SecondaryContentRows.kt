package eu.kanade.domain.sync

import aniyomi.data.sync.causal.SyncBindingSnapshot
import aniyomi.data.sync.causal.getBindingSnapshotsForLocal
import aniyomi.data.sync.causal.rowBindingSnapshots
import aniyomi.data.sync.causal.secondaryCategoryLifetimes
import aniyomi.data.sync.causal.validateHistoryLibraryObservation
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.Stack
import tachiyomi.data.entries.anime.AnimeMapper
import tachiyomi.data.entries.manga.MangaMapper
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Physical lifetimes distinguish a replacement row even when its source and URLs are identical. */
object SecondaryContentRows {
    suspend fun missingMangaFavorites(identities: List<SecondaryContentIdentity>) = PrivateLibraryRows.manga(identities)
    suspend fun missingAnimeFavorites(identities: List<SecondaryContentIdentity>) = PrivateLibraryRows.anime(identities)

    suspend fun observeMangaDuplicate(candidate: tachiyomi.domain.entries.manga.model.Manga) =
        Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
            val current = mangaQueries.getMangaById(candidate.id, MangaMapper::mapManga).executeAsOneOrNull()
                ?.takeIf { it.source == candidate.source && it.url == candidate.url && it.favorite }
                ?: return@await null
            val identity = SecondaryContentIdentity(
                current.id,
                current.source,
                current.url,
                editionGeneration = requireNotNull(
                    syncIncorporationQueries.generation("edition", current.id).executeAsOneOrNull(),
                ),
                editionBindings = syncQueries.getBindingSnapshotsForLocal("edition", current.id)
                    .map { it.toString() }.toSet(),
            )
            current to identity
        }

    suspend fun observeAnimeDuplicate(candidate: tachiyomi.domain.entries.anime.model.Anime) =
        Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
            val current = animeQueries.getAnimeById(candidate.id, AnimeMapper::mapAnime).executeAsOneOrNull()
                ?.takeIf { it.source == candidate.source && it.url == candidate.url && it.favorite }
                ?: return@await null
            val identity = SecondaryContentIdentity(
                current.id,
                current.source,
                current.url,
                editionGeneration = requireNotNull(
                    syncIncorporationQueries.generation("edition", current.id).executeAsOneOrNull(),
                ),
                editionBindings = syncQueries.getBindingSnapshotsForLocal("edition", current.id)
                    .map { it.toString() }.toSet(),
            )
            current to identity
        }

    suspend fun identity(
        stack: Stack,
        parentId: Long,
        sourceId: Long,
        url: String,
        itemId: Long = -1L,
        itemUrl: String? = null,
    ): SecondaryContentIdentity {
        return identities(stack, listOf(SecondaryContentIdentity(parentId, sourceId, url, itemId, itemUrl))).single()
    }

    suspend fun identities(
        stack: Stack,
        values: List<SecondaryContentIdentity>,
    ): List<SecondaryContentIdentity> = when (stack) {
        Stack.MANGA -> Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
            val parentIds = values.map { it.editionId }.distinct()
            val itemIds = values.map { it.itemId }.filter { it != -1L }.distinct()
            val parentGenerations = parentIds.chunked(900).flatMap { ids ->
                syncSecondaryQueries.rowGenerations("edition", ids).executeAsList()
            }.associate { it.local_id to it.generation }
            val itemGenerations = itemIds.chunked(900).flatMap { ids ->
                syncSecondaryQueries.rowGenerations("item", ids).executeAsList()
            }.associate { it.local_id to it.generation }
            val parentBindings = parentIds.chunked(900).flatMap { ids ->
                syncSecondaryQueries.rowBindingSnapshots("edition", ids)
            }.groupBy { it.localId }
            val itemBindings = itemIds.chunked(900).flatMap { ids ->
                syncSecondaryQueries.rowBindingSnapshots("item", ids)
            }.groupBy { it.localId }
            val missingParents = parentIds.filterNot(parentGenerations::containsKey)
            if (missingParents.isNotEmpty()) {
                check(
                    missingParents.chunked(900).flatMap { ids ->
                        syncSecondaryQueries.bindingParents(ids).executeAsList()
                    }.isEmpty(),
                ) { "Existing title has no physical lifetime" }
                throw SecondaryContentSnapshotExpiredException()
            }
            val missingItems = itemIds.filterNot(itemGenerations::containsKey)
            if (missingItems.isNotEmpty()) {
                check(
                    missingItems.chunked(900).flatMap { ids ->
                        syncSecondaryQueries.bindingItems(ids).executeAsList()
                    }.isEmpty(),
                ) { "Existing item has no physical lifetime" }
                throw SecondaryContentSnapshotExpiredException()
            }
            values.map { identity ->
                identity.copy(
                    editionGeneration = parentGenerations[identity.editionId]
                        ?: throw SecondaryContentSnapshotExpiredException(),
                    itemGeneration = if (identity.itemId == -1L) {
                        null
                    } else {
                        itemGenerations[identity.itemId] ?: throw SecondaryContentSnapshotExpiredException()
                    },
                    editionBindings = parentBindings[identity.editionId].orEmpty().map { it.toString() }.toSet(),
                    itemBindings = if (identity.itemId == -1L) {
                        null
                    } else {
                        itemBindings[identity.itemId].orEmpty().map { it.toString() }.toSet()
                    },
                )
            }
        }
        Stack.ANIME -> Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
            val parentIds = values.map { it.editionId }.distinct()
            val itemIds = values.map { it.itemId }.filter { it != -1L }.distinct()
            val parentGenerations = parentIds.chunked(900).flatMap { ids ->
                syncSecondaryQueries.rowGenerations("edition", ids).executeAsList()
            }.associate { it.local_id to it.generation }
            val itemGenerations = itemIds.chunked(900).flatMap { ids ->
                syncSecondaryQueries.rowGenerations("item", ids).executeAsList()
            }.associate { it.local_id to it.generation }
            val parentBindings = parentIds.chunked(900).flatMap { ids ->
                syncSecondaryQueries.rowBindingSnapshots("edition", ids)
            }.groupBy { it.localId }
            val itemBindings = itemIds.chunked(900).flatMap { ids ->
                syncSecondaryQueries.rowBindingSnapshots("item", ids)
            }.groupBy { it.localId }
            val missingParents = parentIds.filterNot(parentGenerations::containsKey)
            if (missingParents.isNotEmpty()) {
                check(
                    missingParents.chunked(900).flatMap { ids ->
                        syncSecondaryQueries.bindingParents(ids).executeAsList()
                    }.isEmpty(),
                ) { "Existing title has no physical lifetime" }
                throw SecondaryContentSnapshotExpiredException()
            }
            val missingItems = itemIds.filterNot(itemGenerations::containsKey)
            if (missingItems.isNotEmpty()) {
                check(
                    missingItems.chunked(900).flatMap { ids ->
                        syncSecondaryQueries.bindingItems(ids).executeAsList()
                    }.isEmpty(),
                ) { "Existing item has no physical lifetime" }
                throw SecondaryContentSnapshotExpiredException()
            }
            values.map { identity ->
                identity.copy(
                    editionGeneration = parentGenerations[identity.editionId]
                        ?: throw SecondaryContentSnapshotExpiredException(),
                    itemGeneration = if (identity.itemId == -1L) {
                        null
                    } else {
                        itemGenerations[identity.itemId] ?: throw SecondaryContentSnapshotExpiredException()
                    },
                    editionBindings = parentBindings[identity.editionId].orEmpty().map { it.toString() }.toSet(),
                    itemBindings = if (identity.itemId == -1L) {
                        null
                    } else {
                        itemBindings[identity.itemId].orEmpty().map { it.toString() }.toSet()
                    },
                )
            }
        }
    }

    suspend fun titleChildren(
        stack: Stack,
        parentIdentity: SecondaryContentIdentity,
    ): List<SecondaryContentIdentity> {
        val parent = parentIdentity.copy(itemId = -1L, itemUrl = null, itemGeneration = null, itemBindings = null)
        if (!current(stack, listOf(parent))) return emptyList()
        val children = when (stack) {
            Stack.MANGA -> Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
                syncSecondaryQueries.childSetProofRows(listOf(parent.editionId)).executeAsList()
                    .groupBy { it.item_id }.map { (_, rows) ->
                        val item = rows.first()
                        parent.copy(
                            itemId = item.item_id,
                            itemUrl = item.item_url,
                            itemGeneration = requireNotNull(item.row_generation),
                            itemBindings = rows.mapNotNull { row ->
                                row.binding_collection?.let { collection ->
                                    SyncBindingSnapshot(
                                        collectionId = collection,
                                        dataEpoch = requireNotNull(row.binding_epoch),
                                        entityKind = "item",
                                        stableId = requireNotNull(row.binding_id),
                                        localId = row.item_id,
                                        sourceId = row.binding_source,
                                        parentStableId = row.binding_parent,
                                        urlFingerprint = requireNotNull(row.binding_url),
                                    ).toString()
                                }
                            }.toSet(),
                        )
                    }
            }
            Stack.ANIME -> Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
                syncSecondaryQueries.childSetProofRows(listOf(parent.editionId)).executeAsList()
                    .groupBy { it.item_id }.map { (_, rows) ->
                        val item = rows.first()
                        parent.copy(
                            itemId = item.item_id,
                            itemUrl = item.item_url,
                            itemGeneration = requireNotNull(item.row_generation),
                            itemBindings = rows.mapNotNull { row ->
                                row.binding_collection?.let { collection ->
                                    SyncBindingSnapshot(
                                        collectionId = collection,
                                        dataEpoch = requireNotNull(row.binding_epoch),
                                        entityKind = "item",
                                        stableId = requireNotNull(row.binding_id),
                                        localId = row.item_id,
                                        sourceId = row.binding_source,
                                        parentStableId = row.binding_parent,
                                        urlFingerprint = requireNotNull(row.binding_url),
                                    ).toString()
                                }
                            }.toSet(),
                        )
                    }
            }
        }
        return if (current(stack, listOf(parent))) children else emptyList()
    }

    suspend fun childSetProofs(stack: Stack, parentIds: List<Long>): Map<Long, String> {
        val parents = parentIds.distinct()
        if (parents.isEmpty()) return emptyMap()
        return when (stack) {
            Stack.MANGA -> Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
                parents.chunked(900).flatMap { ids ->
                    syncSecondaryRevisionQueries.childSetRevisions(ids).executeAsList()
                }.associate { row ->
                    val generation = checkNotNull(row.parent_generation) { "Existing title has no physical lifetime" }
                    val revision = checkNotNull(row.revision) { "Existing title has no child revision" }
                    row.parent_id to "$generation:$revision"
                }.also { if (it.size != parents.size) throw SecondaryContentSnapshotExpiredException() }
            }
            Stack.ANIME -> Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
                parents.chunked(900).flatMap { ids ->
                    syncSecondaryRevisionQueries.childSetRevisions(ids).executeAsList()
                }.associate { row ->
                    val generation = checkNotNull(row.parent_generation) { "Existing title has no physical lifetime" }
                    val revision = checkNotNull(row.revision) { "Existing title has no child revision" }
                    row.parent_id to "$generation:$revision"
                }.also { if (it.size != parents.size) throw SecondaryContentSnapshotExpiredException() }
            }
        }
    }

    suspend fun categoryLifetimes(stack: Stack): Map<Long, String> = when (stack) {
        Stack.MANGA -> Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
            secondaryCategoryLifetimes()
        }
        Stack.ANIME -> Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
            secondaryCategoryLifetimes()
        }
    }

    suspend fun historyObservationsCurrent(stack: Stack, mutations: List<SecondaryContentMutation>): Boolean =
        when (stack) {
            Stack.MANGA -> Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
                mutations.forEach { validateHistoryLibraryObservation(it) }
                true
            }
            Stack.ANIME -> Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
                mutations.forEach { validateHistoryLibraryObservation(it) }
                true
            }
        }

    data class UpdateParent(
        val id: Long,
        val sourceId: Long,
        val url: String,
    )

    suspend fun mangaUpdateRows(
        parentIds: List<Long>,
        chapterIds: List<Long>,
    ): Pair<Map<Long, UpdateParent>, Map<Long, Chapter>> {
        val distinctParents = parentIds.distinct()
        val distinctChapters = chapterIds.distinct()
        if (distinctParents.isEmpty() && distinctChapters.isEmpty()) {
            return emptyMap<Long, UpdateParent>() to emptyMap()
        }
        return Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
            val parents = distinctParents.chunked(900).flatMap { ids ->
                syncSecondaryQueries.bindingParents(ids).executeAsList()
            }.associate { it.id to UpdateParent(it.id, it.source_id, it.remote_url) }
            val chapters = distinctChapters.chunked(900).flatMap { ids ->
                chapterQueries.getChaptersByIds(ids).executeAsList()
            }.associate { row ->
                row.id to Chapter(
                    id = row.id,
                    mangaId = row.manga_id,
                    read = row.user_read,
                    bookmark = row.user_bookmark,
                    lastPageRead = row.user_last_page_read,
                    dateFetch = row.state_date_fetch,
                    sourceOrder = row.remote_source_order,
                    url = row.remote_url,
                    name = row.remote_name,
                    dateUpload = row.remote_date_upload,
                    chapterNumber = row.remote_chapter_number,
                    scanlator = row.remote_scanlator,
                    lastModifiedAt = row.last_modified_at,
                    version = row.version,
                    memo = row.remote_memo,
                )
            }
            parents to chapters
        }
    }

    suspend fun animeUpdateRows(
        parentIds: List<Long>,
        episodeIds: List<Long>,
    ): Pair<Map<Long, UpdateParent>, Map<Long, Episode>> {
        val distinctParents = parentIds.distinct()
        val distinctEpisodes = episodeIds.distinct()
        if (distinctParents.isEmpty() && distinctEpisodes.isEmpty()) {
            return emptyMap<Long, UpdateParent>() to emptyMap()
        }
        return Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
            val parents = distinctParents.chunked(900).flatMap { ids ->
                syncSecondaryQueries.bindingParents(ids).executeAsList()
            }.associate { it.id to UpdateParent(it.id, it.source_id, it.remote_url) }
            val episodes = distinctEpisodes.chunked(900).flatMap { ids ->
                episodeQueries.getEpisodesByIds(ids).executeAsList()
            }.associate { row ->
                row.id to Episode(
                    id = row.id,
                    animeId = row.anime_id,
                    seen = row.user_seen,
                    bookmark = row.user_bookmark,
                    fillermark = row.user_fillermark,
                    lastSecondSeen = row.user_last_second_seen,
                    totalSeconds = row.remote_total_seconds,
                    dateFetch = row.state_date_fetch,
                    sourceOrder = row.remote_source_order,
                    url = row.remote_url,
                    name = row.remote_name,
                    dateUpload = row.remote_date_upload,
                    episodeNumber = row.remote_episode_number,
                    scanlator = row.remote_scanlator,
                    summary = row.remote_summary,
                    previewUrl = row.remote_preview,
                    lastModifiedAt = row.last_modified_at,
                    version = row.version,
                )
            }
            parents to episodes
        }
    }

    suspend fun current(stack: Stack, identities: List<SecondaryContentIdentity>): Boolean {
        val observed = identities.filter { it.editionGeneration != null || it.itemGeneration != null }
        if (observed.isEmpty()) return true
        val parentIds = observed.map { it.editionId }.distinct()
        val itemIds = observed.map { it.itemId }.filter { it != -1L }.distinct()
        val editionBindingIds = observed.filter { it.editionBindings != null }.map { it.editionId }.distinct()
        val itemBindingIds = observed.filter { it.itemBindings != null }.map { it.itemId }.distinct()
        return when (stack) {
            Stack.MANGA -> Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
                val parents = parentIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.bindingParents(ids).executeAsList()
                }.associateBy { it.id }
                val children = itemIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.bindingItems(ids).executeAsList()
                }.associateBy { it.id }
                val parentGenerations = parentIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.rowGenerations("edition", ids).executeAsList()
                }.associate { it.local_id to it.generation }
                val itemGenerations = itemIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.rowGenerations("item", ids).executeAsList()
                }.associate { it.local_id to it.generation }
                val parentBindings = editionBindingIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.rowBindingSnapshots("edition", ids)
                }.groupBy({ it.localId }, { it.toString() }).mapValues { (_, values) -> values.toSet() }
                val itemBindings = itemBindingIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.rowBindingSnapshots("item", ids)
                }.groupBy({ it.localId }, { it.toString() }).mapValues { (_, values) -> values.toSet() }
                observed.all { identity ->
                    val parent = parents[identity.editionId]
                    val child = if (identity.itemId == -1L) null else children[identity.itemId]
                    parent?.source_id == identity.sourceId &&
                        parent.remote_url == identity.url &&
                        (
                            identity.editionBindings == null ||
                                parentBindings[identity.editionId].orEmpty() == identity.editionBindings
                            ) &&
                        (
                            identity.itemBindings == null ||
                                itemBindings[identity.itemId].orEmpty() == identity.itemBindings
                            ) &&
                        parentGenerations[identity.editionId] == identity.editionGeneration &&
                        (
                            identity.itemId == -1L ||
                                child?.parent_id == identity.editionId &&
                                child.remote_url == identity.itemUrl &&
                                itemGenerations[identity.itemId] == identity.itemGeneration
                            )
                }
            }
            Stack.ANIME -> Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
                val parents = parentIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.bindingParents(ids).executeAsList()
                }.associateBy { it.id }
                val children = itemIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.bindingItems(ids).executeAsList()
                }.associateBy { it.id }
                val parentGenerations = parentIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.rowGenerations("edition", ids).executeAsList()
                }.associate { it.local_id to it.generation }
                val itemGenerations = itemIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.rowGenerations("item", ids).executeAsList()
                }.associate { it.local_id to it.generation }
                val parentBindings = editionBindingIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.rowBindingSnapshots("edition", ids)
                }.groupBy({ it.localId }, { it.toString() }).mapValues { (_, values) -> values.toSet() }
                val itemBindings = itemBindingIds.chunked(900).flatMap { ids ->
                    syncSecondaryQueries.rowBindingSnapshots("item", ids)
                }.groupBy({ it.localId }, { it.toString() }).mapValues { (_, values) -> values.toSet() }
                observed.all { identity ->
                    val parent = parents[identity.editionId]
                    val child = if (identity.itemId == -1L) null else children[identity.itemId]
                    parent?.source_id == identity.sourceId &&
                        parent.remote_url == identity.url &&
                        (
                            identity.editionBindings == null ||
                                parentBindings[identity.editionId].orEmpty() == identity.editionBindings
                            ) &&
                        (
                            identity.itemBindings == null ||
                                itemBindings[identity.itemId].orEmpty() == identity.itemBindings
                            ) &&
                        parentGenerations[identity.editionId] == identity.editionGeneration &&
                        (
                            identity.itemId == -1L ||
                                child?.parent_id == identity.editionId &&
                                child.remote_url == identity.itemUrl &&
                                itemGenerations[identity.itemId] == identity.itemGeneration
                            )
                }
            }
        }
    }
}

internal class SecondaryContentSnapshotExpiredException : IllegalStateException(
    "Secondary rows changed during observation",
)
