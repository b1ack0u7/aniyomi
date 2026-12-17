package aniyomi.domain.sync.causal

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CancelledProjectionTest {
    private class Fixture(val stack: Stack) {
        val edition = EditionKey("collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        val other = ItemKey(edition.id, "/other")
        private val root = ProgressCycles.editionRoot("collection", stack, edition.id)
        fun cycle(item: ItemKey) = CycleRef(root, ProgressCycles.itemRoot(root, item.id))
        val declarations = listOf(
            Operation("collection", stack, "epoch", "setup", 1, "edition", DeclareEdition(edition, "Title", "Source")),
            Operation(
                "collection",
                stack,
                "epoch",
                "setup",
                2,
                "item",
                DeclareItem(item, "Item"),
                context = mapOf("setup" to 1),
            ),
            Operation(
                "collection",
                stack,
                "epoch",
                "setup",
                3,
                "other",
                DeclareItem(other, "Other"),
                context = mapOf("setup" to 2),
            ),
        )
        fun activity(
            item: ItemKey = this.item,
        ) = RecordActivity("same-session", item, cycle(item), 100, 0, emptySet(), "Title", "Item")
        fun record(item: ItemKey = this.item) = Operation(
            "collection",
            stack,
            "epoch",
            "reader",
            1,
            "legitimate",
            activity(item),
            context = mapOf("setup" to 3),
        )
        fun marker() = Operation(
            "collection",
            stack,
            "epoch",
            "cancelled",
            1,
            "cancelled-op",
            RedactedActivity(
                "cancelled-op",
                "a".repeat(64),
                Dot("cancelled", stack, 1),
                "same-session",
                editionId = edition.id,
                itemId = item.id,
                itemUrlHash = item.urlHash,
                validation = ActivityValidation(cycle(item), 0, emptySet()),
            ),
            context = mapOf("setup" to 3),
        )
        fun later() = Operation(
            "collection",
            stack,
            "epoch",
            "cancelled",
            2,
            "later",
            CreateCategory("category", "Later"),
            context = mapOf("setup" to 3, "cancelled" to 1),
        )
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ordinary operation cannot claim terminal cancellation status`(stack: Stack) {
        val f = Fixture(stack)
        shouldThrow<IllegalArgumentException> {
            SyncReducer.reduce(f.declarations + f.record(), setOf("legitimate"))
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled projection cannot suppress a concurrent unrelated session token while legacy redaction does`(
        stack: Stack,
    ) {
        val f = Fixture(stack)
        val operations = f.declarations + f.marker() + f.record(f.other)
        SyncReducer.reduce(operations).history.eligibleActivities shouldBe emptyMap()
        val cancelled = SyncReducer.reduce(operations, setOf("cancelled-op"))
        cancelled.rejected shouldBe emptyMap()
        cancelled.history.eligibleActivities.keys shouldBe setOf("same-session")
        cancelled.history.eligibleActivities.getValue("same-session").item shouldBe f.other
        cancelled.appliedOperationIds shouldBe setOf("edition", "item", "other", "cancelled-op", "legitimate")
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new actual inception may reuse an unproven cancelled token but legacy redaction still rejects reuse`(
        stack: Stack,
    ) {
        val f = Fixture(stack)
        val later = f.record().copy(context = mapOf("setup" to 3, "cancelled" to 1))
        val operations = f.declarations + f.marker() + later
        SyncReducer.reduce(operations).rejected["legitimate"] shouldBe "reused-activity-id"
        val state = SyncReducer.reduce(operations, setOf("cancelled-op"))
        state.rejected shouldBe emptyMap()
        state.history.eligibleActivities.keys shouldBe setOf("same-session")
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled import proof cannot create a false discrepancy for an actual import`(stack: Stack) {
        val f = Fixture(stack)
        val marker = f.marker()
        val importedMarker = marker.copy(
            payload = (marker.payload as RedactedActivity).copy(
                importSourceId = "b".repeat(64),
                decisionId = "decision",
                decisionHash = "c".repeat(64),
            ),
        )
        val actual = f.record(f.other).copy(
            payload = ImportDecision("b".repeat(64), "decision", emptySet(), activity = f.activity(f.other)),
        )
        val operations = f.declarations + importedMarker + actual
        SyncReducer.reduce(operations).history.importConflicts.size shouldBe 1
        val state = SyncReducer.reduce(operations, setOf("cancelled-op"))
        state.history.importConflicts shouldBe emptySet()
        state.history.eligibleActivities.keys shouldBe setOf("same-session")
        state.history.importDecisions shouldBe mapOf("b".repeat(64) to setOf("decision"))
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unproven cancelled quarantine flag cannot invalidate unrelated activity`(stack: Stack) {
        val f = Fixture(stack)
        val marker = f.marker()
        val invalidMarker = marker.copy(payload = (marker.payload as RedactedActivity).copy(invalidActivity = true))
        val operations = f.declarations + invalidMarker + f.record(f.other)
        SyncReducer.reduce(operations).history.invalidActivities shouldBe setOf("same-session")
        val state = SyncReducer.reduce(operations, setOf("cancelled-op"))
        state.history.invalidActivities shouldBe emptySet()
        state.history.eligibleActivities.keys shouldBe setOf("same-session")
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `terminal cancellation does not bypass missing dot prefix context or descriptor`(stack: Stack) {
        val f = Fixture(stack)
        val marker = f.marker()
        val missingPrefix = marker.copy(
            sequence = 2,
            context = marker.context + ("cancelled" to 1L),
            payload = (marker.payload as RedactedActivity).copy(originalDot = marker.dot.copy(sequence = 2)),
        )
        val missingContext = marker.copy(context = marker.context + ("unseen" to 1L))
        listOf(missingPrefix, missingContext).forEach { blocked ->
            val state = SyncReducer.reduce(f.declarations + blocked, setOf("cancelled-op"))
            state.pendingOperationIds shouldBe setOf("cancelled-op")
            state.appliedOperationIds shouldBe setOf("edition", "item", "other")
        }
        val missingDescriptor = SyncReducer.reduce(listOf(marker, f.later()), setOf("cancelled-op"))
        missingDescriptor.appliedOperationIds shouldBe emptySet()
        missingDescriptor.pendingOperationIds shouldBe setOf("cancelled-op", "later")
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled dot cannot invent transitive causal closure or release its successor`(stack: Stack) {
        val f = Fixture(stack)
        val ghost =
            Operation("collection", stack, "epoch", "ghost", 1, "ghost-op", CreateCategory("ghost-category", "Ghost"))
        val dependency = Operation(
            "collection",
            stack,
            "epoch",
            "dependency",
            1,
            "dependency-op",
            CreateCategory("dependency-category", "Dependency"),
            context = mapOf("ghost" to 1),
        )
        val marker = f.marker().copy(context = f.marker().context + ("dependency" to 1L))
        val successor = f.later().copy(context = f.later().context + ("dependency" to 1L))
        val operations = f.declarations + dependency + marker + successor
        val blocked = SyncReducer.reduce(operations, setOf("cancelled-op"))
        blocked.pendingOperationIds shouldBe setOf("dependency-op", "cancelled-op", "later")
        val rejected = SyncReducer.reduce(operations + ghost, setOf("cancelled-op"))
        rejected.rejected["cancelled-op"] shouldBe "nonclosed-context"
        rejected.pendingOperationIds shouldBe setOf("later")
        rejected.appliedOperationIds shouldBe setOf("edition", "item", "other", "ghost-op", "dependency-op")
    }
}
