package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CategoryPreviewTest {
    @Test
    fun `association requires reviewed category revisions in both stacks`() {
        Stack.entries.forEach { stack ->
            val replica = SimulatedReplica("collection", stack, "epoch", "phone")
            val first = replica.author(CreateCategory("category-a", "Same"))
            val second = replica.author(CreateCategory("category-b", "Same"))
            runCatching {
                replica.author(AssociateCategories(setOf("category-a", "category-b"), emptySet()))
            }.isFailure shouldBe true
            val renamed = replica.author(EditCategory("category-a", "Renamed"), setOf(first.operation.operationId))
            val stale = setOf(first.operation.operationId, second.operation.operationId)
            runCatching {
                replica.author(AssociateCategories(setOf("category-a", "category-b"), stale), stale)
            }.isFailure shouldBe true
            val current = setOf(renamed.operation.operationId, second.operation.operationId)
            replica.author(AssociateCategories(setOf("category-a", "category-b"), current), current)
            replica.state.organization.aliases shouldBe
                mapOf("category-a" to "category-a", "category-b" to "category-a")
        }
    }

    @Test
    fun `transport context cannot turn stale category intention into deletion resolution`() {
        Stack.entries.forEach { stack ->
            val replica = SimulatedReplica("collection", stack, "epoch", "phone")
            val created = replica.author(CreateCategory("category-a", "Original"))
            val deleted = replica.author(DeleteCategory("category-a"), setOf(created.operation.operationId))
            val staleRename = replica.author(EditCategory("category-a", "Stale"), setOf(created.operation.operationId))
            val field = FieldRef(Field.CATEGORY_DELETED, categoryId = "category-a")
            val presence = replica.state.organization.registers.getValue(field)
            presence.candidates.map { it.value }.toSet() shouldBe
                setOf(Value.BooleanValue(true), Value.BooleanValue(false))
            runCatching {
                replica.author(EditCategory("category-a", "Not a resolution"), presence.provenance)
            }.isFailure shouldBe true
            replica.author(
                ResolveConflict(field, requireNotNull(presence.conflictId), Value.BooleanValue(false)),
                presence.provenance,
            )
            replica.author(EditCategory("category-a", "Resolved"), setOf(staleRename.operation.operationId))
            replica.state.organization.categoryDeleted("category-a") shouldBe false
            (deleted.operation.operationId in replica.state.appliedOperationIds) shouldBe true
        }
    }

    @Test
    fun `association cannot invent categories from unreviewed references`() {
        Stack.entries.forEach { stack ->
            val replica = SimulatedReplica("collection", stack, "epoch", "phone")
            runCatching {
                replica.author(AssociateCategories(setOf("category-a", "category-b"), emptySet()))
            }.isFailure shouldBe true
            replica.state.organization.aliases shouldBe emptyMap()
        }
    }
}
