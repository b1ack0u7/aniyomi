package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SyncCoreFixesDomainTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `optimized indexed reducer matches full replay across org category deletions seasons conflicts and imports`(
        stack: Stack,
    ) {
        val titleA = EditionKey("collection", stack, 1L, "/title-a")
        val titleB = EditionKey("collection", stack, 1L, "/title-b")
        val itemA = ItemKey(titleA.id, "/item-1")
        val rootA = ProgressCycles.editionRoot("collection", stack, titleA.id)
        val cycleA = CycleRef(rootA, ProgressCycles.itemRoot(rootA, itemA.id))
        val source = "a".repeat(64)

        val ops = mutableListOf<Operation>()
        val clocks = mutableMapOf<String, Long>()
        fun add(
            device: String,
            id: String,
            payload: Payload,
            context: Map<String, Long> = clocks.toMap(),
            basis: Set<String> = emptySet(),
            origin: Origin = Origin.LOCAL_PUBLIC,
        ): Operation {
            val seq = (clocks[device] ?: 0L) + 1L
            clocks[device] = seq
            return Operation(
                collectionId = "collection",
                stack = stack,
                dataEpoch = "epoch",
                deviceId = device,
                sequence = seq,
                operationId = id,
                payload = payload,
                context = context,
                basis = basis,
                origin = origin,
            ).also(ops::add)
        }

        fun addRejected(
            device: String,
            id: String,
            payload: Payload,
            context: Map<String, Long> = clocks.toMap(),
            basis: Set<String> = emptySet(),
        ): Operation = Operation(
            collectionId = "collection",
            stack = stack,
            dataEpoch = "epoch",
            deviceId = device,
            sequence = 1L,
            operationId = id,
            payload = payload,
            context = context,
            basis = basis,
            origin = Origin.LOCAL_PUBLIC,
        ).also(ops::add)

        add("d1", "decl-a", DeclareEdition(titleA, "Title A", "Source"))
        add("d1", "decl-b", DeclareEdition(titleB, "Title B", "Source"))
        add("d1", "decl-item-a", DeclareItem(itemA, "Item 1"))
        add("d1", "cat-1", CreateCategory("cat-1", "Action"))
        add("d1", "cat-2", CreateCategory("cat-2", "Action"))
        add("d1", "mem-1", SetMembership(titleA.id, "cat-1", true))
        val importDecision = ImportDecision(
            source,
            "mem-import",
            emptySet(),
            FieldRef(Field.MEMBERSHIP, editionId = titleB.id, categoryId = "cat-1"),
            Value.BooleanValue(true),
        )
        add("d1", "imp-mem", importDecision, origin = Origin.IMPORT)
        // Memoized payloadHash is stable across repeated calls and recomputes after copy.
        val firstHash = SyncWire.payloadHash(importDecision)
        SyncWire.payloadHash(importDecision) shouldBe firstHash
        SyncWire.payloadHash(importDecision.copy(decisionId = "other-decision")) shouldBe
            SyncWire.computePayloadHash(importDecision.copy(decisionId = "other-decision"))

        addRejected(
            "rej-assoc",
            "assoc-bad",
            AssociateCategories(setOf("cat-1", "cat-2"), setOf("cat-1")),
            basis = setOf("cat-1"),
        )
        add(
            "d1",
            "assoc-ok",
            AssociateCategories(setOf("cat-1", "cat-2"), setOf("cat-1", "cat-2", "mem-1")),
            basis = setOf("cat-1", "cat-2", "mem-1"),
        )
        add("d1", "del-cat-2", DeleteCategory("cat-2"), basis = setOf("cat-2"))
        addRejected(
            "rej-edit",
            "edit-after-del",
            EditCategory("cat-2", "Revive"),
            basis = setOf("del-cat-2"),
        )
        addRejected(
            "rej-mem",
            "mem-after-del",
            SetMemberships(titleA.id, setOf("cat-2")),
            basis = setOf("del-cat-2"),
        )

        if (stack == Stack.ANIME) {
            add("d1", "season-b-under-a", SetSeasonParent(titleB.id, titleA.id, "2"))
            addRejected("rej-season", "season-cycle-rejected", SetSeasonParent(titleA.id, titleB.id, "1"))
        }

        // Concurrent bookmark conflict and valid resolution.
        val beforeConflict = clocks.toMap()
        add("d1", "bm-1", SetBookmark(titleA.id, itemA.id, true), context = beforeConflict)
        add("d2", "bm-2", SetBookmark(titleA.id, itemA.id, false), context = beforeConflict)
        val preResolveState = SyncReducer.reduceByReplay(ops)
        val bmField = FieldRef(Field.BOOKMARK, titleA.id, itemA.id)
        val bmRegister = requireNotNull(preResolveState.registers[bmField])
        val conflictId = requireNotNull(bmRegister.conflictId)
        addRejected(
            "rej-resolve",
            "resolve-bm-stale",
            ResolveConflict(bmField, "wrong-conflict", Value.BooleanValue(true)),
            basis = bmRegister.provenance,
        )
        add(
            "d1",
            "resolve-bm-ok",
            ResolveConflict(bmField, conflictId, Value.BooleanValue(true)),
            basis = bmRegister.provenance,
        )

        // Concurrent category name conflict and valid resolution.
        val beforeCatConflict = clocks.toMap()
        add("d1", "cat-3", CreateCategory("cat-3", "Drama"), context = beforeCatConflict)
        val afterCat3 = clocks.toMap()
        add("d1", "cat-3-a", EditCategory("cat-3", "Drama A"), context = afterCat3, basis = setOf("cat-3"))
        add("d2", "cat-3-b", EditCategory("cat-3", "Drama B"), context = afterCat3, basis = setOf("cat-3"))
        val preCatResolve = SyncReducer.reduceByReplay(ops)
        val catNameField = FieldRef(Field.CATEGORY_NAME, categoryId = "cat-3")
        val catNameReg = requireNotNull(preCatResolve.registers[catNameField])
        add(
            "d1",
            "resolve-cat-ok",
            ResolveConflict(catNameField, requireNotNull(catNameReg.conflictId), Value.TextValue("Drama A")),
            basis = catNameReg.provenance,
        )

        // Position advance so cycle & continuation paths are exercised too.
        val pos = if (stack == Stack.MANGA) Position.Pages(5) else Position.Milliseconds(5000)
        add("d1", "adv-1", Advance(titleA.id, itemA.id, cycleA, pos, ProgressCycles.forwardBranch(cycleA)))

        val expected = SyncReducer.reduceByReplay(ops)
        val actual = SyncReducer.reduce(ops)
        actual shouldBe expected
        actual.rejected["assoc-bad"] shouldBe "incomplete-category-preview"
        actual.rejected["edit-after-del"] shouldBe "category-deleted"
        actual.rejected["mem-after-del"] shouldBe "category-deleted"
        actual.rejected["resolve-bm-stale"] shouldBe "stale-conflict-id"
        if (stack == Stack.ANIME) {
            actual.rejected["season-cycle-rejected"] shouldBe "known-season-cycle"
        }
        actual.registers[bmField]?.value shouldBe Value.BooleanValue(true)
        actual.registers[catNameField]?.value shouldBe Value.TextValue("Drama A")
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `sibling sessions sharing continuation basis and skipping timer-only advances avoid self-conflicts`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val edition = EditionKey("collection", stack, 1L, "/manga/tongari")
        val item1 = ItemKey(edition.id, "/ch-100")
        val item2 = ItemKey(edition.id, "/ch-99")
        val scope = SyncScope("collection", "epoch", "tablet")
        val committed = mutableListOf<Operation>()
        var seq = 0L

        fun append(payload: Payload, basis: Set<String> = emptySet(), id: String): StoredOperation {
            val prev = if (seq == 0L) emptyMap() else mapOf("tablet" to seq)
            val op = Operation("collection", stack, "epoch", "tablet", ++seq, id, payload, prev, basis)
            committed += op
            return StoredOperation.create(op)
        }
        append(DeclareEdition(edition, "Tongari", "Source"), id = "decl-ed")
        append(DeclareItem(item1, "Cap 100"), id = "decl-1")
        append(DeclareItem(item2, "Cap 99"), id = "decl-2")

        val repo = mockk<SyncPersistence>(relaxed = true)
        every { repo.scope } returns scope
        every { repo.historyBarrierGeneration } returns 0L
        coEvery { repo.state() } answers { SyncReducer.reduce(committed) }
        coEvery { repo.reviewedBackupStates(any()) } answers {
            val state = SyncReducer.reduce(committed)
            firstArg<Set<EditionKey>>().associate { it.id to state }
        }
        coEvery { repo.authorBatch(any(), any()) } answers {
            firstArg<List<SyncCommand>>().map { cmd -> append(cmd.payload, cmd.basis, cmd.operationId) }
        }

        ContentSessions.provider = ContentSyncProvider { _, _, itemId ->
            ContentSyncTarget(repo, edition, if (itemId == 1L) item1 else item2)
        }

        val session1 = ContentSessions.open(stack, 1L, 1L, false)
        val session2 = ContentSessions.open(stack, 1L, 2L, false)
        fun pos(value: Long) = if (stack == Stack.MANGA) Position.Pages(value) else Position.Milliseconds(value)

        // Item 1 opens and commits at position 0.
        session1.checkpoint(pos(0), occurredAtUtcMs = 1000L) shouldBe true
        val basisAfter1 = session1.currentContinuationBasis()
        basisAfter1.size shouldBe 1

        // Adopting empty basis does not erase current continuation basis.
        session1.adoptContinuationBasis(emptySet())
        session1.currentContinuationBasis() shouldBe basisAfter1

        // Item 2 adopts Item 1's continuation basis before checkpointing.
        session2.adoptContinuationBasis(basisAfter1)
        session2.checkpoint(pos(17), completed = true, occurredAtUtcMs = 2000L) shouldBe true
        val basisAfter2 = session2.currentContinuationBasis()
        basisAfter2.size shouldBe 1
        (basisAfter2 == basisAfter1) shouldBe false

        // Timer-only history flush on Item 1 with updatePosition = false emits RecordActivity only (no Advance).
        val advancesBeforeTimerFlush = committed.count { it.payload is Advance }
        session1.checkpoint(
            pos(0),
            occurredAtUtcMs = 2500L,
            elapsedMs = 5000L,
            historyActivity = false,
            updatePosition = false,
        ) shouldBe true
        committed.count { it.payload is Advance } shouldBe advancesBeforeTimerFlush
        committed.last().payload::class shouldBe RecordActivity::class

        // Same-position timer flush with default updatePosition = true and historyActivity = false also skips Advance.
        session1.checkpoint(
            pos(0),
            occurredAtUtcMs = 2600L,
            elapsedMs = 3000L,
            historyActivity = false,
        ) shouldBe true
        committed.count { it.payload is Advance } shouldBe advancesBeforeTimerFlush

        // Returning to Item 1 adopts Item 2's basis and advances without creating a CONTINUE conflict.
        session1.adoptContinuationBasis(basisAfter2)
        session1.checkpoint(pos(1), occurredAtUtcMs = 3000L) shouldBe true

        val state = SyncReducer.reduce(committed)
        state.rejected shouldBe emptyMap()
        state.blockedEditions shouldBe emptySet()
        val continuation = state.registers.filterKeys { it.kind == Field.CONTINUE }.values.single()
        continuation.conflictId shouldBe null
        continuation.value shouldBe Value.NullableIdValue(item1.id)
    }

    @Test
    fun `trailingSlashAlternate toggles single trailing slash only on safe non-authority non-query paths`() {
        trailingSlashAlternate("") shouldBe null
        trailingSlashAlternate("/") shouldBe null
        trailingSlashAlternate("/ep/1") shouldBe "/ep/1/"
        trailingSlashAlternate("/ep/1/") shouldBe "/ep/1"
        trailingSlashAlternate("https://example.com") shouldBe null
        trailingSlashAlternate("https://example.com/") shouldBe null
        trailingSlashAlternate("http://example.com:8080") shouldBe null
        trailingSlashAlternate("http://example.com:8080/") shouldBe null
        trailingSlashAlternate("https://example.com/ep/1") shouldBe "https://example.com/ep/1/"
        trailingSlashAlternate("https://example.com/ep/1/") shouldBe "https://example.com/ep/1"
        trailingSlashAlternate("/ep/1?style=list") shouldBe null
        trailingSlashAlternate("/ep/1/?style=list") shouldBe null
        trailingSlashAlternate("/ep/1#page-2") shouldBe null
        trailingSlashAlternate("/ep/1/#page-2") shouldBe null
    }
}
