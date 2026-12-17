package aniyomi.domain.sync.causal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SimulatorTest {
    @Test
    fun `V03 explicit expected maximum across reverse duplicate and seeded deliveries`() {
        Stack.entries.forEach { stack ->
            val fixture = Fixture(stack)
            val phone = fixture.phone.author(fixture.advance(34))
            val tablet = fixture.tablet.author(fixture.advance(49))
            val operations = fixture.declarations + listOf(phone, tablet)
            DeliverySchedules.permutations(operations).forEachIndexed { schedule, deliveries ->
                val replica = fixture.replica("receiver-$schedule")
                deliveries.forEach(replica::receive)
                assertEquals(emptySet<String>(), replica.state.pendingOperationIds)
                assertEquals(emptySet<String>(), replica.state.blockedEditions)
                val value = replica.state.registers.getValue(fixture.positionField).value as Value.PositionValue
                assertEquals(fixture.position(49), value.position)
                assertEquals(
                    setOf(phone.operation.operationId, tablet.operation.operationId),
                    replica.state.registers.getValue(fixture.positionField).provenance,
                )
                assertEquals(SyncReducer.reduce(operations.map { it.operation }), replica.state)
            }
        }
    }

    @Test
    fun `V04 old session basis survives new transport context and still conflicts`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val advance = f.phone.author(f.advance(1080000))
            f.tablet.receive(advance)
            val repositionId = "tablet-${stack.name.lowercase()}-1"
            f.tablet.author(Reposition(f.edition.id, f.item.id, f.cycle, f.position(300000), repositionId))
            assertTrue(f.edition.id in f.tablet.state.blockedEditions)
            f.tablet.operations.forEach(f.phone::receive)
            assertEquals(f.phone.state, f.tablet.state)
            assertNotNull(f.phone.state.registers.getValue(f.positionField).conflictId)
        }
    }

    @Test
    fun `partial delivery waits without falsely applying dependencies`() {
        val f = Fixture(Stack.MANGA)
        val progress = f.phone.author(f.advance(49))
        val receiver = f.replica("receiver")
        receiver.receive(progress)
        assertEquals(setOf(progress.operation.operationId), receiver.state.pendingOperationIds)
        assertTrue(receiver.state.appliedOperationIds.isEmpty())
        f.declarations.reversed().forEach(receiver::receive)
        assertTrue(receiver.state.pendingOperationIds.isEmpty())
        assertTrue(progress.operation.operationId in receiver.state.appliedOperationIds)
    }

    @Test
    fun `V26 response lost after memory commit retries exact bytes once`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val transport = f.transport()
            f.declarations.forEach { transport.publish(it) }
            val activity = f.phone.author(f.activity("activity"))
            assertEquals(null, transport.publish(activity, loseResponse = true))
            assertTrue(activity in f.phone.outbox)
            val receipt = requireNotNull(transport.publish(StoredOperation.decode(activity.bytes())))
            assertTrue(receipt.duplicate)
            assertEquals(3L, transport.head)
            f.phone.acknowledge(receipt)
            assertFalse(activity in f.phone.outbox)
            transport.pull().forEach(f.tablet::receive)
            assertEquals(setOf("activity"), f.tablet.state.history.eligibleActivities.keys)
        }
    }

    @Test
    fun `V27 changed bytes for same id or dot fail without altering memory state`() {
        val f = Fixture(Stack.MANGA)
        val operation = f.phone.author(SetFavorite(f.edition.id, true))
        val previous = f.phone.state
        val changed = StoredOperation.create(operation.operation.copy(payload = SetFavorite(f.edition.id, false)))
        assertThrows(IllegalArgumentException::class.java) { f.phone.receive(changed) }
        val changedId = StoredOperation.create(operation.operation.copy(operationId = "other-id"))
        assertThrows(IllegalArgumentException::class.java) { f.phone.receive(changedId) }
        assertEquals(previous, f.phone.state)
    }

    @Test
    fun `V29 manga memory commit does not acknowledge anime pending operation`() {
        val manga = Fixture(Stack.MANGA)
        val anime = Fixture(Stack.ANIME)
        val transport = manga.transport()
        val receipt = requireNotNull(transport.publish(manga.declarations.first()))
        manga.phone.acknowledge(receipt)
        assertEquals(1, manga.phone.outbox.size)
        assertEquals(2, anime.phone.outbox.size)
        assertThrows(IllegalArgumentException::class.java) { anime.phone.acknowledge(receipt) }
        assertEquals(2, anime.phone.outbox.size)
    }

    @Test
    fun `V30 snapshot at cut and replay tail preserve later advance`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val transport = f.transport()
            f.declarations.forEach { transport.publish(it) }
            val snapshot = transport.snapshot()
            transport.publish(f.phone.author(f.advance(49)))
            val receiver = f.replica("bootstrap")
            receiver.activate(snapshot, transport.pull(snapshot.cut))
            assertEquals(2L, snapshot.cut)
            assertEquals(3L, transport.head)
            assertEquals(f.phone.state, receiver.state)
        }
    }

    @Test
    fun `V31 barrier in tail excludes snapshot activity before activation`() {
        val f = Fixture(Stack.ANIME)
        val transport = f.transport()
        f.declarations.forEach { transport.publish(it) }
        transport.publish(f.phone.author(f.activity("before-clear")))
        val snapshot = transport.snapshot()
        transport.publish(f.phone.author(ClearHistory(HistoryScope())))
        val receiver = f.replica("bootstrap")
        receiver.activate(snapshot, transport.pull(snapshot.cut))
        assertTrue(receiver.state.history.eligibleActivities.isEmpty())
        assertEquals(f.phone.state, receiver.state)
    }

    @Test
    fun `invalid snapshot digest leaves receiver and pending intentions unchanged`() {
        val f = Fixture(Stack.MANGA)
        val transport = f.transport()
        f.declarations.forEach { transport.publish(it) }
        f.tablet.author(SetFavorite(f.edition.id, false))
        val before = f.tablet.state
        val pending = f.tablet.outbox
        assertThrows(IllegalArgumentException::class.java) {
            f.tablet.activate(transport.snapshot().copy(digest = "wrong"), emptyList())
        }
        assertEquals(before, f.tablet.state)
        assertEquals(pending, f.tablet.outbox)
    }

    @Test
    fun `V36 simulated revocation gate and V40 quarantine stop new memory admissions`() {
        val f = Fixture(Stack.ANIME)
        val transport = f.transport()
        transport.revoke("phone")
        assertThrows(IllegalArgumentException::class.java) { transport.publish(f.declarations.first()) }
        assertEquals(0L, transport.head)
        transport.quarantine()
        assertThrows(IllegalStateException::class.java) { transport.pull() }
    }

    @Test
    fun `V38 foreign collection and epoch are rejected with pending data retained`() {
        val f = Fixture(Stack.MANGA)
        val operation = f.phone.author(SetFavorite(f.edition.id, true))
        val foreign = SimulatedReplica("other", Stack.MANGA, "epoch-1", "other-phone")
        assertThrows(IllegalArgumentException::class.java) { foreign.receive(operation) }
        val recovered = ControlledTransport("personal", Stack.MANGA, "epoch-2")
        assertThrows(IllegalArgumentException::class.java) { recovered.publish(operation) }
        assertTrue(operation in f.phone.outbox)
    }

    @Test
    fun `V24 V25 and V39 pure origins never authorize tracker or file effects`() {
        val payloads = listOf<Payload>(SetFavorite("edition", true), SetBookmark("edition", "item", true))
        Origin.entries.forEach { origin ->
            payloads.forEach { payload ->
                val effects = mutationEffects(origin, payload)
                assertFalse(effects.trackers)
                assertFalse(effects.files)
                assertEquals(origin != Origin.REMOTE && origin != Origin.INCOGNITO, effects.publish)
            }
        }
        val f = Fixture(Stack.MANGA)
        assertThrows(IllegalArgumentException::class.java) {
            f.phone.author(SetFavorite(f.edition.id, true), origin = Origin.INCOGNITO)
        }
        assertEquals(2, f.phone.operations.size)
    }

    @Test
    fun `suppressed public pages and snapshots carry only minimal history markers`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val transport = f.transport()
            f.declarations.forEach { transport.publish(it) }
            val activity = f.phone.author(
                f.activity("private-history-id").copy(
                    editionName = "HISTORY-SECRET-TITLE",
                    itemName = "HISTORY-SECRET-CHILD",
                ),
            )
            transport.publish(activity)
            transport.publish(f.phone.author(ClearHistory(HistoryScope())))
            val published = transport.pull()
            val marker = published.single { it.operation.operationId == activity.operation.operationId }
            val payload = marker.operation.payload as RedactedActivity
            assertEquals(activity.hash, payload.originalHash)
            assertEquals(activity.operation.dot, payload.originalDot)
            assertFalse(String(marker.bytes()).contains("HISTORY-SECRET"))
            assertFalse(String(marker.bytes()).contains("occurredAtUtcMs"))
            val receiver = f.replica("sanitized")
            receiver.activate(transport.snapshot(), emptyList())
            assertTrue(receiver.state.history.eligibleActivities.isEmpty())
            assertEquals(f.phone.state.normalized(), receiver.state.normalized())
            receiver.receive(activity)
            assertTrue(receiver.state.history.eligibleActivities.isEmpty())
            assertTrue(
                receiver.operations.single {
                    it.operation.operationId == activity.operation.operationId
                }.operation.payload is RedactedActivity,
            )
        }
    }

    @Test
    fun `invalid authored intention does not occupy sequence or alter state`() {
        val f = Fixture(Stack.MANGA)
        val before = f.phone.state
        assertThrows(IllegalArgumentException::class.java) {
            f.phone.author(f.advance(1).copy(branchId = "unknown-branch"))
        }
        assertEquals(before, f.phone.state)
        assertEquals(3L, f.phone.author(SetFavorite(f.edition.id, true)).operation.sequence)
    }

    @Test
    fun `private overlay stays isolated while remote public progress arrives and is discarded on close`() {
        Stack.entries.forEach { stack ->
            val f = Fixture(stack)
            val forward = f.phone.author(f.advance(18))
            val backId = "tablet-${stack.name.lowercase()}-1"
            val back = f.tablet.author(Reposition(f.edition.id, f.item.id, f.cycle, f.position(5), backId))
            f.phone.receive(back)
            f.tablet.receive(forward)
            val publicBefore = f.phone.state
            val outboxBefore = f.phone.outbox
            val session = TemporarySession(f.phone, "private-session")
            val basis = publicBefore.registers.getValue(f.positionField).provenance
            session.act(basis) { id -> Reposition(f.edition.id, f.item.id, f.cycle, f.position(2), id) }
            session.act(SetCompletion(f.edition.id, f.item.id, f.cycle, true, true))
            session.act(f.activity("private-activity"))
            session.act(SetFavorite(f.edition.id, true))
            session.act(SetBookmark(f.edition.id, f.item.id, true))
            session.act(CreateCategory("private-category", "PRIVATE-ONLY-CATEGORY"))
            session.act(SetMembership(f.edition.id, "private-category", true))
            assertTrue(session.state.blockedEditions.isEmpty())
            assertEquals(publicBefore, f.phone.state)
            assertEquals(outboxBefore, f.phone.outbox)
            assertFalse(f.phone.operations.any { String(it.bytes()).contains("PRIVATE-ONLY") })
            val remote = f.tablet.author(f.advance(30), basis = setOf(forward.operation.operationId))
            f.phone.receive(remote)
            val latestPublic = f.phone.state
            assertTrue(f.edition.id in latestPublic.blockedEditions)
            assertEquals(
                f.position(2),
                (
                    session.state.registers.getValue(f.positionField).value as
                        Value.PositionValue
                    ).position,
            )
            assertEquals(latestPublic, session.close())
            assertEquals(latestPublic, session.state)
            assertThrows(IllegalArgumentException::class.java) { session.act(SetFavorite(f.edition.id, false)) }
        }
    }

    @Test
    fun `public pages respect byte quota without skipping oversized prefix entries`() {
        val replica = SimulatedReplica("personal", Stack.MANGA, "epoch-1", "phone")
        val transport = ControlledTransport("personal", Stack.MANGA, "epoch-1")
        repeat(20) { index ->
            transport.publish(
                replica.author(
                    DeclareEdition(
                        EditionKey("personal", Stack.MANGA, 123, "/$index/" + "u".repeat(8000)),
                        "n".repeat(4000),
                        "s".repeat(4000),
                    ),
                ),
            )
        }
        val first = transport.pull()
        assertTrue(first.size < 20)
        assertTrue(first.sumOf { it.bytes().size } <= SyncWire.MAX_BATCH_BYTES)
        val second = transport.pull(first.size.toLong())
        assertEquals(20, first.size + second.size)
        assertEquals((1L..20L).toList(), (first + second).map { it.operation.sequence })
    }

    @Test
    fun `bounded technical history fingerprints reconstruct aliases without carrying the component`() {
        val f = Fixture(Stack.MANGA)
        val transport = f.transport()
        f.declarations.forEach { transport.publish(it) }
        transport.publish(f.phone.author(f.activity("activity")))
        repeat(4) { index ->
            transport.publish(f.phone.author(AliasItem(f.item, ItemKey(f.edition.id, "/alias-$index"), "proof-$index")))
        }
        transport.publish(f.phone.author(ClearHistory(HistoryScope())))
        val snapshot = transport.snapshot()
        val marker = snapshot.operations.map { it.operation.payload }.filterIsInstance<RedactedActivity>().single()
        assertEquals(f.item.urlHash, marker.itemUrlHash)
        val receiver = f.replica("receiver")
        receiver.activate(snapshot, emptyList())
        assertEquals(f.phone.state.normalized(), receiver.state.normalized())
        assertTrue(receiver.state.itemAliases.size > 2)
    }

    private class Fixture(val stack: Stack) {
        val edition = EditionKey("personal", stack, 123L, "/series")
        val item = ItemKey(edition.id, "/item")
        val cycle = ProgressCycles.editionRoot("personal", stack, edition.id).let {
            CycleRef(it, ProgressCycles.itemRoot(it, item.id))
        }
        val positionField = FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle)
        val phone = replica("phone")
        val tablet = replica("tablet")
        val declarations = listOf(
            phone.author(DeclareEdition(edition, "Series", "Source")),
            phone.author(DeclareItem(item, "Item")),
        ).also { it.forEach(tablet::receive) }

        fun position(value: Long): Position = if (stack == Stack.MANGA) {
            Position.Pages(value)
        } else {
            Position.Milliseconds(value)
        }

        fun advance(value: Long) = Advance(
            edition.id,
            item.id,
            cycle,
            position(value),
            ProgressCycles.forwardBranch(cycle),
        )

        fun activity(id: String) = RecordActivity(
            id,
            item,
            cycle,
            123456789L,
            0,
            emptySet(),
            "Series",
            "Item",
        )

        fun replica(device: String) = SimulatedReplica("personal", stack, "epoch-1", device)
        fun transport() = ControlledTransport("personal", stack, "epoch-1")
    }
}
