package eu.kanade.presentation.entries.components

import aniyomi.domain.sync.causal.Candidate
import aniyomi.domain.sync.causal.ContentDecision
import aniyomi.domain.sync.causal.ContentDecisionItem
import aniyomi.domain.sync.causal.ContentDecisionSnapshot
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
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

@OptIn(ExperimentalCoroutinesApi::class)
class ContentDecisionDraftTest {
    private val originalProvider = ContentSessions.provider

    @AfterEach
    fun detach() {
        ContentSessions.provider = originalProvider
        unmockkObject(ContentDecision.Companion)
    }

    private class Fixture(val stack: Stack) {
        val scope = SyncScope("collection", "epoch", "writer")
        val edition = EditionKey(scope.collectionId, stack, 7, "/title")
        val item = ItemKey(edition.id, "/child3")
        val cycle = CycleRef("edition-cycle", "item-cycle")
        val field = FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle)
        val left = Value.PositionValue(position(5), "left-branch")
        val right = Value.PositionValue(position(15), "right-branch")
        var visible = ContentDecisionPresentation(
            "Current title",
            7,
            "/title",
            listOf(ContentDecisionChoice(3, "Current item", "/child3")),
        )
        var ready = true
        var saved: String? = null
        var observation = ContentDecisionObservation(
            scope,
            "owner-hash",
            7,
            "/title",
            11,
            cycle.editionCycleId,
            mapOf("/child3" to ContentDecisionItemObservation(22, cycle)),
        )
        val snapshot = ContentDecisionSnapshot(
            scope,
            edition,
            1,
            item,
            3,
            SyncReducer.reduce(emptyList()).copy(
                editionCycles = mapOf(edition.id to cycle.editionCycleId),
                itemCycles = mapOf(item.id to cycle),
                registers = mapOf(
                    field to RegisterState<Value>(
                        listOf(Candidate(left, setOf("left")), Candidate(right, setOf("right"))),
                        "conflict",
                    ),
                ),
            ),
            emptyMap(),
            mapOf(item.id to listOf(ContentDecisionItem(item, 3, "Current item"))),
        )

        private fun position(value: Long): Position =
            if (stack == Stack.MANGA) Position.Pages(value) else Position.Milliseconds(value * 1000)

        fun scopeDraft() = requireNotNull(observation.draft("RESOLVE", "/child3", null, null, null))
        fun chosenDraft() = requireNotNull(observation.draft("RESOLVE", "/child3", snapshot, field, left))
        fun authority(preview: ContentDecisionSnapshot = snapshot) = mockk<ContentDecision>(relaxed = true).also {
            every { it.preview } returns preview
            every { it.isCurrent } returns true
        }

        fun controls(
            coroutineScope: kotlinx.coroutines.CoroutineScope,
            private: Boolean = false,
            observer: (suspend (ContentDecisionPresentation, () -> Boolean) -> ContentDecisionObservation)? = null,
        ) = ContentDecisionControls(
            mockk(), coroutineScope, stack, 1,
            privateNow = { private },
            visibleContent = { visible.takeIf { ready } },
            readDraft = { saved },
            writeDraft = { saved = it },
            readyNow = { ready },
            observeDraft = observer ?: { _, current ->
                check(current())
                observation
            },
        ) { ready }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scope selection survives configuration disposal and loading using current names and URL identity`(
        stack: Stack,
    ) =
        runTest {
            val f = Fixture(stack)
            val first = f.controls(this)
            first.resolve(f.visible.title, 7, "/title", f.visible.items)
            runCurrent()
            first.selectedItem = 3
            val saved = requireNotNull(f.saved)
            saved.contains("Current title") shouldBe false
            saved.contains("Current item") shouldBe false
            first.dispose(changingConfiguration = true)
            f.saved shouldBe saved
            f.visible = f.visible.copy(
                title = "Fresh title",
                items = listOf(ContentDecisionChoice(9, "Fresh item", "/child3")),
            )
            f.ready = false
            val restored = f.controls(this)
            restored.invalidateIfNeeded()
            restored.resumePresentation(false)
            f.saved shouldBe saved
            restored.mode shouldBe null
            f.ready = true
            restored.resumePresentation(true)
            restored.mode shouldBe ContentDecisionControls.Mode.RESOLVE
            restored.title shouldBe "Fresh title"
            restored.items.single().name shouldBe "Fresh item"
            restored.selectedItem shouldBe 9L
            restored.decision shouldBe null
            restored.dismiss()
            f.saved shouldBe null
            restored.dispose(changingConfiguration = true)
            f.saved shouldBe null
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `navigation disposal clears the draft rather than reopening it on return`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.saved = f.scopeDraft().encode()
        val controls = f.controls(this)
        controls.resumePresentation(true)
        controls.dispose()
        f.saved shouldBe null
        f.controls(this).resumePresentation(true)
        f.saved shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a conflict choice restores through a new authority without confirming it`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.saved = f.chosenDraft().encode()
        val fresh = f.authority()
        mockkObject(ContentDecision.Companion)
        coEvery { ContentDecision.open(any(), any(), any(), any(), any()) } returns fresh
        val restored = f.controls(this)
        restored.resumePresentation(true)
        restored.decision shouldBe fresh
        restored.selectedField shouldBe f.field
        restored.selectedValue shouldBe f.left
        restored.canProceed shouldBe true
        coVerify(exactly = 0) { fresh.resolve(any(), any()) }
        coVerify(exactly = 0) { fresh.reset() }
        restored.dispose(changingConfiguration = true)
        verify(exactly = 1) { fresh.close() }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `changed owner scope cycles or physical lifetime discard the saved intent before authority capture`(
        stack: Stack,
    ) =
        runTest {
            for (change in listOf<(ContentDecisionObservation) -> ContentDecisionObservation>(
                { it.copy(ownerHash = "different-owner") },
                { it.copy(scope = it.scope.copy(dataEpoch = "different-epoch")) },
                { it.copy(editionCycle = "different-cycle") },
                { it.copy(editionGeneration = 12) },
                { it.copy(items = emptyMap()) },
                { it.copy(items = mapOf("/child3" to ContentDecisionItemObservation(23, null))) },
            )) {
                val f = Fixture(stack)
                f.saved = f.chosenDraft().encode()
                f.observation = change(f.observation)
                val restored = f.controls(this)
                restored.resumePresentation(true)
                restored.mode shouldBe null
                restored.decision shouldBe null
                f.saved shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a resolved or changed conflict is discarded without replaying a pending confirmation`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val changedStates = listOf(
            f.snapshot.state.copy(registers = emptyMap()),
            f.snapshot.state.copy(
                registers = mapOf(f.field to f.snapshot.state.registers.getValue(f.field).copy(conflictId = "new")),
            ),
            f.snapshot.state.copy(
                registers = mapOf(
                    f.field to RegisterState(listOf(Candidate<Value>(f.right, setOf("right"))), "conflict"),
                ),
            ),
        )
        mockkObject(ContentDecision.Companion)
        for (state in changedStates) {
            f.saved = f.chosenDraft().encode()
            val authority = f.authority(f.snapshot.copy(state = state))
            coEvery { ContentDecision.open(any(), any(), any(), any(), any()) } returns authority
            val restored = f.controls(this)
            restored.resumePresentation(true)
            restored.mode shouldBe null
            restored.decision shouldBe null
            f.saved shouldBe null
            coVerify(exactly = 0) { authority.resolve(any(), any()) }
            coVerify(exactly = 0) { authority.reset() }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `candidate ordering changes preserve the chosen value rather than a saved index`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.saved = f.chosenDraft().encode()
        val oldRegister = f.snapshot.state.registers.getValue(f.field)
        val reordered = oldRegister.copy(candidates = oldRegister.candidates.reversed())
        val state = f.snapshot.state.copy(registers = mapOf(f.field to reordered))
        val authority = f.authority(f.snapshot.copy(state = state))
        mockkObject(ContentDecision.Companion)
        coEvery { ContentDecision.open(any(), any(), any(), any(), any()) } returns authority
        val restored = f.controls(this)
        restored.resumePresentation(true)
        restored.selectedValue shouldBe f.left
        coVerify(exactly = 0) { authority.resolve(any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private reset never persists a public draft or performs public observation`(stack: Stack) = runTest {
        val f = Fixture(stack)
        var observations = 0
        val controls = f.controls(this, private = true) { _, _ ->
            observations++
            error("Private RAM only")
        }
        controls.reset(f.visible.title, 7, "/title", f.visible.items)
        controls.selectedItem = 3
        runCurrent()
        f.saved shouldBe null
        observations shouldBe 0
        controls.dispose(changingConfiguration = true)
        f.saved shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a new readiness signal during observation is not lost and does not become polling`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.saved = f.scopeDraft().encode()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val restored = f.controls(this) { _, current ->
            calls++
            if (calls == 1) {
                gate.await()
                error("Index was preparing")
            }
            check(current())
            f.observation
        }
        val first = launch { restored.resumePresentation(true) }
        runCurrent()
        restored.resumePresentation(true)
        gate.complete(Unit)
        runCurrent()
        first.join()
        restored.selectedItem shouldBe 3L
        calls shouldBe 2
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `startup provider replacement can restore only after current owner context matches`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.saved = f.scopeDraft().encode()
        f.ready = false
        val restored = f.controls(this)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        restored.invalidateIfNeeded()
        (f.saved != null) shouldBe true
        f.ready = true
        restored.resumePresentation(true)
        restored.selectedItem shouldBe 3L
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ready signals never rebase an already restored live authority`(stack: Stack) = runTest {
        val f = Fixture(stack)
        f.saved = f.chosenDraft().encode()
        val authority = f.authority()
        mockkObject(ContentDecision.Companion)
        coEvery { ContentDecision.open(any(), any(), any(), any(), any()) } returns authority
        var observations = 0
        val controls = f.controls(this) { _, _ ->
            observations++
            f.observation
        }
        controls.resumePresentation(true)
        observations shouldBe 1
        f.observation = f.observation.copy(editionCycle = "new-cycle")
        controls.resumePresentation(false)
        controls.resumePresentation(true)
        controls.decision shouldBe authority
        observations shouldBe 1
        coVerify(exactly = 1) { ContentDecision.open(any(), any(), any(), any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider change expires a live draft rather than reusing it in a new context`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val controls = f.controls(this)
        controls.resolve(f.visible.title, 7, "/title", f.visible.items)
        runCurrent()
        controls.selectedItem = 3
        (f.saved != null) shouldBe true
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        controls.invalidateIfNeeded()
        f.saved shouldBe null
        controls.mode shouldBe null
        controls.resumePresentation(true)
        controls.mode shouldBe null
    }

    @Test
    fun `public draft encoding contains intent values but no authority or old display names`() {
        val f = Fixture(Stack.MANGA)
        val draft = f.chosenDraft()
        val encoded = draft.encode()
        ContentDecisionDraft.decode(encoded) shouldBe draft
        listOf("Current title", "Current item", "activityId", "context", "snapshot", "session", "provenance").forEach {
            encoded.contains(it) shouldBe false
        }
        ContentDecisionDraft.decode(encoded.replace("\"version\":1,", "")) shouldBe null
    }

    @Test
    fun `garbage unknown versions and inconsistent draft shapes fail closed`() {
        val f = Fixture(Stack.MANGA)
        listOf(
            null,
            "",
            "{}",
            "garbage",
            f.scopeDraft().copy(version = 99).encode(),
            f.scopeDraft().copy(mode = "UNKNOWN").encode(),
            f.scopeDraft().copy(opened = true).encode(),
            f.chosenDraft().copy(value = null).encode(),
        ).forEach {
            ContentDecisionDraft.decode(it) shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `contentDecisionReviewHash tracks membership conflicts and invalidates changed drafts`(stack: Stack) {
        val f = Fixture(stack)
        val membershipField = FieldRef(Field.MEMBERSHIP, f.edition.id, categoryId = "cat-1")
        val membershipRegister = RegisterState<Value>(
            listOf(
                Candidate(Value.BooleanValue(true), setOf("op-local")),
                Candidate(Value.BooleanValue(false), setOf("op-remote")),
            ),
            "membership-conflict-1",
        )
        val baseSnapshot = f.snapshot.copy(
            item = null,
            itemLocalId = null,
            state = f.snapshot.state.copy(registers = emptyMap()),
        )
        val withMembership = baseSnapshot.copy(
            state = baseSnapshot.state.copy(registers = mapOf(membershipField to membershipRegister)),
        )
        val changedMembership = baseSnapshot.copy(
            state = baseSnapshot.state.copy(
                registers = mapOf(membershipField to membershipRegister.copy(conflictId = "membership-conflict-2")),
            ),
        )

        (contentDecisionReviewHash(withMembership) != contentDecisionReviewHash(baseSnapshot)) shouldBe true
        (contentDecisionReviewHash(withMembership) != contentDecisionReviewHash(changedMembership)) shouldBe true

        val draft = requireNotNull(
            f.observation.draft("RESOLVE", null, withMembership, membershipField, Value.BooleanValue(true)),
        )
        draft.matchesReview(withMembership) shouldBe true
        draft.matchesReview(changedMembership) shouldBe false
        draft.matchesReview(baseSnapshot) shouldBe false
    }
}
