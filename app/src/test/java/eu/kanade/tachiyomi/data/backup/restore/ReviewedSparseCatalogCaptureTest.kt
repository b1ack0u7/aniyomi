package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.data.sync.causal.AnimeSyncRepository
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.importer.BackupImportReader
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.DuplicateBackupRestoreTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ReviewedSparseCatalogCaptureTest {
    @ParameterizedTest
    @CsvSource("MANGA, false", "MANGA, true", "ANIME, false", "ANIME, true")
    fun `review revalidates current sparse state before catalog restoration without rejecting an unchanged selection`(
        stack: Stack,
        changedAfterReview: Boolean,
    ) = runBlocking<Unit> {
        withTimeout(10_000) {
            val scope = SyncScope("collection", "epoch", "receiver")
            val options = BackupOptions(categories = false)
            val source = "a".repeat(64)
            val id = when (stack) {
                Stack.MANGA -> ReviewedBackupSection.MANGA.id("/title", "1")
                Stack.ANIME -> ReviewedBackupSection.ANIME.id("/title", "1")
            }
            if (stack == Stack.MANGA) {
                DuplicateBackupRestoreTest.MangaFixture().use { target ->
                    val incoming = BackupManga(
                        1,
                        "/title",
                        "Title",
                        favorite = false,
                        chapters = (1..3).map { BackupChapter("/child-$it", "Child $it", read = true) },
                    )
                    val repository = MangaSyncRepository(target.handler, scope)
                    prepareReceiver(repository)
                    target.titles.insertManga(incoming.getMangaImpl())
                    val parent = requireNotNull(target.titles.getMangaByUrlAndSourceId("/title", 1))
                    val changeSparse = seedSparse(repository, stack, parent.id)
                    target.handler.awaitOne {
                        syncQueries.getScope(scope.collectionId, scope.dataEpoch, scope.deviceId)
                    }.next_sequence shouldBe 1L
                    target.chapters.getChapterByMangaId(parent.id) shouldBe emptyList()
                    val reviewed = target.creator.captureMatches(listOf(incoming), options).single()
                    reviewed.chapters.size shouldBe 3
                    reviewed.chapters.all { it.read && !it.catalogAvailable } shouldBe true
                    val writer = ReviewedBackupSync(repository, source, {})
                    val syncWitness = writer.witnesses(listOf(1L to "/title")).getValue(1L to "/title")
                    val intent = BackupImportReader().fromBackup(Backup(backupManga = listOf(incoming)), source)
                        .manga.titles.single()
                    if (changedAfterReview) changeSparse()
                    suspend fun apply() = target.restorer.restoreReviewed(
                        incoming,
                        emptyList(),
                        ReviewedBackupChoice.USE_BACKUP,
                        guard = {},
                        revalidate = { current, children ->
                            val actual = target.creator.captureCurrent(requireNotNull(current), children, false)
                            if (ProtoBuf.encodeToByteArray(BackupManga.serializer(), reviewed).backupHash() !=
                                ProtoBuf.encodeToByteArray(BackupManga.serializer(), actual).backupHash()
                            ) {
                                throw ReviewedUnitChanged(setOf(id))
                            }
                        },
                        onWarning = {},
                        syncWrite = { localId, children ->
                            writer.restore(intent, localId, children, emptySet()) {
                                if (it != syncWitness) throw ReviewedUnitChanged(setOf(id))
                            }
                        },
                    )
                    if (changedAfterReview) {
                        shouldThrow<ReviewedUnitChanged> { apply() }
                        target.chapters.getChapterByMangaId(parent.id) shouldBe emptyList()
                    } else {
                        apply()
                        val children = target.chapters.getChapterByMangaId(parent.id)
                        children.size shouldBe 3
                        children.all { it.read } shouldBe true
                    }
                    requireCompletions(repository, changedAfterReview)
                }
            } else {
                DuplicateBackupRestoreTest.AnimeFixture().use { target ->
                    val incoming = BackupAnime(
                        1,
                        "/title",
                        "Title",
                        favorite = false,
                        episodes = (1..3).map { BackupEpisode("/child-$it", "Child $it", seen = true) },
                    )
                    val repository = AnimeSyncRepository(target.handler, scope)
                    prepareReceiver(repository)
                    target.titles.insertAnime(incoming.getAnimeImpl())
                    val parent = requireNotNull(target.titles.getAnimeByUrlAndSourceId("/title", 1))
                    val changeSparse = seedSparse(repository, stack, parent.id)
                    target.handler.awaitOne {
                        syncQueries.getScope(scope.collectionId, scope.dataEpoch, scope.deviceId)
                    }.next_sequence shouldBe 1L
                    target.episodes.getEpisodeByAnimeId(parent.id) shouldBe emptyList()
                    val reviewed = target.creator.captureMatches(listOf(incoming), options).single()
                    reviewed.episodes.size shouldBe 3
                    reviewed.episodes.all { it.seen && !it.catalogAvailable } shouldBe true
                    val writer = ReviewedBackupSync(repository, source, {})
                    val syncWitness = writer.witnesses(listOf(1L to "/title")).getValue(1L to "/title")
                    val intent = BackupImportReader().fromBackup(Backup(backupAnime = listOf(incoming)), source)
                        .anime.titles.single()
                    if (changedAfterReview) changeSparse()
                    suspend fun apply() = target.restorer.restoreReviewed(
                        incoming,
                        emptyList(),
                        null,
                        ReviewedBackupChoice.USE_BACKUP,
                        guard = {},
                        revalidate = { current, children ->
                            val actual = target.creator.captureCurrent(requireNotNull(current), children, false)
                            if (ProtoBuf.encodeToByteArray(BackupAnime.serializer(), reviewed).backupHash() !=
                                ProtoBuf.encodeToByteArray(BackupAnime.serializer(), actual).backupHash()
                            ) {
                                throw ReviewedUnitChanged(setOf(id))
                            }
                        },
                        onWarning = {},
                        syncWrite = { localId, children ->
                            writer.restore(intent, localId, children, emptySet()) {
                                if (it != syncWitness) throw ReviewedUnitChanged(setOf(id))
                            }
                        },
                    )
                    if (changedAfterReview) {
                        shouldThrow<ReviewedUnitChanged> { apply() }
                        target.episodes.getEpisodeByAnimeId(parent.id) shouldBe emptyList()
                    } else {
                        apply()
                        val children = target.episodes.getEpisodeByAnimeId(parent.id)
                        children.size shouldBe 3
                        children.all { it.seen } shouldBe true
                    }
                    requireCompletions(repository, changedAfterReview)
                }
            }
        }
    }

    private suspend fun prepareReceiver(repository: SyncPersistence) {
        val job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
        job.total shouldBe 0
        job.automaticRestore shouldBe true
        repository.materializeRemoteLibrary(32) { true }.complete shouldBe true
        repository.outbox() shouldBe emptyList()
    }

    private suspend fun seedSparse(
        repository: SyncPersistence,
        stack: Stack,
        parentId: Long,
    ): suspend () -> Unit {
        val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
        repository.bindEdition(edition, parentId)
        var sequence = 0L
        suspend fun receive(payload: Payload, basis: Set<String> = emptySet()) {
            val previous = sequence++
            repository.receive(
                StoredOperation.create(
                    Operation(
                        edition.collectionId, stack, repository.scope.dataEpoch, "remote", sequence,
                        "remote-$sequence", payload,
                        context = if (previous == 0L) emptyMap() else mapOf("remote" to previous),
                        basis = basis,
                    ),
                ).bytes(),
            )
        }
        receive(DeclareEdition(edition, "Title", "Source"))
        val items = (1..3).map { ItemKey(edition.id, "/child-$it") }
        for ((index, child) in items.withIndex()) {
            receive(DeclareItem(child, "Child ${index + 1}"))
            val cycle = repository.state().itemCycles.getValue(child.id)
            receive(SetCompletion(edition.id, child.id, cycle, true, true))
        }
        while (!repository.prepareReviewedBackupProjection(128) {}) { }
        repository.outbox() shouldBe emptyList()
        return {
            val state = repository.state()
            val item = items.first()
            val cycle = state.itemCycles.getValue(item.id)
            val field = FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle)
            receive(SetCompletion(edition.id, item.id, cycle, false, true), state.registers.getValue(field).provenance)
            while (!repository.prepareReviewedBackupProjection(128) {}) { }
        }
    }

    private suspend fun requireCompletions(repository: SyncPersistence, changed: Boolean) {
        val state = repository.state()
        val completion = state.registers.filterKeys { it.kind == Field.COMPLETION }
        completion.size shouldBe 3
        completion.values.count { it.value == Value.BooleanValue(true) } shouldBe if (changed) 2 else 3
        state.rejected shouldBe emptyMap()
    }
}
