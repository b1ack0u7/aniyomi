package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

@ResourceLock("java.security.Security.providers")
class CanonicalIdentityFastPathTest {
    private class Fixture(val stack: Stack) {
        val a = EditionKey("collection", stack, 31, "/a")
        val b = EditionKey("collection", stack, 31, "/b")
        val x = ItemKey(a.id, "/same-child")
        val y = ItemKey(b.id, "/same-child")
        val renamed = ItemKey(a.id, "/renamed")
        val titleRoot = ProgressCycles.editionRoot("collection", stack, a.id)
        val root = CycleRef(titleRoot, ProgressCycles.itemRoot(titleRoot, x.id))
        val position = if (stack == Stack.MANGA) Position.Pages(3) else Position.Milliseconds(3)

        fun op(id: String, payload: Payload) = Operation("collection", stack, "epoch", id, 1, id, payload)
        fun seed() = listOf(
            op("edition-a", DeclareEdition(a, "A", "Source")),
            op("edition-b", DeclareEdition(b, "B", "Source")),
            op("item-a", DeclareItem(x, "X")),
            op("item-b", DeclareItem(y, "Y")),
        )
        fun marker(id: String) = op(
            id,
            RedactedActivity(
                id,
                "b".repeat(64),
                Dot(id, stack, 1),
                "activity",
                editionId = a.id,
                itemId = x.id,
                invalidActivity = true,
                itemUrlHash = x.urlHash,
            ),
        )
    }

    private val canonicalize = SyncReducer::class.java.getDeclaredMethod("canonicalize", List::class.java)
        .apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun actual(operations: List<Operation>): Source10CanonicalizerReference.CanonicalOperations {
        operations.forEach { it.validate() }
        val result = canonicalize.invoke(SyncReducer, operations)
        fun read(name: String) = result.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(result)
        return Source10CanonicalizerReference.CanonicalOperations(
            read("getOperations") as List<Operation>,
            read("getEditions") as Map<String, String>,
            read("getItems") as Map<String, String>,
        )
    }

    private fun equivalent(operations: List<Operation>): Source10CanonicalizerReference.CanonicalOperations {
        val expected = Source10CanonicalizerReference.canonicalize(operations)
        val result = actual(operations)
        result shouldBe expected
        result.operations.map { StoredOperation.create(it).bytes().toList() } shouldBe
            expected.operations.map { StoredOperation.create(it).bytes().toList() }
        return result
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `identity path preserves fields branches metadata and nested or concurrent reset cycles`(stack: Stack) {
        val f = Fixture(stack)
        val nextTitle = ProgressCycles.editionSuccessor("collection", stack, f.a.id, f.titleRoot)
        val nextRoot = CycleRef(nextTitle, ProgressCycles.itemRoot(nextTitle, f.x.id))
        val nextItem = ProgressCycles.itemSuccessor("collection", stack, f.a.id, f.x.id, nextRoot)
        val payloads = mutableListOf<Payload>(
            SetFavorite(f.a.id, false),
            SetBookmark(f.a.id, f.x.id, true),
            SetCompletion(f.a.id, f.x.id, f.root, true, false),
            Advance(f.a.id, f.x.id, f.root, f.position, ProgressCycles.forwardBranch(f.root)),
            Reposition(f.a.id, f.x.id, f.root, f.position, "previous"),
            SelectContinue(f.a.id, f.x.id, f.root),
            ResetProgress(f.a.id, base = f.root),
            ResetProgress(f.a.id, base = f.root),
            ResetProgress(f.a.id, base = nextRoot),
            ResetProgress(f.a.id, f.x.id, nextRoot),
            ResetProgress(f.a.id, f.x.id, CycleRef(nextTitle, nextItem)),
            RecordActivity("activity", f.x, f.root, 1000, 0, emptySet(), "A", "X"),
            ClearHistory(HistoryScope()),
            CreateCategory("cat-a", "A"),
            EditCategory("cat-a", "B"),
            DeleteCategory("cat-a"),
            AssociateCategories(setOf("cat-a", "cat-b"), emptySet()),
            SetMembership(f.a.id, "cat-a", true),
            SetMemberships(f.a.id, emptySet()),
            SetCategoryOrder(listOf("cat-a", "cat-b")),
            ImportDecision(
                "a".repeat(64),
                "decision",
                emptySet(),
                FieldRef(Field.POSITION, f.a.id, f.x.id, cycle = f.root),
                Value.PositionValue(f.position, ProgressCycles.forwardBranch(f.root)),
            ),
        )
        if (stack == Stack.ANIME) {
            payloads += SetFiller(f.a.id, f.x.id, true)
            payloads += SetSeasonParent(f.a.id, f.b.id, "2.5")
            payloads += SetSeasonOrder(f.b.id, listOf(f.a.id))
        }
        val operations = f.seed() + payloads.mapIndexed { index, payload -> f.op("intent-$index", payload) }
        val result = equivalent(operations)
        result.operations shouldBe operations
        result.editions shouldBe emptyMap()
        result.items shouldBe emptyMap()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unknown bases and sparse pending references remain pending`(stack: Stack) {
        val f = Fixture(stack)
        val unknown = CycleRef("unknown-edition-cycle", "unknown-item-cycle")
        val operations = listOf(
            f.op("reset", ResetProgress(f.a.id, f.x.id, unknown)),
            f.op("advance", Advance(f.a.id, f.x.id, unknown, f.position, ProgressCycles.forwardBranch(unknown))),
            f.op("favorite", SetFavorite(f.b.id, true)),
        )
        equivalent(operations).operations shouldBe operations
        val state = SyncReducer.reduce(operations)
        state.appliedOperationIds shouldBe emptySet()
        state.pendingOperationIds shouldBe operations.map { it.operationId }.toSet()
        state.rejected shouldBe emptyMap()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `edition and item aliases retain full old cycle branch and field remapping`(stack: Stack) {
        val f = Fixture(stack)
        val operations = f.seed() + listOf(
            f.op("alias-edition", AliasEdition(f.a, f.b, "proof")),
            f.op("alias-item", AliasItem(f.x, f.renamed, "proof")),
            f.op("reset", ResetProgress(f.a.id, base = f.root)),
            f.op("advance", Advance(f.a.id, f.x.id, f.root, f.position, ProgressCycles.forwardBranch(f.root))),
            f.op("bookmark", SetBookmark(f.a.id, f.x.id, true)),
        )
        val result = equivalent(operations)
        result.editions.isNotEmpty() shouldBe true
        result.items.isNotEmpty() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `technical markers conservatively retain the full fallback with or without visible aliases`(stack: Stack) {
        val f = Fixture(stack)
        val operations = f.seed() + f.marker("marker")
        equivalent(operations)
        equivalent(operations + f.op("alias", AliasEdition(f.a, f.b, "proof")))
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same mutable input is scanned afresh when aliases and markers replace an ordinary action`(stack: Stack) {
        val f = Fixture(stack)
        val operations = (f.seed() + f.op("changing", SetFavorite(f.a.id, true))).toMutableList()
        val first = equivalent(operations)
        val firstReference = Source10CanonicalizerReference.canonicalize(operations)
        first.editions shouldBe emptyMap()
        operations[operations.lastIndex] = f.op("changing", AliasEdition(f.a, f.b, "proof"))
        first shouldBe firstReference
        equivalent(operations).editions.isNotEmpty() shouldBe true
        operations[operations.lastIndex] = f.marker("changing")
        first shouldBe firstReference
        equivalent(operations)
        operations[operations.lastIndex] = f.op("changing", SetFavorite(f.a.id, false))
        val restored = equivalent(operations)
        restored.operations shouldBe operations
        restored.editions shouldBe emptyMap()
        restored.items shouldBe emptyMap()
        operations.clear()
        first shouldBe firstReference
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public reference syntax origin basis and history barriers remain enforced without aliases`(stack: Stack) {
        val f = Fixture(stack)
        val payloads = listOf(
            DeclareEdition(f.a, "A", "Source"),
            DeclareItem(f.x, "X"),
            RecordActivity("activity", f.x, f.root, 1000, 0, emptySet(), "A", "X"),
            ClearHistory(HistoryScope(f.a.id)),
        )
        val chain = payloads.mapIndexed { index, payload ->
            Operation(
                "collection",
                stack,
                "epoch",
                "phone",
                index + 1L,
                "step-$index",
                payload,
                if (index == 0) emptyMap() else mapOf("phone" to index.toLong()),
            )
        }
        val pending = f.op("pending", SetFavorite("missing-edition", true)).copy(context = mapOf("phone" to 4))
        val privateOperation = f.op("private", SetFavorite(f.a.id, true)).copy(origin = Origin.INCOGNITO)
        val invalid = f.op("invalid", SetFavorite(f.a.id, true)).copy(operationId = "_invalid")
        val basis = f.op(
            "basis",
            ResolveConflict(FieldRef(Field.FAVORITE, f.a.id), "conflict", Value.BooleanValue(true)),
        )
            .copy(context = mapOf("phone" to 4), basis = setOf("unobserved"))
        val state = SyncReducer.reduce(chain + listOf(pending, privateOperation, invalid, basis))
        state.appliedOperationIds shouldBe chain.map { it.operationId }.toSet()
        state.pendingOperationIds shouldBe setOf("pending")
        state.rejected["private"] shouldBe "private-operation"
        state.rejected["_invalid"] shouldBe "Invalid identifier"
        state.rejected["basis"] shouldBe "unobserved-basis"
        state.history.eligibleActivities shouldBe emptyMap()
        assertThrows<IllegalArgumentException> {
            SyncReducer.reduce(chain + f.op("other", SetFavorite(f.a.id, true)).copy(dataEpoch = "other"))
        }.message shouldBe "mixed-stream"
    }
}
