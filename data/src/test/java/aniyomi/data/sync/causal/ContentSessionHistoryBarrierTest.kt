package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentSessionHistoryBarrierTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `open session rotates history after both concurrent barriers on next real activity only`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (repo, edition, item) = prepare(fixture)
                val session = ContentSessions.open(stack, 1, 1, false)
                session.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000000000)
                val old = repo.state().history.eligibleActivities.values.single()
                val tablet = SimulatedReplica("collection", stack, "epoch", "tablet")
                val other = SimulatedReplica("collection", stack, "epoch", "other")
                repo.outbox().forEach {
                    tablet.receive(it)
                    other.receive(it)
                }
                val first = tablet.author(ClearHistory(HistoryScope(edition.id)))
                val second = other.author(ClearHistory(HistoryScope(edition.id, item.id)))
                repo.receive(first.bytes())
                repo.receive(second.bytes())
                repo.state().history.eligibleActivities.size shouldBe 0
                val afterBarrier = fixture.scalar("SELECT COUNT(*) FROM sync_event")
                session.resumeToken()
                fixture.scalar("SELECT COUNT(*) FROM sync_event") shouldBe afterBarrier
                session.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000005000, historyActivity = false)
                repo.state().history.eligibleActivities.size shouldBe 0
                session.checkpoint(position(stack, 4), occurredAtUtcMs = 1700000006000)
                val activity = repo.state().history.eligibleActivities.values.single()
                (activity.activityId == old.activityId) shouldBe false
                activity.checkpoint shouldBe 0
                activity.observedBarriers shouldBe setOf(first.operation.operationId, second.operation.operationId)
                activity.occurredAtUtcMs shouldBe 1700000006000
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "4"
                session.checkpoint(position(stack, 5), occurredAtUtcMs = 1700000007000)
                val next = repo.state().history.eligibleActivities.values.single()
                next.activityId shouldBe activity.activityId
                next.checkpoint shouldBe 1
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale resume token observes stack barrier without resurrecting original identity`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (repo) = prepare(fixture)
                val session = ContentSessions.open(stack, 1, 1, false)
                session.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000000000)
                val token = session.resumeToken()
                val old = repo.state().history.eligibleActivities.values.single().activityId
                val barrier = repo.author(ClearHistory(HistoryScope()))
                val reopened = ContentSessions.open(stack, 1, 1, false, token)
                reopened.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000001000, historyActivity = false)
                repo.state().history.eligibleActivities.size shouldBe 0
                reopened.checkpoint(position(stack, 4), occurredAtUtcMs = 1700000002000)
                val activity = repo.state().history.eligibleActivities.values.single()
                (activity.activityId == old) shouldBe false
                activity.observedBarriers shouldBe setOf(barrier.operation.operationId)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unrelated child clear does not split an open activity`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (repo, edition) = prepare(fixture)
            val session = ContentSessions.open(stack, 1, 1, false)
            session.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000000000)
            val old = repo.state().history.eligibleActivities.values.single().activityId
            val other = ItemKey(edition.id, "/other")
            repo.author(DeclareItem(other, "Other"))
            repo.author(ClearHistory(HistoryScope(edition.id, other.id)))
            session.checkpoint(position(stack, 4), occurredAtUtcMs = 1700000002000)
            val activity = repo.state().history.eligibleActivities.values.single()
            activity.activityId shouldBe old
            activity.checkpoint shouldBe 1
            activity.observedBarriers shouldBe emptySet()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA invalidates old session even after historical barrier`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (repo) = prepare(fixture)
            val session = ContentSessions.open(stack, 1, 1, false)
            session.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000000000)
            repo.author(ClearHistory(HistoryScope()))
            val provider = ContentSessions.provider
            ContentSessions.provider = null
            ContentSessions.provider = provider
            val before = fixture.scalar("SELECT COUNT(*) FROM sync_event")
            session.checkpoint(position(stack, 4), occurredAtUtcMs = 1700000002000)
            fixture.scalar("SELECT COUNT(*) FROM sync_event") shouldBe before
            repo.state().history.eligibleActivities.size shouldBe 0
            session.resumeToken() shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `rollback retries the new activity identity exactly once`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (repo) = prepare(fixture)
            val session = ContentSessions.open(stack, 1, 1, false)
            session.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000000000)
            repo.author(ClearHistory(HistoryScope()))
            fixture.execute(
                "CREATE TRIGGER block_progress BEFORE UPDATE OF ${fixture.progressColumn} ON ${fixture.itemTable} " +
                    "BEGIN SELECT RAISE(ABORT, 'checkpoint'); END",
            )
            org.junit.jupiter.api.assertThrows<Exception> {
                session.checkpoint(position(stack, 4), occurredAtUtcMs = 1700000002000)
            }
            fixture.execute("DROP TRIGGER block_progress")
            session.checkpoint(position(stack, 4), occurredAtUtcMs = 1700000002000)
            val activity = repo.state().history.eligibleActivities.values.single()
            activity.checkpoint shouldBe 0
            val histories = repo.outbox().mapNotNull { it.operation.payload as? RecordActivity }
                .filter { it.activityId == activity.activityId }
            histories.size shouldBe 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `event queued before a barrier cannot adopt it when callback executes later`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (repo) = prepare(fixture)
            val session = ContentSessions.open(stack, 1, 1, false)
            session.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000000000)
            val observation = session.historyObservation()
            repo.author(ClearHistory(HistoryScope()))
            session.checkpoint(
                position(stack, 4),
                occurredAtUtcMs = 1700000001000,
                historyObservation = observation,
            )
            repo.state().history.eligibleActivities.size shouldBe 0
            session.checkpoint(position(stack, 5), occurredAtUtcMs = 1700000002000)
            repo.state().history.eligibleActivities.values.single().checkpoint shouldBe 0
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `token before rotation recovers committed replacement history and command sequence`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (repo) = prepare(fixture)
                val session = ContentSessions.open(stack, 1, 1, false)
                session.checkpoint(position(stack, 3), occurredAtUtcMs = 1700000000000)
                val token = session.resumeToken()
                repo.author(ClearHistory(HistoryScope()))
                session.checkpoint(position(stack, 4), occurredAtUtcMs = 1700000001000)
                val newActivity = repo.state().history.eligibleActivities.values.single().activityId
                val recovered = ContentSessions.open(stack, 1, 1, false, token)
                recovered.checkpoint(position(stack, 5), occurredAtUtcMs = 1700000002000)
                val activity = repo.state().history.eligibleActivities.values.single()
                activity.activityId shouldBe newActivity
                activity.checkpoint shouldBe 1
            }
        }

    private suspend fun prepare(fixture: SyncSqliteFixture): Triple<SyncPersistence, EditionKey, ItemKey> {
        val (titleId, itemId) = fixture.seed()
        val repo = fixture.repository()
        val edition = EditionKey("collection", fixture.stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        repo.bindEdition(edition, titleId)
        repo.bindItem(item, itemId)
        repo.author(DeclareEdition(edition, "Title", "Source"))
        repo.author(DeclareItem(item, "Item"))
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> ContentSyncTarget(repo, edition, item) }
        return Triple(repo, edition, item)
    }

    private fun position(stack: Stack, value: Long): Position =
        if (stack == Stack.MANGA) Position.Pages(value) else Position.Milliseconds(value)
}
