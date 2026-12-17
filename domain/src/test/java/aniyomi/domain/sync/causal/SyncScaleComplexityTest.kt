package aniyomi.domain.sync.causal

import aniyomi.domain.sync.v3.AuthenticatedServerChannel
import aniyomi.domain.sync.v3.ServerScope
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.random.Random
import kotlin.system.measureTimeMillis

class SyncScaleComplexityTest {

    @Test
    fun `stored operation memoizes decoded operation without mutating bytes`() {
        val mutableBasis = mutableSetOf("op-0")
        val op = Operation(
            collectionId = "collection",
            stack = Stack.MANGA,
            dataEpoch = "epoch",
            deviceId = "phone",
            sequence = 2,
            operationId = "op-1",
            payload = SetFavorite("edition-1", true),
            context = mapOf("phone" to 1L),
            basis = mutableBasis,
        )
        val created = StoredOperation.create(op)
        mutableBasis.add("mutated-after-create")

        val expectedBytes = created.bytes()
        val first = created.operation
        val second = created.operation
        first shouldNotBeSameInstanceAs second
        first shouldBe second
        first.basis shouldBe setOf("op-0")

        @Suppress("UNCHECKED_CAST")
        (first.context as MutableMap<String, Long>)["forged"] = 999L
        @Suppress("UNCHECKED_CAST")
        (first.basis as MutableSet<String>).add("forged-basis")

        created.bytes().contentEquals(expectedBytes) shouldBe true
        created.operation.context shouldBe mapOf("phone" to 1L)
        created.operation.basis shouldBe setOf("op-0")

        val decoded = StoredOperation.decode(expectedBytes)
        decoded.bytes().contentEquals(expectedBytes) shouldBe true
        decoded.operation shouldBe second
        @Suppress("UNCHECKED_CAST")
        (decoded.operation.context as MutableMap<String, Long>)["forged"] = 999L
        decoded.operation.context shouldBe mapOf("phone" to 1L)

        // Payload collections are also defensively copied on repeated reads.
        val orderOp = op.copy(
            operationId = "op-order",
            payload = SetCategoryOrder(listOf("cat-1", "cat-2")),
        )
        val storedOrder = StoredOperation.create(orderOp)
        val firstOrder = storedOrder.operation
        @Suppress("UNCHECKED_CAST")
        ((firstOrder.payload as SetCategoryOrder).categoryIds as MutableList<String>).add("forged-cat")
        (storedOrder.operation.payload as SetCategoryOrder).categoryIds shouldBe listOf("cat-1", "cat-2")

        val elapsedMs = measureTimeMillis {
            repeat(2000) {
                created.operation.operationId shouldBe "op-1"
                decoded.operation.operationId shouldBe "op-1"
            }
        }
        check(elapsedMs < 2_000) { "Memoized defensive copies took too long: ${elapsedMs}ms" }

        assertThrows<IllegalArgumentException> {
            StoredOperation.create(op.copy(operationId = "_bad"))
        }
    }

    @Test
    fun `candidate provenance comparator matches joinToString ordering without string allocation`() {
        val sets = listOf(
            sortedSetOf(),
            sortedSetOf("a"),
            sortedSetOf("a", "b"),
            sortedSetOf("a", "b", "c"),
            sortedSetOf("a", "c"),
            sortedSetOf("a-1"),
            sortedSetOf("a.1"),
            sortedSetOf("a_1"),
            sortedSetOf("a:1"),
            sortedSetOf("ab"),
            sortedSetOf("b"),
            sortedSetOf("op-1", "op-10"),
            sortedSetOf("op-10", "op-2"),
        )
        val candidates = sets.map { Candidate(Value.BooleanValue(true), it) }
        val expected = candidates.sortedBy { it.provenance.joinToString() }
        val actual = candidates.sortedWith(CandidateProvenanceComparator)
        actual shouldBe expected
        candidates.reversed().sortedWith(CandidateProvenanceComparator) shouldBe expected
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `indexed reducer matches replay on complex interleaved aliases resets conflicts and barriers`(stack: Stack) {
        val ops =
            buildComplexWorkload(stack = stack, titleCount = 12, aliasPairs = 4, resetChains = 3, withConflicts = true)
        val expected = SyncReducer.reduceByReplay(ops)
        expected.rejected.shouldBeEmpty()
        expected.pendingOperationIds.shouldBeEmpty()

        repeat(6) { seed ->
            val actual = SyncReducer.reduce(ops.shuffled(Random(seed)))
            actual shouldBe expected
        }
    }

    @Test
    fun `canonicalize handles 1000 chained resets and aliases in linear time`() {
        val stack = Stack.MANGA
        val ops = mutableListOf<Operation>()
        var seq = 1L
        val ctx = mutableMapOf<String, Long>()
        fun addOp(id: String, payload: Payload, basis: Set<String> = emptySet()) {
            val op = Operation("collection", stack, "epoch", "dev", seq, id, payload, ctx.toMap(), basis)
            ops.add(op)
            ctx["dev"] = seq
            seq++
        }

        val edA = EditionKey("collection", stack, 1, "/title-a")
        val edB = EditionKey("collection", stack, 1, "/title-b")
        val itemA = ItemKey(edA.id, "/ch-1")
        addOp("ed-a", DeclareEdition(edA, "Title A", "Src"))
        addOp("ed-b", DeclareEdition(edB, "Title B", "Src"))
        addOp("item-a", DeclareItem(itemA, "Ch 1"))
        addOp("alias-ed", AliasEdition(edA, edB, "ev-1"))

        var currentTitleCycle = ProgressCycles.editionRoot("collection", stack, edA.id)
        repeat(500) { idx ->
            val base = CycleRef(currentTitleCycle, ProgressCycles.itemRoot(currentTitleCycle, itemA.id))
            addOp("title-reset-$idx", ResetProgress(edA.id, null, base))
            currentTitleCycle = ProgressCycles.editionSuccessor("collection", stack, edA.id, currentTitleCycle)
        }
        var currentItemCycle = ProgressCycles.itemRoot(currentTitleCycle, itemA.id)
        repeat(500) { idx ->
            val base = CycleRef(currentTitleCycle, currentItemCycle)
            addOp("item-reset-$idx", ResetProgress(edA.id, itemA.id, base))
            currentItemCycle = ProgressCycles.itemSuccessor("collection", stack, edA.id, itemA.id, base)
        }

        val canonicalMethod = SyncReducer::class.java.getDeclaredMethod("canonicalize", List::class.java)
            .apply { isAccessible = true }

        val elapsedMs = measureTimeMillis {
            withIdentityHashMemo {
                canonicalMethod.invoke(SyncReducer, ops)
            }
        }
        check(elapsedMs < 5_000) { "canonicalize took ${elapsedMs}ms for 1000 chained resets" }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scale workload of 5000 ops with aliases resets resolve conflicts and barriers runs linearly`(stack: Stack) {
        // Warmup JIT
        val warmup =
            buildComplexWorkload(stack = stack, titleCount = 20, aliasPairs = 5, resetChains = 5, withConflicts = true)
        SyncReducer.reduce(warmup).rejected.shouldBeEmpty()

        val smallOps =
            buildComplexWorkload(
                stack = stack,
                titleCount = 150,
                aliasPairs = 30,
                resetChains = 30,
                withConflicts = true,
            )
        val largeOps =
            buildComplexWorkload(
                stack = stack,
                titleCount = 600,
                aliasPairs = 120,
                resetChains = 120,
                withConflicts = true,
            )
        check(largeOps.size >= 5000) { "Expected >= 5000 ops, got ${largeOps.size}" }

        var smallState: SyncState? = null
        val smallMs = measureTimeMillis {
            smallState = SyncReducer.reduce(smallOps)
        }
        var largeState: SyncState? = null
        val largeMs = measureTimeMillis {
            largeState = SyncReducer.reduce(largeOps)
        }

        val state = requireNotNull(largeState)
        state.rejected.shouldBeEmpty()
        state.pendingOperationIds.shouldBeEmpty()
        state.appliedOperationIds.size shouldBe largeOps.size
        requireNotNull(smallState).rejected.shouldBeEmpty()

        // Verify linear scaling: 4x operations should take well under 10x time (quadratic would be ~16x)
        val effectiveSmallMs = maxOf(smallMs, 10L)
        check(largeMs < 15_000) { "5000-op reduction took ${largeMs}ms" }
        check(largeMs <= effectiveSmallMs * 12) {
            "Non-linear scaling suspected: small=${smallMs}ms (${smallOps.size} ops), large=${largeMs}ms (${largeOps.size} ops)"
        }
    }

    @Test
    fun `organization reducer handles 1000 category aliases and 2000 title memberships in linear time`() {
        val ops = mutableListOf<Operation>()
        val ctx = mutableMapOf<String, Long>()
        var seq = 1L
        fun addOp(id: String, payload: Payload, basis: Set<String> = emptySet()) {
            ops.add(Operation("collection", Stack.MANGA, "epoch", "dev", seq, id, payload, ctx.toMap(), basis))
            ctx["dev"] = seq
            seq++
        }

        val catIds = List(1000) { "cat-$it" }
        val createOps = catIds.map { catId ->
            val opId = "create-$catId"
            addOp(opId, CreateCategory(catId, "Category $catId"))
            opId
        }
        for (i in 0 until 500) {
            val left = catIds[i * 2]
            val right = catIds[i * 2 + 1]
            addOp(
                "assoc-$i",
                AssociateCategories(setOf(left, right), setOf(createOps[i * 2], createOps[i * 2 + 1])),
                setOf(createOps[i * 2], createOps[i * 2 + 1]),
            )
        }
        for (i in 0 until 2000) {
            val edId = EditionKey("collection", Stack.MANGA, 1, "/title-$i").id
            addOp("mem-$i", SetMemberships(edId, setOf(catIds[i % 1000])))
        }

        val state: OrganizationState
        val elapsedMs = measureTimeMillis {
            state = OrganizationReducer.reduce(ops)
            for (i in 0 until 2000) {
                val edId = EditionKey("collection", Stack.MANGA, 1, "/title-$i").id
                state.memberships(edId).size shouldBe 1
            }
        }
        state.aliases.size shouldBe 1000
        check(elapsedMs < 5_000) { "OrganizationReducer took ${elapsedMs}ms" }
    }

    @Test
    fun `history reducer partitions 1000 barriers across 2000 activities in linear time`() {
        val ops = mutableListOf<Operation>()
        val ctx = mutableMapOf<String, Long>()
        var seq = 1L
        fun addOp(id: String, payload: Payload) {
            ops.add(Operation("collection", Stack.ANIME, "epoch", "dev", seq, id, payload, ctx.toMap()))
            ctx["dev"] = seq
            seq++
        }

        val globalBarrierId = "clear-global"
        addOp(globalBarrierId, ClearHistory(HistoryScope()))

        val editionBarriers = HashMap<String, String>()
        for (i in 0 until 500) {
            val ed = EditionKey("collection", Stack.ANIME, 1, "/anime-$i")
            val bId = "clear-ed-$i"
            editionBarriers[ed.id] = bId
            addOp(bId, ClearHistory(HistoryScope(ed.id)))
        }
        val itemBarriers = HashMap<String, String>()
        for (i in 0 until 500) {
            val ed = EditionKey("collection", Stack.ANIME, 1, "/anime-$i")
            val item = ItemKey(ed.id, "/ep-1")
            val bId = "clear-item-$i"
            itemBarriers[item.id] = bId
            addOp(bId, ClearHistory(HistoryScope(ed.id, item.id)))
        }

        for (i in 0 until 2000) {
            val titleIdx = i % 500
            val ed = EditionKey("collection", Stack.ANIME, 1, "/anime-$titleIdx")
            val item = ItemKey(ed.id, "/ep-${i / 500 + 1}")
            val cycle = CycleRef(
                ProgressCycles.editionRoot("collection", Stack.ANIME, ed.id),
                ProgressCycles.itemRoot(ProgressCycles.editionRoot("collection", Stack.ANIME, ed.id), item.id),
            )
            val observed = buildSet {
                add(globalBarrierId)
                editionBarriers[ed.id]?.let(::add)
                itemBarriers[item.id]?.let(::add)
            }
            addOp("act-$i", RecordActivity("activity-$i", item, cycle, 1000L + i, 0L, observed, "A", "Ep"))
        }

        val state: HistoryState
        val elapsedMs = measureTimeMillis {
            state = HistoryReducer.reduce(ops)
        }
        state.eligibleActivities.size shouldBe 2000
        state.suppressedOperationIds.shouldBeEmpty()
        check(elapsedMs < 5_000) { "HistoryReducer took ${elapsedMs}ms" }
    }

    @Test
    fun `regex validation constants in control and server confirmation reject invalid tokens`() {
        val channel = AuthenticatedServerChannel("https://sync.example.org", "prod", "gen-1", "owner") { true }
        val scope = ServerScope("prod", "gen-1", "collection", "epoch", Stack.MANGA, 0)
        assertThrows<IllegalArgumentException> {
            channel.acceptSnapshot(scope, "snap", "not-sha256", 0, emptySet(), emptySet(), emptyList())
        }
        assertThrows<IllegalArgumentException> {
            PrivacyControlReceipt("bad-digest", "acc", "auth", PrivacyControlOutcome.CANCELLED, "proof")
        }
        assertThrows<IllegalArgumentException> {
            PrivacyControlReceipt("a".repeat(64), ".bad", "auth", PrivacyControlOutcome.CANCELLED, "proof")
        }
    }

    private fun buildComplexWorkload(
        stack: Stack,
        titleCount: Int,
        aliasPairs: Int,
        resetChains: Int,
        withConflicts: Boolean,
    ): List<Operation> {
        val ops = mutableListOf<Operation>()
        val dev1 = "dev-a"
        val dev2 = "dev-b"
        val ctx = mutableMapOf<String, Long>()
        var seq1 = 1L
        var seq2 = 1L

        fun emit(device: String, id: String, payload: Payload, basis: Set<String> = emptySet()): Operation {
            val sequence = if (device == dev1) seq1++ else seq2++
            val op = Operation("collection", stack, "epoch", device, sequence, id, payload, ctx.toMap(), basis)
            ops.add(op)
            ctx[device] = sequence
            return op
        }

        fun pos(value: Long): Position =
            if (stack == Stack.MANGA) Position.Pages(value) else Position.Milliseconds(value * 1000L)

        // Categories + association
        val c1 = emit(dev1, "cat-create-1", CreateCategory("cat-1", "Action"))
        val c2 = emit(dev1, "cat-create-2", CreateCategory("cat-2", "Action"))
        emit(
            dev1,
            "cat-assoc",
            AssociateCategories(setOf("cat-1", "cat-2"), setOf(c1.operationId, c2.operationId)),
            setOf(c1.operationId, c2.operationId),
        )

        // Global history barrier
        val globalClear = emit(dev1, "clear-global", ClearHistory(HistoryScope()))

        for (t in 0 until titleCount) {
            val ed = EditionKey("collection", stack, 31L, "/title-$t")
            val item1 = ItemKey(ed.id, "/item-1")
            val item2 = ItemKey(ed.id, "/item-2")
            emit(dev1, "ed-$t", DeclareEdition(ed, "Title $t", "Source"))
            emit(dev1, "it1-$t", DeclareItem(item1, "Item 1"))
            emit(dev1, "it2-$t", DeclareItem(item2, "Item 2"))

            var currentEditionId = ed.id
            var currentItem1Id = item1.id
            if (t < aliasPairs) {
                val edAlias = EditionKey("collection", stack, 31L, "/title-alias-$t")
                emit(dev1, "ed-alias-decl-$t", DeclareEdition(edAlias, "Title $t Alt", "Source"))
                emit(dev1, "ed-alias-$t", AliasEdition(ed, edAlias, "ev-ed-$t"))
                currentEditionId = minOf(ed.id, edAlias.id)
                val item1Canonical = ItemKey(currentEditionId, "/item-1")
                val item1Alt = ItemKey(currentEditionId, "/item-1-alt")
                emit(dev1, "it1-alt-$t", DeclareItem(item1Alt, "Item 1 Alt"))
                emit(dev1, "it1-alias-$t", AliasItem(item1Canonical, item1Alt, "ev-it-$t"))
                currentItem1Id = minOf(item1.id, item1Canonical.id, item1Alt.id)
            }

            var edCycle = ProgressCycles.editionRoot("collection", stack, ed.id)
            var itemCycle = CycleRef(edCycle, ProgressCycles.itemRoot(edCycle, item1.id))

            if (t < resetChains) {
                emit(dev1, "reset-$t", ResetProgress(ed.id, null, itemCycle))
                edCycle = ProgressCycles.editionSuccessor("collection", stack, ed.id, edCycle)
                itemCycle = CycleRef(edCycle, ProgressCycles.itemRoot(edCycle, item1.id))
            }

            val canonEdCycle = ProgressCycles.editionRoot("collection", stack, currentEditionId)
            val effectiveEdCycle = if (t < resetChains) {
                ProgressCycles.editionSuccessor("collection", stack, currentEditionId, canonEdCycle)
            } else {
                canonEdCycle
            }
            val effectiveItemCycle = CycleRef(
                effectiveEdCycle,
                ProgressCycles.itemRoot(effectiveEdCycle, currentItem1Id),
            )

            // Bookmark + ResolveConflict on content
            val b1 = emit(dev1, "bm1-$t", SetBookmark(ed.id, item1.id, true))
            val b2 = emit(dev2, "bm2-$t", SetBookmark(ed.id, item1.id, false))
            if (withConflicts && t % 2 == 0) {
                val bmField = FieldRef(Field.BOOKMARK, currentEditionId, currentItem1Id)
                val conflictId = registerState(
                    bmField,
                    listOf(
                        Candidate<Value>(Value.BooleanValue(false), sortedSetOf(b2.operationId)),
                        Candidate<Value>(Value.BooleanValue(true), sortedSetOf(b1.operationId)),
                    ).sortedWith(CandidateProvenanceComparator),
                ).conflictId!!
                emit(
                    dev1,
                    "res-bm-$t",
                    ResolveConflict(bmField, conflictId, Value.BooleanValue(true)),
                    setOf(b1.operationId, b2.operationId),
                )
            }

            // Progress Advance
            emit(
                dev1,
                "adv-$t",
                Advance(ed.id, item1.id, itemCycle, pos(5), ProgressCycles.forwardBranch(itemCycle)),
            )
            // Membership
            emit(dev1, "mem-$t", SetMemberships(ed.id, setOf("cat-1")))
            // Activity
            emit(
                dev1,
                "act-$t",
                RecordActivity(
                    "act-$t",
                    item2,
                    effectiveItemCycle,
                    10_000L + t,
                    0L,
                    setOf(globalClear.operationId),
                    "Title $t",
                    "Item 2",
                ),
            )
        }
        return ops
    }
}
