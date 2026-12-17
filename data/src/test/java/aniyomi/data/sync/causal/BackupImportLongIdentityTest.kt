package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class BackupImportLongIdentityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legal long identities retain names progress and original history through bounded stable activity labels`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val editionUrl = "/" + "a".repeat(4999)
            val itemUrl = "/" + "b".repeat(4999)
            val source = BackupImportSource(
                "d".repeat(64),
                stack,
                listOf(
                    BackupImportTitle(
                        23,
                        editionUrl,
                        "Friendly series",
                        true,
                        listOf(
                            BackupImportItem(
                                itemUrl,
                                "Friendly child",
                                true,
                                true,
                                17,
                                historyUtcMs = listOf(1700000000123L),
                            ),
                        ),
                        emptyList(),
                    ),
                ),
                emptyList(),
                categoriesPresent = false,
                seasonsPresent = false,
            )
            val repository = f.repository()
            var job = repository.startBackupImport(repository.previewBackupImport(source) { true }) { true }
            repeat(20) {
                if (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repository.resumeBackupImport(job.jobId, 8) {
                        true
                    }
                }
            }
            job.status shouldBe LocalIncorporationStatus.COMPLETE
            f.scalar("SELECT remote_url FROM ${f.titleTable}") shouldBe editionUrl
            f.scalar("SELECT remote_url FROM ${f.itemTable}") shouldBe itemUrl
            f.scalar("SELECT remote_title FROM ${f.titleTable}") shouldBe "Friendly series"
            f.scalar("SELECT remote_name FROM ${f.itemTable}") shouldBe "Friendly child"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable}") shouldBe "17"
            val history = repository.state().history.eligibleActivities.values.single()
            history.occurredAtUtcMs shouldBe 1700000000123L
            val edition = EditionKey("collection", stack, 23, editionUrl)
            val item = ItemKey(edition.id, itemUrl)
            history.item shouldBe item
            val imported = repository.outbox().mapNotNull { it.operation.payload as? ImportDecision }
                .single { it.activity != null }
            imported.activity?.editionName shouldBe edition.id
            imported.activity?.itemName shouldBe item.id
            val before = repository.outbox().map { it.hash }
            val repeated = repository.startBackupImport(repository.previewBackupImport(source) { true }) { true }
            repeated.status shouldBe LocalIncorporationStatus.COMPLETE
            repository.outbox().map { it.hash } shouldBe before
        }
    }
}
