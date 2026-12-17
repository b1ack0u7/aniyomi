package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class Wave2CausalDomainFixesTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `v1 SetMemberships conflict and historical ResolveConflict replay without stale-conflict-id regression`(
        stack: Stack,
    ) {
        val edition = EditionKey("collection", stack, 1L, "/v1-c12-compat")
        val base = listOf(
            op(stack, "ed-1", DeclareEdition(edition, "Title", "Source"), "phone", 1L),
            op(stack, "cat-1", CreateCategory("cat-1", "Action"), "phone", 2L, mapOf("phone" to 1L)),
        )
        val phoneSelect = op(
            stack,
            "m-phone",
            SetMemberships(edition.id, setOf("cat-1")),
            "phone",
            3L,
            mapOf("phone" to 2L),
        )
        val tabletCreate = op(
            stack,
            "cat-2",
            CreateCategory("cat-2", "QA-ExactDup"),
            "tablet",
            1L,
            mapOf("phone" to 2L),
        )
        val tabletAdd = op(
            stack,
            "m-tablet",
            SetMembership(edition.id, "cat-2", true),
            "tablet",
            2L,
            mapOf("phone" to 2L, "tablet" to 1L),
        )

        val conflicted = SyncReducer.reduce(base + phoneSelect + tabletCreate + tabletAdd)
        val cat2Field = FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "cat-2")
        val cat2Register = conflicted.organization.registers.getValue(cat2Field)
        val conflictId = requireNotNull(cat2Register.conflictId)

        // Historical v1 ResolveConflict followed by a subsequent op from the same writer must stay applied.
        val resolve = op(
            stack,
            "res-cat2",
            ResolveConflict(cat2Field, conflictId, Value.BooleanValue(true)),
            "phone",
            4L,
            mapOf("phone" to 3L, "tablet" to 2L),
            basis = cat2Register.provenance,
        )
        val followup = op(
            stack,
            "fav-after",
            SetFavorite(edition.id, true),
            "phone",
            5L,
            mapOf("phone" to 4L, "tablet" to 2L),
        )

        val fullOps = base + phoneSelect + tabletCreate + tabletAdd + resolve + followup
        val reduced = SyncReducer.reduce(fullOps)
        reduced.rejected shouldBe emptyMap()
        reduced.pendingOperationIds shouldBe emptySet()
        reduced shouldBe SyncReducer.reduceByReplay(fullOps)
        reduced.organization.categoryConflicts shouldBe emptyMap()
        reduced.organization.memberships(edition.id) shouldBe setOf("cat-1", "cat-2")
        reduced.registers.getValue(FieldRef(Field.FAVORITE, edition.id)).value shouldBe Value.BooleanValue(true)
    }

    private fun op(
        stack: Stack,
        id: String,
        payload: Payload,
        device: String,
        sequence: Long,
        context: Map<String, Long> = emptyMap(),
        basis: Set<String> = emptySet(),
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
    )
}
