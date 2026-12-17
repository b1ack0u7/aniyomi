package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PersistenceRedactionTest {
    private class Fixture(val stack: Stack) {
        val edition = EditionKey("collection", stack, 7, "/title")
        val item = ItemKey(edition.id, "/item")
        private val root = ProgressCycles.editionRoot("collection", stack, edition.id)
        val cycle = CycleRef(root, ProgressCycles.itemRoot(root, item.id))
        val declarations = listOf(
            Operation(
                "collection",
                stack,
                "epoch",
                "fixture",
                1,
                "edition",
                DeclareEdition(edition, "Title", "Source"),
            ),
            Operation(
                "collection",
                stack,
                "epoch",
                "fixture",
                2,
                "item",
                DeclareItem(item, "Item"),
                context = mapOf("fixture" to 1),
            ),
        )
        fun activity(
            id: String,
            checkpoint: Long = 0,
            cycle: CycleRef = this.cycle,
            observed: Set<String> = emptySet(),
            start: String? = null,
        ) = Operation(
            "collection",
            stack,
            "epoch",
            "reader",
            checkpoint + 1,
            id,
            RecordActivity(
                "activity", item, cycle, 100 + checkpoint, checkpoint, observed,
                "Activity title", "Activity item", start,
            ),
            context = mapOf("fixture" to 2, "reader" to checkpoint),
        )
        fun marker(operation: Operation): Operation {
            val activity = operation.payload as RecordActivity
            return operation.copy(
                payload = RedactedActivity(
                    operation.operationId,
                    StoredOperation.create(operation).hash,
                    operation.dot,
                    activity.activityId,
                    editionId = activity.item.editionId,
                    itemId = activity.item.id,
                    itemUrlHash = activity.item.urlHash,
                    validation = ActivityValidation(
                        activity.cycle,
                        activity.checkpoint,
                        activity.observedBarriers,
                        activity.startOperationId,
                    ),
                ),
            )
        }
        fun barrier() = Operation(
            "collection",
            stack,
            "epoch",
            "eraser",
            1,
            "barrier",
            ClearHistory(HistoryScope()),
            context = mapOf("fixture" to 2, "reader" to 2),
        )
    }

    @Test
    fun `redacted pending checkpoint still rejects an unknown inception`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val invalid = f.activity("checkpoint", 1, start = "missing")
                .copy(sequence = 1, context = mapOf("fixture" to 2))
            SyncReducer.reduce(f.declarations + invalid).rejected[invalid.operationId] shouldBe "unknown-activity-start"
            SyncReducer.reduce(f.declarations + f.marker(invalid)).rejected[invalid.operationId] shouldBe
                "unknown-activity-start"
        }
    }

    @Test
    fun `redacted checkpoint preserves cycle validation against inception`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val start = f.activity("start")
            val invalid = f.activity("checkpoint", 1, cycle = CycleRef("other", "other"), start = "start")
            SyncReducer.reduce(f.declarations + listOf(start, invalid)).rejected[invalid.operationId] shouldBe
                "changed-activity-identity"
            SyncReducer.reduce(f.declarations + listOf(f.marker(start), f.marker(invalid)))
                .rejected[invalid.operationId] shouldBe "changed-activity-identity"
        }
    }

    @Test
    fun `redacted checkpoint preserves observed barriers against inception`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val start = f.activity("start")
            val barrier = Operation(
                "collection",
                stack,
                "epoch",
                "eraser",
                1,
                "barrier",
                ClearHistory(HistoryScope()),
                context = mapOf("fixture" to 2, "reader" to 1),
            )
            val invalid = f.activity("checkpoint", 1, observed = setOf("barrier"), start = "start")
                .copy(context = mapOf("fixture" to 2, "reader" to 1, "eraser" to 1))
            SyncReducer.reduce(f.declarations + listOf(start, barrier, invalid)).rejected[invalid.operationId] shouldBe
                "changed-activity-identity"
            SyncReducer.reduce(f.declarations + listOf(f.marker(start), barrier, f.marker(invalid)))
                .rejected[invalid.operationId] shouldBe "changed-activity-identity"
        }
    }

    @Test
    fun `redacted activity cannot claim an unobserved barrier`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val invalid = f.activity("start", observed = setOf("missing"))
            SyncReducer.reduce(f.declarations + invalid).rejected[invalid.operationId] shouldBe
                "unobserved-history-barrier"
            SyncReducer.reduce(f.declarations + f.marker(invalid)).rejected[invalid.operationId] shouldBe
                "unobserved-history-barrier"
        }
    }

    @Test
    fun `validated redaction replay matches suppressed original events`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val start = f.activity("start")
            val checkpoint = f.activity("checkpoint", 1, start = "start")
            val original = SyncReducer.reduce(f.declarations + listOf(start, checkpoint, f.barrier())).normalized()
            val redacted = SyncReducer.reduce(
                f.declarations + listOf(f.marker(start), f.marker(checkpoint), f.barrier()),
            )
                .normalized()
            redacted shouldBe original
            redacted.appliedOperationIds shouldBe setOf("edition", "item", "start", "checkpoint", "barrier")
        }
    }

    @Test
    fun `legacy redaction wire remains byte stable when validation proof absent`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val marker = f.marker(f.activity("start"))
            val legacy = marker.copy(payload = (marker.payload as RedactedActivity).copy(validation = null))
            StoredOperation.create(legacy).bytes().toString(Charsets.UTF_8).contains("validation") shouldBe false
            StoredOperation.decode(StoredOperation.create(marker).bytes()).operation shouldBe marker
        }
    }
}
