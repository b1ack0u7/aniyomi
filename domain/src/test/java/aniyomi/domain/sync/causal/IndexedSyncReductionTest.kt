package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import kotlin.random.Random

class IndexedSyncReductionTest {
    @Test
    fun `indexed waves match replay for late identity proofs gaps rejections and cycles`() {
        Stack.entries.forEach { stack ->
            val title = EditionKey("collection", stack, 1, "/title")
            val alias = title.copy(url = "/alias")
            val item = ItemKey(title.id, "/item")
            val canonicalItem = ItemKey(minOf(title.id, alias.id), item.url)
            val operations = listOf(
                operation(stack, "early-favorite", SetFavorite(title.id, false)),
                operation(stack, "late-title", DeclareEdition(title, "Title", "Source")),
                operation(stack, "item", DeclareItem(item, "Item")),
                operation(stack, "alias", AliasEdition(title, alias, "evidence")),
                operation(stack, "bookmark", SetBookmark(alias.id, canonicalItem.id, false)),
                operation(stack, "first", SetFavorite(title.id, true), context = mapOf("bookmark" to 1)),
                operation(stack, "nonclosed", SetFavorite(title.id, false), context = mapOf("first" to 1)),
                operation(stack, "gap", DeclareItem(item, "Not yet"), sequence = 2, context = mapOf("gap" to 1)),
                operation(stack, "left", SetFavorite(title.id, true), context = mapOf("right" to 1)),
                operation(stack, "right", SetFavorite(title.id, true), context = mapOf("left" to 1)),
                operation(stack, "ancestor", SetFavorite(title.id, true), context = mapOf("left" to 1)),
                operation(stack, "absent", SetFavorite("unknown-title", true)),
            )
            val expected = SyncReducer.reduceByReplay(operations)
            expected.pendingOperationIds shouldBe setOf("absent", "gap")
            expected.rejected shouldBe mapOf(
                "ancestor" to "causal-cycle",
                "left" to "causal-cycle",
                "right" to "causal-cycle",
                "nonclosed" to "nonclosed-context",
            )
            ("bookmark" in expected.appliedOperationIds) shouldBe true
            repeat(12) { seed -> SyncReducer.reduce(operations.shuffled(Random(seed))) shouldBe expected }
        }
    }

    @Test
    fun `title projection preserves reset values and concurrent candidates across writers`() {
        Stack.entries.forEach { stack ->
            val title = EditionKey("collection", stack, 1, "/title")
            val other = title.copy(url = "/other")
            val item = ItemKey(title.id, "/item")
            val editionRoot = ProgressCycles.editionRoot("collection", stack, title.id)
            val root = CycleRef(editionRoot, ProgressCycles.itemRoot(editionRoot, item.id))
            val afterReset = CycleRef(
                editionRoot,
                ProgressCycles.itemSuccessor("collection", stack, title.id, item.id, root),
            )
            val source = "f".repeat(64)
            val previous = listOf(
                operation(stack, "title", DeclareEdition(title, "Title", "Source")),
                operation(stack, "item", DeclareItem(item, "Item")),
                operation(stack, "other", DeclareEdition(other, "Other", "Source")),
                operation(stack, "reset", ResetProgress(title.id, item.id, root)),
                operation(stack, "mark", SetBookmark(title.id, item.id, true)),
                operation(stack, "unmark", SetBookmark(title.id, item.id, false)),
            )
            val position = if (stack == Stack.MANGA) Position.Pages(0) else Position.Milliseconds(0)
            val positionField = FieldRef(Field.POSITION, title.id, item.id, cycle = afterReset)
            val bookmarkField = FieldRef(Field.BOOKMARK, title.id, item.id)
            val completionField = FieldRef(Field.COMPLETION, title.id, item.id, cycle = afterReset)
            val cutoff = previous.associate { it.deviceId to it.sequence }
            val changes = listOf(
                operation(
                    stack,
                    "restore",
                    ImportDecision(
                        source,
                        "position",
                        setOf("reset"),
                        positionField,
                        Value.PositionValue(position, ProgressCycles.importBranch(source, "position")),
                    ),
                    context = cutoff,
                    basis = setOf("reset"),
                ),
                operation(
                    stack,
                    "restore-completion",
                    ImportDecision(source, "completion", setOf("reset"), completionField, Value.BooleanValue(false)),
                    device = "restore",
                    sequence = 2,
                    context = cutoff + ("restore" to 1L),
                    basis = setOf("reset"),
                ),
            )
            val expected = SyncReducer.reduceByReplay(previous + changes)
            expected.rejected shouldBe emptyMap()
            val full = SyncReducer.reduce(previous + changes)
            full shouldBe expected
            val scope = previous.filter { SyncReducer.reviewedEditionId(it.payload) == title.id }
            val projection = requireNotNull(SyncReducer.projectReviewedEdition(title.id, scope, changes, cutoff))
            SyncReducer.projectReviewedEdition(title.id, scope.reversed(), changes, cutoff) shouldBe projection
            projection.registers shouldBe expected.registers.filterKeys { it.editionId == title.id }
            projection.items shouldBe expected.items
            projection.itemCycles shouldBe expected.itemCycles
            projection.blockedEditions shouldBe setOf(title.id)
            projection.appliedOperationIds shouldBe (expected.appliedOperationIds - "other")
            projection.registers.getValue(completionField).value shouldBe Value.BooleanValue(false)
            projection.registers.getValue(bookmarkField).provenance shouldBe setOf("mark", "unmark")

            val encoded = ReviewedEditionProjectionCodec.encode(title.id, projection)
            ReviewedEditionProjectionCodec.decode(title.id, encoded) shouldBe projection
            ReviewedEditionProjectionCodec.decode(other.id, encoded) shouldBe null
            ReviewedEditionProjectionCodec.decode(title.id, encoded.substringAfter('\n')) shouldBe null
            val unknownEnvelope = encoded.replaceFirst("reviewed/1 ", "reviewed/2 ")
            ReviewedEditionProjectionCodec.decode(title.id, unknownEnvelope) shouldBe null
            ReviewedEditionProjectionCodec.decode(title.id, encoded + " ") shouldBe null
            val newer = encoded.replaceFirst(Regex("\"version\":[0-9]+"), "\"version\":100")
            ReviewedEditionProjectionCodec.decode(title.id, newer) shouldBe null

            val nonCurrent = changes.first().copy(context = cutoff - "other")
            SyncReducer.projectReviewedEdition(title.id, scope, listOf(nonCurrent), cutoff) shouldBe null
            val crossTitle = operation(stack, "erase", ClearHistory(HistoryScope()), context = cutoff)
            SyncReducer.projectReviewedEdition(title.id, scope, listOf(crossTitle), cutoff) shouldBe null
        }
    }

    private fun operation(
        stack: Stack,
        id: String,
        payload: Payload,
        device: String = id,
        sequence: Long = 1,
        context: Map<String, Long> = emptyMap(),
        basis: Set<String> = emptySet(),
    ) = Operation("collection", stack, "epoch", device, sequence, id, payload, context, basis)
}
