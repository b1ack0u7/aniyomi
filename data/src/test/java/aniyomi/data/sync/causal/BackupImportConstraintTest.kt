package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportCategory
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

class BackupImportConstraintTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fresh preview retires an invalid older plan while preserving its accepted category`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val source = source(stack)
                val first = repository.startBackupImport(repository.previewBackupImport(source) { true }) { true }
                val partial = repository.resumeBackupImport(first.jobId, 2) { true }
                partial.completed shouldBe 2
                f.scalar("SELECT COUNT(*) FROM sync_backup_import_manifest") shouldBe "1"
                val plan = Json.decodeFromString<BackupImportPlan>(
                    requireNotNull(
                        f.scalar("SELECT plan FROM sync_backup_import_job WHERE job_id='${first.jobId}'"),
                    ),
                )
                val invalid = plan.copy(
                    source = plan.source.copy(
                        categories = plan.source.categories + BackupImportCategory(2, "x".repeat(4097), 1),
                    ),
                    units = plan.units.take(2) + IncorporationUnit("category", UUID.randomUUID().toString()) +
                        plan.units.drop(2),
                )
                val encoded = Json.encodeToString(invalid).replace("'", "''")
                f.execute(
                    "UPDATE sync_backup_import_job SET plan='$encoded', total=${invalid.units.size} " +
                        "WHERE job_id='${first.jobId}'",
                )
                val withoutCategories = source.copy(
                    categories = emptyList(),
                    categoriesPresent = false,
                    titles = source.titles.map { it.copy(includeCategories = false) },
                )
                val fresh = repository.previewBackupImport(withoutCategories) { true }
                var next = repository.startBackupImport(fresh) { true }
                repeat(20) {
                    if (next.status == LocalIncorporationStatus.RUNNING) {
                        next = repository.resumeBackupImport(next.jobId, 8) { true }
                    }
                }
                next.status shouldBe LocalIncorporationStatus.COMPLETE
                repository.backupImportJobs().single { it.jobId == first.jobId }.status shouldBe
                    LocalIncorporationStatus.STALE
                f.scalar("SELECT name FROM category WHERE name='Accepted'") shouldBe "Accepted"
                f.scalar("SELECT COUNT(*) FROM sync_backup_import_manifest")!!.toInt().let { it >= 2 } shouldBe true
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "7"
                f.scalar("SELECT COUNT(*) FROM sync_backup_import_job") shouldBe "2"
            }
        }

    private fun source(stack: Stack) = BackupImportSource(
        "a".repeat(64),
        stack,
        listOf(
            BackupImportTitle(
                31,
                "/archive",
                "Archive",
                true,
                listOf(BackupImportItem("/child", "Child", false, false, 7)),
                listOf(1),
            ),
        ),
        listOf(BackupImportCategory(1, "Accepted", 0)),
        seasonsPresent = false,
    )
}
