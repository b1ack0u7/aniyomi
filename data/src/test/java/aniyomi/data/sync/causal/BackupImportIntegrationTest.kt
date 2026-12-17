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
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class BackupImportIntegrationTest {
    private fun source(
        stack: Stack,
        hash: Char = 'a',
        position: Long = 9,
        history: Long = 1234567,
    ) = BackupImportSource(
        hash.toString().repeat(64),
        stack,
        listOf(
            BackupImportTitle(
                31,
                "/backup",
                "Archive",
                true,
                listOf(BackupImportItem("/item", "Chapter", true, true, position, historyUtcMs = listOf(history))),
                listOf(1),
            ),
        ),
        listOf(BackupImportCategory(1, "Archive", 0)),
    )
    private suspend fun SyncPersistence.finish(
        source: BackupImportSource,
        recover: Boolean = false,
    ): LocalIncorporationJob {
        val preview = previewBackupImport(source) { true }
        var job =
            startBackupImport(preview, if (recover) preview.recoverableHistory.map { it.id }.toSet() else emptySet()) {
                true
            }
        repeat(100) {
            if (job.status != LocalIncorporationStatus.RUNNING) return job
            job = resumeBackupImport(job.jobId, 3) { true }
        }
        error("Import did not finish")
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `file import materializes exact identities without extensions and repeating bytes adds no decisions`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                repository.finish(source(stack)).status shouldBe LocalIncorporationStatus.COMPLETE
                val edition = EditionKey("collection", stack, 31, "/backup")
                val item = ItemKey(edition.id, "/item")
                val state = repository.state()
                state.registers.getValue(FieldRef(Field.FAVORITE, edition.id)).value shouldBe Value.BooleanValue(true)
                state.history.eligibleActivities.values.map { it.occurredAtUtcMs } shouldBe listOf(1234567L)
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "9"
                f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "1"
                f.scalar("SELECT COUNT(*) FROM ${f.itemTable}") shouldBe "1"
                state.items.keys shouldBe setOf(item.id)
                val count = repository.outbox().size
                repository.finish(source(stack)).total shouldBe 0
                repository.outbox().size shouldBe count
                repository.outbox().any { it.operation.payload is RecordActivity } shouldBe false
                repository.outbox().filter { it.operation.payload is ImportDecision }.all {
                    it.operation.origin == Origin.IMPORT
                } shouldBe true
                f.scalar("SELECT COUNT(*) FROM sync_backup_import_manifest")?.toInt()?.let { it > 0 } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local SQL progress survives import as concurrent candidate rather than being overwritten`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (_, item) = f.seed("/backup", "/item", 31)
                f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=4 WHERE id=$item")
                val repository = f.repository()
                repository.finish(source(stack)).status shouldBe LocalIncorporationStatus.COMPLETE
                val values = repository.state().registers.filterKeys { it.kind == Field.POSITION }.values
                    .flatMap { it.candidates }.map { (it.value as Value.PositionValue).position }
                values.size shouldBe 2
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=$item") shouldBe "4"
                f.scalar("PRAGMA integrity_check") shouldBe "ok"
                f.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale preview and ABA cannot create a manifest or outbox`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (_, item) = f.seed("/backup", "/item", 31)
            val repository = f.repository()
            val preview = repository.previewBackupImport(source(stack)) { true }
            f.execute("CREATE TABLE same_item AS SELECT * FROM ${f.itemTable} WHERE id=$item")
            f.execute("DELETE FROM ${f.itemTable} WHERE id=$item")
            f.execute("INSERT INTO ${f.itemTable} SELECT * FROM same_item")
            runCatching { repository.startBackupImport(preview) { true } }.isFailure shouldBe true
            f.scalar("SELECT COUNT(*) FROM sync_backup_import_job") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_backup_import_manifest") shouldBe "0"
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history recovery requires previewed selection observes current barriers and preserves original UTC`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val archive = source(stack)
                repository.finish(archive)
                val edition = EditionKey("collection", stack, 31, "/backup")
                repository.author(ClearHistory(HistoryScope(edition.id)))
                repository.state().history.eligibleActivities shouldBe emptyMap()
                val preview = repository.previewBackupImport(archive) { true }
                preview.recoverableHistory.single().occurredAtUtcMs shouldBe 1234567
                repository.finish(archive).status shouldBe LocalIncorporationStatus.COMPLETE
                repository.state().history.eligibleActivities shouldBe emptyMap()
                repository.finish(archive, recover = true).status shouldBe LocalIncorporationStatus.COMPLETE
                val restored = repository.state().history.eligibleActivities.values.single()
                restored.occurredAtUtcMs shouldBe 1234567
                val decision = repository.outbox().mapNotNull { it.operation.payload as? ImportDecision }
                    .single { it.recoverHistory }
                decision.activity?.observedBarriers?.size shouldBe 1
                repository.finish(archive, recover = true).total shouldBe 0
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed batch rolls back receipts and reopens the same durable work`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            var fail = false
            val repository = f.repository(failpoint = { point ->
                if (fail && point == PersistencePoint.OUTBOX) error("controlled failure")
            })
            val preview = repository.previewBackupImport(source(stack)) { true }
            val job = repository.startBackupImport(preview) { true }
            repository.resumeBackupImport(job.jobId, 1) { true }
            val before = f.scalar("SELECT completed FROM sync_backup_import_job")
            fail = true
            runCatching { repository.resumeBackupImport(job.jobId, 8) { true } }.isFailure shouldBe true
            f.scalar("SELECT completed FROM sync_backup_import_job") shouldBe before
            f.scalar("SELECT COUNT(*) FROM sync_backup_import_manifest") shouldBe "0"
            fail = false
            var result = repository.resumeBackupImport(job.jobId, 8) { true }
            repeat(20) {
                if (result.status ==
                    LocalIncorporationStatus.RUNNING
                ) {
                    result = repository.resumeBackupImport(job.jobId, 8) {
                        true
                    }
                }
            }
            result.status shouldBe LocalIncorporationStatus.COMPLETE
            f.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }
}
