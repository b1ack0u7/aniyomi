package eu.kanade.domain.sync

import androidx.lifecycle.SavedStateHandle
import aniyomi.domain.sync.causal.Candidate
import aniyomi.domain.sync.causal.ContentCaptureReadiness
import aniyomi.domain.sync.causal.ContentContinuationItem
import aniyomi.domain.sync.causal.ContentContinuationRevision
import aniyomi.domain.sync.causal.ContentContinuationSnapshot
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.RegisterState
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentContinuationTest {
    private val originalProvider = ContentSessions.provider

    @AfterEach
    fun restore() {
        ContentSessions.provider = originalProvider
    }

    private fun snapshot(stack: Stack): ContentContinuationSnapshot {
        val edition = EditionKey("collection", stack, 7, "/title")
        val item = ItemKey(edition.id, "/child2")
        val cycle = CycleRef("edition-cycle", "child2-cycle")
        val position = if (stack == Stack.MANGA) Position.Pages(4) else Position.Milliseconds(60000, 660000)
        val continuation = FieldRef(Field.CONTINUE, edition.id, cycle = CycleRef(cycle.editionCycleId, "continue"))
        val registers = mapOf(
            continuation to RegisterState<Value>(
                listOf(Candidate(Value.NullableIdValue(item.id), setOf("observed"))),
                null,
            ),
            FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle) to
                RegisterState<Value>(listOf(Candidate(Value.BooleanValue(true), setOf("completed"))), null),
            FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle) to
                RegisterState<Value>(
                    listOf(Candidate(Value.PositionValue(position, "branch"), setOf("position"))),
                    null,
                ),
        )
        val state = SyncReducer.reduce(emptyList()).copy(
            registers = registers,
            editionCycles = mapOf(edition.id to cycle.editionCycleId),
            itemCycles = mapOf(item.id to cycle),
        )
        return ContentContinuationSnapshot(
            SyncScope("collection", "epoch", "writer"), edition, 1, 11, state, emptyMap(),
            mapOf(item.id to listOf(ContentContinuationItem(item, 2, "Child2", 22))),
            catalogUnadmitted = false,
            owner = "owner",
        )
    }

    private fun provider(
        snapshot: ContentContinuationSnapshot,
        owner: String = "owner",
    ) = object : ContentSyncProvider {
        override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = error("Read-only capture only")
        override fun historyIntentOwner(stack: Stack) = owner
        override suspend fun captureContinuation(stack: Stack, editionId: Long, isCurrent: () -> Boolean) = snapshot
    }

    private fun observation(snapshot: ContentContinuationSnapshot): ContentContinuationObservation =
        Json.decodeFromString((ContentContinuation.select(snapshot) as ContentContinuationSelection.Target).observation)

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `completed child remains the continuation and resumes its causal position`(stack: Stack) {
        val snapshot = snapshot(stack)
        val selected = ContentContinuation.select(snapshot) as ContentContinuationSelection.Target
        selected.localId shouldBe 2L
        selected.available shouldBe true
        ContentContinuation.validate(snapshot, observation(snapshot), 2) shouldBe
            if (stack == Stack.MANGA) Position.Pages(4) else Position.Milliseconds(60000, 660000)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `absent continuation preserves legacy but a conflicting continuation blocks it`(stack: Stack) {
        val snapshot = snapshot(stack)
        val field = snapshot.state.registers.keys.single { it.kind == Field.CONTINUE }
        val absent = snapshot.copy(state = snapshot.state.copy(registers = snapshot.state.registers - field))
        ContentContinuation.select(absent).available shouldBe null
        val conflict = snapshot.state.registers.getValue(field).copy(conflictId = "conflict")
        val blocked = ContentContinuation.select(
            snapshot.copy(state = snapshot.state.copy(registers = snapshot.state.registers + (field to conflict))),
        )
        blocked shouldBe ContentContinuationSelection.Blocked
        blocked.available shouldBe false
        blocked.hasConflict shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `blocked edition distinguishes sync conflict from general unavailability`(stack: Stack) {
        val snapshot = snapshot(stack)
        val blocked = ContentContinuation.select(
            snapshot.copy(state = snapshot.state.copy(blockedEditions = setOf(snapshot.edition.id))),
        )
        blocked shouldBe ContentContinuationSelection.Blocked
        blocked.available shouldBe false
        blocked.hasConflict shouldBe true

        val unavailable = ContentContinuation.select(snapshot.copy(continuationItems = emptyMap()))
        unavailable shouldBe ContentContinuationSelection.Unavailable
        unavailable.available shouldBe false
        unavailable.hasConflict shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing or ambiguous physical continuation never falls back to another child`(stack: Stack) {
        val snapshot = snapshot(stack)
        ContentContinuation.select(snapshot.copy(continuationItems = emptyMap())) shouldBe
            ContentContinuationSelection.Unavailable
        val (key, items) = snapshot.continuationItems.entries.single()
        ContentContinuation.select(snapshot.copy(continuationItems = mapOf(key to items + items))) shouldBe
            ContentContinuationSelection.Unavailable
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a late scope cycle identity or continuation basis change rejects the launch observation`(stack: Stack) {
        val snapshot = snapshot(stack)
        val expected = observation(snapshot)
        val changedScope = snapshot.copy(scope = snapshot.scope.copy(dataEpoch = "new"))
        ContentContinuation.validate(changedScope, expected, 2) shouldBe null
        val changedCycle = expected.copy(cycle = expected.cycle.copy(itemCycleId = "new"))
        ContentContinuation.validate(snapshot, changedCycle, 2) shouldBe null
        val changedItem = expected.copy(item = expected.item.copy(url = "/other"))
        ContentContinuation.validate(snapshot, changedItem, 2) shouldBe null
        ContentContinuation.validate(snapshot, expected.copy(basis = setOf("old")), 2) shouldBe null
        ContentContinuation.validate(snapshot, expected.copy(positionBasis = setOf("old-position")), 2) shouldBe null
        ContentContinuation.validate(snapshot, expected, 3) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `position conflicts cannot become a zero resume or an unread fallback`(stack: Stack) {
        val snapshot = snapshot(stack)
        val field = snapshot.state.registers.keys.single { it.kind == Field.POSITION }
        val register = snapshot.state.registers.getValue(field).copy(conflictId = "position-conflict")
        ContentContinuation.select(
            snapshot.copy(state = snapshot.state.copy(registers = snapshot.state.registers + (field to register))),
        ) shouldBe ContentContinuationSelection.Unavailable
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `canonical alias fields still resolve the exact physical child`(stack: Stack) {
        val snapshot = snapshot(stack)
        val raw = observation(snapshot)
        val edition = raw.edition.copy(url = "/canonical")
        val item = ItemKey(edition.id, "/canonical-child")
        val registers = snapshot.state.registers.mapKeys { (field, _) ->
            field.copy(editionId = edition.id, itemId = field.itemId?.let { item.id })
        }.mapValues { (field, register) ->
            if (field.kind == Field.CONTINUE) {
                register.copy(candidates = listOf(Candidate<Value>(Value.NullableIdValue(item.id), raw.basis)))
            } else {
                register
            }
        }
        val aliased = snapshot.copy(
            continuationItems = mapOf(item.id to snapshot.continuationItems.values.single()),
            state = snapshot.state.copy(
                registers = registers,
                editionAliases = mapOf(raw.edition.id to edition.id),
                itemAliases = mapOf(raw.item.id to item.id),
                editionCycles = mapOf(edition.id to raw.cycle.editionCycleId),
                itemCycles = mapOf(item.id to raw.cycle),
            ),
        )
        val selected = ContentContinuation.select(aliased) as ContentContinuationSelection.Target
        selected.localId shouldBe 2L
        ContentContinuation.validate(aliased, observation(aliased), 2) shouldBe
            if (stack == Stack.MANGA) Position.Pages(4) else Position.Milliseconds(60000, 660000)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a valid undeclared catalogue keeps Start without pretending capture is unavailable`(stack: Stack) {
        val catalog = snapshot(stack).copy(
            state = SyncReducer.reduce(emptyList()),
            continuationItems = emptyMap(),
            catalogUnadmitted = true,
        )
        ContentContinuation.select(catalog) shouldBe ContentContinuationSelection.Legacy
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `account owner and physical lifetime changes reject otherwise identical launch state`(stack: Stack) {
        val snapshot = snapshot(stack)
        val original = observation(snapshot)
        ContentContinuation.validate(snapshot.copy(owner = "another-owner"), original, 2) shouldBe null
        ContentContinuation.validate(snapshot.copy(editionGeneration = 12), original, 2) shouldBe null
        val (key, items) = snapshot.continuationItems.entries.single()
        val replaced = snapshot.copy(continuationItems = mapOf(key to items.map { it.copy(generation = 23) }))
        ContentContinuation.validate(replaced, original, 2) shouldBe null
    }

    @Test
    fun `intent default extras cannot mark a new reader or player continuation as already applied`() {
        val state = SavedStateHandle(mapOf(ContentContinuation.EXTRA to "incoming-observation"))
        state.get<String>(ContentContinuation.READER_APPLIED) shouldBe null
        state.get<String>(ContentContinuation.PLAYER_APPLIED) shouldBe null
        ContentContinuation.activeItem(
            2,
            state[ContentContinuation.EXTRA],
            state[ContentContinuation.PLAYER_APPLIED],
            4,
        ) { error("New activity must not use an old token") } shouldBe 2L
    }

    @Test
    fun `own activity child switch restores its active child but a new intent never adopts it`() {
        ContentContinuation.activeItem(2, "same", "same", 4) { it == 4L } shouldBe 4L
        ContentContinuation.activeItem(2, "new-intent", "old-intent", 4) { true } shouldBe 2L
        ContentContinuation.activeItem(2, "same", "same", 4) { false } shouldBe null
        ContentContinuation.activeItem(2, "same", "same", null) { true } shouldBe null
    }

    @Test
    fun `a missing provider after any active capture failure cannot become legacy`() {
        ContentContinuation.missingProvider(false, null) shouldBe ContentContinuationSelection.Legacy
        ContentContinuation.missingProvider(false, LibrarySyncState()) shouldBe ContentContinuationSelection.Legacy
        listOf(
            LibrarySyncState(enabled = true),
            LibrarySyncState(profileReadFailed = true),
            LibrarySyncState(switchingProfile = true),
            LibrarySyncState(differentProfileOwner = true),
            LibrarySyncState(capturingOffline = true),
        ).forEach {
            ContentContinuation.missingProvider(false, it) shouldBe ContentContinuationSelection.Unavailable
        }
        ContentContinuation.missingProvider(true, LibrarySyncState()) shouldBe ContentContinuationSelection.Unavailable
    }

    @Test
    fun `private and disabled sessions retain legacy without reading public decisions`() = runBlocking<Unit> {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("No public capture") }
        ContentContinuation.select(Stack.MANGA, 1, true) { true } shouldBe ContentContinuationSelection.Legacy
        ContentSessions.provider = null
        ContentContinuation.select(Stack.ANIME, 1, false) { true } shouldBe ContentContinuationSelection.Legacy
    }

    @Test
    fun `normal Local retains the explicit local route but restricted Local cannot become a public legacy capture`() =
        runBlocking<Unit> {
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = error("No public capture")
                override suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long) = true
            }
            ContentContinuation.select(Stack.MANGA, 1, false) { true } shouldBe ContentContinuationSelection.Legacy
            val restricted = snapshot(Stack.ANIME).let { it.copy(edition = it.edition.copy(sourceId = 0)) }
            ContentSessions.provider = provider(restricted)
            ContentContinuation.select(Stack.ANIME, 1, false) { true } shouldBe ContentContinuationSelection.Unavailable
        }

    @Test
    fun `startup capture failure cannot expose the legacy write path`() = runBlocking<Unit> {
        ContentSessions.provider = object : ContentSyncProvider, ContentCaptureReadiness {
            override suspend fun awaitCaptureReady() {
                ContentSessions.provider = null
            }
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = error("Not ready")
        }
        ContentContinuation.select(Stack.MANGA, 1, false) { true } shouldBe ContentContinuationSelection.Unavailable
    }

    @Test
    fun `startup cancellation is propagated`() = runBlocking<Unit> {
        ContentSessions.provider = object : ContentSyncProvider, ContentCaptureReadiness {
            override suspend fun awaitCaptureReady(): Unit = throw CancellationException("Cancelled")
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = error("Not ready")
        }
        (
            runCatching { ContentContinuation.select(Stack.ANIME, 1, false) { true } }.exceptionOrNull()
                is CancellationException
            ) shouldBe true
    }

    @Test
    fun `a ready replacement provider is captured after the startup guard releases`() = runBlocking<Unit> {
        val snapshot = snapshot(Stack.MANGA)
        val ready = provider(snapshot)
        ContentSessions.provider = object : ContentSyncProvider, ContentCaptureReadiness {
            override suspend fun awaitCaptureReady() {
                ContentSessions.provider = ready
            }
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = error("Startup guard")
        }
        val selection = ContentContinuation.select(Stack.MANGA, 1, false) { true }
        (selection is ContentContinuationSelection.Target) shouldBe true
    }

    @Test
    fun `an active provider without a supported catalogue capture stays unavailable`() = runBlocking<Unit> {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentContinuation.select(Stack.ANIME, 1, false) { true } shouldBe ContentContinuationSelection.Unavailable
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a saved marker without a validated own restored session cannot resume`(stack: Stack) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val selected = ContentContinuation.select(snapshot) as ContentContinuationSelection.Target
        val session = mockk<aniyomi.domain.sync.causal.ContentSession>()
        every { session.ownsRestoredContinuation(any(), any(), any(), any(), any(), any(), any()) } returns false
        ContentSessions.provider = provider(snapshot)
        runCatching {
            ContentContinuation.restore(selected.observation, stack, 1, 2, session) { true }
        }.isFailure shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a session opened across a position or continuation update cannot show the old launch position`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val selected = ContentContinuation.select(snapshot) as ContentContinuationSelection.Target
        val session = mockk<aniyomi.domain.sync.causal.ContentSession>()
        every { session.matchesContinuationObservation(any(), any(), any(), any(), any(), any(), any()) } returns false
        ContentSessions.provider = provider(snapshot)
        runCatching {
            ContentContinuation.validate(selected.observation, stack, 1, 2, false, session) { true }
        }.isFailure shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fresh matching session resumes the observed completed child without a native zero fallback`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val selected = ContentContinuation.select(snapshot) as ContentContinuationSelection.Target
        val session = mockk<aniyomi.domain.sync.causal.ContentSession>()
        every { session.matchesContinuationObservation(any(), any(), any(), any(), any(), any(), "owner") } returns true
        ContentSessions.provider = provider(snapshot)
        ContentContinuation.validate(selected.observation, stack, 1, 2, false, session) { true } shouldBe
            if (stack == Stack.MANGA) Position.Pages(4) else Position.Milliseconds(60000, 660000)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same-scope owner change between detail and activity rejects the old launch`(stack: Stack) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val selected = ContentContinuation.select(snapshot) as ContentContinuationSelection.Target
        ContentSessions.provider = provider(snapshot, owner = "another-owner")
        runCatching {
            ContentContinuation.validate(selected.observation, stack, 1, 2, false, mockk(relaxed = true)) { true }
        }.isFailure shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private or expired launch cannot use a public resume observation`(stack: Stack) = runBlocking<Unit> {
        val selected = ContentContinuation.select(snapshot(stack)) as ContentContinuationSelection.Target
        val session = mockk<aniyomi.domain.sync.causal.ContentSession>()
        runCatching {
            ContentContinuation.validate(selected.observation, stack, 1, 2, true, session) { true }
        }.isFailure shouldBe true
        runCatching {
            ContentContinuation.validate(selected.observation, stack, 1, 2, false, session) { false }
        }.isFailure shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new activities must recapture the observation before returning any position`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val selected = ContentContinuation.select(snapshot) as ContentContinuationSelection.Target
        ContentSessions.provider = provider(snapshot.copy(scope = snapshot.scope.copy(dataEpoch = "replacement")))
        runCatching {
            ContentContinuation.validate(selected.observation, stack, 1, 2, false, mockk(relaxed = true)) { true }
        }.isFailure shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `causal-only changes refresh availability and replacing the provider closes its old subscription`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            val ready = snapshot(stack)
            val field = ready.state.registers.keys.single { it.kind == Field.CONTINUE }
            val conflict = ready.state.registers.getValue(field).copy(conflictId = "conflict")
            var observed = ready.copy(state = ready.state.copy(registers = ready.state.registers + (field to conflict)))
            val updates = MutableStateFlow(
                ContentContinuationRevision(ready.scope, 0, 0, 0, true, false, 1, null, null, null, null),
            )
            var closed = 0
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) = error("Read only")
                override fun historyIntentOwner(stack: Stack) = "owner"
                override suspend fun captureContinuation(
                    stack: Stack,
                    editionId: Long,
                    isCurrent: () -> Boolean,
                ) = observed
                override fun continuationChanges(stack: Stack) = flow {
                    try {
                        emitAll(updates)
                    } finally {
                        closed++
                    }
                }
            }
            val availability = Channel<Boolean?>(Channel.UNLIMITED)
            val observer = launch {
                ContentContinuation.changes(stack).collect {
                    availability.send(ContentContinuation.select(stack, 1, false) { true }.available)
                }
            }
            try {
                withTimeout(5000) { availability.receiveAsFlow().first { it == false } } shouldBe false
                observed = ready
                updates.value = updates.value.copy(causalRevision = 1)
                withTimeout(5000) { availability.receiveAsFlow().first { it == true } } shouldBe true
                ContentSessions.provider = null
                withTimeout(5000) { availability.receiveAsFlow().first { it == null } } shouldBe null
                closed shouldBe 1
            } finally {
                observer.cancelAndJoin()
                availability.close()
            }
        }
}
