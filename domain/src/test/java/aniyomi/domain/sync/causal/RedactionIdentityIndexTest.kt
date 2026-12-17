package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class RedactionIdentityIndexTest {
    private class Fixture(val stack: Stack) {
        private val aliases = listOf(
            EditionKey("collection", stack, 31, "/a"),
            EditionKey("collection", stack, 31, "/b"),
        ).sortedBy { it.id }
        val previous = aliases.last()
        val canonical = aliases.first()
        val other = EditionKey("collection", stack, 31, "/other")
        val child = ItemKey(previous.id, "/child")
        val otherChild = ItemKey(other.id, "/other-child")
        val cycle = root(previous, child)
        val otherCycle = root(other, otherChild)

        private fun root(edition: EditionKey, item: ItemKey): CycleRef {
            val title = ProgressCycles.editionRoot("collection", stack, edition.id)
            return CycleRef(title, ProgressCycles.itemRoot(title, item.id))
        }

        fun phone(sequence: Long, id: String, payload: Payload) = Operation(
            "collection",
            stack,
            "epoch",
            "phone",
            sequence,
            id,
            payload,
            buildMap {
                if (sequence > 1) put("phone", sequence - 1)
                if (sequence >= 4) put("reader", 1)
            },
        )

        val declarations = listOf(
            phone(1, "previous", DeclareEdition(previous, "Previous", "Source")),
            phone(2, "other", DeclareEdition(other, "Other", "Source")),
            phone(3, "other-child", DeclareItem(otherChild, "Other child")),
        )
        private val original = Operation(
            "collection",
            stack,
            "epoch",
            "reader",
            1,
            "redacted",
            RecordActivity("session", child, cycle, 100, 0, emptySet(), "Previous", "Child"),
            mapOf("phone" to 3),
        )
        val marker = original.copy(
            payload = RedactedActivity(
                original.operationId,
                StoredOperation.create(original).hash,
                original.dot,
                "session",
                editionId = previous.id,
                itemId = child.id,
                itemUrlHash = child.urlHash,
                validation = ActivityValidation(cycle, 0, emptySet()),
            ),
        )
        val barrier = phone(4, "clear", ClearHistory(HistoryScope(previous.id)))
        val cut = declarations + marker + barrier

        fun newStart() = Operation(
            "collection",
            stack,
            "epoch",
            "new-reader",
            1,
            "new-start",
            RecordActivity("session", otherChild, otherCycle, 200, 0, emptySet(), "Other", "Other child"),
            mapOf("phone" to 4, "reader" to 1),
        )

        fun position(value: Long): Position = when (stack) {
            Stack.MANGA -> Position.Pages(value)
            Stack.ANIME -> Position.Milliseconds(value * 1000, 660000)
        }
    }

    private fun equivalent(operations: List<Operation>, cancelled: Set<String> = emptySet()): SyncState {
        val expected = SyncReducer.reduceByReplay(operations, cancelled)
        listOf(operations, operations.reversed()).forEach { input ->
            SyncReducer.reduce(input, cancelled) shouldBe expected
            SyncReducer.reduceForOpening(input, cancelled) {} shouldBe expected
        }
        return expected
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `suppressed inception still rejects reuse while cancelled marker cannot manufacture activity`(stack: Stack) {
        val f = Fixture(stack)
        val suppressed = equivalent(f.cut + f.newStart())
        suppressed.rejected["new-start"] shouldBe "reused-activity-id"
        suppressed.history.eligibleActivities shouldBe emptyMap()

        val cancelled = setOf("redacted")
        equivalent(f.cut, cancelled).history.eligibleActivities shouldBe emptyMap()
        val actual = equivalent(f.cut + f.newStart(), cancelled)
        actual.rejected shouldBe emptyMap()
        actual.history.eligibleActivities.keys shouldBe setOf("session")
        actual.history.eligibleActivities.getValue("session").item shouldBe f.otherChild
        actual.history.eligibleActivities.getValue("session").provenance shouldBe setOf("new-start")
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `redaction leaves later progress and reset cycles of another title intact`(stack: Stack) {
        val f = Fixture(stack)
        val title = ProgressCycles.editionSuccessor("collection", stack, f.other.id, f.otherCycle.editionCycleId)
        val next = CycleRef(title, ProgressCycles.itemRoot(title, f.otherChild.id))
        val advance = f.phone(
            6,
            "advance",
            Advance(f.other.id, f.otherChild.id, next, f.position(7), ProgressCycles.forwardBranch(next)),
        )
        val operations = f.cut + listOf(
            f.phone(5, "reset", ResetProgress(f.other.id, base = f.otherCycle)),
            advance,
            f.phone(7, "bookmark", SetBookmark(f.other.id, f.otherChild.id, true)),
            f.phone(
                8,
                "unknown-cycle",
                Advance(
                    f.other.id,
                    f.otherChild.id,
                    CycleRef("unknown-title", "unknown-child"),
                    f.position(8),
                    "unknown-branch",
                ),
            ),
        )
        val state = equivalent(operations)
        state.rejected shouldBe mapOf("unknown-cycle" to "unknown-cycle")
        state.editionCycles[f.other.id] shouldBe title
        state.registers.getValue(FieldRef(Field.POSITION, f.other.id, f.otherChild.id, cycle = next))
            .candidates.single().value shouldBe Value.PositionValue(f.position(7), ProgressCycles.forwardBranch(next))
        state.history.eligibleActivities shouldBe emptyMap()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late alias keeps the child proof retained only in a redaction and preserves canonical cycles`(stack: Stack) {
        val f = Fixture(stack)
        val counterpart = ItemKey(f.canonical.id, f.child.url)
        val operations = f.cut + listOf(
            f.phone(5, "canonical", DeclareEdition(f.canonical, "Canonical", "Source")),
            f.phone(6, "alias", AliasEdition(f.previous, f.canonical, "confirmed-url-change")),
            f.phone(7, "bookmark", SetBookmark(f.canonical.id, counterpart.id, true)),
            f.phone(
                8,
                "advance",
                Advance(f.previous.id, f.child.id, f.cycle, f.position(9), ProgressCycles.forwardBranch(f.cycle)),
            ),
        )
        val state = equivalent(operations)
        state.rejected shouldBe emptyMap()
        state.pendingOperationIds shouldBe emptySet()
        val representative = minOf(f.child.id, counterpart.id)
        state.itemAliases[f.child.id] shouldBe representative
        state.itemAliases[counterpart.id] shouldBe representative
        val title = ProgressCycles.editionRoot("collection", stack, f.canonical.id)
        val canonicalCycle = CycleRef(title, ProgressCycles.itemRoot(title, representative))
        state.itemCycles[representative] shouldBe canonicalCycle
        state.registers.getValue(FieldRef(Field.POSITION, f.canonical.id, representative, cycle = canonicalCycle))
            .candidates.single().value shouldBe
            Value.PositionValue(f.position(9), ProgressCycles.forwardBranch(canonicalCycle))
        state.history.eligibleActivities shouldBe emptyMap()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `redaction fingerprint and legacy inception checks still apply without aliases`(stack: Stack) {
        val f = Fixture(stack)
        val legacy = f.marker.copy(payload = (f.marker.payload as RedactedActivity).copy(validation = null))
        equivalent(f.declarations + legacy + f.barrier + f.newStart())
            .rejected["new-start"] shouldBe "reused-activity-id"

        val invalid = f.marker.copy(payload = (f.marker.payload as RedactedActivity).copy(itemId = "wrong-child"))
        val state = equivalent(f.declarations + invalid)
        state.rejected["redacted"] shouldBe "Wrong item binding"
        state.history.eligibleActivities shouldBe emptyMap()
    }
}
