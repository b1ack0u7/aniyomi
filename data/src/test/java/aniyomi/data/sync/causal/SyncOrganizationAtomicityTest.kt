package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.normalized
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

class SyncOrganizationAtomicityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `organization local failure at every boundary rolls back rows basis sequence and outbox`(stack: Stack) =
        runBlocking<Unit> {
            listOf(
                PersistencePoint.EVENT,
                PersistencePoint.PROJECTION,
                PersistencePoint.CHECKPOINT,
                PersistencePoint.SEQUENCE,
                PersistencePoint.OUTBOX,
            ).forEach { point ->
                SyncSqliteFixture(stack).use { f ->
                    var fail: PersistencePoint? = null
                    val repo = f.repository(failpoint = { if (it == fail) error("organization-$point") })
                    val (title) = f.seed()
                    val key = EditionKey("collection", stack, 1, "/title")
                    repo.bindEdition(key, title)
                    repo.author(DeclareEdition(key, "Title", "Source"))
                    val category = UUID.randomUUID().toString()
                    val create = repo.author(CreateCategory(category, "Personal"))
                    val state = repo.state()
                    val outgoing = repo.outbox()
                    val rows = f.rows("SELECT id, name, sort, flags, hidden FROM category ORDER BY id", 5)
                    fail = point
                    runCatching {
                        repo.author(SetMemberships(key.id, setOf(category)), setOf(create.operation.operationId))
                    }.isFailure shouldBe true
                    repo.state() shouldBe state
                    repo.outbox() shouldBe outgoing
                    repo.checkpoints() shouldBe mapOf("phone" to 2L)
                    f.scalar("SELECT next_sequence FROM sync_scope") shouldBe "3"
                    f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "0"
                    f.rows("SELECT id, name, sort, flags, hidden FROM category ORDER BY id", 5) shouldBe rows
                    fail = null
                    val retry = repo.author(
                        SetMemberships(key.id, setOf(category)),
                        setOf(create.operation.operationId),
                    )
                    retry.operation.sequence shouldBe 3L
                    retry.operation.basis shouldBe setOf(create.operation.operationId)
                    f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "1"
                    assertIntegrity(f)
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SQLite abort after first membership restores complete old set and exact sequence`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                val (title) = f.seed()
                val key = EditionKey("collection", stack, 1, "/title")
                repo.bindEdition(key, title)
                repo.author(DeclareEdition(key, "Title", "Source"))
                val ids = List(3) { UUID.randomUUID().toString() }
                val creates = ids.mapIndexed { i, id -> repo.author(CreateCategory(id, "Category $i")) }
                repo.author(SetMemberships(key.id, setOf(ids[0])), creates.map { it.operation.operationId }.toSet())
                val before = repo.state()
                val outgoing = repo.outbox()
                val membership = f.rows("SELECT * FROM ${f.membershipTable}", 3)
                f.execute(
                    "CREATE TRIGGER sync_partial_organization AFTER INSERT ON ${f.membershipTable} " +
                        "WHEN (SELECT count(*) FROM ${f.membershipTable} WHERE ${f.titleTable}_id = $title) = 2 " +
                        "BEGIN SELECT RAISE(ABORT, 'partial-memberships'); END",
                )
                runCatching {
                    repo.author(SetMemberships(key.id, ids.toSet()), before.appliedOperationIds)
                }.isFailure shouldBe true
                repo.state() shouldBe before
                repo.outbox() shouldBe outgoing
                repo.checkpoints() shouldBe mapOf("phone" to 5L)
                f.scalar("SELECT next_sequence FROM sync_scope") shouldBe "6"
                f.rows("SELECT * FROM ${f.membershipTable}", 3) shouldBe membership
                f.execute("DROP TRIGGER sync_partial_organization")
                repo.author(SetMemberships(key.id, ids.toSet()), before.appliedOperationIds)
                    .operation.sequence shouldBe 6L
                f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "3"
                assertIntegrity(f)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `remote organization abort rolls back inbox and checkpoint and retries without echo`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                val category = UUID.randomUUID().toString()
                val create = remote.author(CreateCategory(category, "Remote"))
                f.execute(
                    "CREATE TRIGGER sync_category_abort BEFORE INSERT ON category " +
                        "BEGIN SELECT RAISE(ABORT, 'category-failed'); END",
                )
                runCatching { repo.receive(create.bytes()) }.isFailure shouldBe true
                repo.checkpoints() shouldBe emptyMap()
                repo.categoryBindings() shouldBe emptyMap()
                f.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                f.scalar("SELECT count(*) FROM category") shouldBe "1"
                f.execute("DROP TRIGGER sync_category_abort")
                repo.receive(create.bytes())
                repo.receive(create.bytes())
                repo.checkpoints() shouldBe mapOf("tablet" to 1L)
                repo.outbox() shouldBe emptyList()
                f.scalar("SELECT count(*) FROM category") shouldBe "2"
                f.scalar("SELECT count(*) FROM sync_event") shouldBe "1"
                assertIntegrity(f)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `inverse organization delivery survives reopen lost ACK and repeated exact replay`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            val (title) = f.seed()
            f.execute("UPDATE ${f.titleTable} SET favorite = 1 WHERE id = $title")
            val repo = f.repository()
            val key = EditionKey("collection", stack, 1, "/title")
            repo.bindEdition(key, title)
            val declaration = repo.author(DeclareEdition(key, "Title", "Source"))
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            remote.receive(declaration)
            val category = UUID.randomUUID().toString()
            val create = remote.author(CreateCategory(category, "Remote"))
            val member = remote.author(SetMemberships(key.id, setOf(category)), setOf(create.operation.operationId))
            val clear = remote.author(SetMemberships(key.id, emptySet()), setOf(member.operation.operationId))
            repo.receive(clear.bytes())
            repo.receive(member.bytes())
            repo.checkpoints() shouldBe mapOf("phone" to 1L)
            f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "0"
            repo.receive(create.bytes())
            val expected = repo.state().normalized()
            val bindings = repo.categoryBindings()
            f.scalar("SELECT categories FROM ${f.libraryView} WHERE id = $title") shouldBe "0"
            f.closeConnection()
            SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                val next = reopened.repository()
                next.outbox() shouldBe listOf(declaration)
                listOf(clear, member, create, clear).forEach { next.receive(it.bytes()) }
                next.state().normalized() shouldBe expected
                next.categoryBindings() shouldBe bindings
                next.checkpoints() shouldBe mapOf("phone" to 1L, "tablet" to 3L)
                next.outbox() shouldBe listOf(declaration)
                next.acknowledge(declaration.receipt())
                next.acknowledge(declaration.receipt())
                next.outbox() shouldBe emptyList()
                reopened.scalar("SELECT count(*) FROM ${reopened.membershipTable}") shouldBe "0"
                reopened.scalar("SELECT count(*) FROM category WHERE id > 0") shouldBe "1"
                assertIntegrity(reopened)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `one category row cannot be adopted by another collection or epoch`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            f.seedCategory(9, "Local", flags = 77, hidden = true)
            val first = f.repository()
            val category = UUID.randomUUID().toString()
            first.bindCategory(category, 9)
            first.author(CreateCategory(category, "Shared"))
            listOf(SyncScope("other", "epoch", "phone"), SyncScope("collection", "other", "phone"))
                .forEach { scope ->
                    val other = f.repository(scope)
                    runCatching { other.bindCategory(UUID.randomUUID().toString(), 9) }.isFailure shouldBe true
                    other.categoryBindings() shouldBe emptyMap()
                    other.checkpoints() shouldBe emptyMap()
                }
            f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id = 9") shouldBe "Shared:77:1"
            first.categoryBindings()[category] shouldBe 9L
            assertIntegrity(f)
        }
    }

    private suspend fun assertIntegrity(fixture: SyncSqliteFixture) {
        fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        fixture.scalar("PRAGMA foreign_key_check") shouldBe null
    }
}
