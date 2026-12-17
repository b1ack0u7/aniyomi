package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.data.sync.causal.AnimeSyncRepository
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.importer.BackupImportReader
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.DuplicateBackupRestoreTest
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ReviewedDetachedCatalogRestoreTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reviewed restore retains absent personal state through syncWrite without child IDs`(stack: Stack) =
        runBlocking<Unit> {
            val scope = SyncScope("collection", "epoch", "writer")
            if (stack == Stack.MANGA) {
                DuplicateBackupRestoreTest.MangaFixture().use { target ->
                    val child = BackupChapter(
                        "/missing",
                        "Missing",
                        read = true,
                        bookmark = true,
                        lastPageRead = 51,
                        catalogAvailable = false,
                    )
                    val backup = BackupManga(
                        1,
                        "/title",
                        "Title",
                        favorite = false,
                        chapters = listOf(child, BackupChapter("/intact", "Intact")),
                        history = listOf(BackupHistory(child.url, 123456, chapter = child.historyMetadata())),
                    )
                    val decoded = BackupImportReader().read(
                        ProtoBuf.encodeToByteArray(
                            Backup.serializer(),
                            Backup(backupManga = listOf(backup), isLegacy = false),
                        ),
                    )
                    val title = decoded.manga.titles.single()
                    val repository = MangaSyncRepository(target.handler, scope)
                    val writer = ReviewedBackupSync(repository, decoded.importSourceId, {})
                    suspend fun restore() = target.restorer.restoreReviewed(
                        backup,
                        emptyList(),
                        ReviewedBackupChoice.USE_BACKUP,
                        guard = {},
                        revalidate = { _, _ -> },
                        onWarning = {},
                        syncWrite = { localId, ids ->
                            ids.keys shouldBe setOf("/intact")
                            writer.restore(title, localId, ids, emptySet(), checkWitness = {}).shouldBe(emptyMap())
                        },
                    )
                    restore()
                    requirePersonalState(repository, stack)
                    val parent = requireNotNull(target.titles.getMangaByUrlAndSourceId("/title", 1))
                    target.chapters.getChapterByMangaId(parent.id).map { it.url } shouldBe listOf("/intact")
                    target.db.historyQueries.getHistoryByMangaId(parent.id).executeAsList() shouldBe emptyList()
                    val outbox = repository.outbox().map { it.hash }
                    restore()
                    repository.outbox().map { it.hash } shouldBe outbox
                    target.creator(BackupOptions(readEntries = false)).toList() shouldBe emptyList()
                    target.db.syncReviewProjectionQueries.saveMigration(scope.collectionId, scope.dataEpoch, 0, -1, 0)
                    val exported = target.creator(BackupOptions()).toList().single()
                    exported.chapters.single { it.url == "/missing" }.catalogAvailable shouldBe false
                    exported.chapters.single { it.url == "/missing" }.lastPageRead shouldBe 51L
                    exported.history.single().lastRead shouldBe 123456L
                }
            } else {
                DuplicateBackupRestoreTest.AnimeFixture().use { target ->
                    val child = BackupEpisode(
                        "/missing",
                        "Missing",
                        seen = true,
                        bookmark = true,
                        lastSecondSeen = 51,
                        catalogAvailable = false,
                    )
                    val backup = BackupAnime(
                        1,
                        "/title",
                        "Title",
                        favorite = false,
                        episodes = listOf(child, BackupEpisode("/intact", "Intact")),
                        history = listOf(BackupAnimeHistory(child.url, 123456, episode = child.historyMetadata())),
                    )
                    val decoded = BackupImportReader().read(
                        ProtoBuf.encodeToByteArray(
                            Backup.serializer(),
                            Backup(backupAnime = listOf(backup), isLegacy = false),
                        ),
                    )
                    val title = decoded.anime.titles.single()
                    val repository = AnimeSyncRepository(target.handler, scope)
                    val writer = ReviewedBackupSync(repository, decoded.importSourceId, {})
                    suspend fun restore() = target.restorer.restoreReviewed(
                        backup,
                        emptyList(),
                        parentId = null,
                        choice = ReviewedBackupChoice.USE_BACKUP,
                        guard = {},
                        revalidate = { _, _ -> },
                        onWarning = {},
                        syncWrite = { localId, ids ->
                            ids.keys shouldBe setOf("/intact")
                            writer.restore(title, localId, ids, emptySet(), checkWitness = {}).shouldBe(emptyMap())
                        },
                    )
                    restore()
                    requirePersonalState(repository, stack)
                    val parent = requireNotNull(target.titles.getAnimeByUrlAndSourceId("/title", 1))
                    target.episodes.getEpisodeByAnimeId(parent.id).map { it.url } shouldBe listOf("/intact")
                    target.db.anime_historyQueries.getHistoryByAnimeId(parent.id).executeAsList() shouldBe emptyList()
                    val outbox = repository.outbox().map { it.hash }
                    restore()
                    repository.outbox().map { it.hash } shouldBe outbox
                    target.creator(BackupOptions(readEntries = false)).toList() shouldBe emptyList()
                    target.db.syncReviewProjectionQueries.saveMigration(scope.collectionId, scope.dataEpoch, 0, -1, 0)
                    val exported = target.creator(BackupOptions()).toList().single()
                    exported.episodes.single { it.url == "/missing" }.catalogAvailable shouldBe false
                    exported.episodes.single { it.url == "/missing" }.lastSecondSeen shouldBe 51L
                    exported.history.single().lastRead shouldBe 123456L
                }
            }
        }

    private suspend fun requirePersonalState(repository: SyncPersistence, stack: Stack) {
        val state = repository.state()
        val declaration = state.items.values.flatten().single().value
        declaration.key.url shouldBe "/missing"
        val child = declaration.key.id
        val edition = declaration.key.editionId
        val cycle = requireNotNull(state.itemCycles[child])
        state.registers[FieldRef(Field.COMPLETION, edition, child, cycle = cycle)]?.value
            .shouldBe(Value.BooleanValue(true))
        val position = state.registers[FieldRef(Field.POSITION, edition, child, cycle = cycle)]?.value
            as Value.PositionValue
        position.position shouldBe if (stack == Stack.MANGA) Position.Pages(51) else Position.Milliseconds(51)
        state.history.eligibleActivities.values.single().item shouldBe ItemKey(edition, "/missing")
    }
}
