package eu.kanade.tachiyomi.data.backup.cloud

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga

internal class CloudBackupV1(
    operations: Collection<Operation>,
    cancelled: Set<String>,
    private val kinds: Set<CloudBackupKind>,
) {
    private val manga = Projection(operations.filter { it.stack == Stack.MANGA }, Stack.MANGA, cancelled)
    private val anime = Projection(operations.filter { it.stack == Stack.ANIME }, Stack.ANIME, cancelled)

    fun supplemental(backup: Backup): Backup = backup.withoutDevicePlaybackSettings().copy(
        backupManga = backup.backupManga.map { entry ->
            val edition = manga.edition(entry.source, entry.url) ?: return@map entry
            val chapters = entry.chapters.map { item ->
                if (manga.item(edition, item.url) == null) {
                    item
                } else {
                    item.copy(read = false, bookmark = false, lastPageRead = 0)
                }
            }
            val history = entry.history.map { record ->
                if (manga.item(edition, record.url) == null) {
                    record
                } else {
                    record.copy(
                        lastRead = 0,
                        chapter = record.chapter?.copy(read = false, bookmark = false, lastPageRead = 0),
                    )
                }
            }
            entry.copy(favorite = false, chapters = chapters, history = history)
        },
        backupAnime = backup.backupAnime.map { entry ->
            val edition = anime.edition(entry.source, entry.url) ?: return@map entry
            val episodes = entry.episodes.map { item ->
                if (anime.item(edition, item.url) == null) {
                    item
                } else {
                    item.copy(seen = false, bookmark = false, fillermark = false, lastSecondSeen = 0, totalSeconds = 0)
                }
            }
            val history = entry.history.map { record ->
                if (anime.item(edition, record.url) == null) {
                    record
                } else {
                    record.copy(
                        lastRead = 0,
                        episode = record.episode?.copy(
                            seen = false,
                            bookmark = false,
                            fillermark = false,
                            lastSecondSeen = 0,
                            totalSeconds = 0,
                        ),
                    )
                }
            }
            entry.copy(favorite = false, episodes = episodes, history = history)
        },
    )

    fun reconstruct(backup: Backup): Backup {
        val mangaCategories = if (CloudBackupKind.MANGA_CATEGORY in kinds) {
            CloudBackupCategoryProjection(manga.organization, backup.backupCategories)
        } else {
            null
        }
        val animeCategories = if (CloudBackupKind.ANIME_CATEGORY in kinds) {
            CloudBackupCategoryProjection(anime.organization, backup.backupAnimeCategories)
        } else {
            null
        }
        return backup.copy(
            backupManga = if (CloudBackupKind.MANGA_ENTRY in kinds) {
                restoreManga(backup.backupManga, mangaCategories)
            } else {
                emptyList()
            },
            backupAnime = if (CloudBackupKind.ANIME_ENTRY in kinds) {
                restoreAnime(backup.backupAnime, animeCategories)
            } else {
                emptyList()
            },
            backupCategories = mangaCategories?.categories ?: backup.backupCategories,
            backupAnimeCategories = animeCategories?.categories ?: backup.backupAnimeCategories,
        )
    }

    private fun restoreManga(
        metadata: List<BackupManga>,
        categories: CloudBackupCategoryProjection?,
    ): List<BackupManga> {
        val entries = metadata.associateByTo(linkedMapOf()) { it.source to it.url }
        manga.addFavoriteEditions { source, url, title ->
            entries.putIfAbsent(source to url, BackupManga(source, url, title))
        }
        return entries.values.map { original ->
            val edition = manga.edition(original.source, original.url)
            val entry = categories?.let { original.copy(categories = it.references(edition, original.categories)) }
                ?: original
            edition ?: return@map entry
            val chapters = entry.chapters.associateByTo(linkedMapOf()) { it.url }
            val activity = manga.history[edition].orEmpty()
            val supplemental = entry.history.associateBy { it.url }
            if (CloudBackupKind.MANGA_ITEM in kinds) {
                for ((url, name) in manga.items[edition].orEmpty()) {
                    chapters.putIfAbsent(url, BackupChapter(url, name, chapterNumber = UNKNOWN_ITEM_NUMBER))
                }
            }
            val history = if (CloudBackupKind.MANGA_ACTIVITY in kinds) {
                entry.history.filter { manga.item(edition, it.url) == null } + activity.map { (url, record) ->
                    val part = supplemental[url]
                    BackupHistory(
                        url,
                        record.occurredAtUtcMs,
                        part?.readDuration ?: 0,
                        part?.chapter ?: chapters[url] ?: BackupChapter(
                            url,
                            record.itemName,
                            chapterNumber = UNKNOWN_ITEM_NUMBER,
                        ),
                    )
                }
            } else {
                emptyList()
            }
            entry.copy(
                favorite = manga.boolean(Field.FAVORITE, edition, null, entry.favorite),
                chapters = chapters.values.map { chapter ->
                    val item = manga.item(edition, chapter.url) ?: return@map chapter
                    val position = manga.position(edition, item) as? Position.Pages
                    chapter.copy(
                        read = manga.boolean(Field.COMPLETION, edition, item, false),
                        bookmark = manga.boolean(Field.BOOKMARK, edition, item, false),
                        lastPageRead = position?.pageIndex ?: 0,
                    )
                },
                history = history,
            )
        }
    }

    private fun restoreAnime(
        metadata: List<BackupAnime>,
        categories: CloudBackupCategoryProjection?,
    ): List<BackupAnime> {
        val entries = metadata.associateByTo(linkedMapOf()) { it.source to it.url }
        anime.addFavoriteEditions { source, url, title ->
            entries.putIfAbsent(source to url, BackupAnime(source, url, title))
        }
        return entries.values.map { original ->
            val edition = anime.edition(original.source, original.url)
            val entry = categories?.let { original.copy(categories = it.references(edition, original.categories)) }
                ?: original
            edition ?: return@map entry
            val episodes = entry.episodes.associateByTo(linkedMapOf()) { it.url }
            val activity = anime.history[edition].orEmpty()
            val supplemental = entry.history.associateBy { it.url }
            if (CloudBackupKind.ANIME_ITEM in kinds) {
                for ((url, name) in anime.items[edition].orEmpty()) {
                    episodes.putIfAbsent(url, BackupEpisode(url, name, episodeNumber = UNKNOWN_ITEM_NUMBER))
                }
            }
            val history = if (CloudBackupKind.ANIME_ACTIVITY in kinds) {
                entry.history.filter { anime.item(edition, it.url) == null } + activity.map { (url, record) ->
                    val part = supplemental[url]
                    BackupAnimeHistory(
                        url,
                        record.occurredAtUtcMs,
                        part?.readDuration ?: 0,
                        part?.episode ?: episodes[url] ?: BackupEpisode(
                            url,
                            record.itemName,
                            episodeNumber = UNKNOWN_ITEM_NUMBER,
                        ),
                    )
                }
            } else {
                emptyList()
            }
            entry.copy(
                favorite = anime.boolean(Field.FAVORITE, edition, null, entry.favorite),
                episodes = episodes.values.map { episode ->
                    val item = anime.item(edition, episode.url) ?: return@map episode
                    val position = anime.position(edition, item) as? Position.Milliseconds
                    episode.copy(
                        seen = anime.boolean(Field.COMPLETION, edition, item, false),
                        bookmark = anime.boolean(Field.BOOKMARK, edition, item, false),
                        fillermark = anime.boolean(Field.FILLER, edition, item, episode.fillermark),
                        lastSecondSeen = position?.positionMs ?: 0,
                        totalSeconds = position?.durationMs ?: 0,
                    )
                },
                history = history,
            )
        }
    }

    private class Projection(operations: List<Operation>, private val stack: Stack, cancelled: Set<String>) {
        private val collection = operations.firstOrNull()?.collectionId
        private val state: SyncState = SyncReducer.reduce(operations, cancelled)
        val organization get() = state.organization
        private val editions = state.editions.values.mapNotNull { it.firstOrNull()?.value }
        val items = state.items.values.mapNotNull { it.firstOrNull()?.value }.groupBy {
            state.editionAliases[it.key.editionId] ?: it.key.editionId
        }.mapValues { (_, items) -> items.associate { it.key.url to it.name } }
        val history = state.history.eligibleActivities.values.groupBy {
            state.editionAliases[it.item.editionId] ?: it.item.editionId
        }.mapValues { (_, records) ->
            records.groupBy { it.item.url }.mapValues { (_, events) -> events.maxBy { it.occurredAtUtcMs } }
        }

        fun edition(source: Long, url: String): String? {
            val id = EditionKey(collection ?: return null, stack, source, url).id
            return (state.editionAliases[id] ?: id).takeIf(state.editions::containsKey)
        }

        fun item(edition: String, url: String): String? {
            val id = ItemKey(edition, url).id
            return (state.itemAliases[id] ?: id).takeIf(state.items::containsKey)
        }

        fun addFavoriteEditions(add: (source: Long, url: String, title: String) -> Unit) {
            for (entry in editions) {
                val id = edition(entry.key.sourceId, entry.key.url) ?: continue
                if (boolean(Field.FAVORITE, id, null, false)) add(entry.key.sourceId, entry.key.url, entry.name)
            }
        }

        fun boolean(field: Field, edition: String, item: String?, fallback: Boolean): Boolean {
            val cycle = if (field == Field.COMPLETION) state.itemCycles[item] else null
            return (value(FieldRef(field, edition, item, cycle = cycle)) as? Value.BooleanValue)?.value ?: fallback
        }

        fun position(edition: String, item: String): Position? =
            (value(FieldRef(Field.POSITION, edition, item, cycle = state.itemCycles[item])) as? Value.PositionValue)
                ?.position

        private fun value(field: FieldRef): Value? {
            val register = state.registers[field] ?: return null
            check(register.conflictId == null) { "The selected Sync cut has unresolved progress decisions" }
            return register.value
        }
    }

    private companion object {
        const val UNKNOWN_ITEM_NUMBER = -1F
    }
}
