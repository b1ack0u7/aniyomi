package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SnapshotJournalRegressionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `snapshot preserves backup journals and local reference boundaries`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.repository()
                val source = source(stack)
                repo.finishImport(source)
                fixture.seedCategory(91, "Local setting category")
                fixture.execute("DELETE FROM category WHERE id=91")
                val journals = fixture.journals()
                val wire = repo.outbox().map { it.bytes().toList() }
                val state = repo.state()
                val checkpoints = repo.checkpoints()
                val snapshot = repo.prepareSnapshot { true }
                repo.completeSnapshot(snapshot.snapshotId)
                repo.activateSnapshot(repo.previewSnapshot(snapshot.snapshotId) { true }) { true }
                fixture.journals() shouldBe journals
                repo.outbox().map { it.bytes().toList() } shouldBe wire
                repo.checkpoints() shouldBe checkpoints
                repo.state() shouldBe state
                repo.finishImport(source)
                repo.outbox().map { it.bytes().toList() } shouldBe wire
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new clear scrubs recovered import and invalidates frozen chunks before reopen`(stack: Stack) =
        runBlocking<Unit> {
            val fixture = SyncSqliteFixture(stack)
            val directory = fixture.directory
            val repo = fixture.repository()
            val source = source(stack)
            repo.finishImport(source)
            repo.author(ClearHistory(HistoryScope()), operationId = "initial-clear")
            val recovery = repo.previewBackupImport(source) { true }
            recovery.recoverableHistory.map { it.occurredAtUtcMs } shouldBe listOf(HISTORY_UTC)
            var job = repo.startBackupImport(recovery, recovery.recoverableHistory.map { it.id }.toSet()) { true }
            repeat(20) {
                if (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repo.resumeBackupImport(job.jobId, 8) { true }
                }
            }
            job.status shouldBe LocalIncorporationStatus.COMPLETE
            repo.state().history.eligibleActivities.values.map { it.occurredAtUtcMs } shouldBe listOf(HISTORY_UTC)
            val snapshot = repo.prepareSnapshot { true }
            repo.completeSnapshot(snapshot.snapshotId)
            val review = repo.previewSnapshot(snapshot.snapshotId) { true }
            repo.author(ClearHistory(HistoryScope()), operationId = "clear-recovered-import")
            runCatching { repo.activateSnapshot(review) { true } }.isFailure shouldBe true
            fixture.scalar("SELECT count(*) FROM sync_snapshot_chunk") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM sync_snapshot_job WHERE source IS NOT NULL") shouldBe "0"
            fixture.closeConnection()
            SyncSqliteFixture(stack, directory, create = false).use { reopened ->
                val current = reopened.repository()
                current.state().history.eligibleActivities shouldBe emptyMap()
                current.snapshots().single().phase shouldBe SnapshotPhase.INVALID
                current.finishImport(source)
                current.state().history.eligibleActivities shouldBe emptyMap()
                current.outbox().any { it.operation.operationId == "clear-recovered-import" } shouldBe true
                reopened.scalar("SELECT sum(length(original_bytes)) FROM sync_outbox WHERE suppressed=1") shouldBe "0"
                reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    private fun source(stack: Stack) = BackupImportSource(
        "a".repeat(64),
        stack,
        listOf(
            BackupImportTitle(
                63,
                "/snapshot-title",
                "Snapshot title",
                true,
                listOf(
                    BackupImportItem(
                        "/snapshot-item",
                        "Snapshot item",
                        false,
                        true,
                        12,
                        historyUtcMs = listOf(HISTORY_UTC),
                    ),
                ),
                emptyList(),
            ),
        ),
        emptyList(),
        categoriesPresent = false,
        seasonsPresent = false,
    )

    private suspend fun SyncPersistence.finishImport(source: BackupImportSource) {
        var job = startBackupImport(previewBackupImport(source) { true }) { true }
        repeat(30) {
            if (job.status != LocalIncorporationStatus.RUNNING) {
                job.status shouldBe LocalIncorporationStatus.COMPLETE
                return
            }
            job = resumeBackupImport(job.jobId, 8) { true }
        }
        error("Controlled import did not finish")
    }

    private suspend fun SyncPersistence.completeSnapshot(id: String) {
        repeat(30) {
            val job = resumeSnapshot(id) { true }
            if (job.phase == SnapshotPhase.VERIFIED) return
        }
        error("Controlled snapshot did not finish")
    }

    private suspend fun SyncSqliteFixture.journals(): Map<String, List<List<String?>>> =
        listOf(
            "sync_backup_import_job",
            "sync_backup_import_manifest",
            "sync_backup_import_observation",
            "sync_backup_import_projection",
            "sync_incorporation_job",
            "sync_incorporation_receipt",
            "sync_category_reference_boundary",
            "sync_category_local_identity",
        ).associateWith { table ->
            val columns = rows("PRAGMA table_info($table)", 6).size
            rows("SELECT * FROM $table ORDER BY 1,2", columns)
        }

    private companion object {
        const val HISTORY_UTC = 1823847625834L
    }
}
