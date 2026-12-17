package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.SetSeasonOrder
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.normalized
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class SyncSeasonIntegrationTest {
    @Test
    fun `missing local parent stays pending then binding materializes exact label without touching presentation`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val repo = f.repository()
                val child = seed(f, repo, "/child")
                val parent = EditionKey("collection", Stack.ANIME, 1, "/parent")
                f.execute(
                    "UPDATE anime SET user_season_flags = 123, user_episode_flags = 456 WHERE id = ${child.local}",
                )
                repo.author(SetSeasonParent(child.key.id, parent.id, "Special A"))
                f.scalar("SELECT parent_id FROM anime WHERE id = ${child.local}") shouldBe null
                f.scalar("SELECT projection_status FROM sync_season_projection") shouldBe "pending"
                f.scalar("SELECT descriptive_number FROM sync_season_projection") shouldBe "Special A"
                repo.author(DeclareEdition(parent, "Parent", "Source"))
                val (parentLocal, _) = f.seed("/parent", "/parent-item")
                repo.bindEdition(parent, parentLocal)
                f.scalar("SELECT parent_id FROM anime WHERE id = ${child.local}") shouldBe parentLocal.toString()
                f.scalar("SELECT remote_season_number FROM anime WHERE id = ${child.local}") shouldBe "-1.0"
                f.scalar("SELECT user_season_flags FROM anime WHERE id = ${child.local}") shouldBe "123"
                f.scalar("SELECT user_episode_flags FROM anime WHERE id = ${child.local}") shouldBe "456"
                f.scalar("SELECT projection_status FROM sync_season_projection") shouldBe "applied"
                f.scalar("SELECT count(*) FROM pragma_foreign_key_check") shouldBe "0"
            }
        }

    @Test
    fun `inverse remote delivery and duplicate reopen keep order reparenting and zero echo`() = runBlocking<Unit> {
        val f = SyncSqliteFixture(Stack.ANIME)
        val repo = f.repository()
        val parent = seed(f, repo, "/parent")
        val other = seed(f, repo, "/other")
        val first = seed(f, repo, "/first")
        val second = seed(f, repo, "/second")
        val remote = replica(parent, other, first, second)
        val relation = remote.author(SetSeasonParent(first.key.id, parent.key.id, "2.5"))
        val relation2 = remote.author(SetSeasonParent(second.key.id, parent.key.id, "3"))
        val order = remote.author(SetSeasonOrder(parent.key.id, listOf(second.key.id, first.key.id)))
        listOf(order, relation2, relation).forEach { repo.receive(it.bytes()) }
        f.scalar("SELECT remote_season_source_order FROM anime WHERE id = ${first.local}") shouldBe "1"
        f.scalar("SELECT remote_season_source_order FROM anime WHERE id = ${second.local}") shouldBe "0"
        val reparent = remote.author(
            SetSeasonParent(first.key.id, other.key.id, "4"),
            setOf(relation.operation.operationId),
        )
        repo.receive(reparent.bytes())
        val expected = repo.state().normalized()
        val outgoing = repo.outbox()
        f.closeConnection()
        SyncSqliteFixture(Stack.ANIME, f.directory, create = false).use { reopened ->
            val next = reopened.repository()
            next.receive(reparent.bytes())
            next.state().normalized() shouldBe expected
            next.outbox() shouldBe outgoing
            reopened.scalar("SELECT parent_id FROM anime WHERE id = ${first.local}") shouldBe other.local.toString()
            reopened.scalar("SELECT remote_season_number FROM anime WHERE id = ${first.local}") shouldBe "4.0"
        }
    }

    @Test
    fun `concurrent cycle retracts both edges and causal cycle is rejected`() = runBlocking<Unit> {
        listOf(false, true).forEach { inverse ->
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val repo = f.repository()
                val a = seed(f, repo, "/a")
                val b = seed(f, repo, "/b")
                val left = replica(a, b)
                val right = SimulatedReplica("collection", Stack.ANIME, "epoch", "other-device")
                listOf(a, b).forEach { right.receive(it.declaration) }
                val edge = left.author(SetSeasonParent(a.key.id, b.key.id, "1"))
                val opposite = right.author(SetSeasonParent(b.key.id, a.key.id, "2"))
                (if (inverse) listOf(opposite, edge) else listOf(edge, opposite)).forEach { repo.receive(it.bytes()) }
                repo.state().organization.seasonCycles shouldBe setOf(setOf(a.key.id, b.key.id))
                f.scalar("SELECT count(*) FROM anime WHERE parent_id IS NOT NULL") shouldBe "0"
                f.scalar("SELECT count(*) FROM sync_season_projection WHERE projection_status = 'cycle'") shouldBe "2"
                val observer = SimulatedReplica("collection", Stack.ANIME, "epoch", "observer")
                listOf(a, b).forEach { observer.receive(it.declaration) }
                observer.receive(edge)
                runCatching { observer.author(SetSeasonParent(b.key.id, a.key.id)) }.isFailure shouldBe true
                runCatching { repo.author(SetSeasonParent(a.key.id, a.key.id)) }.isFailure shouldBe true
            }
        }
    }

    @Test
    fun `partial relation SQL abort rolls back every row event checkpoint and intention`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val a = seed(f, repo, "/a")
            val b = seed(f, repo, "/b")
            val parent = seed(f, repo, "/parent")
            val first = repo.author(SetSeasonParent(a.key.id, parent.key.id, "1"))
            repo.author(SetSeasonParent(b.key.id, parent.key.id, "2"))
            val originalOrder = repo.author(SetSeasonOrder(parent.key.id, listOf(a.key.id, b.key.id)))
            val before = repo.state().normalized()
            val outbox = repo.outbox()
            val checkpoints = repo.checkpoints()
            f.execute(
                "CREATE TRIGGER abort_second_season BEFORE UPDATE OF remote_season_source_order ON anime " +
                    "WHEN new.id = ${b.local} AND " +
                    "(SELECT remote_season_source_order FROM anime WHERE id = ${a.local}) = 1 " +
                    "BEGIN SELECT RAISE(ABORT, 'partial-season'); END",
            )
            runCatching {
                repo.author(
                    SetSeasonOrder(parent.key.id, listOf(b.key.id, a.key.id)),
                    setOf(originalOrder.operation.operationId),
                )
            }.isFailure shouldBe true
            f.scalar("SELECT remote_season_source_order FROM anime WHERE id = ${a.local}") shouldBe "0"
            repo.state().normalized() shouldBe before
            repo.outbox() shouldBe outbox
            repo.checkpoints() shouldBe checkpoints
            f.execute("DROP TRIGGER abort_second_season")
            repo.author(SetSeasonParent(a.key.id, null), setOf(first.operation.operationId))
            f.scalar("SELECT parent_id FROM anime WHERE id = ${a.local}") shouldBe null
        }
    }

    @Test
    fun `conflicting parents clear old topology and reused IDs never receive organization`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val child = seed(f, repo, "/child")
            val a = seed(f, repo, "/a")
            val b = seed(f, repo, "/b")
            val left = replica(child, a, b)
            val right = SimulatedReplica("collection", Stack.ANIME, "epoch", "other-device")
            listOf(child, a, b).forEach { right.receive(it.declaration) }
            repo.receive(left.author(SetSeasonParent(child.key.id, a.key.id)).bytes())
            repo.receive(right.author(SetSeasonParent(child.key.id, b.key.id)).bytes())
            f.scalar("SELECT parent_id FROM anime WHERE id = ${child.local}") shouldBe null
            f.scalar("SELECT projection_status FROM sync_season_projection") shouldBe "conflict"
            f.execute("UPDATE anime SET remote_url = '/replacement', parent_id = ${a.local} WHERE id = ${child.local}")
            repo.author(SetSeasonOrder(a.key.id, listOf(child.key.id)))
            f.scalar("SELECT parent_id FROM anime WHERE id = ${child.local}") shouldBe a.local.toString()
            f.scalar("SELECT remote_url FROM anime WHERE id = ${child.local}") shouldBe "/replacement"
            f.scalar("SELECT projection_status FROM sync_season_projection") shouldBe "stale"
        }
    }

    @Test
    fun `unowned edge cannot complete a projected cycle and local flags survive`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val a = seed(f, repo, "/a")
            val b = seed(f, repo, "/b")
            f.execute("UPDATE anime SET parent_id = ${a.local}, user_season_flags = 999 WHERE id = ${b.local}")
            repo.author(SetSeasonParent(a.key.id, b.key.id, "1"))
            f.scalar("SELECT parent_id FROM anime WHERE id = ${a.local}") shouldBe null
            f.scalar("SELECT parent_id FROM anime WHERE id = ${b.local}") shouldBe a.local.toString()
            f.scalar("SELECT user_season_flags FROM anime WHERE id = ${b.local}") shouldBe "999"
            f.scalar("SELECT projection_status FROM sync_season_projection") shouldBe "cycle"
        }
    }

    @Test
    fun `concurrent season orders retain candidates and project neutral order`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val parent = seed(f, repo, "/parent")
            val a = seed(f, repo, "/a")
            val b = seed(f, repo, "/b")
            val first = repo.author(SetSeasonParent(a.key.id, parent.key.id))
            val second = repo.author(SetSeasonParent(b.key.id, parent.key.id))
            val left = replica(parent, a, b)
            val right = SimulatedReplica("collection", Stack.ANIME, "epoch", "other-device")
            listOf(parent, a, b).forEach { right.receive(it.declaration) }
            listOf(first, second).forEach {
                left.receive(it)
                right.receive(it)
            }
            repo.receive(left.author(SetSeasonOrder(parent.key.id, listOf(a.key.id, b.key.id))).bytes())
            f.scalar("SELECT remote_season_source_order FROM anime WHERE id = ${b.local}") shouldBe "1"
            repo.receive(right.author(SetSeasonOrder(parent.key.id, listOf(b.key.id, a.key.id))).bytes())
            f.scalar("SELECT count(*) FROM anime WHERE remote_season_source_order != 0") shouldBe "0"
            repo.state().organization.registers.entries.single {
                it.key.kind == aniyomi.domain.sync.causal.Field.SEASON_ORDER
            }.value.candidates.size shouldBe 2
        }
    }

    @Test
    fun `late edition alias materializes pending parent without guessing by name`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repo = f.repository()
            val child = seed(f, repo, "/child")
            val parent = seed(f, repo, "/parent")
            val oldParent = EditionKey("collection", Stack.ANIME, 1, "/old-parent")
            repo.author(DeclareEdition(oldParent, "same name", "Source"))
            repo.author(SetSeasonParent(child.key.id, oldParent.id, "4"))
            f.scalar("SELECT parent_id FROM anime WHERE id = ${child.local}") shouldBe null
            repo.author(AliasEdition(oldParent, parent.key, "verified-source-redirect"))
            f.scalar("SELECT parent_id FROM anime WHERE id = ${child.local}") shouldBe parent.local.toString()
            f.scalar("SELECT remote_season_number FROM anime WHERE id = ${child.local}") shouldBe "4.0"
            f.scalar("SELECT projection_status FROM sync_season_projection") shouldBe "applied"
        }
    }

    private suspend fun seed(f: SyncSqliteFixture, repo: SyncPersistence, url: String): Bound {
        val (local, _) = f.seed(url, "$url-item")
        val key = EditionKey("collection", Stack.ANIME, 1, url)
        repo.bindEdition(key, local)
        return Bound(local, key, repo.author(DeclareEdition(key, url, "Source")))
    }

    private fun replica(vararg titles: Bound) = SimulatedReplica("collection", Stack.ANIME, "epoch", "tablet").also {
        titles.forEach { title -> it.receive(title.declaration) }
    }

    private data class Bound(val local: Long, val key: EditionKey, val declaration: StoredOperation)
}
