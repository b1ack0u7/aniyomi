package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class RestoredContinuationTest {
    private val originalProvider = ContentSessions.provider

    @AfterEach
    fun restore() {
        ContentSessions.provider = originalProvider
    }

    private class Fixture(stack: Stack) {
        val scope = SyncScope("collection", "epoch", "writer")
        val edition = EditionKey("collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/child2")
        val cycle = CycleRef("edition-cycle", "child2-cycle")
        val field = FieldRef(Field.CONTINUE, edition.id, cycle = CycleRef(cycle.editionCycleId, "continue"))
        val repository = mockk<SyncPersistence>()
        val target = ContentSyncTarget(repository, edition, item)
        val token = ContentSessionToken(
            scope = scope,
            edition = edition,
            item = item,
            cycle = cycle,
            basis = listOf(
                ContentSessionBasis(field, setOf("old-progress")),
                ContentSessionBasis(
                    FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle),
                    setOf("old-position"),
                ),
            ),
            branch = "branch",
            lastPosition = if (stack == Stack.MANGA) Position.Pages(4) else Position.Milliseconds(60000),
            activityId = "own-activity",
            checkpoint = 1,
            activityStart = "activity-start",
            barriers = emptySet(),
            mutationSequence = 0,
        )
        init {
            every { repository.scope } returns scope
        }
        fun restored(owner: String? = null) = ContentSession(
            false,
            target,
            null,
            token.copy(historyOwner = owner),
            openingHistoryOwner = owner,
        )
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `only restored own session with exact live scope cycle identity and basis owns the continuation`(stack: Stack) {
        ContentSessions.provider = null
        val f = Fixture(stack)
        val session = f.restored()
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            null,
        ) shouldBe true
        session.ownsRestoredContinuation(
            f.scope.copy(dataEpoch = "other"),
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            null,
        ) shouldBe false
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item.copy(url = "/other"),
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            null,
        ) shouldBe false
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item,
            f.cycle.copy(itemCycleId = "new"),
            setOf("old-progress"),
            setOf("old-position"),
            null,
        ) shouldBe false
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("remote-progress"),
            setOf("old-position"),
            null,
        ) shouldBe false
        session.close()
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            null,
        ) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `recovery of an own committed checkpoint advances the restored continuation proof`(stack: Stack) {
        ContentSessions.provider = null
        val f = Fixture(stack)
        val session = f.restored()
        val id = "own-activity:0:progress"
        val position = if (stack == Stack.MANGA) Position.Pages(9) else Position.Milliseconds(90000)
        val operation = Operation(
            f.scope.collectionId,
            stack,
            f.scope.dataEpoch,
            f.scope.deviceId,
            1,
            id,
            Advance(f.edition.id, f.item.id, f.cycle, position, "branch", setOf("old-progress")),
            context = emptyMap(),
            basis = setOf("old-progress"),
        )
        session.recoverCommitted(listOf(StoredOperation.create(operation)))
        session.ownsRestoredContinuation(f.scope, f.edition, f.item, f.cycle, setOf(id), setOf(id), null) shouldBe true
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            null,
        ) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider replacement invalidates restored authority without a legacy escape`(stack: Stack) {
        ContentSessions.provider = null
        val f = Fixture(stack)
        val session = f.restored()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> f.target }
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            null,
        ) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a fresh session cannot impersonate an activity restored from its own token`(stack: Stack) {
        ContentSessions.provider = null
        val f = Fixture(stack)
        val state = SyncReducer.reduce(emptyList()).copy(
            editionCycles = mapOf(f.edition.id to f.cycle.editionCycleId),
            itemCycles = mapOf(f.item.id to f.cycle),
            registers = mapOf(
                f.field to RegisterState(
                    listOf(Candidate<Value>(Value.NullableIdValue(f.item.id), setOf("old-progress"))),
                    null,
                ),
                FieldRef(Field.POSITION, f.edition.id, f.item.id, cycle = f.cycle) to RegisterState(
                    listOf(
                        Candidate<Value>(
                            Value.PositionValue(requireNotNull(f.token.lastPosition), "branch"),
                            setOf("old-position"),
                        ),
                    ),
                    null,
                ),
            ),
        )
        val session = ContentSession(false, f.target, state)
        session.matchesContinuationObservation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            null,
        ) shouldBe true
        session.matchesContinuationObservation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("remote-position"),
            null,
        ) shouldBe false
        session.matchesContinuationObservation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("remote-continuation"),
            setOf("old-position"),
            null,
        ) shouldBe false
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            null,
        ) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `account owner replacement cannot reuse the same scope and continuation provenance`(stack: Stack) {
        val f = Fixture(stack)
        var owner = "owner-one"
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = f.target
            override fun historyIntentOwner(stack: Stack) = owner
        }
        val session = f.restored(owner)
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            owner,
        ) shouldBe true
        owner = "owner-two"
        session.ownsRestoredContinuation(
            f.scope,
            f.edition,
            f.item,
            f.cycle,
            setOf("old-progress"),
            setOf("old-position"),
            owner,
        ) shouldBe false
    }
}
