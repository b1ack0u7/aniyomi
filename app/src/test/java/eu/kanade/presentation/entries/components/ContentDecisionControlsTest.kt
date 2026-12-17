package eu.kanade.presentation.entries.components

import android.content.Context
import android.widget.Toast
import aniyomi.domain.sync.causal.Candidate
import aniyomi.domain.sync.causal.ConflictOperationOrigin
import aniyomi.domain.sync.causal.ContentDecision
import aniyomi.domain.sync.causal.ContentDecisionSnapshot
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryState
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.OrganizationState
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.RegisterState
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import eu.kanade.domain.sync.PrivateResetDecision
import eu.kanade.tachiyomi.util.system.toast
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.aniyomi.AYMR

class ContentDecisionControlsTest {
    private val originalProvider = ContentSessions.provider

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `private reset uses only its RAM callback with the visible identity and scope`() {
        runTest {
            var publicTargets = 0
            ContentSessions.provider = ContentSyncProvider { _, _, _ ->
                publicTargets++
                error("A private reset must not open a public decision")
            }
            var confirmed = 0
            val controls = ContentDecisionControls(
                mockk(),
                this,
                Stack.ANIME,
                31,
                privateNow = { true },
                openPrivateReset = { id, source, url, itemUrl, current ->
                    id shouldBe 12L
                    source shouldBe 7L
                    url shouldBe "/title"
                    itemUrl shouldBe "/item"
                    PrivateResetDecision(current) { confirmed++ }
                },
            ) { true }
            controls.reset("Title", 7, "/title", listOf(ContentDecisionChoice(12, "Item", "/item")))
            controls.selectedItem = 12
            controls.open()
            runCurrent()
            controls.decision shouldBe null
            controls.privateDecision?.isCurrent shouldBe true
            controls.confirm()
            runCurrent()

            confirmed shouldBe 1
            publicTargets shouldBe 0
            controls.mode shouldBe null
            controls.privateDecision shouldBe null
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a late private preview is closed after its picker was dismissed`() {
        runTest {
            val pending = CompletableDeferred<Unit>()
            var committed = 0
            lateinit var captured: PrivateResetDecision
            val controls = ContentDecisionControls(
                mockk(),
                this,
                Stack.MANGA,
                31,
                privateNow = { true },
                openPrivateReset = { _, _, _, _, current ->
                    pending.await()
                    PrivateResetDecision(current) { committed++ }.also { captured = it }
                },
            ) { true }
            controls.reset("Title", 7, "/title", emptyList())
            controls.open()
            runCurrent()
            controls.dismiss()
            pending.complete(Unit)
            runCurrent()
            controls.reset("Title", 7, "/title", emptyList())

            captured.isCurrent shouldBe false
            committed shouldBe 0
            controls.privateDecision shouldBe null
            controls.mode shouldBe ContentDecisionControls.Mode.RESET
        }
    }

    @Test
    fun `provider ABA permanently closes a private picker before a public preview exists`() = runTest {
        val provider = ContentSessions.provider
        var current = true
        val controls = ContentDecisionControls(mockk<Context>(), this, Stack.MANGA, 1) { current }
        try {
            controls.reset("Title", 7, "/title", emptyList())
            current = false
            ContentSessions.provider = mockk<ContentSyncProvider>()
            ContentSessions.provider = provider
            controls.invalidateIfNeeded()
            controls.mode shouldBe null
            current = true
            controls.reset("Title", 7, "/title", emptyList())
            controls.invalidateIfNeeded()
            controls.mode shouldBe null
        } finally {
            controls.dispose()
            ContentSessions.provider = provider
        }
    }

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = originalProvider
    }

    @Test
    fun `visible identity rejects reused title or item ids`() {
        val edition = EditionKey("c", Stack.MANGA, 1, "/title")
        val snapshot = ContentDecisionSnapshot(
            SyncScope("c", "epoch", "device"),
            edition,
            10,
            ItemKey(edition.id, "/item"),
            42,
            mockk(),
            emptyMap(),
        )
        val choice = ContentDecisionChoice(42, "Item", "/item")
        matchesVisibleContent(snapshot, 1, "/title", choice) shouldBe true
        matchesVisibleContent(snapshot, 2, "/title", choice) shouldBe false
        matchesVisibleContent(snapshot, 1, "/reused", choice) shouldBe false
        matchesVisibleContent(snapshot, 1, "/title", choice.copy(url = "/reused")) shouldBe false
        matchesVisibleContent(snapshot, 1, "/title", choice.copy(id = 43)) shouldBe false
    }

    @Test
    fun `equal visible position from distinct branches remains gated while sub-second anime times distinguish`() {
        val first = Value.PositionValue(Position.Pages(3), "first")
        val second = Value.PositionValue(Position.Pages(3), "second")
        val different = Value.PositionValue(Position.Pages(4), "second")
        hasIndistinguishableValues(listOf(first, second)) shouldBe true
        hasIndistinguishableValues(listOf(first, different)) shouldBe false
        val timed = Value.PositionValue(Position.Milliseconds(1234, 8000), "first")
        val sameSecondDifferentMs = Value.PositionValue(Position.Milliseconds(1999, 9000), "second")
        val exactSameMs = Value.PositionValue(Position.Milliseconds(1234, 9000), "second")
        hasIndistinguishableValues(listOf(timed, sameSecondDifferentMs)) shouldBe false
        needsSubSecondPrecision(listOf(timed, sameSecondDifferentMs)) shouldBe true
        hasIndistinguishableValues(listOf(timed, exactSameMs)) shouldBe true
        needsSubSecondPrecision(listOf(timed, exactSameMs)) shouldBe false
    }

    @Test
    fun `continuation choices allow selecting present item even if alternate is missing locally`() {
        val first = Value.NullableIdValue("a")
        val second = Value.NullableIdValue("b")
        val choices = listOf(first, second)
        val partialLabels = mapOf("a" to "Chapter one")
        hasMissingContinuation(choices, partialLabels) shouldBe true
        isCandidateSelectable(first, partialLabels) shouldBe true
        isCandidateSelectable(second, partialLabels) shouldBe false
        isCandidateSelectable(Value.NullableIdValue(null), partialLabels) shouldBe true
        hasAnySelectableCandidate(choices, partialLabels) shouldBe true
        hasAnySelectableCandidate(listOf(second), partialLabels) shouldBe false
        hasMissingContinuation(choices, mapOf("a" to "Chapter one", "b" to "Chapter two")) shouldBe false
        hasIndistinguishableValues(choices, mapOf("a" to "Chapter one", "b" to "Chapter one")) shouldBe true
        hasIndistinguishableValues(choices, mapOf("a" to "Chapter one", "b" to "Chapter two")) shouldBe false
    }

    @Test
    fun `provenance classifier distinguishes local, remote, both, and device-attributed import origins`() {
        val origins = mapOf(
            "op-local" to ConflictOperationOrigin("dev-a", Origin.LOCAL_PUBLIC),
            "op-remote" to ConflictOperationOrigin("dev-b", Origin.LOCAL_PUBLIC),
            "op-import-local" to ConflictOperationOrigin("dev-a", Origin.IMPORT),
            "op-import-remote" to ConflictOperationOrigin("dev-b", Origin.IMPORT),
            "op-import-unknown" to ConflictOperationOrigin("", Origin.IMPORT),
        )
        classifyOperationProvenance(setOf("op-local"), origins, "dev-a") shouldBe ConflictProvenanceKind.THIS_DEVICE
        classifyOperationProvenance(setOf("op-remote"), origins, "dev-a") shouldBe ConflictProvenanceKind.OTHER_DEVICE
        classifyOperationProvenance(
            setOf("op-local", "op-remote"),
            origins,
            "dev-a",
        ) shouldBe ConflictProvenanceKind.BOTH_DEVICES
        classifyOperationProvenance(setOf("op-import-local"), origins, "dev-a") shouldBe
            ConflictProvenanceKind.THIS_DEVICE_IMPORT
        classifyOperationProvenance(setOf("op-import-remote"), origins, "dev-a") shouldBe
            ConflictProvenanceKind.OTHER_DEVICE_IMPORT
        classifyOperationProvenance(
            setOf("op-import-local", "op-import-remote"),
            origins,
            "dev-a",
        ) shouldBe ConflictProvenanceKind.BOTH_DEVICES
        classifyOperationProvenance(setOf("op-import-unknown"), origins, "dev-a") shouldBe
            ConflictProvenanceKind.IMPORT
        classifyOperationProvenance(setOf("op-unknown"), origins, "dev-a") shouldBe
            ConflictProvenanceKind.SYNCED_HISTORY

        ConflictProvenanceKind.THIS_DEVICE.matchesOriginPreference(preferLocal = true) shouldBe true
        ConflictProvenanceKind.THIS_DEVICE_IMPORT.matchesOriginPreference(preferLocal = true) shouldBe true
        ConflictProvenanceKind.OTHER_DEVICE_IMPORT.matchesOriginPreference(preferLocal = true) shouldBe false
        ConflictProvenanceKind.OTHER_DEVICE.matchesOriginPreference(preferLocal = false) shouldBe true
        ConflictProvenanceKind.OTHER_DEVICE_IMPORT.matchesOriginPreference(preferLocal = false) shouldBe true
        ConflictProvenanceKind.THIS_DEVICE_IMPORT.matchesOriginPreference(preferLocal = false) shouldBe false
        ConflictProvenanceKind.IMPORT.matchesOriginPreference(preferLocal = true) shouldBe false
        ConflictProvenanceKind.IMPORT.matchesOriginPreference(preferLocal = false) shouldBe false

        val edition = EditionKey("c", Stack.MANGA, 1, "/title")
        val snapshot = ContentDecisionSnapshot(
            scope = SyncScope("c", "epoch", "dev-a"),
            edition = edition,
            editionLocalId = 10,
            item = null,
            itemLocalId = null,
            state = mockk(relaxed = true),
            context = mapOf("dev-a" to 1L, "dev-b" to 1L),
            operationOrigins = origins,
        )
        val localCand = Candidate<Value>(Value.BooleanValue(true), setOf("op-local"))
        val remoteCand = Candidate<Value>(Value.BooleanValue(false), setOf("op-remote"))
        val localImportCand = Candidate<Value>(Value.BooleanValue(true), setOf("op-import-local"))
        val remoteImportCand = Candidate<Value>(Value.BooleanValue(false), setOf("op-import-remote"))
        classifyCandidateProvenance(localCand, listOf(localCand, remoteCand), snapshot) shouldBe
            ConflictProvenanceKind.THIS_DEVICE
        classifyCandidateProvenance(remoteCand, listOf(localCand, remoteCand), snapshot) shouldBe
            ConflictProvenanceKind.OTHER_DEVICE
        classifyCandidateProvenance(localImportCand, listOf(localImportCand, remoteImportCand), snapshot) shouldBe
            ConflictProvenanceKind.THIS_DEVICE_IMPORT
        classifyCandidateProvenance(remoteImportCand, listOf(localImportCand, remoteImportCand), snapshot) shouldBe
            ConflictProvenanceKind.OTHER_DEVICE_IMPORT
    }

    @Test
    fun `countResolvableByOrigin counts unambiguous live and cross-device import conflicts per origin`() {
        val edition = EditionKey("c", Stack.MANGA, 1, "/title")
        val ch1 = ContentDecisionChoice(11L, "Chapter 1", "/ch-1")
        val ch2 = ContentDecisionChoice(12L, "Chapter 2", "/ch-2")
        val ch3 = ContentDecisionChoice(13L, "Chapter 3", "/ch-3")
        val ch4 = ContentDecisionChoice(14L, "Chapter 4", "/ch-4")
        val item1 = ItemKey(edition.id, ch1.url)
        val item2 = ItemKey(edition.id, ch2.url)
        val item3 = ItemKey(edition.id, ch3.url)
        val item4 = ItemKey(edition.id, ch4.url)
        val origins = mapOf(
            "op-local-1" to ConflictOperationOrigin("dev-a", Origin.LOCAL_PUBLIC),
            "op-remote-1" to ConflictOperationOrigin("dev-b", Origin.LOCAL_PUBLIC),
            "op-local-2" to ConflictOperationOrigin("dev-a", Origin.LOCAL_PUBLIC),
            "op-import-local-1" to ConflictOperationOrigin("dev-a", Origin.IMPORT),
            "op-import-local-2" to ConflictOperationOrigin("dev-a", Origin.IMPORT),
            "op-import-remote" to ConflictOperationOrigin("dev-b", Origin.IMPORT),
        )
        val registers = mapOf(
            // Ch1: clear local vs remote -> counts for both local and remote
            FieldRef(Field.BOOKMARK, edition.id, item1.id) to RegisterState<Value>(
                candidates = listOf(
                    Candidate(Value.BooleanValue(true), setOf("op-local-1")),
                    Candidate(Value.BooleanValue(false), setOf("op-remote-1")),
                ),
                conflictId = "c-1",
            ),
            // Ch2: local live vs same-device import -> ambiguous for local (2 local candidates), 0 for remote
            FieldRef(Field.BOOKMARK, edition.id, item2.id) to RegisterState<Value>(
                candidates = listOf(
                    Candidate(Value.BooleanValue(true), setOf("op-local-2")),
                    Candidate(Value.BooleanValue(false), setOf("op-import-local-1")),
                ),
                conflictId = "c-2",
            ),
            // Ch3: cross-device import vs import -> counts for both local and remote
            FieldRef(Field.BOOKMARK, edition.id, item3.id) to RegisterState<Value>(
                candidates = listOf(
                    Candidate(Value.BooleanValue(true), setOf("op-import-local-1")),
                    Candidate(Value.BooleanValue(false), setOf("op-import-remote")),
                ),
                conflictId = "c-3",
            ),
            // Ch4: same-device import vs import -> ambiguous for both
            FieldRef(Field.BOOKMARK, edition.id, item4.id) to RegisterState<Value>(
                candidates = listOf(
                    Candidate(Value.BooleanValue(true), setOf("op-import-local-1")),
                    Candidate(Value.BooleanValue(false), setOf("op-import-local-2")),
                ),
                conflictId = "c-4",
            ),
        )
        val state = SyncState(
            registers = registers,
            editionCycles = emptyMap(),
            itemCycles = emptyMap(),
            blockedEditions = setOf(edition.id),
            editionAliases = emptyMap(),
            itemAliases = emptyMap(),
            appliedOperationIds = emptySet(),
            pendingOperationIds = emptySet(),
            rejected = emptyMap(),
            organization = OrganizationState(
                registers = emptyMap(),
                aliases = emptyMap(),
                categoryConflicts = emptyMap(),
                seasonCycles = emptySet(),
                pendingCategoryIds = emptySet(),
                pendingSeasonParents = emptySet(),
            ),
            history = HistoryState(
                eligibleActivities = emptyMap(),
                barriers = emptyMap(),
                redactedOperationIds = emptySet(),
                redactedActivityIds = emptySet(),
                suppressedOperationIds = emptySet(),
                invalidActivities = emptySet(),
                importDecisions = emptyMap(),
                importDecisionHashes = emptyMap(),
                importConflicts = emptySet(),
            ),
        )
        val snapshot = ContentDecisionSnapshot(
            scope = SyncScope("c", "epoch", "dev-a"),
            edition = edition,
            editionLocalId = 10L,
            item = item1,
            itemLocalId = ch1.id,
            state = state,
            context = mapOf("dev-a" to 1L, "dev-b" to 1L),
            operationOrigins = origins,
        )
        val choices = listOf(ch1, ch2, ch3, ch4)

        countResolvableByOrigin(snapshot, choices, preferLocal = true) shouldBe 2
        countResolvableByOrigin(snapshot, choices, preferLocal = false) shouldBe 2

        val sameDeviceImportOnlySnapshot = snapshot.copy(
            state = state.copy(
                registers = mapOf(
                    FieldRef(Field.BOOKMARK, edition.id, item4.id) to registers.getValue(
                        FieldRef(Field.BOOKMARK, edition.id, item4.id),
                    ),
                ),
            ),
        )
        countResolvableByOrigin(sameDeviceImportOnlySnapshot, choices, preferLocal = true) shouldBe 0
        countResolvableByOrigin(sameDeviceImportOnlySnapshot, choices, preferLocal = false) shouldBe 0
    }

    @Test
    fun `switchScope returns to scope picker only when multiple conflicted scopes exist`() {
        val controls = controls { true }
        val ch1 = ContentDecisionChoice(11L, "Chapter 1", "/ch-1")
        val ch2 = ContentDecisionChoice(12L, "Chapter 2", "/ch-2")
        val singleDecision = mockk<ContentDecision>(relaxed = true)
        controls.resolve("Title", 1, "/title", listOf(ch1, ch2))
        controls.conflictedScopes = listOf(ConflictedScopeOption(ch1, 1, listOf(Field.BOOKMARK)))
        controls.decision = singleDecision
        controls.switchScope()
        controls.decision shouldBe singleDecision
        verify(exactly = 0) { singleDecision.close() }

        val multiScopes = listOf(
            ConflictedScopeOption(ch1, 1, listOf(Field.BOOKMARK)),
            ConflictedScopeOption(ch2, 1, listOf(Field.BOOKMARK)),
        )
        controls.conflictedScopes = multiScopes
        controls.selectedItem = ch1.id
        controls.selectedField = FieldRef(Field.BOOKMARK, "ed", "it1")
        controls.selectedValue = Value.BooleanValue(true)
        controls.switchScope()

        controls.decision shouldBe null
        controls.mode shouldBe ContentDecisionControls.Mode.RESOLVE
        controls.conflictedScopes shouldBe multiScopes
        controls.selectedItem shouldBe ch1.id
        controls.selectedField shouldBe null
        controls.selectedValue shouldBe null
        verify(exactly = 1) { singleDecision.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `probe failure surfaces error state instead of spinning forever and retry recovers`() = runTest {
        var attempts = 0
        ContentSessions.provider = ContentSyncProvider { _, _, _ ->
            attempts++
            error("temporary probe failure")
        }
        val controls = ContentDecisionControls(
            mockk(relaxed = true),
            this,
            Stack.MANGA,
            1,
        ) { true }
        controls.resolve("Title", 1, "/title", emptyList())
        runCurrent()
        controls.probingConflicts shouldBe false
        controls.probeError shouldBe AYMR.strings.sync_content_probe_failed
        attempts shouldBe 1

        controls.retryProbe()
        runCurrent()
        attempts shouldBe 2
        controls.probingConflicts shouldBe false
        controls.probeError shouldBe AYMR.strings.sync_content_probe_failed
        controls.dispose()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `resolve in private mode allows organization conflicts while hiding progress conflicts`() = runTest {
        val context = mockk<Context>()
        mockUnavailable(context)
        val edition = EditionKey("c", Stack.MANGA, 1L, "/title")
        val item = ItemKey(edition.id, "/ch-1")
        val ch1 = ContentDecisionChoice(42L, "Chapter 1", "/ch-1")
        val stateWithOrgAndProgress = SyncState(
            registers = mapOf(
                FieldRef(Field.FAVORITE, edition.id) to RegisterState<Value>(
                    candidates = listOf(
                        Candidate(Value.BooleanValue(true), setOf("op-a")),
                        Candidate(Value.BooleanValue(false), setOf("op-b")),
                    ),
                    conflictId = "c-fav",
                ),
                FieldRef(Field.COMPLETION, edition.id, item.id) to RegisterState<Value>(
                    candidates = listOf(
                        Candidate(Value.BooleanValue(true), setOf("op-c")),
                        Candidate(Value.BooleanValue(false), setOf("op-d")),
                    ),
                    conflictId = "c-comp",
                ),
            ),
            editionCycles = emptyMap(),
            itemCycles = emptyMap(),
            blockedEditions = setOf(edition.id),
            editionAliases = emptyMap(),
            itemAliases = emptyMap(),
            appliedOperationIds = emptySet(),
            pendingOperationIds = emptySet(),
            rejected = emptyMap(),
            organization = OrganizationState(
                registers = emptyMap(),
                aliases = emptyMap(),
                categoryConflicts = emptyMap(),
                seasonCycles = emptySet(),
                pendingCategoryIds = emptySet(),
                pendingSeasonParents = emptySet(),
            ),
            history = HistoryState(
                eligibleActivities = emptyMap(),
                barriers = emptyMap(),
                redactedOperationIds = emptySet(),
                redactedActivityIds = emptySet(),
                suppressedOperationIds = emptySet(),
                invalidActivities = emptySet(),
                importDecisions = emptyMap(),
                importDecisionHashes = emptyMap(),
                importConflicts = emptySet(),
            ),
        )
        val snapshot = ContentDecisionSnapshot(
            scope = SyncScope("c", "epoch", "dev-a"),
            edition = edition,
            editionLocalId = 1L,
            item = null,
            itemLocalId = null,
            state = stateWithOrgAndProgress,
            context = mapOf("dev-a" to 1L, "dev-b" to 1L),
        )
        val fakeDecision = mockk<ContentDecision>(relaxed = true) {
            every { preview } returns snapshot
            every { isCurrent } returns true
        }
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        val controls = ContentDecisionControls(
            context = context,
            scope = this,
            stack = Stack.MANGA,
            editionId = 1,
            privateNow = { true },
            openDecision = { _, _, _, _, _ -> fakeDecision },
        ) { true }
        try {
            controls.resolve("Title", 1, "/title", listOf(ch1))
            runCurrent()
            controls.mode shouldBe ContentDecisionControls.Mode.RESOLVE
            controls.probingConflicts shouldBe false
            controls.probeError shouldBe null
            controls.hasHiddenProgressConflicts shouldBe true
            controls.allowedResolveFields shouldBe ORGANIZATION_CONFLICT_FIELDS
            controls.conflictedScopes shouldBe listOf(
                ConflictedScopeOption(item = null, conflictCount = 1, fields = listOf(Field.FAVORITE)),
            )
            controls.decision shouldBe fakeDecision

            controls.selectedItem = ch1.id
            controls.open()
            runCurrent()
            controls.mode shouldBe null
            verify(exactly = 1) {
                context.stringResource(AYMR.strings.sync_content_progress_conflict_incognito_notice)
            }
            verify(exactly = 1) { context.toast("Unavailable", any(), any()) }
        } finally {
            controls.dispose()
            unmockUnavailable()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `resolveAllByOrigin in private mode resolves only organization conflicts and hides remaining item conflicts`() =
        runTest {
            val context = mockk<Context>()
            mockUnavailable(context)
            val edition = EditionKey("c", Stack.MANGA, 1L, "/title")
            val item = ItemKey(edition.id, "/ch-1")
            val ch1 = ContentDecisionChoice(42L, "Chapter 1", "/ch-1")
            val favoriteField = FieldRef(Field.FAVORITE, edition.id)
            val completionField = FieldRef(Field.COMPLETION, edition.id, item.id)
            val progressOnlyState = SyncState(
                registers = mapOf(
                    favoriteField to RegisterState<Value>(
                        candidates = listOf(Candidate(Value.BooleanValue(true), setOf("op-res"))),
                        conflictId = null,
                    ),
                    completionField to RegisterState<Value>(
                        candidates = listOf(
                            Candidate(Value.BooleanValue(true), setOf("op-local-item")),
                            Candidate(Value.BooleanValue(false), setOf("op-remote-item")),
                        ),
                        conflictId = "c-comp",
                    ),
                ),
                editionCycles = emptyMap(),
                itemCycles = emptyMap(),
                blockedEditions = setOf(edition.id),
                editionAliases = emptyMap(),
                itemAliases = emptyMap(),
                appliedOperationIds = emptySet(),
                pendingOperationIds = emptySet(),
                rejected = emptyMap(),
                organization = OrganizationState(
                    registers = emptyMap(),
                    aliases = emptyMap(),
                    categoryConflicts = emptyMap(),
                    seasonCycles = emptySet(),
                    pendingCategoryIds = emptySet(),
                    pendingSeasonParents = emptySet(),
                ),
                history = HistoryState(
                    eligibleActivities = emptyMap(),
                    barriers = emptyMap(),
                    redactedOperationIds = emptySet(),
                    redactedActivityIds = emptySet(),
                    suppressedOperationIds = emptySet(),
                    invalidActivities = emptySet(),
                    importDecisions = emptyMap(),
                    importDecisionHashes = emptyMap(),
                    importConflicts = emptySet(),
                ),
            )
            val initialState = progressOnlyState.copy(
                registers = progressOnlyState.registers + (
                    favoriteField to RegisterState<Value>(
                        candidates = listOf(
                            Candidate(Value.BooleanValue(true), setOf("op-local-fav")),
                            Candidate(Value.BooleanValue(false), setOf("op-remote-fav")),
                        ),
                        conflictId = "c-fav",
                    )
                    ),
            )
            val snapshot = ContentDecisionSnapshot(
                scope = SyncScope("c", "epoch", "dev-a"),
                edition = edition,
                editionLocalId = 1L,
                item = null,
                itemLocalId = null,
                state = initialState,
                context = mapOf("dev-a" to 1L, "dev-b" to 1L),
                operationOrigins = mapOf(
                    "op-local-fav" to ConflictOperationOrigin("dev-a", Origin.LOCAL_PUBLIC),
                    "op-remote-fav" to ConflictOperationOrigin("dev-b", Origin.LOCAL_PUBLIC),
                    "op-local-item" to ConflictOperationOrigin("dev-a", Origin.LOCAL_PUBLIC),
                    "op-remote-item" to ConflictOperationOrigin("dev-b", Origin.LOCAL_PUBLIC),
                ),
            )

            collectResolvableByOrigin(
                snapshot = snapshot,
                choices = listOf(ch1),
                preferLocal = true,
                allowedFields = ORGANIZATION_CONFLICT_FIELDS,
                privateMode = true,
            ) shouldBe listOf(favoriteField to Value.BooleanValue(true))

            val batchArgs = mutableListOf<List<Pair<FieldRef, Value>>>()
            val fakeDecision = mockk<ContentDecision>(relaxed = true) {
                every { preview } returns snapshot
                every { isCurrent } returns true
                coEvery { resolveBatch(any()) } coAnswers {
                    batchArgs += firstArg<List<Pair<FieldRef, Value>>>()
                    progressOnlyState
                }
            }
            var openCalls = 0
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            val controls = ContentDecisionControls(
                context = context,
                scope = this,
                stack = Stack.MANGA,
                editionId = 1,
                privateNow = { true },
                openDecision = { _, _, _, _, _ ->
                    openCalls++
                    fakeDecision
                },
            ) { true }
            try {
                controls.resolve("Title", 1, "/title", listOf(ch1))
                runCurrent()
                openCalls shouldBe 1

                controls.resolveAllByOrigin(preferLocal = true)
                runCurrent()

                // Only FAVORITE resolved in batch; remaining item conflict filtered out and dialog dismissed.
                batchArgs shouldBe listOf(listOf(favoriteField to Value.BooleanValue(true)))
                openCalls shouldBe 1
                controls.mode shouldBe null
                controls.decision shouldBe null
            } finally {
                controls.dispose()
                unmockUnavailable()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a closed picker cannot attach its delayed preview to a later dialog`() {
        runTest {
            val target = CompletableDeferred<ContentSyncTarget?>()
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> target.await() }
            val controls = ContentDecisionControls(mockk(), this, Stack.MANGA, 1) { true }
            controls.resolve("Title", 1, "/title", listOf(ContentDecisionChoice(42, "Item", "/item")))
            controls.open()
            runCurrent()
            controls.dismiss()
            target.complete(ContentSyncTarget(mockk<SyncPersistence>(), EditionKey("c", Stack.MANGA, 1, "/title")))
            runCurrent()

            controls.decision shouldBe null
            controls.reset("Title", 1, "/title", listOf(ContentDecisionChoice(42, "Item", "/item")))
            controls.mode shouldBe ContentDecisionControls.Mode.RESET
            controls.decision shouldBe null
        }
    }

    @Test
    fun `temporary preparation closes the picker but permits a new intent with the same authority`() = runTest {
        val provider = ContentSessions.provider
        var current = true
        val controls = ContentDecisionControls(mockk<Context>(), this, Stack.MANGA, 1) { current }
        try {
            controls.resolve("Title", 1, "/title", listOf(ContentDecisionChoice(42, "Item", "/item")))
            controls.selectedItem = 42
            current = false
            controls.invalidateIfNeeded()
            controls.mode shouldBe null
            controls.selectedItem shouldBe null
            current = true
            controls.reset("Title", 1, "/title", listOf(ContentDecisionChoice(42, "Item", "/item")))
            controls.invalidateIfNeeded()
            controls.mode shouldBe ContentDecisionControls.Mode.RESET
            controls.selectedItem shouldBe null
            controls.decision shouldBe null
        } finally {
            controls.dispose()
            ContentSessions.provider = provider
        }
    }

    @Test
    fun `initial unreadiness cannot poison a later decision after the same view becomes ready`() = runTest {
        val provider = ContentSessions.provider
        var ready = false
        val controls = ContentDecisionControls(mockk<Context>(), this, Stack.MANGA, 11) { ready }
        try {
            controls.invalidateIfNeeded()
            controls.resolve("Title", 1, "/title", emptyList())
            controls.invalidateIfNeeded()
            controls.mode shouldBe null
            ready = true
            controls.resolve("Title", 1, "/title", listOf(ContentDecisionChoice(42, "Item", "/item")))
            controls.invalidateIfNeeded()
            controls.mode shouldBe ContentDecisionControls.Mode.RESOLVE
            controls.title shouldBe "Title"
            controls.items shouldBe listOf(ContentDecisionChoice(42, "Item", "/item"))
        } finally {
            controls.dispose()
            ContentSessions.provider = provider
        }
    }

    @Test
    fun `privacy transition remains invalid after temporary unreadiness has recovered`() = runTest {
        val provider = ContentSessions.provider
        var current = true
        val controls = ContentDecisionControls(mockk<Context>(), this, Stack.ANIME, 1) { current }
        try {
            controls.resolve("Title", 1, "/title", emptyList())
            ContentPrivacyBoundary.change {
                current = false
                controls.invalidateIfNeeded()
                controls.mode shouldBe null
            }
            current = true
            controls.resolve("Title", 1, "/title", emptyList())
            controls.invalidateIfNeeded()
            controls.mode shouldBe null
        } finally {
            controls.dispose()
            ContentSessions.provider = provider
        }
    }

    @Test
    fun `controls created during an ongoing privacy transition cannot begin a usable picker`() = runTest {
        val provider = ContentSessions.provider
        var controls: ContentDecisionControls? = null
        try {
            ContentPrivacyBoundary.change {
                val captured = ContentDecisionControls(mockk<Context>(), this, Stack.MANGA, 1) { true }
                controls = captured
                captured.resolve("Title", 1, "/title", emptyList())
                captured.invalidateIfNeeded()
                captured.mode shouldBe null
            }
            val captured = requireNotNull(controls)
            captured.resolve("Title", 1, "/title", emptyList())
            captured.invalidateIfNeeded()
            captured.mode shouldBe null
        } finally {
            controls?.dispose()
            ContentSessions.provider = provider
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `confirming while unavailable closes a private preview without poisoning a fresh picker`() = runTest {
        val provider = ContentSessions.provider
        val context = mockk<Context>()
        var ready = true
        var committed = 0
        val controls = ContentDecisionControls(context, this, Stack.MANGA, 1) { ready }
        try {
            mockUnavailable(context)
            controls.reset("Title", 1, "/title", emptyList())
            val previous = PrivateResetDecision({ ready }) { committed++ }
            controls.privateDecision = previous
            ready = false
            controls.confirm()
            ready = true
            controls.mode shouldBe null
            controls.privateDecision shouldBe null
            previous.isCurrent shouldBe false
            controls.confirm()
            runCurrent()
            committed shouldBe 0
            controls.reset("Title", 1, "/title", emptyList())
            controls.invalidateIfNeeded()
            controls.mode shouldBe ContentDecisionControls.Mode.RESET
            controls.privateDecision = PrivateResetDecision({ ready }) { committed++ }
            controls.confirm()
            runCurrent()
            committed shouldBe 1
        } finally {
            controls.dispose()
            ContentSessions.provider = provider
            unmockUnavailable()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `confirming while unavailable closes the public preview before readiness returns`() = runTest {
        val provider = ContentSessions.provider
        val context = mockk<Context>()
        var ready = true
        val controls = ContentDecisionControls(context, this, Stack.MANGA, 1) { ready }
        val captured = mockk<ContentDecision>(relaxed = true)
        try {
            mockUnavailable(context)
            controls.reset("Title", 1, "/title", emptyList())
            controls.decision = captured
            ready = false
            controls.confirm()
            ready = true
            controls.mode shouldBe null
            controls.decision shouldBe null
            controls.confirm()
            runCurrent()
            verify(exactly = 1) { captured.close() }
            coVerify(exactly = 0) { captured.reset() }
            controls.resolve("Title", 1, "/title", emptyList())
            controls.invalidateIfNeeded()
            controls.mode shouldBe ContentDecisionControls.Mode.RESOLVE
        } finally {
            controls.dispose()
            ContentSessions.provider = provider
            unmockUnavailable()
        }
    }

    @Test
    fun `a duplicate busy confirmation does not discard its active preview`() = runTest {
        val provider = ContentSessions.provider
        val context = mockk<Context>()
        val controls = ContentDecisionControls(context, this, Stack.MANGA, 1) { true }
        val captured = mockk<ContentDecision>(relaxed = true)
        try {
            mockUnavailable(context)
            controls.reset("Title", 1, "/title", emptyList())
            controls.decision = captured
            controls.busy = true
            controls.confirm()
            controls.mode shouldBe ContentDecisionControls.Mode.RESET
            controls.decision shouldBe captured
            verify(exactly = 0) { captured.close() }
        } finally {
            controls.dispose()
            ContentSessions.provider = provider
            unmockUnavailable()
        }
    }

    @Test
    fun `dismiss clears selected target before a different intent`() {
        val controls = controls { true }
        controls.resolve("Title", 1, "/title", listOf(ContentDecisionChoice(42, "Item", "/item")))
        controls.selectedItem = 42
        controls.dismiss()
        controls.reset("Title", 1, "/title", listOf(ContentDecisionChoice(42, "Item", "/item")))

        controls.mode shouldBe ContentDecisionControls.Mode.RESET
        controls.selectedItem shouldBe null
    }

    @Test
    fun `disposed view cannot reopen a decision`() = runTest {
        val provider = ContentSessions.provider
        var ready = true
        val controls = ContentDecisionControls(mockk<Context>(), this, Stack.MANGA, 1) { ready }
        try {
            controls.resolve("Title", 1, "/title", listOf(ContentDecisionChoice(42, "Item", "/item")))
            controls.dispose()
            ready = false
            controls.invalidateIfNeeded()
            ready = true
            controls.reset("Title", 1, "/title", listOf(ContentDecisionChoice(42, "Item", "/item")))
            controls.invalidateIfNeeded()
            controls.mode shouldBe null
        } finally {
            controls.dispose()
            ContentSessions.provider = provider
        }
    }

    private fun controls(current: () -> Boolean) = ContentDecisionControls(
        context = mockk<Context>(),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        stack = Stack.MANGA,
        editionId = 1,
        current = current,
    )

    private fun mockUnavailable(context: Context) {
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt", "eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
        every { context.stringResource(any()) } returns "Unavailable"
        every { context.toast(any<String>(), any(), any()) } returns mockk<Toast>()
    }

    private fun unmockUnavailable() {
        unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt", "eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
    }
}
