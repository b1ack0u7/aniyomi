package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class EventStoreRedactionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `control redacts a previously decoded original inside the same store before rebuilding current state`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { sourceFixture ->
                SyncSqliteFixture(stack).use { receiver ->
                    val source = sourceFixture.controlledRepository(authority)
                    val destination = receiver.controlledRepository(authority, "tablet")
                    val keys = sourceFixture.prepare(source)
                    val (title, item) = receiver.seed()
                    destination.bindEdition(keys.edition, title)
                    destination.bindItem(keys.item, item)
                    authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                    val original = source.author(keys.activity("public-original"), operationId = "original")
                    source.outbox().forEach { destination.receive(it.bytes()) }
                    destination.state().history.eligibleActivities.keys shouldBe setOf("public-original")
                    receiver.scalar("SELECT COUNT(*) FROM ${receiver.historyTable}") shouldBe "1"
                    source.author(ClearHistory(HistoryScope()), operationId = "barrier")
                    source.outbox().filter { it.operation.sequence < original.operation.sequence }.forEach {
                        source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                    }
                    val request = source.preparePrivacyControls().single()
                    val receipt = authority.reconcile("account", "phone", request)
                    receipt.outcome shouldBe PrivacyControlOutcome.CANCELLED
                    destination.reconcilePrivacy(request, receipt)
                    val current = destination.state()
                    current.history.eligibleActivities shouldBe emptyMap()
                    current.pendingOperationIds shouldBe emptySet()
                    current.rejected shouldBe emptyMap()
                    destination.checkpoints() shouldBe mapOf("phone" to 4L)
                    destination.outbox() shouldBe emptyList()
                    receiver.scalar("SELECT COUNT(*) FROM ${receiver.historyTable}") shouldBe "0"
                    val raw = receiver.scalar(
                        "SELECT CAST(projection_bytes AS TEXT) FROM sync_event WHERE operation_id='original'",
                    )!!
                    val marker = StoredOperation.decode(raw.toByteArray()).operation.payload as RedactedActivity
                    marker.originalHash shouldBe original.hash
                    raw.contains("Secret activity") shouldBe false
                    val rows = receiver.allTableValues()
                    destination.receive(original.bytes())
                    destination.state() shouldBe current
                    receiver.allTableValues() shouldBe rows
                    receiver.scalar("PRAGMA integrity_check") shouldBe "ok"
                    receiver.scalar("PRAGMA foreign_key_check") shouldBe null
                }
            }
        }
    }

    private suspend fun SyncSqliteFixture.allTableValues(): Map<String, List<List<String?>>> {
        val names = rows(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
            1,
        ).map { requireNotNull(it.single()) }
        return names.associateWith { table ->
            val columns = rows("PRAGMA table_info(\"$table\")", 6).map { requireNotNull(it[1]) }
            val projection = columns.joinToString(",") { "quote(\"$it\")" }
            rows("SELECT $projection FROM \"$table\"", columns.size).sortedBy { it.toString() }
        }
    }
}
