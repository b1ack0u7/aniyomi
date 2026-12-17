package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HistorySessionTest {
    @AfterEach
    fun detachProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `open public session receives deletion without history until the next real activity`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                    val child = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
                    ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                        ContentSyncTarget(repository, keys.edition, keys.item)
                    }
                    val session = ContentSessions.open(stack, title, child, false)
                    session.checkpoint(position(stack, 10), occurredAtUtcMs = 100, editionName = "OLD-HISTORY")
                    val old = repository.outbox().map { it.operation.payload }
                        .filterIsInstance<RecordActivity>().single()
                    repository.author(ClearHistory(HistoryScope()), operationId = "first-clear")
                    repository.author(
                        ClearHistory(HistoryScope(keys.edition.id, keys.item.id)),
                        operationId = "second-clear",
                    )
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    session.checkpoint(position(stack, 10), occurredAtUtcMs = 200, historyActivity = false)
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    repository.outbox().map { it.operation.payload }
                        .filterIsInstance<RecordActivity>() shouldBe emptyList()
                    session.checkpoint(position(stack, 11), occurredAtUtcMs = 300, editionName = "NEW-HISTORY")
                    val fresh = repository.outbox().map { it.operation.payload }
                        .filterIsInstance<RecordActivity>().single()
                    (fresh.activityId == old.activityId) shouldBe false
                    fresh.checkpoint shouldBe 0L
                    fresh.startOperationId shouldBe null
                    fresh.observedBarriers shouldBe setOf("first-clear", "second-clear")
                    fresh.occurredAtUtcMs shouldBe 300L
                    repository.state().history.eligibleActivities.keys shouldBe setOf(fresh.activityId)
                    fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "11"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `recovered old token does not manufacture post deletion activity on a lifecycle checkpoint`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                    val child = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
                    ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                        ContentSyncTarget(repository, keys.edition, keys.item)
                    }
                    val original = ContentSessions.open(stack, title, child, false)
                    original.checkpoint(position(stack, 14), occurredAtUtcMs = 14)
                    val saved = original.resumeToken()
                    val previous = repository.state().history.eligibleActivities.keys.single()
                    original.close()
                    repository.author(ClearHistory(HistoryScope(keys.edition.id)), operationId = "after-save-clear")
                    val recovered = ContentSessions.open(stack, title, child, false, saved)
                    recovered.checkpoint(position(stack, 14), occurredAtUtcMs = 15, historyActivity = false)
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    recovered.checkpoint(position(stack, 15), occurredAtUtcMs = 16)
                    val activity = repository.state().history.eligibleActivities.values.single()
                    (activity.activityId == previous) shouldBe false
                    activity.occurredAtUtcMs shouldBe 16L
                    activity.observedBarriers shouldBe setOf("after-save-clear")
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `real callback queued before barrier cannot claim a fresh activity when delivered late`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                    val child = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
                    ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                        ContentSyncTarget(repository, keys.edition, keys.item)
                    }
                    val session = ContentSessions.open(stack, title, child, false)
                    session.checkpoint(position(stack, 21), occurredAtUtcMs = 21)
                    val queuedObservation = session.historyObservation()
                    repository.author(ClearHistory(HistoryScope()), operationId = "queued-callback-clear")
                    session.checkpoint(
                        position(stack, 22),
                        occurredAtUtcMs = 22,
                        historyObservation = queuedObservation,
                    )
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    session.checkpoint(position(stack, 23), occurredAtUtcMs = 23)
                    val real = repository.state().history.eligibleActivities.values.single()
                    real.occurredAtUtcMs shouldBe 23L
                    real.observedBarriers shouldBe setOf("queued-callback-clear")
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA cannot turn a late old public callback into a new historical activity`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                    val child = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
                    val provider = ContentSyncProvider { _, _, _ ->
                        ContentSyncTarget(repository, keys.edition, keys.item)
                    }
                    ContentSessions.provider = provider
                    val stale = ContentSessions.open(stack, title, child, false)
                    stale.checkpoint(position(stack, 20), occurredAtUtcMs = 20)
                    repository.author(ClearHistory(HistoryScope()), operationId = "before-aba-clear")
                    val before = fixture.rows(
                        "SELECT operation_id, original_hash FROM sync_event ORDER BY operation_id",
                        2,
                    )
                    ContentSessions.provider = null
                    ContentSessions.provider = provider
                    stale.checkpoint(position(stack, 99), occurredAtUtcMs = 99)
                    fixture.rows(
                        "SELECT operation_id, original_hash FROM sync_event ORDER BY operation_id",
                        2,
                    ) shouldBe before
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "20"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `owner change within the same provider and scope invalidates an old public session`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    var owner = "original-owner"
                    ContentSessions.provider = object : ContentSyncProvider {
                        override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                            ContentSyncTarget(repository, keys.edition, keys.item)
                        override suspend fun organizationTarget(stack: Stack) = repository
                        override fun historyIntentOwner(stack: Stack) = owner
                    }
                    val session = ContentSessions.open(stack, 1, 1, false)
                    session.checkpoint(position(stack, 41), occurredAtUtcMs = 41)
                    val saved = session.resumeToken()
                    val before = fixture.rows(
                        "SELECT operation_id, original_hash FROM sync_event ORDER BY operation_id",
                        2,
                    )
                    owner = "different-owner-identical-scope-strings"
                    session.checkpoint(position(stack, 99), occurredAtUtcMs = 99)
                    fixture.rows(
                        "SELECT operation_id, original_hash FROM sync_event ORDER BY operation_id",
                        2,
                    ) shouldBe before
                    fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "41"
                    repository.state().history.eligibleActivities.values.single().occurredAtUtcMs shouldBe 41L
                    session.resumeToken() shouldBe null
                    runCatching { ContentSessions.open(stack, 1, 1, false, saved) }.isFailure shouldBe true
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `owner change also invalidates both ordinary and explicit legacy sessions without a target`(stack: Stack) =
        runBlocking<Unit> {
            for (allowProvider in listOf(true, false)) {
                var owner = "legacy-owner-original"
                ContentSessions.provider = object : ContentSyncProvider {
                    override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = null
                    override fun historyIntentOwner(stack: Stack) = owner
                }
                val session = ContentSessions.open(stack, 1, 1, false, allowProvider = allowProvider)
                session.permitsLegacyWrites shouldBe true
                owner = "legacy-owner-replaced"
                session.isCurrentContext shouldBe false
                session.checkpoint(position(stack, 88), occurredAtUtcMs = 88) shouldBe true
                session.permitsLegacyWrites shouldBe false
                session.resumeToken() shouldBe null
            }
        }

    private fun position(stack: Stack, amount: Long): Position =
        if (stack == Stack.MANGA) Position.Pages(amount) else Position.Milliseconds(amount)
}
