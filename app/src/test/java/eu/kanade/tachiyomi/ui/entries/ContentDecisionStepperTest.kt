package eu.kanade.tachiyomi.ui.entries

import android.content.Context
import aniyomi.domain.sync.causal.Candidate
import aniyomi.domain.sync.causal.ConflictOperationOrigin
import aniyomi.domain.sync.causal.ContentDecision
import aniyomi.domain.sync.causal.ContentDecisionSnapshot
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import eu.kanade.presentation.entries.components.ConflictProvenanceKind
import eu.kanade.presentation.entries.components.ContentDecisionChoice
import eu.kanade.presentation.entries.components.ContentDecisionControls
import eu.kanade.presentation.entries.components.ContentDecisionDraft
import eu.kanade.presentation.entries.components.classifyCandidateProvenance
import eu.kanade.presentation.entries.components.discoverConflictedScopes
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ContentDecisionStepperTest {
    @BeforeEach
    fun prepare() {
        Dispatchers.setMain(StandardTestDispatcher())
        ContentSessions.provider = null
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        Dispatchers.resetMain()
    }

    @Test
    fun `discoverConflictedScopes filters out unconflicted items and orders title then items`() {
        val fixture = MultiConflictFixture()
        val scopes = discoverConflictedScopes(fixture.replica.state, fixture.edition.id, fixture.choices)

        scopes shouldHaveSize 2
        scopes[0].item shouldBe fixture.choices[0]
        scopes[0].conflictCount shouldBe 2
        scopes[0].fields shouldContainExactly listOf(Field.COMPLETION, Field.BOOKMARK)
        scopes[1].item shouldBe fixture.choices[2]
        scopes[1].conflictCount shouldBe 1
        scopes[1].fields shouldContainExactly listOf(Field.POSITION)
    }

    @Test
    fun `controls auto-advance across multiple conflicts using fresh single-commit ContentDecisions`() = runTest {
        val fixture = MultiConflictFixture()
        val controls = fixture.controls(this)

        controls.resolve("Test Manga", 1L, "manga-url", fixture.choices)
        runCurrent()

        controls.conflictedScopes?.size shouldBe 2
        controls.selectedItem shouldBe 101L
        controls.open()
        runCurrent()
        controls.decision shouldNotBe null
        controls.resolvedCount shouldBe 0

        // Resolve conflict 1 on Episode/Chapter 1 (COMPLETION)
        val firstField = FieldRef(Field.COMPLETION, fixture.edition.id, fixture.item1.id, cycle = fixture.item1Cycle)
        controls.selectedField = firstField
        controls.selectedValue = Value.BooleanValue(true)
        controls.confirm()
        runCurrent()

        controls.resolvedCount shouldBe 1
        controls.selectedField shouldBe null
        controls.selectedValue shouldBe null
        controls.decision shouldNotBe null
        controls.selectedItem shouldBe 101L

        // Resolve conflict 2 on Chapter 1 (BOOKMARK) -> should auto-advance to Chapter 3!
        val secondField = FieldRef(Field.BOOKMARK, fixture.edition.id, fixture.item1.id)
        controls.selectedField = secondField
        controls.selectedValue = Value.BooleanValue(true)
        controls.confirm()
        runCurrent()

        controls.resolvedCount shouldBe 2
        controls.selectedItem shouldBe 103L
        controls.decision shouldNotBe null

        // Resolve conflict 3 on Chapter 3 (POSITION) -> should complete and dismiss cleanly!
        val thirdField = FieldRef(Field.POSITION, fixture.edition.id, fixture.item3.id, cycle = fixture.item3Cycle)
        val thirdCandidate = fixture.replica.state.registers.getValue(thirdField).candidates.first().value
        controls.selectedField = thirdField
        controls.selectedValue = thirdCandidate
        controls.confirm()
        runCurrent()

        controls.mode shouldBe null
        controls.decision shouldBe null
        fixture.openedItems shouldContainExactly listOf(null, 101L, 101L, 103L)
    }

    @Test
    fun `controls open directly without scope picker when only one item has conflicts`() = runTest {
        val fixture = MultiConflictFixture(includeItem3Conflict = false)
        val controls = fixture.controls(this)

        controls.resolve("Test Manga", 1L, "manga-url", fixture.choices)
        runCurrent()

        controls.conflictedScopes?.size shouldBe 1
        controls.selectedItem shouldBe 101L
        controls.decision shouldNotBe null
        fixture.openedItems shouldContainExactly listOf(null, 101L)
    }

    @Test
    fun `draft preserves resolvedCount and selection across configuration change serialization`() {
        val fixture = MultiConflictFixture()
        val field = FieldRef(Field.COMPLETION, fixture.edition.id, fixture.item1.id, cycle = fixture.item1Cycle)
        val register = fixture.replica.state.registers.getValue(field)
        val draft = ContentDecisionDraft(
            version = 1,
            mode = "RESOLVE",
            opened = true,
            sourceId = 1L,
            editionUrl = "manga-url",
            itemUrl = "ch-1",
            scope = fixture.scope,
            ownerHash = "owner",
            editionGeneration = 1L,
            editionCycle = fixture.editionCycle,
            itemGeneration = 1L,
            itemCycle = fixture.item1Cycle,
            reviewHash = "hash",
            field = field,
            value = Value.BooleanValue(true),
            conflictId = register.conflictId,
            resolvedCount = 2,
        )
        val decoded = ContentDecisionDraft.decode(draft.encode())
        decoded shouldBe draft
        decoded?.resolvedCount shouldBe 2
    }

    @Test
    fun `classifyCandidateProvenance distinguishes pending local, other device, both, and import`() {
        val fixture = MultiConflictFixture()
        val snapshot = ContentDecisionSnapshot(
            scope = fixture.scope,
            edition = fixture.edition,
            editionLocalId = 1L,
            item = fixture.item1,
            itemLocalId = 101L,
            state = fixture.replica.state.copy(pendingOperationIds = setOf("local-op-1")),
            context = mapOf("device-a" to 5L, "device-b" to 3L),
        )
        val localCandidate = Candidate<Value>(Value.BooleanValue(true), setOf("local-op-1"))
        val otherCandidate = Candidate<Value>(Value.BooleanValue(false), setOf("remote-op-2"))
        val bothCandidate = Candidate<Value>(Value.BooleanValue(true), setOf("local-op-1", "remote-op-2"))
        val all = listOf(localCandidate, otherCandidate)

        classifyCandidateProvenance(localCandidate, all, snapshot) shouldBe ConflictProvenanceKind.THIS_DEVICE
        classifyCandidateProvenance(otherCandidate, all, snapshot) shouldBe ConflictProvenanceKind.OTHER_DEVICE
        classifyCandidateProvenance(bothCandidate, all, snapshot) shouldBe ConflictProvenanceKind.BOTH_DEVICES

        val localOnlySnapshot = snapshot.copy(
            state = fixture.replica.state.copy(pendingOperationIds = emptySet()),
            context = mapOf("device-a" to 5L),
        )
        classifyCandidateProvenance(otherCandidate, all, localOnlySnapshot) shouldBe ConflictProvenanceKind.IMPORT
    }

    @Test
    fun `confirm updates resolvedCount atomically with reopened decision without off-by-one window`() = runTest {
        val fixture = MultiConflictFixture()
        val reopenGate = CompletableDeferred<Unit>()
        var reopenCalls = 0
        val controls = fixture.controls(
            testScope = this,
            onBeforeOpen = { item ->
                if (item == 101L) {
                    reopenCalls++
                    if (reopenCalls == 2) reopenGate.await()
                }
            },
        )

        controls.resolve("Test Manga", 1L, "manga-url", fixture.choices)
        runCurrent()
        controls.open()
        runCurrent()

        val initialDecision = requireNotNull(controls.decision)
        controls.resolvedCount shouldBe 0
        val firstField = FieldRef(Field.COMPLETION, fixture.edition.id, fixture.item1.id, cycle = fixture.item1Cycle)
        controls.selectedField = firstField
        controls.selectedValue = Value.BooleanValue(true)
        controls.confirm()
        runCurrent()

        // While reopening the next decision is in flight, resolvedCount must NOT advance ahead of decision.
        controls.busy shouldBe true
        controls.decision shouldBe initialDecision
        controls.resolvedCount shouldBe 0

        reopenGate.complete(Unit)
        runCurrent()

        controls.busy shouldBe false
        (controls.decision !== initialDecision) shouldBe true
        controls.resolvedCount shouldBe 1
        controls.dispose()
    }

    @Test
    fun `resolveAllByOrigin batches multi-chapter conflicts in one call and reopens once with atomic resolvedCount`() =
        runTest {
            val fixture = MultiConflictFixture(includeAmbiguousItem2 = true)
            val reopenGate = CompletableDeferred<Unit>()
            var openCount = 0
            val controls = fixture.controls(
                testScope = this,
                onBeforeOpen = { item ->
                    openCount++
                    if (item == 102L && openCount > 2) reopenGate.await()
                },
            )

            controls.resolve("Test Manga", 1L, "manga-url", fixture.choices)
            runCurrent()
            controls.open()
            runCurrent()

            val initialDecision = requireNotNull(controls.decision)
            controls.resolvedCount shouldBe 0

            controls.resolveAllByOrigin(preferLocal = true)
            runCurrent()

            // Before the single post-batch reopen finishes, resolvedCount must not jump ahead of decision.
            controls.busy shouldBe true
            controls.decision shouldBe initialDecision
            controls.resolvedCount shouldBe 0

            reopenGate.complete(Unit)
            runCurrent()

            controls.busy shouldBe false
            controls.resolvedCount shouldBe 3
            (controls.decision !== initialDecision) shouldBe true
            controls.selectedItem shouldBe 102L
            controls.conflictedScopes?.map { it.item?.id } shouldContainExactly listOf(102L)
            coVerify(exactly = 1) { fixture.repository.authorContentDecisionBatch(any(), any(), any()) }
            coVerify(exactly = 0) { fixture.repository.authorContentDecision(any(), any(), any()) }
            fixture.batchSizes shouldContainExactly listOf(3)
            fixture.openedItems shouldContainExactly listOf(null, 101L, 102L)
            controls.dispose()
        }

    private class MultiConflictFixture(
        includeItem3Conflict: Boolean = true,
        includeAmbiguousItem2: Boolean = false,
    ) {
        val scope = SyncScope("col", "epoch", "device-a")
        val replica = SimulatedReplica("col", Stack.MANGA, "epoch", "device-a")
        val peer = SimulatedReplica("col", Stack.MANGA, "epoch", "device-b")
        val edition = EditionKey("col", Stack.MANGA, 1L, "manga-url")
        val item1 = ItemKey(edition.id, "ch-1")
        val item2 = ItemKey(edition.id, "ch-2")
        val item3 = ItemKey(edition.id, "ch-3")
        val choices = listOf(
            ContentDecisionChoice(101L, "Chapter 1", "ch-1"),
            ContentDecisionChoice(102L, "Chapter 2", "ch-2"),
            ContentDecisionChoice(103L, "Chapter 3", "ch-3"),
        )
        val editionCycle = ProgressCycles.editionRoot("col", Stack.MANGA, edition.id)
        val item1Cycle = CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, item1.id))
        val item3Cycle = CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, item3.id))
        val openedItems = mutableListOf<Long?>()
        val batchSizes = mutableListOf<Int>()
        val repository = mockk<SyncPersistence>()

        init {
            val dEd = replica.author(DeclareEdition(edition, "Test Manga", "Test Source"))
            val d1 = replica.author(DeclareItem(item1, "Chapter 1"))
            val d2 = replica.author(DeclareItem(item2, "Chapter 2"))
            val d3 = replica.author(DeclareItem(item3, "Chapter 3"))
            peer.receive(dEd)
            peer.receive(d1)
            peer.receive(d2)
            peer.receive(d3)

            // Conflict 1 & 2 on item1: completion + bookmark
            replica.author(SetCompletion(edition.id, item1.id, item1Cycle, true, manual = true))
            replica.receive(peer.author(SetCompletion(edition.id, item1.id, item1Cycle, false, manual = true)))
            replica.author(SetBookmark(edition.id, item1.id, true))
            replica.receive(peer.author(SetBookmark(edition.id, item1.id, false)))

            // Conflict 3 on item3: position (optional)
            if (includeItem3Conflict) {
                val localBranch = nextOperationId(replica)
                val peerBranch = nextOperationId(peer)
                replica.author(
                    Reposition(edition.id, item3.id, item3Cycle, Position.Pages(5), localBranch),
                )
                replica.receive(
                    peer.author(Reposition(edition.id, item3.id, item3Cycle, Position.Pages(12), peerBranch)),
                )
            }

            // Optional ambiguous import-vs-import conflict on item2
            if (includeAmbiguousItem2) {
                val importA = identityHash("ambig-import-a", "MANGA")
                val importB = identityHash("ambig-import-b", "MANGA")
                val item2Bookmark = FieldRef(Field.BOOKMARK, edition.id, item2.id)
                replica.receive(
                    peer.author(
                        ImportDecision(importA, "a", emptySet(), item2Bookmark, Value.BooleanValue(true)),
                        origin = Origin.IMPORT,
                    ),
                )
                replica.receive(
                    peer.author(
                        ImportDecision(importB, "b", emptySet(), item2Bookmark, Value.BooleanValue(false)),
                        origin = Origin.IMPORT,
                    ),
                )
            }

            every { repository.scope } returns scope
            coEvery { repository.state() } answers { replica.state }
            coEvery {
                repository.captureContentDecision(any(), any(), any(), any(), any())
            } answers {
                val ed = firstArg<EditionKey>()
                val edLocal = secondArg<Long>()
                val it = thirdArg<ItemKey?>()
                val itLocal = arg<Long?>(3)
                ContentDecisionSnapshot(
                    scope = scope,
                    edition = ed,
                    editionLocalId = edLocal,
                    item = it,
                    itemLocalId = itLocal,
                    state = replica.state,
                    context = replica.context(),
                    continuationItems = emptyMap(),
                    operationOrigins = replica.operations.associate { op ->
                        op.operation.operationId to ConflictOperationOrigin(
                            op.operation.deviceId,
                            op.operation.origin,
                        )
                    },
                )
            }
            coEvery {
                repository.authorContentDecision(any(), any(), any())
            } answers {
                val command = secondArg<SyncCommand>()
                val payload = command.payload as ResolveConflict
                replica.author(payload, command.basis)
            }
            coEvery {
                repository.authorContentDecisionBatch(any(), any(), any())
            } answers {
                val commands = secondArg<List<SyncCommand>>()
                batchSizes += commands.size
                commands.map { command ->
                    val payload = command.payload as ResolveConflict
                    replica.author(payload, command.basis)
                }
            }

            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget {
                    val itemKey = when (itemId) {
                        101L -> item1
                        102L -> item2
                        103L -> item3
                        else -> null
                    }
                    return ContentSyncTarget(repository, edition, itemKey)
                }

                override suspend fun organizationTarget(stack: Stack): SyncPersistence? = null
            }
        }

        fun controls(
            testScope: TestScope,
            onBeforeOpen: suspend (Long?) -> Unit = {},
        ): ContentDecisionControls {
            val context = mockk<Context>(relaxed = true)
            return ContentDecisionControls(
                context = context,
                scope = testScope,
                stack = Stack.MANGA,
                editionId = 1L,
                openDecision = { s, e, i, p, g ->
                    onBeforeOpen(i)
                    openedItems += i
                    ContentDecision.open(s, e, i, p, g)
                },
                current = { true },
            )
        }

        private fun nextOperationId(target: SimulatedReplica): String {
            val nextSeq = (target.context()[target.deviceId] ?: 0L) + 1L
            return "${target.deviceId}-${target.stack.name.lowercase()}-$nextSeq"
        }
    }
}
