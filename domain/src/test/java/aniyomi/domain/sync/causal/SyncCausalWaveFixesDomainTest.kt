package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SyncCausalWaveFixesDomainTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `semantic validator matches full replay after category deletion association and recovery`(stack: Stack) {
        val operations = mutableListOf<Operation>()
        var phoneSeq = 0L
        var tabletSeq = 0L
        val context = mutableMapOf<String, Long>()
        fun addPhone(id: String, payload: Payload, basis: Set<String> = emptySet()): Operation {
            phoneSeq++
            val op = Operation("collection", stack, "epoch", "phone", phoneSeq, id, payload, context.toMap(), basis)
            context["phone"] = phoneSeq
            operations += op
            return op
        }
        fun addTablet(
            id: String,
            payload: Payload,
            basis: Set<String> = emptySet(),
            ctx: Map<String, Long> = context.toMap(),
        ): Operation {
            tabletSeq++
            val op = Operation("collection", stack, "epoch", "tablet", tabletSeq, id, payload, ctx, basis)
            context["tablet"] = tabletSeq
            operations += op
            return op
        }

        val catDeleted = addPhone("create-del", CreateCategory("cat-del", "Deleted"))
        val catLive = addPhone("create-live", CreateCategory("cat-live", "Live"))
        val catMerge = addPhone("create-merge", CreateCategory("cat-merge", "Merged"))
        val catRecover = addPhone("create-recover", CreateCategory("cat-recover", "Recoverable"))

        val delOp = addPhone("delete-cat", DeleteCategory("cat-del"), setOf(catDeleted.operationId))

        // Many SetMemberships across live categories after deletion must stay O(M) and match replay.
        val editions = (1..250).map { idx ->
            val key = EditionKey("collection", stack, 1L, "/title/$idx")
            addPhone("ed-$idx", DeclareEdition(key, "Title $idx", "Source"))
            key
        }
        val firstMembership = addPhone("m-1", SetMemberships(editions.first().id, setOf("cat-live")))
        for (i in 1 until editions.size) {
            addPhone("m-${i + 1}", SetMemberships(editions[i].id, setOf("cat-live")))
        }
        addPhone(
            "m-1-update",
            SetMemberships(editions.first().id, setOf("cat-live")),
            setOf(firstMembership.operationId),
        )

        // Writing to a deleted category with deletion in reviewed basis must be rejected.
        operations += Operation(
            "collection",
            stack,
            "epoch",
            "bad-edit-device",
            1L,
            "bad-edit-deleted",
            EditCategory("cat-del", "ShouldFail"),
            context.toMap(),
            setOf(delOp.operationId),
        )
        operations += Operation(
            "collection",
            stack,
            "epoch",
            "bad-member-device",
            1L,
            "bad-member-deleted",
            SetMemberships(editions.first().id, setOf("cat-del")),
            context.toMap(),
            setOf(delOp.operationId),
        )

        // Concurrent deletion vs edit on catRecover, then explicit recovery via ResolveConflict.
        val beforeRecoverCtx = context.toMap()
        val recDel = addPhone("rec-del", DeleteCategory("cat-recover"), setOf(catRecover.operationId))
        val recEdit = addTablet(
            "rec-edit",
            EditCategory("cat-recover", "Kept"),
            setOf(catRecover.operationId),
            ctx = beforeRecoverCtx,
        )
        val previewState = SyncReducer.reduceByReplay(operations)
        val recField = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-recover")
        val recConflictId = requireNotNull(previewState.organization.registers[recField]?.conflictId)
        val recResolve = addPhone(
            "rec-resolve",
            ResolveConflict(recField, recConflictId, Value.BooleanValue(false)),
            setOf(recDel.operationId, recEdit.operationId),
        )
        // Post-recovery edit has deletion in transitive reviewed basis, but deletion was superseded.
        addPhone("rec-edit-after", EditCategory("cat-recover", "RenamedAfterRecovery"), setOf(recResolve.operationId))

        // Associate catMerge with catLive using full observed revision provenance.
        val assocBasis = listOf("cat-live", "cat-merge").flatMap { cat ->
            listOf(
                FieldRef(Field.CATEGORY_NAME, categoryId = cat),
                FieldRef(Field.CATEGORY_DELETED, categoryId = cat),
            ).flatMap { previewState.organization.registers[it]?.provenance.orEmpty() }
        }.toSet()
        addPhone("assoc-live", AssociateCategories(setOf("cat-live", "cat-merge"), assocBasis), assocBasis)

        val indexed = SyncReducer.reduce(operations)
        val replay = SyncReducer.reduceByReplay(operations)
        indexed shouldBe replay
        indexed.rejected["bad-edit-deleted"] shouldBe "category-deleted"
        indexed.rejected["bad-member-deleted"] shouldBe "category-deleted"
        ("rec-edit-after" in indexed.appliedOperationIds) shouldBe true
        ("assoc-live" in indexed.appliedOperationIds) shouldBe true
        ("m-250" in indexed.appliedOperationIds) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reviewed edition projection supports RecordActivity and reconciled ClearHistory barriers`(stack: Stack) {
        val edition = EditionKey("collection", stack, 1L, "/kimi")
        val item = ItemKey(edition.id, "/kimi/1")
        val edCycle = ProgressCycles.editionRoot("collection", stack, edition.id)
        val itemCycle = CycleRef(edCycle, ProgressCycles.itemRoot(edCycle, item.id))

        val op1 = Operation("collection", stack, "epoch", "phone", 1L, "op-1", DeclareEdition(edition, "Kimi", "Src"))
        val op2 = Operation(
            "collection",
            stack,
            "epoch",
            "phone",
            2L,
            "op-2",
            DeclareItem(item, "Ep 1"),
            mapOf("phone" to 1L),
        )
        val redacted = Operation(
            "collection",
            stack,
            "epoch",
            "phone",
            3L,
            "op-3",
            RedactedActivity(
                originalOperationId = "op-3",
                originalHash = "a".repeat(64),
                originalDot = Dot("phone", stack, 3L),
                activityId = "act-old",
                editionId = edition.id,
                itemId = item.id,
                itemUrlHash = item.urlHash,
            ),
            mapOf("phone" to 2L),
        )
        val clear = Operation(
            "collection",
            stack,
            "epoch",
            "phone",
            4L,
            "op-4",
            ClearHistory(HistoryScope()),
            mapOf("phone" to 3L),
        )
        val act0 = Operation(
            "collection",
            stack,
            "epoch",
            "phone",
            5L,
            "op-5",
            RecordActivity(
                activityId = "act-new",
                item = item,
                cycle = itemCycle,
                occurredAtUtcMs = 50_000L,
                checkpoint = 0L,
                observedBarriers = setOf("op-4"),
                editionName = "Kimi",
                itemName = "Ep 1",
            ),
            mapOf("phone" to 4L),
        )
        val act1 = Operation(
            "collection",
            stack,
            "epoch",
            "phone",
            6L,
            "op-6",
            RecordActivity(
                activityId = "act-new",
                item = item,
                cycle = itemCycle,
                occurredAtUtcMs = 60_000L,
                checkpoint = 1L,
                observedBarriers = setOf("op-4"),
                editionName = "Kimi",
                itemName = "Ep 1",
                startOperationId = "op-5",
            ),
            mapOf("phone" to 5L),
        )

        val applied = listOf(op1, op2, redacted, clear)
        val additions = listOf(act0, act1)
        val checkpoint = mapOf("phone" to 4L)
        val projected = requireNotNull(
            SyncReducer.projectReviewedEdition(edition.id, applied, additions, checkpoint),
        )
        val full = SyncReducer.reduce(applied + additions)
        projected.history shouldBe full.history
        projected.appliedOperationIds shouldBe full.appliedOperationIds

        val encoded = ReviewedEditionProjectionCodec.encode(edition.id, projected)
        ReviewedEditionProjectionCodec.decode(edition.id, encoded) shouldBe projected
    }
}
