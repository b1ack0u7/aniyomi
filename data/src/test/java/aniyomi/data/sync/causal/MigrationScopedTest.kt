package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MigrationScopedTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `outbox failure rolls back destination source and migration receipt before exact retry`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (source, sourceItem) = f.seed("/source", "/source-child", 31)
                val (destination, destinationItem) = f.seed("/target", "/target-child", 32)
                f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$source")
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=$sourceItem")
                var fail = false
                val repository = f.repository(failpoint = {
                    if (fail && it == PersistencePoint.OUTBOX) error("controlled migration outbox failure")
                })
                val snapshot = repository.observeMigration(source, destination) { true }
                val plan = repository.planMigration(
                    snapshot,
                    MigrationChoices(true, listOf(MigrationPair(sourceItem, destinationItem))),
                ) { true }
                fail = true
                shouldThrowAny { repository.commitMigration(plan) { true } }
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$source") shouldBe "1"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$destination") shouldBe "0"
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$destinationItem") shouldBe "0"
                f.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "0"
                repository.outbox() shouldBe emptyList()
                fail = false
                repository.commitMigration(plan) { true }.complete shouldBe true
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$source") shouldBe "0"
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$destinationItem") shouldBe "1"
                val committed = repository.outbox()
                repository.commitMigration(plan) { true }.replayed shouldBe true
                repository.outbox() shouldBe committed
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category lifetime replacement after plan cannot apply membership to its new meaning`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (source, _) = f.seed("/source", "/source-child", 31)
                val (destination, _) = f.seed("/target", "/target-child", 32)
                f.seedCategory(9, "Observed category")
                f.execute("INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES ($source,9)")
                f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$source")
                val repository = f.repository()
                val snapshot = repository.observeMigration(source, destination) { true }
                val plan = repository.planMigration(snapshot, MigrationChoices(true, categories = true)) { true }
                f.execute("DELETE FROM category WHERE id=9")
                f.seedCategory(9, "Observed category")
                shouldThrowAny { repository.commitMigration(plan) { true } }
                f.scalar("SELECT count(*) FROM ${f.membershipTable} WHERE ${f.titleTable}_id=$destination") shouldBe "0"
                f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$source") shouldBe "1"
                repository.outbox() shouldBe emptyList()
                f.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history recovery requires a current barrier preview and keeps original UTC without activity`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                repository.author(ClearHistory(HistoryScope()))
                val (source, sourceItem) = f.seed("/source", "/source-child", 31)
                val (destination, destinationItem) = f.seed("/target", "/target-child", 32)
                val childColumn = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
                val dateColumn = if (stack == Stack.MANGA) "last_read" else "last_seen"
                val extraColumn = if (stack == Stack.MANGA) ",time_read" else ""
                val extraValue = if (stack == Stack.MANGA) ",0" else ""
                f.execute(
                    "INSERT INTO ${f.historyTable}($childColumn,$dateColumn$extraColumn) " +
                        "VALUES($sourceItem,1700000123456$extraValue)",
                )
                val choices = MigrationChoices(
                    false,
                    listOf(MigrationPair(sourceItem, destinationItem)),
                    history = true,
                )
                val observed = repository.observeMigration(source, destination) { true }
                val old = repository.planMigration(observed, choices) { true }
                val oldHistory = requireNotNull(old.importPreview).recoverableHistory
                oldHistory.any { it.titleUrl == "/target" && it.occurredAtUtcMs == 1700000123456L } shouldBe true
                repository.author(ClearHistory(HistoryScope()))
                shouldThrowAny { repository.commitMigration(old, oldHistory.map { it.id }.toSet()) { true } }
                f.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "0"
                val freshSnapshot = repository.observeMigration(source, destination) { true }
                val fresh = repository.planMigration(freshSnapshot, choices) { true }
                val recover = requireNotNull(fresh.importPreview).recoverableHistory.filter { it.titleUrl == "/target" }
                recover.map { it.occurredAtUtcMs } shouldBe listOf(1700000123456L)
                repository.commitMigration(fresh, recover.map { it.id }.toSet()) { true }.complete shouldBe true
                f.scalar("SELECT $dateColumn FROM ${f.historyTable} WHERE $childColumn=$destinationItem") shouldBe
                    "1700000123456"
                repository.outbox().none { it.operation.payload is RecordActivity } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reopening database after response loss recognizes the same committed receipt`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val f = SyncSqliteFixture(stack)
        var originalClosed = false
        try {
            val (source, sourceItem) = f.seed("/source", "/source-child", 31)
            val (destination, destinationItem) = f.seed("/target", "/target-child", 32)
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$source")
            f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=$sourceItem")
            val repository = f.repository()
            val snapshot = repository.observeMigration(source, destination) { true }
            val plan = repository.planMigration(
                snapshot,
                MigrationChoices(true, listOf(MigrationPair(sourceItem, destinationItem))),
            ) { true }
            repository.commitMigration(plan) { true }.complete shouldBe true
            val committedIds = repository.outbox().map { it.operation.operationId }
            f.closeConnection()
            originalClosed = true
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val resumed = reopened.repository()
                resumed.commitMigration(plan) { true }.replayed shouldBe true
                resumed.outbox().map { it.operation.operationId } shouldBe committedIds
                reopened.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "1"
                resumed.observeMigration(source, destination) { true }.previousReceipts shouldBe listOf(plan.id)
            }
        } finally {
            if (!originalClosed) f.close()
        }
    }
}
