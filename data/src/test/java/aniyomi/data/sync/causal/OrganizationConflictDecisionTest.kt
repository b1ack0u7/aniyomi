package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetCategoryOrder
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class OrganizationConflictDecisionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit recovery retains category when deletion conflicts with edit`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { local ->
            SyncSqliteFixture(stack).use { peer ->
                val repo = local.repository()
                val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                local.seedCategory(10, "Initial", flags = 17, hidden = true)
                repo.bindCategory("category", 10)
                val create = repo.author(CreateCategory("category", "Initial"))
                other.receive(create.bytes())
                val basis = setOf(create.operation.operationId)
                repo.author(EditCategory("category", "Edited"), basis)
                repo.receive(other.author(DeleteCategory("category"), basis).bytes())
                val field = FieldRef(Field.CATEGORY_DELETED, categoryId = "category")
                val preview = repo.previewOrganizationConflict(field) { true }
                val choice = Value.BooleanValue(false)
                val command = SyncCommand(ResolveConflict(field, preview.conflictId, choice), preview.basis, "recover")
                repo.resolveOrganizationConflict(preview, command) { true }
                repo.state().organization.categoryDeleted("category") shouldBe false
                local.scalar("SELECT flags || ':' || hidden FROM category WHERE id = 10") shouldBe "17:1"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit order resolution and sqlite projection abort remain atomic`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { local ->
            SyncSqliteFixture(stack).use { peer ->
                val repo = local.repository()
                val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                local.seedCategory(10, "First")
                local.seedCategory(11, "Second")
                repo.bindCategory("a", 10)
                repo.bindCategory("b", 11)
                val first = repo.author(CreateCategory("a", "First"))
                val second = repo.author(CreateCategory("b", "Second"))
                other.receive(first.bytes())
                other.receive(second.bytes())
                repo.author(SetCategoryOrder(listOf("a", "b")))
                repo.receive(other.author(SetCategoryOrder(listOf("b", "a"))).bytes())
                val field = FieldRef(Field.CATEGORY_ORDER)
                val preview = repo.previewOrganizationConflict(field) { true }
                val choice = Value.IdsValue(listOf("b", "a"))
                val command = SyncCommand(ResolveConflict(field, preview.conflictId, choice), preview.basis, "order")
                val before = repo.outbox().size
                local.execute(
                    "CREATE TRIGGER fail_order BEFORE UPDATE OF sort ON category " +
                        "BEGIN SELECT RAISE(ABORT, 'projection failure'); END",
                )
                runCatching { repo.resolveOrganizationConflict(preview, command) { true } }.isFailure shouldBe true
                repo.outbox().size shouldBe before
                (repo.state().organization.registers[field]?.conflictId != null) shouldBe true
                local.execute("DROP TRIGGER fail_order")
                repo.resolveOrganizationConflict(preview, command) { true }
                repo.state().organization.registers[field]?.value shouldBe choice
                local.scalar("SELECT sort FROM category WHERE id = 11") shouldBe "0"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote candidate after preview remains unresolved after observed choice`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { local ->
            SyncSqliteFixture(stack).use { peer ->
                SyncSqliteFixture(stack).use { third ->
                    val repo = local.repository()
                    val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                    val late = third.repository(SyncScope("collection", "epoch", "third"))
                    local.seedCategory(10, "Initial")
                    repo.bindCategory("category", 10)
                    val create = repo.author(CreateCategory("category", "Initial"))
                    other.receive(create.bytes())
                    late.receive(create.bytes())
                    val basis = setOf(create.operation.operationId)
                    repo.author(EditCategory("category", "Mine"), basis)
                    val theirs = other.author(EditCategory("category", "Theirs"), basis)
                    repo.receive(theirs.bytes())
                    val field = FieldRef(Field.CATEGORY_NAME, categoryId = "category")
                    val preview = repo.previewOrganizationConflict(field) { true }
                    preview.candidates.toSet() shouldBe setOf(Value.TextValue("Mine"), Value.TextValue("Theirs"))
                    val lateEdit = late.author(EditCategory("category", "Late"), basis)
                    repo.receive(lateEdit.bytes())
                    val command = SyncCommand(
                        ResolveConflict(field, preview.conflictId, Value.TextValue("Mine")),
                        preview.basis,
                        "decision",
                    )
                    repo.resolveOrganizationConflict(preview, command) { true }
                    val register = requireNotNull(repo.state().organization.registers[field])
                    register.candidates.map { it.value }.toSet() shouldBe
                        setOf(Value.TextValue("Mine"), Value.TextValue("Late"))
                    (register.conflictId != null) shouldBe true
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `revoked context and missing binding reject without outbox mutation`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { local ->
            SyncSqliteFixture(stack).use { peer ->
                val repo = local.repository()
                val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                local.seedCategory(10, "Initial")
                repo.bindCategory("category", 10)
                val create = repo.author(CreateCategory("category", "Initial"))
                other.receive(create.bytes())
                val basis = setOf(create.operation.operationId)
                repo.author(EditCategory("category", "Mine"), basis)
                repo.receive(other.author(EditCategory("category", "Theirs"), basis).bytes())
                val field = FieldRef(Field.CATEGORY_NAME, categoryId = "category")
                val preview = repo.previewOrganizationConflict(field) { true }
                val command = SyncCommand(
                    ResolveConflict(field, preview.conflictId, Value.TextValue("Mine")),
                    preview.basis,
                    "decision",
                )
                val before = repo.outbox().size
                runCatching { repo.resolveOrganizationConflict(preview, command) { false } }.isFailure shouldBe true
                local.execute("DELETE FROM category WHERE id = 10")
                runCatching { repo.resolveOrganizationConflict(preview, command) { true } }.isFailure shouldBe true
                repo.outbox().size shouldBe before
            }
        }
    }
}
