package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class BackupImportMetadataTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `related concurrent archives with renamed metadata preserve one original history observation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { phone ->
                SyncSqliteFixture(stack).use { tablet ->
                    val first = source(stack)
                    val second = first.copy(
                        importSourceId = "b".repeat(64),
                        titles = first.titles.map { title ->
                            title.copy(
                                name = "Renamed series",
                                items = title.items.map { it.copy(name = "Renamed child") },
                            )
                        },
                    )
                    val a = phone.repository(SyncScope("collection", "epoch", "phone"))
                    val b = tablet.repository(SyncScope("collection", "epoch", "tablet"))
                    a.finish(first)
                    b.finish(second)
                    val aOutbox = a.outbox()
                    val bOutbox = b.outbox()
                    aOutbox.forEach { b.receive(it.bytes()) }
                    bOutbox.forEach { a.receive(it.bytes()) }
                    for (repository in listOf(a, b)) {
                        val history = repository.state().history
                        history.invalidActivities shouldBe emptySet()
                        history.eligibleActivities.size shouldBe 1
                        history.eligibleActivities.values.single().occurredAtUtcMs shouldBe 1700000000123L
                    }
                    phone.scalar("SELECT remote_title FROM ${phone.titleTable}") shouldBe "Original series"
                    tablet.scalar("SELECT remote_title FROM ${tablet.titleTable}") shouldBe "Renamed series"
                }
            }
        }

    private fun source(stack: Stack) = BackupImportSource(
        "a".repeat(64),
        stack,
        listOf(
            BackupImportTitle(
                63,
                "/series",
                "Original series",
                true,
                listOf(
                    BackupImportItem(
                        "/child",
                        "Original child",
                        false,
                        false,
                        4,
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

    private suspend fun SyncPersistence.finish(source: BackupImportSource) {
        var job = startBackupImport(previewBackupImport(source) { true }) { true }
        repeat(30) {
            if (job.status != LocalIncorporationStatus.RUNNING) {
                job.status shouldBe LocalIncorporationStatus.COMPLETE
                return
            }
            job = resumeBackupImport(job.jobId, 8) { true }
        }
        error("Import stalled")
    }
}
