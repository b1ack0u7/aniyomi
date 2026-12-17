package eu.kanade.tachiyomi.data.download

import aniyomi.data.sync.causal.getBindingSnapshotsForLocal
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import tachiyomi.data.entries.anime.AnimeMapper
import tachiyomi.data.entries.manga.MangaMapper
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Publication stays inside the read transaction that verified the persisted original identity. */
object NotificationDownloadRows {
    suspend fun restoreManga(
        proofs: List<NotificationDownloadProof>,
        publish: (Map<String, Pair<Manga, Chapter>?>) -> List<MangaDownload>,
    ): List<MangaDownload> = Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
        val rows = proofs.associate { proof ->
            val parent = mangaQueries.getMangaById(proof.parentId, MangaMapper::mapManga)
                .executeAsOneOrNull()
            val child = chapterQueries.getChapterById(proof.itemId).executeAsOneOrNull()
            val identity = if (parent == null || child == null || child.manga_id != parent.id) {
                null
            } else {
                SecondaryContentIdentity(
                    parent.id, parent.source, parent.url, child.id, child.remote_url,
                    syncIncorporationQueries.generation("edition", parent.id).executeAsOneOrNull(),
                    syncIncorporationQueries.generation("item", child.id).executeAsOneOrNull(),
                    syncQueries.getBindingSnapshotsForLocal("edition", parent.id)
                        .map { it.toString() }.toSet(),
                    syncQueries.getBindingSnapshotsForLocal("item", child.id)
                        .map { it.toString() }.toSet(),
                )
            }
            val valid = proof.stack == Stack.MANGA &&
                identity != null &&
                proof.matches(identity) &&
                (
                    identity.editionBindings.orEmpty().isNotEmpty() ||
                        syncQueries.legacyHistoryIdentityBlocked(
                            proof.sourceId,
                            proof.parentUrlHash,
                        ).executeAsOne() == 0L
                    )
            val models = if (!valid || parent == null || child == null) {
                null
            } else {
                parent to Chapter(
                    id = child.id,
                    mangaId = child.manga_id,
                    read = child.user_read,
                    bookmark = child.user_bookmark,
                    lastPageRead = child.user_last_page_read,
                    dateFetch = child.state_date_fetch,
                    sourceOrder = child.remote_source_order,
                    url = child.remote_url,
                    name = child.remote_name,
                    dateUpload = child.remote_date_upload,
                    chapterNumber = child.remote_chapter_number,
                    scanlator = child.remote_scanlator,
                    lastModifiedAt = child.last_modified_at,
                    version = child.version,
                    memo = child.remote_memo,
                )
            }
            proof.commandId to models
        }
        publish(rows)
    }

    suspend fun restoreAnime(
        proofs: List<NotificationDownloadProof>,
        publish: (Map<String, Pair<Anime, Episode>?>) -> List<AnimeDownload>,
    ): List<AnimeDownload> = Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
        val rows = proofs.associate { proof ->
            val parent = animeQueries.getAnimeById(proof.parentId, AnimeMapper::mapAnime)
                .executeAsOneOrNull()
            val child = episodeQueries.getEpisodeById(proof.itemId).executeAsOneOrNull()
            val identity = if (parent == null || child == null || child.anime_id != parent.id) {
                null
            } else {
                SecondaryContentIdentity(
                    parent.id, parent.source, parent.url, child.id, child.remote_url,
                    syncIncorporationQueries.generation("edition", parent.id).executeAsOneOrNull(),
                    syncIncorporationQueries.generation("item", child.id).executeAsOneOrNull(),
                    syncQueries.getBindingSnapshotsForLocal("edition", parent.id)
                        .map { it.toString() }.toSet(),
                    syncQueries.getBindingSnapshotsForLocal("item", child.id)
                        .map { it.toString() }.toSet(),
                )
            }
            val valid = proof.stack == Stack.ANIME &&
                identity != null &&
                proof.matches(identity) &&
                (
                    identity.editionBindings.orEmpty().isNotEmpty() ||
                        syncQueries.legacyHistoryIdentityBlocked(
                            proof.sourceId,
                            proof.parentUrlHash,
                        ).executeAsOne() == 0L
                    )
            val models = if (!valid || parent == null || child == null) {
                null
            } else {
                parent to Episode(
                    id = child.id,
                    animeId = child.anime_id,
                    seen = child.user_seen,
                    bookmark = child.user_bookmark,
                    fillermark = child.user_fillermark,
                    lastSecondSeen = child.user_last_second_seen,
                    totalSeconds = child.remote_total_seconds,
                    dateFetch = child.state_date_fetch,
                    sourceOrder = child.remote_source_order,
                    url = child.remote_url,
                    name = child.remote_name,
                    dateUpload = child.remote_date_upload,
                    episodeNumber = child.remote_episode_number,
                    scanlator = child.remote_scanlator,
                    summary = child.remote_summary,
                    previewUrl = child.remote_preview,
                    lastModifiedAt = child.last_modified_at,
                    version = child.version,
                )
            }
            proof.commandId to models
        }
        publish(rows)
    }
}
