package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class BackupImportPlanPagingTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `large unicode backup plans reopen resume and redact history with bounded cursor values`(stack: Stack) =
        runBlocking<Unit> {
            val original = SyncSqliteFixture(stack, maxCursorValueBytes = 2 * 1024 * 1024)
            try {
                val source = BackupImportSource(
                    importSourceId = "a".repeat(64),
                    stack = stack,
                    titles = listOf(
                        BackupImportTitle(
                            sourceId = 41,
                            url = "/backup",
                            name = "Biblioteca 漢字 🧭",
                            favorite = true,
                            items = listOf(
                                BackupImportItem(
                                    url = "/child",
                                    name = "Capítulo 漢字 🧭",
                                    completed = true,
                                    bookmark = false,
                                    position = 0,
                                    historyUtcMs = listOf(1_790_000_000_000L),
                                ),
                            ),
                            categories = emptyList(),
                        ),
                    ),
                    categories = emptyList(),
                    exclusions = listOf("警告🧭é|".repeat(600_000)),
                )
                val repository = original.repository()
                val started = repository.startBackupImport(repository.previewBackupImport(source) { true }) { true }
                val planBytes = requireNotNull(
                    original.scalar("SELECT length(CAST(plan AS BLOB)) FROM sync_backup_import_job"),
                ).toLong()
                (planBytes > 5 * 1024 * 1024) shouldBe true
                original.closeConnection()

                SyncSqliteFixture(
                    stack,
                    original.directory,
                    create = false,
                    maxCursorValueBytes = 2 * 1024 * 1024,
                ).use { reopened ->
                    val resumed = reopened.repository()
                    resumed.backupImportJobs().single() shouldBe started
                    val progress = resumed.resumeBackupImport(started.jobId, 1) { true }
                    progress.completed shouldBe 1
                    progress.status shouldBe LocalIncorporationStatus.RUNNING
                    val before = Json.decodeFromString<BackupImportPlan>(
                        requireNotNull(reopened.scalar("SELECT plan FROM sync_backup_import_job")),
                    )
                    before.source shouldBe source

                    resumed.author(ClearHistory(HistoryScope()))
                    val after = Json.decodeFromString<BackupImportPlan>(
                        requireNotNull(reopened.scalar("SELECT plan FROM sync_backup_import_job")),
                    )
                    after.source shouldBe source.copy(
                        titles = source.titles.map { title ->
                            title.copy(items = title.items.map { it.copy(historyUtcMs = emptyList()) })
                        },
                    )
                    reopened.repository().backupImportJobs().single().completed shouldBe progress.completed
                    resumed.state().history.eligibleActivities shouldBe emptyMap()
                    reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                    reopened.scalar("PRAGMA foreign_key_check") shouldBe null
                }
            } finally {
                original.close()
            }
        }
}
