package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource

class HistoryImportTest {
    @ParameterizedTest
    @CsvSource("MANGA,child", "ANIME,child", "MANGA,title", "ANIME,title", "MANGA,stack", "ANIME,stack")
    fun `new guarded barrier scrubs selected recovery plans and reopen requires fresh consent`(
        stack: Stack,
        boundary: String,
    ) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        val repository = fixture.importRepository()
        val source = source(stack)
        repository.finishBackup(
            source.copy(
                titles = source.titles.map { title ->
                    title.copy(items = title.items.map { it.copy(historyUtcMs = emptyList()) })
                },
            ),
        )
        val titleId = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable} WHERE remote_url='/one'"))
            .toLong()
        val childId = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable} WHERE remote_url='/first'"))
            .toLong()
        suspend fun clear(id: String) = repository.clearHistory(
            repository.previewHistoryClear(
                if (boundary == "stack") null else titleId,
                if (boundary == "child") childId else null,
            ) { true },
            id,
        ) { true }
        clear("initial-deletion")
        val preview = repository.previewBackupImport(source) { true }
        val affected = if (boundary == "stack") setOf(FIRST_UTC, SECOND_UTC) else setOf(FIRST_UTC)
        preview.recoverableHistory.map { it.occurredAtUtcMs }.toSet() shouldBe affected
        val job = repository.startBackupImport(preview, preview.recoverableHistory.map { it.id }.toSet()) { true }
        val partial = repository.resumeBackupImport(job.jobId, 1) { true }
        partial.status shouldBe LocalIncorporationStatus.RUNNING
        clear("new-deletion")
        val plan = requireNotNull(fixture.scalar("SELECT plan FROM sync_backup_import_job WHERE job_id='${job.jobId}'"))
        affected.forEach { plan.contains(it.toString()) shouldBe false }
        if (boundary != "stack") plan.contains(SECOND_UTC.toString()) shouldBe true
        fixture.closeConnection()
        SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
            val current = reopened.importRepository()
            current.resumeBackupImport(job.jobId, 8) { true }.status shouldBe LocalIncorporationStatus.STALE
            current.finishBackup(source)
            current.state().history.eligibleActivities.values.map { it.occurredAtUtcMs }.toSet() shouldBe
                if (boundary == "stack") emptySet() else setOf(SECOND_UTC)
            val fresh = current.previewBackupImport(source) { true }
            fresh.recoverableHistory.map { it.occurredAtUtcMs }.toSet() shouldBe affected
            fresh.recoverableHistory.all { it.barriers.size == 2 } shouldBe true
            current.finishBackup(
                current.startBackupImport(fresh, fresh.recoverableHistory.map { it.id }.toSet()) { true },
            )
            current.state().history.eligibleActivities.values.map { it.occurredAtUtcMs }.toSet() shouldBe
                setOf(FIRST_UTC, SECOND_UTC)
            val before = current.outbox()
            current.finishBackup(source)
            current.finishBackup(source.copy(importSourceId = "d".repeat(64)))
            current.outbox() shouldBe before
            current.state().history.eligibleActivities.size shouldBe 2
            current.outbox().none { it.operation.payload is RecordActivity } shouldBe true
            val recoveries = current.outbox().mapNotNull { it.operation.payload as? ImportDecision }
                .filter { it.recoverHistory }
            recoveries.size shouldBe affected.size
            recoveries.all { it.previewBasis.size == 2 && it.activity?.occurredAtUtcMs in affected } shouldBe true
            reopened.scalar("SELECT remote_title FROM ${reopened.titleTable} WHERE id=$titleId") shouldBe "Catalog one"
            reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `title barrier scrubs frozen incorporation history without deleting unrelated catalog or dates`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (first, firstChild) = fixture.seed("/one", "/first", 81)
                val (_, secondChild) = fixture.seed("/two", "/second", 81)
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                val repository = fixture.importRepository()
                repository.finishLocal()
                fixture.insertHistory(firstChild, FIRST_UTC)
                fixture.insertHistory(secondChild, SECOND_UTC)
                val pending = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
                val preview = repository.previewHistoryClear(first, null) { true }
                repository.clearHistory(preview, "clear-pending-incorporation") { true }
                val plans = requireNotNull(fixture.scalar("SELECT group_concat(plan) FROM sync_incorporation_job"))
                plans.contains(FIRST_UTC.toString()) shouldBe false
                plans.contains(SECOND_UTC.toString()) shouldBe true
                repository.resumeLocalIncorporation(pending.jobId, 8) { true }.status shouldBe
                    LocalIncorporationStatus.STALE
                repository.finishLocal()
                repository.state().history.eligibleActivities.values.map { it.occurredAtUtcMs } shouldBe
                    listOf(SECOND_UTC)
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "2"
                fixture.scalar("SELECT count(*) FROM ${fixture.itemTable}") shouldBe "2"
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable} WHERE favorite=1") shouldBe "2"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `completed import deletion keeps only technical receipt without history payload in events or retries`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.importRepository()
                val archive = source(stack)
                repository.finishBackup(archive)
                val original = repository.outbox().filter {
                    (it.operation.payload as? ImportDecision)?.activity != null
                }
                original.size shouldBe 2
                repository.clearHistory(repository.previewHistoryClear(null, null) { true }, "delete-imports") { true }
                repository.state().history.eligibleActivities shouldBe emptyMap()
                original.forEach { operation ->
                    val id = operation.operation.operationId
                    fixture.scalar("SELECT length(original_bytes) FROM sync_outbox WHERE operation_id='$id'") shouldBe
                        "0"
                    fixture.scalar("SELECT original_hash FROM sync_event WHERE operation_id='$id'") shouldBe
                        operation.hash
                    val projection = requireNotNull(
                        fixture.scalar(
                            "SELECT CAST(projection_bytes AS TEXT) FROM sync_event WHERE operation_id='$id'",
                        ),
                    )
                    projection.contains(FIRST_UTC.toString()) shouldBe false
                    projection.contains(SECOND_UTC.toString()) shouldBe false
                    projection.contains("/first") shouldBe false
                    projection.contains("/second") shouldBe false
                    projection.contains("occurredAtUtcMs") shouldBe false
                    projection.contains("editionName") shouldBe false
                    projection.contains("itemName") shouldBe false
                    projection.contains("RedactedActivity") shouldBe true
                }
                val importPlans =
                    requireNotNull(fixture.scalar("SELECT group_concat(plan) FROM sync_backup_import_job"))
                importPlans.contains(FIRST_UTC.toString()) shouldBe false
                importPlans.contains(SECOND_UTC.toString()) shouldBe false
                fixture.rows("SELECT entity_id FROM sync_backup_import_manifest", 1).flatten().filterNotNull().all {
                    FIRST_UTC.toString() !in it && SECOND_UTC.toString() !in it
                } shouldBe true
                repository.finishBackup(archive)
                repository.state().history.eligibleActivities shouldBe emptyMap()
                fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "2"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporated history identifiers and suppression receipts reveal no original UTC or URLs`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (_, child) = fixture.seed("/history-title", "/history-child", 81)
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                fixture.insertHistory(child, FIRST_UTC)
                val repository = fixture.importRepository()
                repository.finishLocal()
                val historical = repository.outbox().single {
                    (it.operation.payload as? ImportDecision)?.activity !=
                        null
                }
                historical.operation.operationId.length shouldBe 64
                historical.operation.operationId.contains(FIRST_UTC.toString()) shouldBe false
                repository.clearHistory(
                    repository.previewHistoryClear(null, null) {
                        true
                    },
                    "delete-incorporated",
                ) { true }
                val marker = requireNotNull(
                    fixture.scalar(
                        "SELECT CAST(projection_bytes AS TEXT) FROM sync_event " +
                            "WHERE operation_id='${historical.operation.operationId}'",
                    ),
                )
                listOf(FIRST_UTC.toString(), "/history-title", "/history-child", "occurredAtUtcMs").forEach {
                    marker.contains(it) shouldBe false
                }
                fixture.scalar("SELECT sum(length(original_bytes)) FROM sync_outbox WHERE suppressed=1") shouldBe "0"
                val plans = requireNotNull(fixture.scalar("SELECT group_concat(plan) FROM sync_incorporation_job"))
                plans.contains(FIRST_UTC.toString()) shouldBe false
                repository.state().history.eligibleActivities shouldBe emptyMap()
                fixture.scalar("SELECT remote_url FROM ${fixture.titleTable}") shouldBe "/history-title"
                fixture.scalar("SELECT remote_url FROM ${fixture.itemTable}") shouldBe "/history-child"
            }
        }

    private fun source(stack: Stack) = BackupImportSource(
        "c".repeat(64),
        stack,
        listOf(
            BackupImportTitle(
                81,
                "/one",
                "Catalog one",
                true,
                listOf(BackupImportItem("/first", "Catalog first", false, true, 9, historyUtcMs = listOf(FIRST_UTC))),
                emptyList(),
            ),
            BackupImportTitle(
                81,
                "/two",
                "Catalog two",
                true,
                listOf(
                    BackupImportItem("/second", "Catalog second", false, true, 13, historyUtcMs = listOf(SECOND_UTC)),
                ),
                emptyList(),
            ),
        ),
        emptyList(),
        categoriesPresent = false,
        seasonsPresent = false,
    )

    private fun SyncSqliteFixture.importRepository(): SyncPersistence {
        val scope = SyncScope("history-import", "epoch", "phone")
        return if (stack == Stack.MANGA) {
            MangaSyncRepository(requireNotNull(mangaHandler), scope)
        } else {
            AnimeSyncRepository(requireNotNull(animeHandler), scope)
        }
    }

    private suspend fun SyncPersistence.finishBackup(source: BackupImportSource) =
        finishBackup(startBackupImport(previewBackupImport(source) { true }) { true })

    private suspend fun SyncPersistence.finishBackup(initial: LocalIncorporationJob) {
        var job = initial
        repeat(50) {
            if (job.status != LocalIncorporationStatus.RUNNING) {
                job.status shouldBe LocalIncorporationStatus.COMPLETE
                return
            }
            job = resumeBackupImport(job.jobId, 8) { true }
        }
        error("Import stalled")
    }

    private suspend fun SyncPersistence.finishLocal() {
        var job = startLocalIncorporation(previewLocalIncorporation { true }) { true }
        repeat(50) {
            if (job.status != LocalIncorporationStatus.RUNNING) {
                job.status shouldBe LocalIncorporationStatus.COMPLETE
                return
            }
            job = resumeLocalIncorporation(job.jobId, 8) { true }
        }
        error("Incorporation stalled")
    }

    private suspend fun SyncSqliteFixture.insertHistory(item: Long, utc: Long) {
        if (stack == Stack.MANGA) {
            execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($item,$utc,0)")
        } else {
            execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($item,$utc)")
        }
    }

    private companion object {
        const val FIRST_UTC = 876543210123L
        const val SECOND_UTC = 876543219876L
    }
}
