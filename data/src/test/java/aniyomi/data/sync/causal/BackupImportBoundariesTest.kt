package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportEdition
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class BackupImportBoundariesTest {
    @Test
    fun `anime child referencing an excluded Local parent imports without publishing the excluded relation`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val repository = f.repository()
                val file = source(Stack.ANIME).let { source ->
                    source.copy(
                        seasonsPresent = true,
                        titles = source.titles.map { it.copy(parent = BackupImportEdition(0, "/local")) } +
                            BackupImportTitle(0, "/local", "Local parent", true, emptyList(), emptyList()),
                    )
                }
                val preview = repository.previewBackupImport(file) { true }
                preview.exclusions.any { it.contains("Season references") } shouldBe true
                repository.finish(repository.startBackupImport(preview) { true })
                f.scalar("SELECT COUNT(*) FROM anime") shouldBe "1"
                f.scalar("SELECT COUNT(*) FROM anime WHERE source_id=0") shouldBe "0"
                repository.state().organization.registers.keys.none {
                    it.kind == Field.SEASON_PARENT || it.kind == Field.SEASON_ORDER
                } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category order observes a newly inserted category even when its local id was reused`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                f.seedCategory(5, "Before", 2)
                val repository = f.repository()
                val file = source(stack)
                repository.finish(repository.startBackupImport(repository.previewBackupImport(file) { true }) { true })
                f.execute("DELETE FROM category WHERE id=5")
                f.seedCategory(5, "New identity", 2)
                val next = file.copy(importSourceId = "c".repeat(64))
                val preview = repository.previewBackupImport(next) { true }
                val newIdentity = preview.localPreview.categoryIdentities.getValue(5)
                repository.finish(repository.startBackupImport(preview) { true })
                val order = repository.state().organization.registers.getValue(FieldRef(Field.CATEGORY_ORDER))
                order.candidates.any { newIdentity in (it.value as Value.IdsValue).ids } shouldBe true
                repository.categoryBindings()[newIdentity] shouldBe 5L
                f.scalar("SELECT name FROM category WHERE id=5") shouldBe "New identity"
            }
        }

    private fun source(stack: Stack) = BackupImportSource(
        "b".repeat(64),
        stack,
        listOf(
            BackupImportTitle(
                41,
                "/remote",
                "Remote",
                true,
                listOf(BackupImportItem("/child", "Child", false, false, 8)),
                emptyList(),
            ),
        ),
        emptyList(),
        categoriesPresent = false,
        seasonsPresent = false,
    )

    private suspend fun SyncPersistence.finish(initial: LocalIncorporationJob) {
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
}
