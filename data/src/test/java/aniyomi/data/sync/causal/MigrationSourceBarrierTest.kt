package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MigrationSourceBarrierTest {
    private suspend fun fixture(stack: Stack, block: suspend (SyncSqliteFixture, Long, Long, Long, Long) -> Unit) {
        SyncSqliteFixture(stack).use { f ->
            val (old, oldItem) = f.seed("/old", "/old-item", 31)
            val (target, targetItem) = f.seed("/target", "/target-item", 32)
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$old")
            f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=$oldItem")
            val repository = f.repository()
            var job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            while (job.status == LocalIncorporationStatus.RUNNING) {
                job = repository.resumeLocalIncorporation(job.jobId, 32) { true }
            }
            val edition = EditionKey("collection", stack, 31, "/old")
            repository.author(ClearHistory(HistoryScope(edition.id, null)))
            val child = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
            val date = if (stack == Stack.MANGA) "last_read" else "last_seen"
            f.execute(
                "INSERT INTO ${f.historyTable}($child,$date${if (stack == Stack.MANGA) ",time_read" else ""}) " +
                    "VALUES($oldItem,1234567${if (stack == Stack.MANGA) ",31" else ""})",
            )
            block(f, old, oldItem, target, targetItem)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `source-only clear blocks ghost history transfer without explicit source recovery`(stack: Stack) =
        runBlocking<Unit> {
            fixture(stack) { f, old, oldItem, target, targetItem ->
                val repository = f.repository()
                val snapshot = repository.observeMigration(old, target) { true }
                val plan = repository.planMigration(
                    snapshot,
                    MigrationChoices(
                        true,
                        listOf(MigrationPair(oldItem, targetItem)),
                        history = true,
                    ),
                ) { true }
                plan.sourceRecoverableHistory.size shouldBe 1
                plan.importPreview?.recoverableHistory?.isEmpty() shouldBe true
                val outbox = repository.outbox().size
                shouldThrowAny { repository.commitMigration(plan) { true } }
                repository.outbox().size shouldBe outbox
                val childColumn = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
                f.scalar("SELECT COUNT(*) FROM ${f.historyTable} WHERE $childColumn=$targetItem") shouldBe "0"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$old") shouldBe "1"
                f.scalar("SELECT COUNT(*) FROM sync_migration_receipt") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit observed source recovery transfers original UTC without time or a new session`(stack: Stack) =
        runBlocking<Unit> {
            fixture(stack) { f, old, oldItem, target, targetItem ->
                val repository = f.repository()
                val snapshot = repository.observeMigration(old, target) { true }
                val plan = repository.planMigration(
                    snapshot,
                    MigrationChoices(
                        true,
                        listOf(MigrationPair(oldItem, targetItem)),
                        history = true,
                    ),
                ) { true }
                repository.commitMigration(plan, plan.sourceRecoverableHistory.map { it.id }.toSet()) { true }
                    .complete shouldBe true
                val child = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
                val date = if (stack == Stack.MANGA) "last_read" else "last_seen"
                f.scalar("SELECT $date FROM ${f.historyTable} WHERE $child=$targetItem") shouldBe "1234567"
                if (stack == Stack.MANGA) {
                    f.scalar("SELECT time_read FROM history WHERE chapter_id=$targetItem") shouldBe "0"
                }
                val targetEdition = EditionKey("collection", stack, 32, "/target").id
                repository.state().history.eligibleActivities.values.filter { it.item.editionId == targetEdition }
                    .map { it.occurredAtUtcMs } shouldBe listOf(1234567L)
                val count = repository.outbox().size
                repository.commitMigration(plan, plan.sourceRecoverableHistory.map { it.id }.toSet()) { true }
                    .replayed shouldBe true
                repository.outbox().size shouldBe count
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `eligible source activity that observed barriers is not described as suppressed by an old clear`(stack: Stack) =
        runBlocking<Unit> {
            fixture(stack) { f, old, oldItem, target, targetItem ->
                val repository = f.repository()
                val edition = EditionKey("collection", stack, 31, "/old")
                val item = ItemKey(edition.id, "/old-item")
                val editionCycle = ProgressCycles.editionRoot("collection", stack, edition.id)
                val cycle = CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, item.id))
                val barriers = repository.state().history.barriers.keys
                repository.author(
                    RecordActivity(
                        "eligible-source",
                        item,
                        cycle,
                        1234567,
                        0,
                        barriers,
                        "Source",
                        "Item",
                    ),
                )
                val snapshot = repository.observeMigration(old, target) { true }
                val plan = repository.planMigration(
                    snapshot,
                    MigrationChoices(
                        false,
                        listOf(MigrationPair(oldItem, targetItem)),
                        history = true,
                    ),
                ) { true }
                plan.sourceRecoverableHistory shouldBe emptyList()
                repository.commitMigration(plan) { true }.complete shouldBe true
                repository.state().history.eligibleActivities.values.filter {
                    it.item.editionId == EditionKey("collection", stack, 32, "/target").id
                }.map { it.occurredAtUtcMs } shouldBe listOf(1234567L)
            }
        }
}
