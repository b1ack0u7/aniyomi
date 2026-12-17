package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.SetCategoryOrder
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

class SyncCategoryIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same names stay independent and presentation survives rename order association and empty membership`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val (first, _) = f.seed()
            val (second, _) = f.seed("/second", "/second-item")
            val keys =
                listOf(EditionKey("collection", stack, 1, "/title"), EditionKey("collection", stack, 1, "/second"))
            keys.zip(listOf(first, second)).forEach { (key, local) ->
                repo.bindEdition(key, local)
                repo.author(DeclareEdition(key, "Title", ""))
            }
            val ids = listOf(UUID.randomUUID().toString(), UUID.randomUUID().toString()).sorted()
            f.seedCategory(10, "Same", flags = 17, hidden = true)
            f.seedCategory(11, "Same", flags = 29)
            repo.bindCategory(ids[0], 10)
            repo.bindCategory(ids[1], 11)
            ids.forEach { repo.author(CreateCategory(it, "Same")) }
            repo.author(SetMembership(keys[0].id, ids[0], true))
            repo.author(SetMembership(keys[1].id, ids[1], true))
            f.scalar("SELECT COUNT(*) FROM category WHERE id > 0") shouldBe "2"
            repo.author(SetCategoryOrder(ids.reversed()))
            f.scalar("SELECT sort FROM category WHERE id = 10") shouldBe "1"
            val before = repo.state().appliedOperationIds
            repo.author(AssociateCategories(ids.toSet(), before), before)
            repo.categoryBindings().values.toSet() shouldBe setOf(10L)
            repo.bindCategory(ids[1], 10)
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id = 10") shouldBe "2"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id = 11") shouldBe "0"
            repo.author(EditCategory(ids[1], "Renamed"), repo.state().appliedOperationIds)
            f.scalar("SELECT name FROM category WHERE id = 10") shouldBe "Renamed"
            f.scalar("SELECT flags || ':' || hidden FROM category WHERE id = 10") shouldBe "17:1"
            f.scalar("SELECT flags || ':' || hidden FROM category WHERE id = 11") shouldBe "29:0"
            repo.author(SetMemberships(keys[0].id, emptySet()), repo.state().appliedOperationIds)
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE ${f.titleTable}_id = $first") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE ${f.titleTable}_id = $second") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "2"
            f.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delete followed by unknown concurrent edit restores presentation and members without choosing intent`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            SyncSqliteFixture(stack).use { peer ->
                val repo = f.repository()
                val remote = peer.repository(SyncScope("collection", "epoch", "tablet"))
                val (title, _) = f.seed()
                val key = EditionKey("collection", stack, 1, "/title")
                repo.bindEdition(key, title)
                repo.author(DeclareEdition(key, "Title", ""))
                val category = UUID.randomUUID().toString()
                f.seedCategory(8, "Original", flags = 41, hidden = true)
                repo.bindCategory(category, 8)
                val create = repo.author(CreateCategory(category, "Original"))
                val member = repo.author(SetMembership(key.id, category, true), setOf(create.operation.operationId))
                repo.outbox().forEach { remote.receive(it.bytes()) }
                val edit = remote.author(EditCategory(category, "Other"), setOf(create.operation.operationId))
                repo.author(DeleteCategory(category), setOf(create.operation.operationId, member.operation.operationId))
                f.scalar("SELECT COUNT(*) FROM category WHERE id = 8") shouldBe "0"
                repo.receive(edit.bytes())
                repo.state().organization.categoryConflicts.isNotEmpty() shouldBe true
                val restored = requireNotNull(repo.categoryBindings()[category])
                f.scalar("SELECT flags || ':' || hidden FROM category WHERE id = $restored") shouldBe "41:1"
                f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id = $restored") shouldBe "1"
                f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "1"
                f.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `system categories are rejected and deletion invalidates reused local id`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val id = UUID.randomUUID().toString()
            runCatching { repo.bindCategory(id, 0) }.isFailure shouldBe true
            listOf("0", "system:default").forEach { reserved ->
                runCatching { repo.author(CreateCategory(reserved, "Invalid")) }.isFailure shouldBe true
            }
            f.seedCategory(7, "Bound", flags = 3)
            repo.bindCategory(id, 7)
            repo.author(CreateCategory(id, "Bound"))
            f.execute("DELETE FROM category WHERE id = 7")
            f.seedCategory(7, "Unrelated", flags = 99, hidden = true)
            repo.categoryBindings()[id] shouldBe null
            repo.author(EditCategory(id, "Synced"), repo.state().appliedOperationIds)
            val projected = requireNotNull(repo.categoryBindings()[id])
            (projected != 7L) shouldBe true
            f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = 7") shouldBe
                "Unrelated:99:1"
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "2"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent names orders and membership preserve conflicts and each devices local presentation`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            SyncSqliteFixture(stack).use { g ->
                val left = f.repository()
                val right = g.repository(SyncScope("collection", "epoch", "tablet"))
                val (a, _) = f.seed()
                val (b, _) = g.seed()
                val key = EditionKey("collection", stack, 1, "/title")
                left.bindEdition(key, a)
                right.bindEdition(key, b)
                left.author(DeclareEdition(key, "Title", ""))
                val ids = listOf(UUID.randomUUID().toString(), UUID.randomUUID().toString())
                ids.forEachIndexed { index, id ->
                    f.seedCategory(index + 20L, "Name", flags = 12, hidden = true)
                    g.seedCategory(index + 30L, "Name", flags = 64)
                    left.bindCategory(id, index + 20L)
                    right.bindCategory(id, index + 30L)
                    left.author(CreateCategory(id, "Name"))
                }
                left.outbox().forEach { right.receive(it.bytes()) }
                val basis = left.state().appliedOperationIds
                left.author(EditCategory(ids[0], "Left"), basis)
                left.author(SetCategoryOrder(ids), basis)
                left.author(SetMembership(key.id, ids[0], true), basis)
                right.author(EditCategory(ids[0], "Right"), basis)
                right.author(SetCategoryOrder(ids.reversed()), basis)
                right.author(SetMembership(key.id, ids[0], false), basis)
                right.outbox().forEach { left.receive(it.bytes()) }
                left.outbox().forEach { right.receive(it.bytes()) }
                listOf(left, right).forEach { repo ->
                    val registers = repo.state().organization.registers
                    registers[FieldRef(Field.CATEGORY_NAME, categoryId = ids[0])]?.conflictId.isNullOrEmpty() shouldBe
                        false
                    registers[FieldRef(Field.CATEGORY_ORDER)]?.conflictId.isNullOrEmpty() shouldBe false
                    registers[FieldRef(Field.MEMBERSHIP, editionId = key.id, categoryId = ids[0])]
                        ?.conflictId.isNullOrEmpty() shouldBe false
                }
                f.scalar("SELECT flags || ':' || hidden FROM category WHERE id = 20") shouldBe "12:1"
                g.scalar("SELECT flags || ':' || hidden FROM category WHERE id = 30") shouldBe "64:0"
                f.scalar("PRAGMA foreign_key_check") shouldBe null
                g.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late concurrent membership conflicts with deletion and restores rows while causal removal stays removed`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            SyncSqliteFixture(stack).use { g ->
                val left = f.repository()
                val right = g.repository(SyncScope("collection", "epoch", "tablet"))
                val (a, _) = f.seed()
                val (b, _) = g.seed()
                val key = EditionKey("collection", stack, 1, "/title")
                left.bindEdition(key, a)
                right.bindEdition(key, b)
                left.author(DeclareEdition(key, "Title", ""))
                val category = UUID.randomUUID().toString()
                val create = left.author(CreateCategory(category, "Name"))
                left.outbox().forEach { right.receive(it.bytes()) }
                val add = right.author(SetMembership(key.id, category, true), setOf(create.operation.operationId))
                left.author(DeleteCategory(category), setOf(create.operation.operationId))
                f.scalar("SELECT COUNT(*) FROM category WHERE id > 0") shouldBe "0"
                left.receive(add.bytes())
                left.state().organization.categoryConflicts.isNotEmpty() shouldBe true
                val local = requireNotNull(left.categoryBindings()[category])
                f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id = $local") shouldBe "1"
                left.author(SetMemberships(key.id, emptySet()), left.state().appliedOperationIds)
                f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
                left.receive(add.bytes())
                f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM ${f.itemTable}") shouldBe "1"
                f.scalar("PRAGMA foreign_key_check") shouldBe null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late association with observed deletion does not resurrect aliases or membership`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                SyncSqliteFixture(stack).use { g ->
                    val left = f.repository()
                    val right = g.repository(SyncScope("collection", "epoch", "tablet"))
                    val (title, _) = f.seed()
                    val key = EditionKey("collection", stack, 1, "/title")
                    left.bindEdition(key, title)
                    left.author(DeclareEdition(key, "Title", ""))
                    val ids = listOf(UUID.randomUUID().toString(), UUID.randomUUID().toString()).sorted()
                    ids.forEach { left.author(CreateCategory(it, "Same")) }
                    left.author(SetMembership(key.id, ids[0], true))
                    val before = left.state().appliedOperationIds
                    val association = left.author(AssociateCategories(ids.toSet(), before), before)
                    val deletion = left.author(DeleteCategory(ids[1]), left.state().appliedOperationIds)
                    val events = left.outbox()
                    events.filter { it != association }.forEach { right.receive(it.bytes()) }
                    right.state().pendingOperationIds.contains(deletion.operation.operationId) shouldBe true
                    right.receive(association.bytes())
                    right.receive(association.bytes())
                    ids.forEach { right.state().organization.categoryDeleted(it) shouldBe true }
                    g.scalar("SELECT COUNT(*) FROM category WHERE id > 0") shouldBe "0"
                    g.scalar("SELECT COUNT(*) FROM ${g.membershipTable}") shouldBe "0"
                    f.scalar("SELECT COUNT(*) FROM category WHERE id > 0") shouldBe "1"
                    left.categoryBindings().values.toSet() shouldBe setOf(null)
                    f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
                    g.scalar("PRAGMA foreign_key_check") shouldBe null
                    right.outbox() shouldBe emptyList()
                }
            }
        }
}
