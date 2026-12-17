package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SyncPersistenceAdversarialTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent authors allocate exactly one contiguous durable dot per intention`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val operations = coroutineScope {
                (1..24).map { number ->
                    async { repo.author(DeclareEdition(EditionKey("collection", stack, 1, "/$number"), "", "")) }
                }.awaitAll()
            }
            operations.map { it.operation.sequence }.sorted() shouldBe (1L..24L).toList()
            repo.checkpoints() shouldBe mapOf("phone" to 24L)
            repo.outbox().map { it.hash }.toSet() shouldBe operations.map { it.hash }.toSet()
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "24"
            f.scalar("SELECT next_sequence FROM sync_scope") shouldBe "25"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ACK failure rolls back deletion and one device cannot acknowledge another local stream`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val phone = f.repository()
                val tablet = f.repository(SyncScope("collection", "epoch", "tablet"))
                val operation = phone.author(DeclareEdition(EditionKey("collection", stack, 1, "/a"), "", ""))
                val failing = f.repository(failpoint = { if (it == PersistencePoint.ACK) error("crash") })
                runCatching { failing.acknowledge(operation.receipt()) }.isFailure shouldBe true
                phone.outbox().single().hash shouldBe operation.hash
                runCatching { tablet.acknowledge(operation.receipt()) }.isFailure shouldBe true
                tablet.outbox() shouldBe emptyList()
                phone.outbox().size shouldBe 1
                phone.acknowledge(operation.receipt())
                phone.outbox() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `generated schema rejects receipt and outbox mutation and privacy suppression reversal`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                val edition = EditionKey("collection", stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                repo.author(DeclareEdition(edition, "", ""))
                repo.author(DeclareItem(item, ""))
                val cycle = rootCycle(edition, item)
                val activity = repo.author(
                    RecordActivity("session", item, cycle, 100, 0, emptySet(), "Secret", "Secret"),
                )
                repo.author(ClearHistory(HistoryScope()))
                val id = activity.operation.operationId
                listOf(
                    "UPDATE sync_event SET original_hash = 'tampered' WHERE operation_id = '$id'",
                    "UPDATE sync_event SET sequence = 100 WHERE operation_id = '$id'",
                    "UPDATE sync_outbox SET original_bytes = X'00' WHERE operation_id = '$id'",
                    "UPDATE sync_outbox SET suppressed = 0 WHERE operation_id = '$id'",
                ).forEach { sql -> runCatching { f.execute(sql) }.isFailure shouldBe true }
                repo.privacyHeld().single().hash shouldBe activity.hash
                f.scalar("SELECT suppressed FROM sync_outbox WHERE operation_id = '$id'") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending redacted checkpoint cannot gain a missing or different start after reopen`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val repo = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repo.author(DeclareEdition(edition, "", ""))
            repo.author(DeclareItem(item, ""))
            val cycle = rootCycle(edition, item)
            val start = remote(
                stack,
                1,
                "start",
                RecordActivity("real-session", item, cycle, 101, 0, emptySet(), "", ""),
            )
            val pending = remote(
                stack,
                2,
                "checkpoint",
                RecordActivity("impostor-session", item, cycle, 102, 1, emptySet(), "SECRET", "SECRET", "start"),
            )
            repo.receive(pending.bytes())
            repo.state().pendingOperationIds shouldBe setOf("checkpoint")
            repo.author(ClearHistory(HistoryScope()))
            val saved = f.directory
            f.closeConnection()
            SyncSqliteFixture(stack, saved, create = false).use { reopened ->
                val next = reopened.repository()
                next.receive(start.bytes())
                next.state().rejected.keys shouldBe setOf("checkpoint")
                next.checkpoints()["remote"] shouldBe 1L
                next.state().history.eligibleActivities shouldBe emptyMap()
                next.receive(pending.bytes())
                next.checkpoints()["remote"] shouldBe 1L
                reopened.scalar(
                    "SELECT COUNT(*) FROM sync_outbox AS o " +
                        "JOIN sync_writer_key AS w ON w.id = o.writer_rowid WHERE w.writer_id = 'remote'",
                ) shouldBe "0"
                reopened.scalar(
                    "SELECT instr(CAST(projection_bytes AS TEXT), 'SECRET') " +
                        "FROM sync_event WHERE operation_id = 'checkpoint'",
                ) shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fresh same collection device cannot impersonate phone stream or reuse its bound row in another epoch`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (title, itemId) = f.seed()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            val repo = f.repository()
            repo.bindEdition(edition, title)
            repo.bindItem(item, itemId)
            val declared = repo.author(DeclareEdition(edition, "", ""))
            val foreign = f.repository(SyncScope("collection", "later-epoch", "phone"))
            runCatching { foreign.bindEdition(edition, title) }.isFailure shouldBe true
            foreign.state().appliedOperationIds shouldBe emptySet()
            val forged = StoredOperation.create(
                declared.operation.copy(
                    sequence = 2,
                    operationId = "forgery",
                    payload = SetFavorite(edition.id, true),
                    context = mapOf("phone" to 1),
                ),
            )
            runCatching { repo.receive(forged.bytes()) }.isFailure shouldBe true
            repo.checkpoints() shouldBe mapOf("phone" to 1L)
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = $title") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `rejected duplicate inception cannot erase legitimate already committed history`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title, child) = f.seed()
            val repo = f.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repo.bindEdition(edition, title)
            repo.bindItem(item, child)
            repo.author(DeclareEdition(edition, "", ""))
            repo.author(DeclareItem(item, ""))
            val valid = repo.author(
                RecordActivity("same-session", item, rootCycle(edition, item), 100, 0, emptySet(), "Good", "Good"),
            )
            val rejected = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "remote",
                    1,
                    "bad-start",
                    RecordActivity("same-session", item, rootCycle(edition, item), 999, 0, emptySet(), "Bad", "Bad"),
                    mapOf("phone" to 3L),
                ),
            )
            repo.receive(rejected.bytes())
            repo.state().rejected.keys shouldBe setOf("bad-start")
            repo.state().history.eligibleActivities.keys shouldBe setOf("same-session")
            repo.state().history.eligibleActivities.getValue("same-session").occurredAtUtcMs shouldBe 100L
            repo.outbox().any { it.hash == valid.hash } shouldBe true
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                reopened.repository().state().history.eligibleActivities.keys shouldBe setOf("same-session")
                reopened.scalar("SELECT COUNT(*) FROM ${reopened.historyTable}") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending duplicate inception cannot erase history before its prefix arrives`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                val edition = EditionKey("collection", stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                repo.author(DeclareEdition(edition, "", ""))
                repo.author(DeclareItem(item, ""))
                val valid = repo.author(
                    RecordActivity("session", item, rootCycle(edition, item), 100, 0, emptySet(), "Good", "Good"),
                )
                val pending = StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "remote",
                        2,
                        "pending-start",
                        RecordActivity("session", item, rootCycle(edition, item), 999, 0, emptySet(), "Bad", "Bad"),
                        mapOf("phone" to 3L, "remote" to 1L),
                    ),
                )
                repo.receive(pending.bytes())
                repo.state().pendingOperationIds shouldBe setOf("pending-start")
                repo.state().history.eligibleActivities.keys shouldBe setOf("session")
                repo.outbox().any { it.hash == valid.hash } shouldBe true
                repo.checkpoints() shouldBe mapOf("phone" to 3L)
            }
        }

    private fun rootCycle(edition: EditionKey, item: ItemKey): CycleRef {
        val root = ProgressCycles.editionRoot("collection", edition.stack, edition.id)
        return CycleRef(root, ProgressCycles.itemRoot(root, item.id))
    }

    private fun remote(stack: Stack, sequence: Long, id: String, payload: Payload) = StoredOperation.create(
        Operation(
            "collection",
            stack,
            "epoch",
            "remote",
            sequence,
            id,
            payload,
            mapOf("phone" to 2L) + if (sequence > 1) mapOf("remote" to sequence - 1) else emptyMap(),
        ),
    )
}
