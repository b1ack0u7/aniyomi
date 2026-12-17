package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HardenedCausalDomainFixesTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped reviewed projection strips import decision maps and round-trips through codec`(stack: Stack) {
        val first = EditionKey("collection", stack, 1, "/first")
        val second = EditionKey("collection", stack, 1, "/second")
        val importSource = "a".repeat(64)
        val base = listOf(
            op(stack, "ed-1", DeclareEdition(first, "First", "Source"), device = "phone", sequence = 1),
            op(
                stack,
                "ed-2",
                DeclareEdition(second, "Second", "Source"),
                device = "phone",
                sequence = 2,
                context = mapOf("phone" to 1),
            ),
            op(
                stack,
                "cat-1",
                CreateCategory("cat-1", "Action"),
                device = "phone",
                sequence = 3,
                context = mapOf("phone" to 2),
            ),
            op(
                stack,
                "imp-m1",
                ImportDecision(
                    importSource,
                    "dec-1",
                    emptySet(),
                    FieldRef(Field.MEMBERSHIP, first.id, categoryId = "cat-1"),
                    Value.BooleanValue(true),
                ),
                device = "phone",
                sequence = 4,
                context = mapOf("phone" to 3),
                origin = Origin.IMPORT,
            ),
        )

        SyncReducer.reviewedOpeningCategoryDependency(base[3].payload) shouldBe false
        SyncReducer.reviewedOpeningCategoryDependency(SetMembership(first.id, "cat-1", true)) shouldBe true
        SyncReducer.reviewedOpeningCategoryDependency(SetMemberships(first.id, setOf("cat-1"))) shouldBe true

        val scope = base.filter {
            SyncReducer.reviewedEditionId(it.payload) == first.id ||
                SyncReducer.reviewedOpeningCategoryDependency(it.payload)
        }
        val projected = requireNotNull(
            SyncReducer.projectReviewedEdition(first.id, scope, emptyList(), mapOf("phone" to 4)),
        )
        projected.history.importDecisions shouldBe emptyMap()
        projected.history.importDecisionHashes shouldBe emptyMap()
        projected.organization.memberships(first.id) shouldBe setOf("cat-1")
        val encoded = ReviewedEditionProjectionCodec.encode(first.id, projected)
        ReviewedEditionProjectionCodec.decode(first.id, encoded) shouldBe projected

        // Conflicted ImportDecision(MEMBERSHIP) on a foreign edition still preserves categoryConflicts.
        val foreignA = op(
            stack,
            "imp-m2-a",
            ImportDecision(
                importSource,
                "dec-2a",
                emptySet(),
                FieldRef(Field.MEMBERSHIP, second.id, categoryId = "cat-1"),
                Value.BooleanValue(true),
            ),
            device = "phone",
            sequence = 5,
            context = mapOf("phone" to 4),
            origin = Origin.IMPORT,
        )
        val foreignB = op(
            stack,
            "imp-m2-b",
            ImportDecision(
                "b".repeat(64),
                "dec-2b",
                emptySet(),
                FieldRef(Field.MEMBERSHIP, second.id, categoryId = "cat-1"),
                Value.BooleanValue(false),
            ),
            device = "tablet",
            sequence = 1,
            context = mapOf("phone" to 4),
            origin = Origin.IMPORT,
        )
        val expected = SyncReducer.reduceByReplay(base + foreignA + foreignB)
        val projectedWithForeignConflict = requireNotNull(
            SyncReducer.projectReviewedEdition(
                first.id,
                scope + foreignA + foreignB,
                emptyList(),
                mapOf("phone" to 5, "tablet" to 1),
            ),
        )
        projectedWithForeignConflict.organization.categoryConflicts shouldBe expected.organization.categoryConflicts
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `commitCompletionBatch chunks cleanly and chains continuationBasis without conflicts`(stack: Stack) =
        runBlocking<Unit> {
            val count = 135
            val edition = EditionKey("collection", stack, 1, "/title")
            val scope = SyncScope("collection", "epoch", "phone")
            val items = (1..count).associate { it.toLong() to ItemKey(edition.id, "/item/$it") }
            val operations = mutableListOf<Operation>()
            var seq = 0L
            fun addBase(id: String, payload: Payload) {
                val context = if (seq == 0L) emptyMap() else mapOf("phone" to seq)
                operations += Operation("collection", stack, "epoch", "phone", ++seq, id, payload, context)
            }
            addBase("ed", DeclareEdition(edition, "Title", "Source"))
            items.values.forEachIndexed { idx, item -> addBase("it-$idx", DeclareItem(item, "Item $idx")) }
            var currentState = SyncReducer.reduce(operations)
            val batchSizes = mutableListOf<Int>()
            val repo = mockk<SyncPersistence>(relaxed = true)
            every { repo.scope } returns scope
            every { repo.historyBarrierGeneration } returns 0
            coEvery { repo.reviewedBackupStates(any()) } answers {
                firstArg<Set<EditionKey>>().associate { it.id to currentState }
            }
            coEvery { repo.authorBatch(any(), any()) } answers {
                val cmds = firstArg<List<SyncCommand>>()
                batchSizes += cmds.size
                val authored = cmds.map { cmd ->
                    val context = mapOf("phone" to seq)
                    val op = Operation(
                        "collection",
                        stack,
                        "epoch",
                        "phone",
                        ++seq,
                        cmd.operationId,
                        cmd.payload,
                        context,
                        cmd.basis,
                    )
                    operations += op
                    StoredOperation.create(op)
                }
                currentState = SyncReducer.reduce(operations)
                authored
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    ContentSyncTarget(repo, edition, items[itemId])

                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ) = ContentSessionBatchTarget(
                    repo,
                    ContentSessionCapture(scope, edition, itemIds.associateWith { items[it] }, currentState),
                )
            }
            val sessionsMap = ContentSessions.openBatch(stack, 1L, items.keys.toList(), private = false)
            val sessions = items.keys.map { requireNotNull(sessionsMap[it]) }

            // Mark all 135 items completed in 1 batch TX (135 <= 256 commands).
            val readHandled = ContentSessions.commitCompletionBatch(sessions, value = true, resetPosition = false)
            readHandled shouldBe List(count) { true }
            batchSizes shouldBe listOf(count)
            sessions.all { it.permitsEffects(Field.COMPLETION, true) } shouldBe true

            // Mark all 135 items uncompleted with resetPosition=true (270 cmds -> 2 chunks: 128*2=256 + 7*2=14).
            batchSizes.clear()
            val unreadHandled = ContentSessions.commitCompletionBatch(sessions, value = false, resetPosition = true)
            unreadHandled shouldBe List(count) { true }
            batchSizes shouldBe listOf(256, 14)
            sessions.all { it.permitsEffects(Field.COMPLETION, false) } shouldBe true
            sessions.all { it.permitsEffects } shouldBe true
            val contField = FieldRef(
                Field.CONTINUE,
                edition.id,
                cycle = CycleRef(ProgressCycles.editionRoot("collection", stack, edition.id), "continue"),
            )
            currentState.registers.getValue(contField).conflictId shouldBe null

            // Mark batch for bookmark (and filler on Anime).
            batchSizes.clear()
            val markHandled = ContentSessions.commitMarkBatch(
                sessions.take(5),
                bookmark = true,
                filler = if (stack == Stack.ANIME) true else null,
            )
            markHandled shouldBe List(5) { true }
            batchSizes shouldBe listOf(if (stack == Stack.ANIME) 10 else 5)
            sessions.take(5).all { it.permitsEffects(Field.BOOKMARK, true) } shouldBe true
            if (stack == Stack.ANIME) {
                sessions.take(5).all { it.permitsEffects(Field.FILLER, true) } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `secondary bulk unread chains continuationBasis and verifies via reviewedBackupStates`(stack: Stack) =
        runBlocking<Unit> {
            val edition = EditionKey("collection", stack, 1, "/title")
            val scope = SyncScope("collection", "epoch", "phone")
            val item1 = ItemKey(edition.id, "/item/1")
            val item2 = ItemKey(edition.id, "/item/2")
            val item3 = ItemKey(edition.id, "/item/3")
            val operations = mutableListOf<Operation>()
            var seq = 0L
            fun addBase(id: String, payload: Payload) {
                val context = if (seq == 0L) emptyMap() else mapOf("phone" to seq)
                operations += Operation("collection", stack, "epoch", "phone", ++seq, id, payload, context)
            }
            addBase("ed", DeclareEdition(edition, "Title", "Source"))
            addBase("it-1", DeclareItem(item1, "Item 1"))
            addBase("it-2", DeclareItem(item2, "Item 2"))
            addBase("it-3", DeclareItem(item3, "Item 3"))
            var currentState = SyncReducer.reduce(operations)
            var fullStateCalls = 0
            var reviewedStateCalls = 0
            val repo = mockk<IndexedReviewedStatePersistence>(relaxed = true)
            every { repo.scope } returns scope
            every { repo.historyBarrierGeneration } returns 0
            coEvery { repo.state() } answers {
                fullStateCalls++
                currentState
            }
            coEvery { repo.reviewedBackupStates(any()) } answers {
                reviewedStateCalls++
                firstArg<Set<EditionKey>>().associate { it.id to currentState }
            }
            coEvery { repo.categoryBindings() } returns emptyMap()
            coEvery { repo.authorBatch(any(), any()) } answers {
                val cmds = firstArg<List<SyncCommand>>()
                val authored = cmds.map { cmd ->
                    val context = mapOf("phone" to seq)
                    val op = Operation(
                        "collection",
                        stack,
                        "epoch",
                        "phone",
                        ++seq,
                        cmd.operationId,
                        cmd.payload,
                        context,
                        cmd.basis,
                    )
                    operations += op
                    StoredOperation.create(op)
                }
                currentState = SyncReducer.reduce(operations)
                authored
            }
            val itemsByLocal = mapOf(10L to item1, 11L to item2, 12L to item3)
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    ContentSyncTarget(repo, edition, itemsByLocal.getValue(itemId))

                override suspend fun targets(
                    stack: Stack,
                    identities: List<SecondaryContentIdentity>,
                    isCurrent: () -> Boolean,
                ) = identities.map { ContentSyncTarget(repo, edition, itemsByLocal.getValue(it.itemId)) }

                override suspend fun captureSecondary(
                    stack: Stack,
                    repository: SyncPersistence,
                    editions: Set<EditionKey>,
                    isCurrent: () -> Boolean,
                ) = SecondaryContentSnapshots(
                    scope,
                    editions.associate { it.id to currentState },
                    emptyMap(),
                )
            }

            val session = SecondaryContentSession(stack)
            val ids = listOf(
                SecondaryContentIdentity(1L, 1L, "/title", 10L, "/item/1"),
                SecondaryContentIdentity(1L, 1L, "/title", 11L, "/item/2"),
                SecondaryContentIdentity(1L, 1L, "/title", 12L, "/item/3"),
            )
            session.observe(ids)
            val batch = session.prepare(ids.map { SecondaryContentMutation(it, completion = false) })
            batch.commit() shouldBe true
            batch.permitsEffects shouldBe true
            fullStateCalls shouldBe 0
            (reviewedStateCalls > 0) shouldBe true
            val contField = FieldRef(
                Field.CONTINUE,
                edition.id,
                cycle = CycleRef(ProgressCycles.editionRoot("collection", stack, edition.id), "continue"),
            )
            currentState.registers.getValue(contField).conflictId shouldBe null
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SetMemberships frontier tracks empty sets post-conflict resolves and codec v6 round-trip`(stack: Stack) {
        val edition = EditionKey("collection", stack, 1, "/frontier")
        val ops = listOf(
            op(stack, "ed", DeclareEdition(edition, "Frontier", "Source"), "phone", 1),
            op(stack, "cat-a", CreateCategory("cat-a", "A"), "phone", 2, mapOf("phone" to 1)),
            op(stack, "cat-b", CreateCategory("cat-b", "B"), "phone", 3, mapOf("phone" to 2)),
            op(stack, "cat-c", CreateCategory("cat-c", "C"), "phone", 4, mapOf("phone" to 3)),
            op(stack, "sm-empty", SetMemberships(edition.id, emptySet()), "phone", 5, mapOf("phone" to 4)),
        )
        val afterEmpty = SyncReducer.reduce(ops)
        afterEmpty.organization.membershipSelectionHeads[edition.id] shouldBe setOf("sm-empty")

        // Round-trip through ReviewedEditionProjectionCodec (v6) and reject stale v5 payloads.
        val projected = requireNotNull(
            SyncReducer.projectReviewedEdition(edition.id, ops, emptyList(), mapOf("phone" to 5)),
        )
        projected.organization.membershipSelectionHeads[edition.id] shouldBe setOf("sm-empty")
        val encoded = ReviewedEditionProjectionCodec.encode(edition.id, projected)
        ReviewedEditionProjectionCodec.decode(edition.id, encoded) shouldBe projected
        val staleV5Payload = encoded.substringAfter('\n').replace("\"version\":6", "\"version\":5")
        val staleV5 = "reviewed/1 " + sha256(staleV5Payload.encodeToByteArray()) + '\n' + staleV5Payload
        ReviewedEditionProjectionCodec.decode(edition.id, staleV5) shouldBe null

        // Subsequent SetMemberships([cat-a]) citing membershipSelectionHeads resolves cleanly with zero conflict.
        val addA = op(
            stack,
            "sm-a",
            SetMemberships(edition.id, setOf("cat-a")),
            "phone",
            6,
            mapOf("phone" to 5),
            basis = afterEmpty.organization.membershipSelectionHeads[edition.id].orEmpty(),
        )
        val afterAddA = SyncReducer.reduce(ops + addA)
        afterAddA.rejected shouldBe emptyMap()
        afterAddA.organization.memberships(edition.id) shouldBe setOf("cat-a")
        afterAddA.organization.membershipSelectionHeads[edition.id] shouldBe setOf("sm-a")
        afterAddA.organization.categoryConflicts shouldBe emptyMap()

        // Concurrent SetMemberships([cat-a]) vs SetMemberships([cat-b]) resolved per-category keeps both heads
        // so a later SetMemberships([cat-a, cat-c]) includes them and adds cat-c with zero retroactive conflict.
        val base = ops.take(4)
        val left = op(stack, "sm-left", SetMemberships(edition.id, setOf("cat-a")), "phone", 5, mapOf("phone" to 4))
        val right = op(stack, "sm-right", SetMemberships(edition.id, setOf("cat-b")), "tablet", 1, mapOf("phone" to 4))
        val conflicted = SyncReducer.reduce(base + left + right)
        val fieldA = FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "cat-a")
        val fieldB = FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "cat-b")
        val resA = op(
            stack,
            "res-a",
            ResolveConflict(fieldA, requireNotNull(conflicted.registers[fieldA]?.conflictId), Value.BooleanValue(true)),
            "phone",
            6,
            mapOf("phone" to 5, "tablet" to 1),
            basis = conflicted.registers.getValue(fieldA).provenance,
        )
        val resB = op(
            stack,
            "res-b",
            ResolveConflict(
                fieldB,
                requireNotNull(conflicted.registers[fieldB]?.conflictId),
                Value.BooleanValue(false),
            ),
            "phone",
            7,
            mapOf("phone" to 6, "tablet" to 1),
            basis = conflicted.registers.getValue(fieldB).provenance,
        )
        val afterResolve = SyncReducer.reduce(base + left + right + resA + resB)
        afterResolve.organization.categoryConflicts shouldBe emptyMap()
        afterResolve.organization.membershipSelectionHeads[edition.id] shouldBe setOf("sm-left", "sm-right")

        val nextBasis = afterResolve.registers
            .filterKeys { it.kind == Field.MEMBERSHIP && it.editionId == edition.id }
            .values.flatMap { it.provenance }.toSet() +
            afterResolve.organization.membershipSelectionHeads[edition.id].orEmpty()
        val addC = op(
            stack,
            "sm-ac",
            SetMemberships(edition.id, setOf("cat-a", "cat-c")),
            "phone",
            8,
            mapOf("phone" to 7, "tablet" to 1),
            basis = nextBasis,
        )
        val afterAddC = SyncReducer.reduce(base + left + right + resA + resB + addC)
        afterAddC.rejected shouldBe emptyMap()
        afterAddC.organization.categoryConflicts shouldBe emptyMap()
        afterAddC.organization.memberships(edition.id) shouldBe setOf("cat-a", "cat-c")
        afterAddC.organization.membershipSelectionHeads[edition.id] shouldBe setOf("sm-ac")
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ContentSession CategoryMembershipDecision and SecondaryContentSession chain empty SetMemberships basis`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val edition = EditionKey("collection", stack, 1, "/chain")
        val scope = SyncScope("collection", "epoch", "phone")
        val operations = mutableListOf<Operation>()
        var seq = 0L
        fun appendOp(id: String, payload: Payload, basis: Set<String> = emptySet()): StoredOperation {
            val context = if (seq == 0L) emptyMap() else mapOf("phone" to seq)
            val created = Operation("collection", stack, "epoch", "phone", ++seq, id, payload, context, basis)
            operations += created
            return StoredOperation.create(created)
        }
        appendOp("ed", DeclareEdition(edition, "Chain", "Source"))
        appendOp("cat-a", CreateCategory("cat-a", "A"))
        appendOp("cat-b", CreateCategory("cat-b", "B"))
        var currentState = SyncReducer.reduce(operations)
        val bindings = mapOf("cat-a" to 10L, "cat-b" to 20L)

        val repo = mockk<SyncPersistence>(relaxed = true)
        every { repo.scope } returns scope
        every { repo.organizationStack } returns stack
        every { repo.historyBarrierGeneration } returns 0
        coEvery { repo.state() } answers { currentState }
        coEvery { repo.categoryBindings() } returns bindings
        coEvery { repo.reviewedBackupStates(any()) } answers {
            firstArg<Set<EditionKey>>().associate { it.id to currentState }
        }
        coEvery { repo.captureSecondaryContent(any(), any()) } answers {
            SecondaryContentSnapshots(scope, firstArg<Set<EditionKey>>().associate { it.id to currentState }, bindings)
        }
        coEvery { repo.authorBatch(any(), any()) } answers {
            val authored = firstArg<List<SyncCommand>>().map { cmd ->
                appendOp(cmd.operationId, cmd.payload, cmd.basis)
            }
            currentState = SyncReducer.reduce(operations)
            authored
        }
        coEvery { repo.authorOrganizationBatch(any(), any(), any(), any()) } answers {
            val authored = firstArg<List<SyncCommand>>().map { cmd ->
                appendOp(cmd.operationId, cmd.payload, cmd.basis)
            }
            currentState = SyncReducer.reduce(operations)
            authored
        }
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                ContentSyncTarget(repo, edition, null)

            override suspend fun targets(
                stack: Stack,
                identities: List<SecondaryContentIdentity>,
                isCurrent: () -> Boolean,
            ) = identities.map { ContentSyncTarget(repo, edition, null) }

            override suspend fun organizationTarget(stack: Stack) = repo

            override suspend fun captureSecondary(
                stack: Stack,
                repository: SyncPersistence,
                editions: Set<EditionKey>,
                isCurrent: () -> Boolean,
            ) = SecondaryContentSnapshots(scope, editions.associate { it.id to currentState }, bindings)
        }

        // 1. ContentSession: SetMemberships([]) -> SetMemberships([cat-a]) + resumeToken & recoverCommitted.
        val contentSession = ContentSessions.open(stack, 1L, -1L, false)
        try {
            contentSession.memberships(emptySet()) shouldBe true
            val emptyOpId = operations.last().operationId
            val token = Json.decodeFromString<ContentSessionToken>(requireNotNull(contentSession.resumeToken()))
            token.membershipSelectionHeads shouldBe setOf(emptyOpId)

            val restored = ContentSession(false, ContentSyncTarget(repo, edition, null), null, token)
            restored.recoverCommitted(listOf(StoredOperation.create(operations.last())))
            restored.memberships(setOf("cat-a")) shouldBe true
            operations.last().basis.contains(emptyOpId) shouldBe true
            currentState.organization.memberships(edition.id) shouldBe setOf("cat-a")
            currentState.organization.categoryConflicts shouldBe emptyMap()
        } finally {
            contentSession.close()
        }

        // 2. CategoryMembershipDecision: sequential decision([]) -> decision([cat-b]).
        val identity = SecondaryContentIdentity(1L, 1L, "/chain")
        val writer = mockk<SecondaryContentWriter>(relaxed = true)
        val parentDecision = CategoryMembershipDecision(stack, identity, false) { true }
        parentDecision.observe()
        val clearDecision = parentDecision.decision()
        clearDecision.commit(emptySet(), writer) shouldBe true
        clearDecision.requiresConflictDecision shouldBe false
        val clearedOpId = operations.last().operationId
        val addDecision = parentDecision.decision()
        addDecision.commit(setOf(20L), writer) shouldBe true
        addDecision.requiresConflictDecision shouldBe false
        operations.last().basis.contains(clearedOpId) shouldBe true
        currentState.organization.memberships(edition.id) shouldBe setOf("cat-b")
        currentState.organization.categoryConflicts shouldBe emptyMap()

        // 3. SecondaryContentSession: sequential prepare([]) -> prepare([cat-a]).
        val secondary = SecondaryContentSession(stack)
        secondary.observe(listOf(identity))
        val clearBatch = secondary.prepare(listOf(SecondaryContentMutation(identity, memberships = emptySet())))
        clearBatch.commit() shouldBe true
        val secClearedOpId = operations.last().operationId
        val addBatch = secondary.prepare(listOf(SecondaryContentMutation(identity, memberships = setOf(10L))))
        addBatch.commit() shouldBe true
        addBatch.permitsEffects shouldBe true
        operations.last().basis.contains(secClearedOpId) shouldBe true
        currentState.organization.memberships(edition.id) shouldBe setOf("cat-a")
        currentState.organization.categoryConflicts shouldBe emptyMap()
    }

    private fun op(
        stack: Stack,
        id: String,
        payload: Payload,
        device: String,
        sequence: Long,
        context: Map<String, Long> = emptyMap(),
        basis: Set<String> = emptySet(),
        origin: Origin = Origin.LOCAL_PUBLIC,
    ) = Operation(
        collectionId = "collection",
        stack = stack,
        dataEpoch = "epoch",
        deviceId = device,
        sequence = sequence,
        operationId = id,
        payload = payload,
        context = context,
        basis = basis,
        origin = origin,
    )
}
