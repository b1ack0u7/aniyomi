package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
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

class MigrationSourceRecoveryTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `source child suppression cannot escape by copying its old UTC to a different edition`(stack: Stack) =
        runBlocking<Unit> {
            fixture(stack) { f, source, sourceItem, destination, destinationItem ->
                val repository = f.repository()
                val observed = repository.observeMigration(source, destination) { true }
                val plan = repository.planMigration(
                    observed,
                    MigrationChoices(true, listOf(MigrationPair(sourceItem, destinationItem)), history = true),
                ) { true }
                val outbox = repository.outbox()
                shouldThrowAny { repository.commitMigration(plan) { true } }
                repository.outbox() shouldBe outbox
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$source") shouldBe "1"
                f.scalar(
                    "SELECT count(*) FROM ${f.historyTable} WHERE ${childColumn(stack)}=$destinationItem",
                ) shouldBe "0"
                f.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `another source child deletion invalidates old recovery and fresh explicit recovery keeps original UTC`(
        stack: Stack,
    ) = runBlocking<Unit> {
        fixture(stack) { f, source, sourceItem, destination, destinationItem ->
            val repository = f.repository()
            val choices = MigrationChoices(false, listOf(MigrationPair(sourceItem, destinationItem)), history = true)
            val observed = repository.observeMigration(source, destination) { true }
            val old = repository.planMigration(observed, choices) { true }
            val consent = old.sourceRecoverableHistory.map { it.id }.toSet()
            consent.isNotEmpty() shouldBe true
            val edition = EditionKey("collection", stack, 31, "/source")
            val item = ItemKey(edition.id, "/source-child")
            repository.author(ClearHistory(HistoryScope(edition.id, item.id)))
            shouldThrowAny { repository.commitMigration(old, consent) { true } }
            f.scalar("SELECT count(*) FROM ${f.historyTable} WHERE ${childColumn(stack)}=$destinationItem") shouldBe "0"
            ghost(f, sourceItem)
            val freshSnapshot = repository.observeMigration(source, destination) { true }
            val fresh = repository.planMigration(freshSnapshot, choices) { true }
            val selected = fresh.sourceRecoverableHistory.map { it.id }.toSet() +
                requireNotNull(fresh.importPreview).recoverableHistory.map { it.id }
            selected.isNotEmpty() shouldBe true
            repository.commitMigration(fresh, selected) { true }.complete shouldBe true
            val dateColumn = if (stack == Stack.MANGA) "last_read" else "last_seen"
            f.scalar(
                "SELECT $dateColumn FROM ${f.historyTable} WHERE ${childColumn(stack)}=$destinationItem",
            ) shouldBe "1700000765432"
            if (stack == Stack.MANGA) {
                f.scalar("SELECT time_read FROM history WHERE chapter_id=$destinationItem") shouldBe "0"
            }
            repository.outbox().none { it.operation.payload is RecordActivity } shouldBe true
            val outbox = repository.outbox()
            repository.commitMigration(fresh, selected) { true }.replayed shouldBe true
            repository.outbox() shouldBe outbox
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `eligible activity that already observes source deletion does not need a recovery decision`(stack: Stack) =
        runBlocking<Unit> {
            fixture(stack) { f, source, sourceItem, destination, destinationItem ->
                val repository = f.repository()
                val edition = EditionKey("collection", stack, 31, "/source")
                val item = ItemKey(edition.id, "/source-child")
                val state = repository.state()
                val editionCycle = state.editionCycles[edition.id] ?: ProgressCycles.editionRoot(
                    "collection",
                    stack,
                    edition.id,
                )
                val cycle = state.itemCycles[item.id] ?: CycleRef(
                    editionCycle,
                    ProgressCycles.itemRoot(editionCycle, item.id),
                )
                repository.author(
                    RecordActivity(
                        "controlled-new-activity",
                        item,
                        cycle,
                        1700000765442,
                        0,
                        state.history.barriers.keys,
                        "Title",
                        "Item",
                    ),
                )
                val before = repository.outbox().count { it.operation.payload is RecordActivity }
                val snapshot = repository.observeMigration(source, destination) { true }
                val plan = repository.planMigration(
                    snapshot,
                    MigrationChoices(false, listOf(MigrationPair(sourceItem, destinationItem)), history = true),
                ) { true }
                repository.commitMigration(plan) { true }.complete shouldBe true
                val dateColumn = if (stack == Stack.MANGA) "last_read" else "last_seen"
                f.scalar(
                    "SELECT $dateColumn FROM ${f.historyTable} WHERE ${childColumn(stack)}=$destinationItem",
                ) shouldBe "1700000765442"
                repository.outbox().count { it.operation.payload is RecordActivity } shouldBe before
            }
        }

    private suspend fun fixture(
        stack: Stack,
        test: suspend (SyncSqliteFixture, Long, Long, Long, Long) -> Unit,
    ) {
        SyncSqliteFixture(stack).use { f ->
            val (source, sourceItem) = f.seed("/source", "/source-child", 31)
            val (destination, destinationItem) = f.seed("/destination", "/destination-child", 32)
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$source")
            val repository = f.repository()
            var job = repository.startLocalIncorporation(repository.previewLocalIncorporation { true }) { true }
            while (job.status == LocalIncorporationStatus.RUNNING) {
                job = repository.resumeLocalIncorporation(job.jobId, 32) { true }
            }
            val edition = EditionKey("collection", stack, 31, "/source")
            val item = ItemKey(edition.id, "/source-child")
            repository.bindEdition(edition, source)
            repository.bindItem(item, sourceItem)
            repository.author(DeclareEdition(edition, "Title", "Controlled source"))
            repository.author(DeclareItem(item, "Item"))
            repository.author(ClearHistory(HistoryScope(edition.id, item.id)))
            ghost(f, sourceItem)
            test(f, source, sourceItem, destination, destinationItem)
        }
    }

    private suspend fun ghost(f: SyncSqliteFixture, item: Long) {
        val dateColumn = if (f.stack == Stack.MANGA) "last_read" else "last_seen"
        f.execute(
            "INSERT OR REPLACE INTO ${f.historyTable}(${childColumn(f.stack)},$dateColumn" +
                "${if (f.stack == Stack.MANGA) ",time_read" else ""}) VALUES($item,1700000765432" +
                "${if (f.stack == Stack.MANGA) ",17" else ""})",
        )
    }

    private fun childColumn(stack: Stack) = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
}
