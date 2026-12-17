package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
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
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HistoryDelayedBarrierTest {
    @AfterEach
    fun detachProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing non barrier predecessor cannot launder a callback into post deletion activity`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                        ContentSyncTarget(repository, keys.edition, keys.item)
                    }
                    val session = ContentSessions.open(stack, 1, 1, false)
                    session.checkpoint(position(stack, 21), occurredAtUtcMs = 21)
                    val remote = SimulatedReplica("collection", stack, "epoch", "tablet-deferred")
                    repository.outbox().forEach(remote::receive)
                    val predecessor = remote.author(SetFavorite(keys.edition.id, true))
                    val deletion = remote.author(ClearHistory(HistoryScope()))
                    repository.receive(deletion.bytes())
                    repository.state().history.barriers shouldBe emptyMap()
                    val queuedObservation = session.historyObservation()
                    repository.receive(predecessor.bytes())
                    repository.state().history.barriers.keys shouldBe setOf(deletion.operation.operationId)
                    session.checkpoint(
                        position(stack, 22),
                        occurredAtUtcMs = 22,
                        historyObservation = queuedObservation,
                    )
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "22"
                    session.checkpoint(position(stack, 23), occurredAtUtcMs = 23)
                    val actual = repository.state().history.eligibleActivities.values.single()
                    actual.occurredAtUtcMs shouldBe 23L
                    actual.observedBarriers shouldBe setOf(deletion.operation.operationId)
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `another local device writer of the same collection epoch invalidates a queued callback`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                        ContentSyncTarget(repository, keys.edition, keys.item)
                    }
                    val session = ContentSessions.open(stack, 1, 1, false)
                    session.checkpoint(position(stack, 31), occurredAtUtcMs = 31)
                    val queuedObservation = session.historyObservation()
                    val remote = SimulatedReplica("collection", stack, "epoch", "tablet-sibling-receiver")
                    repository.outbox().forEach(remote::receive)
                    val deletion = remote.author(ClearHistory(HistoryScope()))
                    val sibling = fixture.controlledRepository(authority, "other-local-device")
                    sibling.receive(deletion.bytes())
                    session.checkpoint(
                        position(stack, 32),
                        occurredAtUtcMs = 32,
                        historyObservation = queuedObservation,
                    )
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    session.checkpoint(position(stack, 33), occurredAtUtcMs = 33)
                    val actual = repository.state().history.eligibleActivities.values.single()
                    actual.occurredAtUtcMs shouldBe 33L
                    actual.observedBarriers shouldBe setOf(deletion.operation.operationId)
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `alias making an existing barrier applicable does not turn an older callback into a fresh activity`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.controlledRepository(authority)
                val keys = fixture.prepare(repository)
                val (otherTitle, otherChild) = fixture.seed("/other-title", "/other-child")
                val otherEdition = EditionKey("collection", stack, 1, "/other-title")
                val otherItem = ItemKey(otherEdition.id, "/other-child")
                repository.bindEdition(otherEdition, otherTitle)
                repository.bindItem(otherItem, otherChild)
                repository.author(DeclareEdition(otherEdition, "Other title", "Source"))
                repository.author(DeclareItem(otherItem, "Other item"))
                repository.author(
                    ClearHistory(HistoryScope(otherEdition.id)),
                    operationId = "previously-unrelated-barrier",
                )
                ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                    ContentSyncTarget(repository, keys.edition, keys.item)
                }
                val session = ContentSessions.open(stack, 1, 1, false)
                session.checkpoint(position(stack, 51), occurredAtUtcMs = 51)
                val queuedObservation = session.historyObservation()
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet-alias")
                repository.outbox().forEach(remote::receive)
                val titleAlias = remote.author(AliasEdition(keys.edition, otherEdition, "controlled-same-title"))
                repository.receive(titleAlias.bytes())
                session.checkpoint(
                    position(stack, 52),
                    occurredAtUtcMs = 52,
                    historyObservation = queuedObservation,
                )
                repository.state().history.eligibleActivities shouldBe emptyMap()
                session.checkpoint(position(stack, 53), occurredAtUtcMs = 53)
                val actual = repository.state().history.eligibleActivities.values.single()
                actual.occurredAtUtcMs shouldBe 53L
                actual.observedBarriers shouldBe setOf("previously-unrelated-barrier")
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `child alias making an old child barrier applicable cannot authorize an older queued callback`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(repository)
                    val (temporaryTitle, otherChild) = fixture.seed("/temporary-title", "/other-child")
                    val parent = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                    fixture.execute("UPDATE ${fixture.itemTable} SET $parent=1 WHERE id=$otherChild")
                    fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id=$temporaryTitle")
                    val otherItem = ItemKey(keys.edition.id, "/other-child")
                    repository.bindItem(otherItem, otherChild)
                    repository.author(DeclareItem(otherItem, "Alias target child"))
                    repository.author(
                        ClearHistory(HistoryScope(keys.edition.id, otherItem.id)),
                        operationId = "previously-unrelated-child-barrier",
                    )
                    ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                        ContentSyncTarget(repository, keys.edition, keys.item)
                    }
                    val session = ContentSessions.open(stack, 1, 1, false)
                    session.checkpoint(position(stack, 61), occurredAtUtcMs = 61)
                    val queuedObservation = session.historyObservation()
                    val remote = SimulatedReplica("collection", stack, "epoch", "tablet-child-alias")
                    repository.outbox().forEach(remote::receive)
                    val alias = remote.author(AliasItem(keys.item, otherItem, "controlled-same-child"))
                    repository.receive(alias.bytes())
                    session.checkpoint(
                        position(stack, 62),
                        occurredAtUtcMs = 62,
                        historyObservation = queuedObservation,
                    )
                    repository.state().history.eligibleActivities shouldBe emptyMap()
                    session.checkpoint(position(stack, 63), occurredAtUtcMs = 63)
                    val actual = repository.state().history.eligibleActivities.values.single()
                    actual.occurredAtUtcMs shouldBe 63L
                    actual.observedBarriers shouldBe setOf("previously-unrelated-child-barrier")
                }
            }
        }

    private fun position(stack: Stack, amount: Long): Position =
        if (stack == Stack.MANGA) Position.Pages(amount) else Position.Milliseconds(amount)
}
