package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetCategoryOrder
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.normalized
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SyncOrganizationAdversarialTest {
    @Test
    fun `identical local and shared category IDs cannot cross manga anime`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.MANGA).use { manga ->
            SyncSqliteFixture(Stack.ANIME).use { anime ->
                val m = manga.repository()
                val a = anime.repository()
                manga.seedCategory(7, "Same", flags = 31, hidden = true)
                anime.seedCategory(7, "Same", flags = 82)
                m.bindCategory("same-id", 7)
                a.bindCategory("same-id", 7)
                val mc = m.createCategory("same-id", "Same")
                a.createCategory("same-id", "Same")
                m.renameCategory("same-id", "Manga only", setOf(mc.operation.operationId))
                manga.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = 7") shouldBe
                    "Manga only:31:1"
                anime.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = 7") shouldBe
                    "Same:82:0"
                val before = a.state()
                runCatching { a.receive(mc.bytes()) }.isFailure shouldBe true
                a.state() shouldBe before
                anime.scalar("SELECT count(*) FROM pragma_foreign_key_check") shouldBe "0"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `empty membership cannot silently remove an unobserved concurrent addition`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val (local, _) = f.seed()
            f.execute("UPDATE ${f.titleTable} SET favorite = 1 WHERE id = $local")
            val key = EditionKey("collection", stack, 1, "/title")
            repo.bindEdition(key, local)
            repo.author(DeclareEdition(key, "Title", "Source"))
            repo.createCategory("a", "A")
            repo.createCategory("b", "B")
            val oldMember = repo.author(SetMembership(key.id, "a", true))
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            repo.outbox().forEach(remote::receive)
            val unseen = remote.author(SetMembership(key.id, "b", true))
            repo.setMemberships(key.id, emptySet(), setOf(oldMember.operation.operationId))
            f.scalar("SELECT categories FROM ${f.libraryView} WHERE id = $local") shouldBe "0"
            repo.receive(unseen.bytes())
            val field = FieldRef(Field.MEMBERSHIP, editionId = key.id, categoryId = "b")
            val conflict = repo.state().organization.registers.getValue(field)
            conflict.candidates.map { it.value }.toSet() shouldBe
                setOf(Value.BooleanValue(false), Value.BooleanValue(true))
            repo.author(
                ResolveConflict(field, requireNotNull(conflict.conflictId), Value.BooleanValue(true)),
                conflict.provenance,
            )
            val category = requireNotNull(repo.categoryBindings()["b"])
            f.scalar("SELECT categories FROM ${f.libraryView} WHERE id = $local") shouldBe category.toString()
            f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "1"
            f.scalar("SELECT count(*) FROM pragma_foreign_key_check") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit category name and order resolutions survive physical reopen with local presentation`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val repo = f.repository()
            f.seedCategory(11, "A", flags = 101, hidden = true)
            repo.bindCategory("a", 11)
            val a = repo.createCategory("a", "A")
            repo.createCategory("b", "B")
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            repo.outbox().forEach(remote::receive)
            repo.renameCategory("a", "Left", setOf(a.operation.operationId))
            repo.setCategoryOrder(listOf("a", "b"), emptySet())
            val rename = remote.author(EditCategory("a", "Right"), setOf(a.operation.operationId))
            val order = remote.author(SetCategoryOrder(listOf("b", "a")))
            repo.receive(rename.bytes())
            repo.receive(order.bytes())
            listOf(
                FieldRef(Field.CATEGORY_NAME, categoryId = "a") to Value.TextValue("Right"),
                FieldRef(Field.CATEGORY_ORDER) to Value.IdsValue(listOf("b", "a")),
            ).forEach { (field, choice) ->
                val current = repo.state().organization.registers.getValue(field)
                repo.author(ResolveConflict(field, requireNotNull(current.conflictId), choice), current.provenance)
            }
            f.scalar("SELECT name || ':' || sort || ':' || flags || ':' || hidden FROM category WHERE id = 11") shouldBe
                "Right:1:101:1"
            val state = repo.state().normalized()
            val outgoing = repo.outbox()
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val next = reopened.repository()
                next.receive(order.bytes())
                next.receive(rename.bytes())
                next.state().normalized() shouldBe state
                next.outbox() shouldBe outgoing
                reopened.scalar(
                    "SELECT name || ':' || sort || ':' || flags || ':' || hidden FROM category WHERE id = 11",
                ) shouldBe "Right:1:101:1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `rename with deletion basis cannot recreate a causally deleted category`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val create = repo.createCategory("a", "A")
            val deletion = repo.deleteCategory("a", setOf(create.operation.operationId))
            val before = repo.state()
            val outgoing = repo.outbox()
            val checkpoints = repo.checkpoints()
            val sequence = f.scalar("SELECT next_sequence FROM sync_scope")
            val attempt = runCatching { repo.renameCategory("a", "Resurrected", setOf(deletion.operation.operationId)) }
            attempt.isFailure shouldBe true
            repo.state() shouldBe before
            repo.outbox() shouldBe outgoing
            repo.checkpoints() shouldBe checkpoints
            f.scalar("SELECT next_sequence FROM sync_scope") shouldBe sequence
            f.scalar("SELECT count(*) FROM category WHERE id > 0") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `membership and repeated creation cannot replace category deletion as an ordinary edit`(stack: Stack) =
        runBlocking<Unit> {
            repeat(3) { variant ->
                SyncSqliteFixture(stack).use { f ->
                    val repo = f.repository()
                    val key = edition(f, repo, "/title").first
                    val create = repo.createCategory("a", "A")
                    val deletion = repo.deleteCategory("a", setOf(create.operation.operationId))
                    val before = repo.state()
                    val basis = setOf(deletion.operation.operationId)
                    val result = runCatching {
                        when (variant) {
                            0 -> repo.author(SetMembership(key.id, "a", false), basis)
                            1 -> repo.setMemberships(key.id, setOf("a"), basis)
                            else -> repo.author(CreateCategory("a", "Again"), basis)
                        }
                    }
                    result.isFailure shouldBe true
                    repo.state() shouldBe before
                    f.scalar("SELECT count(*) FROM category WHERE id > 0") shouldBe "0"
                    f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "0"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `tombstoned binding must not delete an unrelated personal category`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val create = repo.createCategory("a", "A")
            repo.deleteCategory("a", setOf(create.operation.operationId))
            f.seedCategory(91, "Unrelated", flags = 137, hidden = true)
            val before = repo.state()
            runCatching { repo.bindCategory("a", 91) }.isFailure shouldBe true
            f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = 91") shouldBe
                "Unrelated:137:1"
            repo.state() shouldBe before
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `alias and transitive basis cannot launder a category tombstone`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            repo.createCategory("a", "Same")
            repo.createCategory("b", "Same")
            val preview = repo.state().appliedOperationIds
            repo.author(AssociateCategories(setOf("a", "b"), preview), preview)
            val deletion = repo.deleteCategory("b", repo.state().appliedOperationIds)
            val order = repo.setCategoryOrder(emptyList(), setOf(deletion.operation.operationId))
            val state = repo.state()
            val outgoing = repo.outbox()
            val checkpoints = repo.checkpoints()
            val sequence = f.scalar("SELECT next_sequence FROM sync_scope")
            runCatching {
                repo.renameCategory("b", "Laundered", setOf(order.operation.operationId))
            }.isFailure shouldBe true
            repo.state() shouldBe state
            repo.outbox() shouldBe outgoing
            repo.checkpoints() shouldBe checkpoints
            f.scalar("SELECT next_sequence FROM sync_scope") shouldBe sequence
            repo.categoryBindings().values.toSet() shouldBe setOf(null)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `editing a deletion conflict cannot silently resolve presence but explicit choice can`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                f.seedCategory(18, "A", flags = 73, hidden = true)
                repo.bindCategory("a", 18)
                val create = repo.createCategory("a", "A")
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                remote.receive(create)
                val edit = remote.author(EditCategory("a", "Concurrent"), setOf(create.operation.operationId))
                repo.deleteCategory("a", setOf(create.operation.operationId))
                repo.receive(edit.bytes())
                val before = repo.state()
                runCatching { repo.renameCategory("a", "Implicit restore", before.appliedOperationIds) }
                    .isFailure shouldBe true
                repo.state() shouldBe before
                val field = FieldRef(Field.CATEGORY_DELETED, categoryId = "a")
                val conflict = before.organization.registers.getValue(field)
                repo.author(
                    ResolveConflict(field, requireNotNull(conflict.conflictId), Value.BooleanValue(false)),
                    conflict.provenance,
                )
                val name = repo.state().organization.registers.getValue(FieldRef(Field.CATEGORY_NAME, categoryId = "a"))
                repo.renameCategory("a", "Explicit restore", name.provenance)
                val local = requireNotNull(repo.categoryBindings()["a"])
                f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = $local") shouldBe
                    "Explicit restore:73:1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `archive rollback is atomic and does not corrupt category presentation or outbox`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                f.seedCategory(13, "Original", flags = 255, hidden = true)
                repo.bindCategory("a", 13)
                val create = repo.createCategory("a", "Original")
                val state = repo.state()
                val outgoing = repo.outbox()
                val checkpoints = repo.checkpoints()
                f.execute(
                    "CREATE TRIGGER refuse_delete BEFORE DELETE ON category WHEN old.id = 13 " +
                        "BEGIN SELECT RAISE(ABORT, 'delete-after-archive'); END",
                )
                runCatching { repo.deleteCategory("a", setOf(create.operation.operationId)) }.isFailure shouldBe true
                repo.state() shouldBe state
                repo.outbox() shouldBe outgoing
                repo.checkpoints() shouldBe checkpoints
                repo.categoryBindings()["a"] shouldBe 13L
                f.scalar("SELECT count(*) FROM sync_category_archive") shouldBe "0"
                f.scalar("SELECT count(*) FROM sync_category_member_archive") shouldBe "0"
                f.scalar("SELECT flags || ':' || hidden FROM category WHERE id = 13") shouldBe "255:1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `archived membership never attaches to a different title reusing a local ID`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val (local, _) = f.seed()
            val key = EditionKey("collection", stack, 1, "/title")
            repo.bindEdition(key, local)
            repo.author(DeclareEdition(key, "Title", "Source"))
            repo.createCategory("a", "A")
            repo.author(SetMembership(key.id, "a", true))
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            repo.outbox().forEach(remote::receive)
            val edit = remote.author(EditCategory("a", "Concurrent"), repo.state().appliedOperationIds)
            repo.deleteCategory("a", repo.state().appliedOperationIds)
            f.execute("UPDATE ${f.titleTable} SET remote_url = '/different' WHERE id = $local")
            repo.receive(edit.bytes())
            repo.state().organization.categoryConflicts.isNotEmpty() shouldBe true
            f.scalar("SELECT count(*) FROM category WHERE id > 0") shouldBe "1"
            f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "0"
            f.scalar("SELECT remote_url FROM ${f.titleTable} WHERE id = $local") shouldBe "/different"
            f.scalar("SELECT count(*) FROM pragma_foreign_key_check") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `matching shared IDs in different collections create separate rows and independent presentation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val first = f.repository()
                val second = f.repository(SyncScope("other", "epoch", "tablet"))
                val created = first.createCategory("a", "Same")
                val id = requireNotNull(first.categoryBindings()["a"])
                f.execute("UPDATE category SET flags = 123, hidden = 1 WHERE id = $id")
                second.createCategory("a", "Same")
                val otherId = requireNotNull(second.categoryBindings()["a"])
                (id != otherId) shouldBe true
                second.renameCategory("a", "Other", second.state().appliedOperationIds)
                first.renameCategory("a", "First", setOf(created.operation.operationId))
                f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = $id") shouldBe
                    "First:123:1"
                f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = $otherId") shouldBe
                    "Other:0:0"
                runCatching { first.bindCategory("foreign", otherId) }.isFailure shouldBe true
            }
        }

    @Test
    fun `breaking a concurrent season cycle applies the remaining relation and preserves flags`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val a = edition(f, repo, "/a")
            val b = edition(f, repo, "/b")
            f.execute("UPDATE anime SET user_season_flags = 987 WHERE id = ${b.second}")
            val left = SimulatedReplica("collection", Stack.ANIME, "epoch", "left")
            val right = SimulatedReplica("collection", Stack.ANIME, "epoch", "right")
            repo.outbox().forEach {
                left.receive(it)
                right.receive(it)
            }
            val ab = left.author(SetSeasonParent(a.first.id, b.first.id, "One"))
            val ba = right.author(SetSeasonParent(b.first.id, a.first.id, "Two"))
            repo.receive(ab.bytes())
            repo.receive(ba.bytes())
            f.scalar("SELECT count(*) FROM anime WHERE parent_id IS NOT NULL") shouldBe "0"
            repo.author(SetSeasonParent(a.first.id, null), setOf(ab.operation.operationId))
            repo.state().organization.seasonCycles shouldBe emptySet()
            f.scalar("SELECT parent_id FROM anime WHERE id = ${b.second}") shouldBe a.second.toString()
            f.scalar("SELECT user_season_flags FROM anime WHERE id = ${b.second}") shouldBe "987"
            f.scalar(
                "SELECT descriptive_number FROM sync_season_projection WHERE edition_id = '${b.first.id}'",
            ) shouldBe "Two"
            f.scalar("SELECT count(*) FROM pragma_foreign_key_check") shouldBe "0"
        }
    }

    private suspend fun edition(f: SyncSqliteFixture, repo: SyncPersistence, url: String): Pair<EditionKey, Long> {
        val (local, _) = f.seed(url, "$url-child")
        val key = EditionKey("collection", f.stack, 1, url)
        repo.bindEdition(key, local)
        repo.author(DeclareEdition(key, "Title", "Source"))
        return key to local
    }
}
