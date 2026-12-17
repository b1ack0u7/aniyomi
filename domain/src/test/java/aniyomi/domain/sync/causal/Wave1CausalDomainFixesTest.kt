package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class Wave1CausalDomainFixesTest {
    @AfterEach
    fun tearDown() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-09 Wire string fast-path preserves exact decoding hashes and error semantics`(stack: Stack) {
        val edition = EditionKey("collection", stack, 7L, "/title/a-b")
        val cases = listOf(
            DeclareEdition(edition, "Plain ASCII Title", "Source"),
            DeclareEdition(edition, "Unicode 日本語 \uD83D\uDE00 Café", "Source/1"),
            DeclareEdition(edition, "Quoted \"title\" \\ slash \n line \t tab", "Escaped \"src\""),
        )
        for ((index, payload) in cases.withIndex()) {
            val op = Operation(
                collectionId = "collection",
                stack = stack,
                dataEpoch = "epoch",
                deviceId = "phone",
                sequence = index + 1L,
                operationId = "op-$index",
                payload = payload,
                context = if (index == 0) emptyMap() else mapOf("phone" to index.toLong()),
            )
            val stored = StoredOperation.create(op)
            val decoded = SyncWire.decode(stored.bytes())
            decoded shouldBe op
            StoredOperation.decode(stored.bytes()).hash shouldBe stored.hash
        }

        val sampleJson = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "epoch",
                "phone",
                1L,
                "op-dup",
                DeclareEdition(edition, "Title", "Source"),
            ),
        ).bytes().decodeToString()

        // Escaped duplicate JSON key must still be rejected.
        val dupEscapedKey = sampleJson.replaceFirst(
            "\"deviceId\":\"phone\"",
            "\"deviceId\":\"phone\",\"\\u0064eviceId\":\"phone\"",
        )
        assertThrows<IllegalArgumentException> {
            SyncWire.decode(dupEscapedKey.encodeToByteArray())
        }.message shouldBe "Duplicate JSON key"

        // Control char in URL still fails Wire validation, and invalid escape / unterminated string still fail.
        val controlInUrl = sampleJson.replaceFirst("\"/title/a-b\"", "\"/title/\u0001a-b\"")
        assertThrows<IllegalArgumentException> {
            SyncWire.decode(controlInUrl.encodeToByteArray())
        }.message shouldBe "Invalid URL"

        val badEscape = sampleJson.replaceFirst("\"Title\"", "\"Ti\\xtle\"")
        assertThrows<Exception> {
            SyncWire.decode(badEscape.encodeToByteArray())
        }

        val unterminated = sampleJson.substring(0, sampleJson.lastIndexOf('"'))
        assertThrows<IllegalStateException> {
            SyncWire.decode(unterminated.encodeToByteArray())
        }.message shouldBe "Unterminated JSON string"
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-02 projectReviewedEdition admits concurrent multi-device ops with contextTips and rejects nonclosed-context`(
        stack: Stack,
    ) {
        val e1 = EditionKey("collection", stack, 1L, "/e1")
        val e2 = EditionKey("collection", stack, 1L, "/e2")

        val op1 = Operation(
            "collection",
            stack,
            "epoch",
            "devA",
            1L,
            "op-e1",
            DeclareEdition(e1, "E1", "Src"),
        )
        val op2 = Operation(
            "collection",
            stack,
            "epoch",
            "devA",
            2L,
            "op-e2",
            DeclareEdition(e2, "E2", "Src"),
            context = mapOf("devA" to 1L),
        )
        val op3 = Operation(
            "collection",
            stack,
            "epoch",
            "devA",
            3L,
            "op-e1-fav-a",
            SetFavorite(e1.id, true),
            context = mapOf("devA" to 2L),
        )
        val op4 = Operation(
            "collection",
            stack,
            "epoch",
            "devB",
            1L,
            "op-e2-fav-b",
            SetFavorite(e2.id, true),
            context = mapOf("devA" to 2L),
        )
        val baseline = listOf(op1, op2, op3, op4)
        val checkpoint = mapOf("devA" to 3L, "devB" to 1L)
        val e1Applied = baseline.filter { SyncReducer.reviewedEditionId(it.payload) == e1.id }
        val tipContexts = baseline.associate { it.dot to it.context }

        // Valid concurrent op from devB on E1: observes devA:2 and devB:1, does NOT observe devA:3.
        val concurrentValid = Operation(
            "collection",
            stack,
            "epoch",
            "devB",
            2L,
            "op-e1-fav-b",
            SetFavorite(e1.id, false),
            context = mapOf("devA" to 2L, "devB" to 1L),
        )
        // Strict mode without contextTips still returns null.
        SyncReducer.projectReviewedEdition(e1.id, e1Applied, listOf(concurrentValid), checkpoint) shouldBe null

        // With verified contextTips, concurrent op succeeds and matches full SyncReducer.reduce().
        val projected = requireNotNull(
            SyncReducer.projectReviewedEdition(
                e1.id,
                e1Applied,
                listOf(concurrentValid),
                checkpoint,
                contextTips = tipContexts,
            ),
        )
        val expected = SyncReducer.reduce(baseline + concurrentValid)
        projected.registers shouldBe expected.registers.filterKeys { it.editionId == e1.id }
        projected.blockedEditions shouldBe setOf(e1.id)
        projected.appliedOperationIds shouldBe (e1Applied.map { it.operationId }.toSet() + concurrentValid.operationId)

        // Multi-op intra-run chain referencing a dot added earlier in the same additions list.
        val concurrentFollowUp = Operation(
            "collection",
            stack,
            "epoch",
            "devB",
            3L,
            "op-e1-fav-b2",
            SetFavorite(e1.id, true),
            context = mapOf("devA" to 2L, "devB" to 2L),
            basis = setOf(concurrentValid.operationId),
        )
        val projectedChain = requireNotNull(
            SyncReducer.projectReviewedEdition(
                e1.id,
                e1Applied,
                listOf(concurrentValid, concurrentFollowUp),
                checkpoint,
                contextTips = tipContexts,
            ),
        )
        val expectedChain = SyncReducer.reduce(baseline + concurrentValid + concurrentFollowUp)
        projectedChain.registers shouldBe expectedChain.registers.filterKeys { it.editionId == e1.id }

        // Adversarial nonclosed-context counterexample: devC references devB:1 (which requires devA:2),
        // but omits devA:2 (only has devA:1). Even though devB:1 is on E2 (not in E1's applied list),
        // projectReviewedEdition MUST return null, matching SyncReducer.reduce() rejecting "nonclosed-context"!
        val nonClosed = Operation(
            "collection",
            stack,
            "epoch",
            "devC",
            1L,
            "op-nonclosed",
            SetFavorite(e1.id, false),
            context = mapOf("devA" to 1L, "devB" to 1L),
        )
        SyncReducer.projectReviewedEdition(
            e1.id,
            e1Applied,
            listOf(nonClosed),
            checkpoint,
            contextTips = tipContexts,
        ) shouldBe null
        SyncReducer.reduce(baseline + nonClosed).rejected[nonClosed.operationId] shouldBe "nonclosed-context"

        // Missing tip context (dot absent from contextTips) must also return null.
        SyncReducer.projectReviewedEdition(
            e1.id,
            e1Applied,
            listOf(concurrentValid),
            checkpoint,
            contextTips = tipContexts - op4.dot,
        ) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-01 ContentSession checkpoint avoids state scans on normal turns and still catches mid-session ClearHistory`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val scope = SyncScope("collection", "epoch", "phone")
        val edition = EditionKey("collection", stack, 1L, "/manga-1")
        val item = ItemKey(edition.id, "/ch-1")
        val committed = mutableListOf<Operation>()
        var seq = 0L
        var barrierGen = 0L
        var stateCalls = 0
        var reviewedStateCalls = 0

        fun append(payload: Payload, basis: Set<String> = emptySet(), id: String): StoredOperation {
            val prev = if (seq == 0L) emptyMap() else mapOf("phone" to seq)
            val op = Operation("collection", stack, "epoch", "phone", ++seq, id, payload, prev, basis)
            committed += op
            return StoredOperation.create(op)
        }
        append(DeclareEdition(edition, "Title", "Src"), id = "decl-e")
        append(DeclareItem(item, "Ch 1"), id = "decl-i")

        val repo = mockk<IndexedReviewedStatePersistence>(relaxed = true)
        every { repo.scope } returns scope
        every { repo.historyBarrierGeneration } answers { barrierGen }
        coEvery { repo.state() } answers {
            stateCalls++
            SyncReducer.reduce(committed)
        }
        coEvery { repo.reviewedBackupStates(any()) } answers {
            reviewedStateCalls++
            val reduced = SyncReducer.reduce(committed)
            firstArg<Set<EditionKey>>().associate { it.id to reduced }
        }
        coEvery { repo.authorBatch(any(), any()) } answers {
            firstArg<List<SyncCommand>>().map { cmd -> append(cmd.payload, cmd.basis, cmd.operationId) }
        }

        ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition, item) }
        val session = ContentSessions.open(stack, 1L, 1L, false)
        fun pos(v: Long) = if (stack == Stack.MANGA) Position.Pages(v) else Position.Milliseconds(v)

        // Page 1 and Page 2: same barrier generation -> ZERO repo.state() calls and ZERO pre-write barrier reloads!
        stateCalls = 0
        reviewedStateCalls = 0
        session.checkpoint(pos(1), occurredAtUtcMs = 1_000L, historyObservation = barrierGen) shouldBe true
        session.checkpoint(pos(2), occurredAtUtcMs = 2_000L, historyObservation = barrierGen) shouldBe true
        stateCalls shouldBe 0
        // Only the 1 post-write projectionAcceptance call per checkpoint (2 total), 0 pre-write barrier queries.
        reviewedStateCalls shouldBe 2
        val firstActivity = committed.filter { it.payload is RecordActivity }.last().payload as RecordActivity
        firstActivity.checkpoint shouldBe 1L
        firstActivity.observedBarriers shouldBe emptySet()

        // Mid-session ClearHistory arrives and bumps historyBarrierGeneration 0 -> 2.
        val barrierOp = append(ClearHistory(HistoryScope(edition.id)), id = "clear-mid-session")
        barrierGen = 2L

        // Deferred non-activity tick passes historyObservation == 2 (like ReaderViewModel/PlayerViewModel!)
        // with historyActivity = false -> must NOT adopt barrier yet or hide it from the next real page turn!
        session.checkpoint(
            pos(2),
            occurredAtUtcMs = 2_500L,
            historyActivity = false,
            historyObservation = barrierGen,
        ) shouldBe true
        stateCalls shouldBe 0

        // Page 3 passes historyObservation == 2 (matching current barrierGen!) -> MUST still detect
        // barriersGeneration != 2, reload barriers via edition-scoped reviewedBackupStates (0 state() calls!),
        // rotate activityId, and include barrierOp in observedBarriers!
        val beforePage3Reviewed = reviewedStateCalls
        session.checkpoint(pos(3), occurredAtUtcMs = 3_000L, historyObservation = barrierGen) shouldBe true
        stateCalls shouldBe 0
        // 1 edition-scoped barrier refresh + 1 post-write projectionAcceptance = 2 calls.
        (reviewedStateCalls - beforePage3Reviewed) shouldBe 2
        val rotatedActivity = committed.filter { it.payload is RecordActivity }.last().payload as RecordActivity
        (rotatedActivity.activityId != firstActivity.activityId) shouldBe true
        rotatedActivity.checkpoint shouldBe 0L
        rotatedActivity.observedBarriers shouldBe setOf(barrierOp.operation.operationId)

        // Page 4 at generation 2 -> barriersGeneration is now cached at 2 -> ZERO barrier refresh!
        val beforePage4Reviewed = reviewedStateCalls
        session.checkpoint(pos(4), occurredAtUtcMs = 4_000L, historyObservation = barrierGen) shouldBe true
        stateCalls shouldBe 0
        (reviewedStateCalls - beforePage4Reviewed) shouldBe 1
        val continuedActivity = committed.filter { it.payload is RecordActivity }.last().payload as RecordActivity
        continuedActivity.activityId shouldBe rotatedActivity.activityId
        continuedActivity.checkpoint shouldBe 1L
    }

    @Test
    fun `C-01 OrganizationSession MEMBERSHIP resolveConflict inspects via reviewedBackupStates`() =
        runBlocking<Unit> {
            for (stack in Stack.entries) {
                val scope = SyncScope("collection", "epoch", "phone")
                val edition = EditionKey("collection", stack, 1L, "/title-mem")
                val catId = "cat-1"
                val ops = mutableListOf(
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "phone",
                        1L,
                        "decl-e",
                        DeclareEdition(edition, "Title", "Src"),
                    ),
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "phone",
                        2L,
                        "create-c",
                        CreateCategory(catId, "Cat"),
                        context = mapOf("phone" to 1L),
                    ),
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "phone",
                        3L,
                        "m-phone",
                        SetMembership(edition.id, catId, true),
                        context = mapOf("phone" to 2L),
                    ),
                    Operation(
                        "collection",
                        stack,
                        "epoch",
                        "tablet",
                        1L,
                        "m-tablet",
                        SetMembership(edition.id, catId, false),
                        context = mapOf("phone" to 2L),
                    ),
                )
                val initialState = SyncReducer.reduce(ops)
                val field = FieldRef(Field.MEMBERSHIP, editionId = edition.id, categoryId = catId)
                val register = requireNotNull(initialState.organization.registers[field])
                val bindings = mapOf<String, Long?>(catId to 10L)
                val preview = OrganizationConflictPreview(
                    scope = scope,
                    field = field,
                    candidates = register.candidates.map { it.value },
                    conflictId = requireNotNull(register.conflictId),
                    basis = register.provenance,
                    bindings = bindings,
                    state = initialState,
                    context = mapOf("phone" to 3L, "tablet" to 1L),
                    categories = emptyList(),
                )

                var stateCalls = 0
                var reviewedCalls = 0
                val repo = mockk<IndexedReviewedStatePersistence>(relaxed = true)
                every { repo.scope } returns scope
                every { repo.organizationStack } returns stack
                coEvery { repo.categoryBindings() } returns bindings
                coEvery { repo.state() } answers {
                    stateCalls++
                    SyncReducer.reduce(ops)
                }
                coEvery { repo.previewOrganizationConflict(field, any()) } returns preview
                coEvery { repo.resolveOrganizationConflict(preview, any(), any()) } answers {
                    val cmd = secondArg<SyncCommand>()
                    val op = Operation(
                        "collection",
                        stack,
                        "epoch",
                        "phone",
                        4L,
                        cmd.operationId,
                        cmd.payload,
                        mapOf("phone" to 3L, "tablet" to 1L),
                        cmd.basis,
                    )
                    ops += op
                    StoredOperation.create(op)
                }
                coEvery { repo.reviewedBackupStates(any()) } answers {
                    reviewedCalls++
                    val reduced = SyncReducer.reduce(ops)
                    firstArg<Set<EditionKey>>().associate { it.id to reduced }
                }

                ContentSessions.provider = object : ContentSyncProvider {
                    override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = null
                    override suspend fun organizationTarget(stack: Stack): SyncPersistence = repo
                }

                val session = OrganizationSessions.open(stack, false)
                val observedPreview = session.previewConflict(field)
                stateCalls = 0
                reviewedCalls = 0
                session.resolveConflict(observedPreview, Value.BooleanValue(true)) { true } shouldBe true
                session.requiresConflictDecision shouldBe false
                stateCalls shouldBe 0
                reviewedCalls shouldBe 1
            }
        }
}
