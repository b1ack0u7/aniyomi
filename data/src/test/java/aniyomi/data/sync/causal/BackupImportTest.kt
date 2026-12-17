package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportCategory
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class BackupImportTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `files sharing history never resurrect an imported value superseded by a later decision`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val source = source(stack)
                repository.finish(source)
                val edition = EditionKey("collection", stack, 41, "/backup")
                val favorite = FieldRef(Field.FAVORITE, edition.id)
                val old = repository.state().registers.getValue(favorite).provenance
                repository.setFavorite(edition.id, false, old)
                val before = repository.outbox().size
                val related = source.copy(importSourceId = "b".repeat(64))
                repository.finish(related)
                repository.state().registers.getValue(favorite).value shouldBe Value.BooleanValue(false)
                repository.outbox().size shouldBe before
                repository.state().history.eligibleActivities.size shouldBe 1
                repository.outbox().any { it.operation.payload is RecordActivity } shouldBe false
                f.scalar("SELECT COUNT(DISTINCT source_id) FROM sync_backup_import_manifest") shouldBe "2"
                val after = repository.outbox().map { it.hash }
                repository.finish(source)
                repository.outbox().map { it.hash } shouldBe after
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `current non incorporated rows survive discrepant backup as candidates without invented basis`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (_, item) = f.seed("/backup", "/same", 41)
                f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=13, user_bookmark=1 WHERE id=$item")
                val repository = f.repository()
                val source = source(stack)
                val preview = repository.previewBackupImport(source) { true }
                preview.entries.single().matching shouldBe true
                preview.discrepancies.isNotEmpty() shouldBe true
                repository.finish(source)
                val edition = EditionKey("collection", stack, 41, "/backup")
                val child = ItemKey(edition.id, "/same")
                repository.state().registers.filterKeys { it.kind == Field.POSITION && it.itemId == child.id }.values
                    .single().candidates.map {
                        (it.value as Value.PositionValue).position.toString()
                    }.toSet().size shouldBe
                    2
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$item") shouldBe "13"
                repository.outbox().filter { it.operation.payload is ImportDecision }.all {
                    (it.operation.payload as ImportDecision).previewBasis.isEmpty()
                } shouldBe true
                repository.outbox().none { it.operation.payload is RecordActivity } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `barriers require original dates individually selected and a new preview after another deletion`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                repository.author(ClearHistory(HistoryScope()))
                val source = source(stack)
                val preview = repository.previewBackupImport(source) { true }
                preview.recoverableHistory.map { it.occurredAtUtcMs } shouldBe listOf(UTC)
                repository.finish(source)
                repository.state().history.eligibleActivities shouldBe emptyMap()
                f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
                val recovery = repository.previewBackupImport(source) { true }
                repository.author(ClearHistory(HistoryScope()))
                runCatching {
                    repository.startBackupImport(
                        recovery,
                        recovery.recoverableHistory.mapTo(mutableSetOf()) {
                            it.id
                        },
                    ) {
                        true
                    }
                }.isFailure shouldBe true
                val fresh = repository.previewBackupImport(source) { true }
                fresh.recoverableHistory.single().barriers.size shouldBe 2
                val started = repository.startBackupImport(fresh, setOf(fresh.recoverableHistory.single().id)) { true }
                repository.finish(started)
                repository.state().history.eligibleActivities.values.map { it.occurredAtUtcMs } shouldBe listOf(UTC)
                f.scalar(
                    "SELECT ${if (stack == Stack.MANGA) "last_read" else "last_seen"} FROM ${f.historyTable}",
                ) shouldBe
                    UTC.toString()
                repository.outbox().filter { (it.operation.payload as? ImportDecision)?.recoverHistory == true }
                    .size shouldBe 1
                repository.outbox().none { it.operation.payload is RecordActivity } shouldBe true
                repository.finish(source)
                repository.state().history.eligibleActivities.size shouldBe 1
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ABA row recreation rejects old consent with no manifest or job`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (_, item) = f.seed("/backup", "/same", 41)
            val repository = f.repository()
            val preview = repository.previewBackupImport(source(stack)) { true }
            f.execute("CREATE TABLE saved_child AS SELECT * FROM ${f.itemTable} WHERE id=$item")
            f.execute("DELETE FROM ${f.itemTable} WHERE id=$item")
            f.execute("INSERT INTO ${f.itemTable} SELECT * FROM saved_child")
            f.execute("DROP TABLE saved_child")
            runCatching { repository.startBackupImport(preview) { true } }.isFailure shouldBe true
            repository.backupImportJobs() shouldBe emptyList()
            f.scalar("SELECT COUNT(*) FROM sync_backup_import_manifest") shouldBe "0"
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `context scope and recovery choices cannot be substituted at confirmation`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            val preview = repository.previewBackupImport(source(stack)) { true }
            runCatching { repository.startBackupImport(preview) { false } }.isFailure shouldBe true
            runCatching { repository.startBackupImport(preview, setOf("not shown")) { true } }.isFailure shouldBe true
            runCatching {
                repository.startBackupImport(preview.copy(scope = SyncScope("alien", "epoch", "phone"))) { true }
            }.isFailure shouldBe true
            repository.backupImportJobs() shouldBe emptyList()
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manifest failure rolls back real projection and reopened job retries without duplicate decisions`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val source = source(stack)
                val started = repository.startBackupImport(repository.previewBackupImport(source) { true }) { true }
                val partial = repository.resumeBackupImport(started.jobId, 1) { true }
                f.execute(
                    "CREATE TRIGGER reject_backup_manifest BEFORE INSERT ON sync_backup_import_manifest " +
                        "BEGIN SELECT RAISE(ABORT, 'independent failure'); END",
                )
                val eventCount = f.scalar("SELECT COUNT(*) FROM sync_event")
                runCatching { repository.resumeBackupImport(started.jobId, 1) { true } }.isFailure shouldBe true
                f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe eventCount
                repository.backupImportJobs().single().completed shouldBe partial.completed
                f.execute("DROP TRIGGER reject_backup_manifest")
                val reopened = f.repository()
                reopened.finish(reopened.backupImportJobs().single())
                reopened.state().history.eligibleActivities.size shouldBe 1
                val ids = reopened.outbox().map { it.operation.operationId }
                ids.toSet().size shouldBe ids.size
                f.scalar("PRAGMA integrity_check") shouldBe "ok"
                f.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `exact parents and excluded Local identities never join by child url or title`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repository = f.repository()
            val first = source(stack).titles.single()
            repository.finish(
                source(stack).copy(
                    titles = listOf(
                        first,
                        first.copy(url = "/other"),
                        first.copy(sourceId = 42),
                        first.copy(sourceId = 0),
                    ),
                ),
            )
            f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "3"
            f.scalar("SELECT COUNT(*) FROM ${f.itemTable}") shouldBe "3"
            repository.state().items.size shouldBe 3
            repository.state().history.eligibleActivities.size shouldBe 3
            repository.state().editions.values.flatten().none { it.value.key.sourceId == 0L } shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category homonyms keep independent identities pending explicit association`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            f.seedCategory(10, "Queue")
            val repository = f.repository()
            repository.finish(
                source(stack).copy(
                    categories = listOf(BackupImportCategory(1, "Queue", 0)),
                    categoriesPresent = true,
                    titles = source(stack).titles.map { it.copy(categories = listOf(1)) },
                ),
            )
            f.scalar("SELECT COUNT(*) FROM category WHERE name='Queue'") shouldBe "2"
            repository.categoryBindings().values.filterNotNull().toSet().size shouldBe 2
            repository.state().organization.aliases shouldBe emptyMap()
            repository.outbox().none { it.operation.payload is RecordActivity } shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `membership projection markers preserve a later SQL restoration of an older membership`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val original = source(stack).copy(
                    categories = listOf(BackupImportCategory(1, "Queue", 0)),
                    categoriesPresent = true,
                    titles = source(stack).titles.map { it.copy(categories = listOf(1)) },
                )
                repository.finish(original)
                val edition = EditionKey("collection", stack, 41, "/backup").id
                val category = repository.categoryBindings().keys.single()
                val field = FieldRef(Field.MEMBERSHIP, edition, categoryId = category)
                val old = repository.state().organization.registers.getValue(field).provenance
                repository.setMemberships(edition, emptySet(), old)
                f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
                val titleId = requireNotNull(f.scalar("SELECT id FROM ${f.titleTable}"))
                val categoryId = requireNotNull(repository.categoryBindings()[category])
                f.execute(
                    "INSERT INTO ${f.membershipTable} (${f.titleTable}_id, category_id) " +
                        "VALUES ($titleId, $categoryId)",
                )
                repository.finish(
                    original.copy(
                        importSourceId = "c".repeat(64),
                        categories = emptyList(),
                        categoriesPresent = false,
                        titles = original.titles.map { it.copy(includeCategories = false) },
                    ),
                )
                f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id=$categoryId") shouldBe "1"
                repository.state().organization.registers.getValue(field).candidates.map { it.value }.toSet() shouldBe
                    setOf(Value.BooleanValue(true), Value.BooleanValue(false))
            }
        }

    @Test
    fun `manga commit survives independent anime rollback without a combined success`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.MANGA).use { manga ->
            SyncSqliteFixture(Stack.ANIME).use { anime ->
                val mangaRepository = manga.repository()
                val animeRepository = anime.repository()
                val mangaJob = mangaRepository.finish(source(Stack.MANGA))
                val animeJob = animeRepository.startBackupImport(
                    animeRepository.previewBackupImport(source(Stack.ANIME)) { true },
                ) { true }
                animeRepository.resumeBackupImport(animeJob.jobId, 1) { true }
                anime.execute(
                    "CREATE TRIGGER reject_anime_import BEFORE INSERT ON sync_backup_import_manifest " +
                        "BEGIN SELECT RAISE(ABORT, 'anime import failure'); END",
                )
                runCatching { animeRepository.resumeBackupImport(animeJob.jobId, 8) { true } }.isFailure shouldBe true
                mangaRepository.backupImportJobs().single().status shouldBe LocalIncorporationStatus.COMPLETE
                animeRepository.backupImportJobs().single().status shouldBe LocalIncorporationStatus.RUNNING
                manga.scalar("SELECT COUNT(*) FROM ${manga.titleTable}") shouldBe "1"
                anime.scalar("SELECT COUNT(*) FROM ${anime.titleTable}") shouldBe "0"
                mangaRepository.resumeBackupImport(mangaJob.jobId, 1) { true } shouldBe mangaJob
                anime.execute("DROP TRIGGER reject_anime_import")
                anime.repository().finish(animeRepository.backupImportJobs().single())
                anime.scalar("SELECT COUNT(*) FROM ${anime.titleTable}") shouldBe "1"
            }
        }
    }

    private fun source(stack: Stack) = BackupImportSource(
        "a".repeat(64),
        stack,
        listOf(
            BackupImportTitle(
                41,
                "/backup",
                "Same title",
                true,
                listOf(BackupImportItem("/same", "Same child", false, false, 4, historyUtcMs = listOf(UTC))),
                emptyList(),
            ),
        ),
        emptyList(),
        categoriesPresent = false,
        seasonsPresent = false,
    )

    private fun SyncSqliteFixture.repository(): SyncPersistence = if (stack == Stack.MANGA) {
        MangaSyncRepository(requireNotNull(mangaHandler), SyncScope("collection", "epoch", "phone"))
    } else {
        AnimeSyncRepository(requireNotNull(animeHandler), SyncScope("collection", "epoch", "phone"))
    }

    private suspend fun SyncPersistence.finish(source: BackupImportSource) =
        finish(startBackupImport(previewBackupImport(source) { true }) { true })

    private suspend fun SyncPersistence.finish(initial: LocalIncorporationJob): LocalIncorporationJob {
        var job = initial
        var rounds = 0
        while (job.status == LocalIncorporationStatus.RUNNING) {
            check(rounds++ < 100) { "Import stalled" }
            job = resumeBackupImport(job.jobId, 1) { true }
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
        return job
    }

    private companion object {
        const val UTC = 1_700_000_000_123L
    }
}
