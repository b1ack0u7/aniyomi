package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.ConflictOperationOrigin
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.OrganizationConflictPreview
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryDialog
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryScreenModel
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryScreenState
import eu.kanade.tachiyomi.ui.category.manga.MangaCategoryDialog
import eu.kanade.tachiyomi.ui.category.manga.MangaCategoryScreenModel
import eu.kanade.tachiyomi.ui.category.manga.MangaCategoryScreenState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.service.LibraryPreferences

class CategoryConflictAutoAdvanceTest {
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

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `resolving one category conflict auto-advances to the remaining conflict on a fresh session`(
        stack: Stack,
    ) = runTest {
        val categories = listOf(Category(1, "Action", 0, 0, false), Category(2, "Drama", 1, 0, false))
        val rows = MutableStateFlow(categories)
        val privacy = MutableStateFlow(false)
        val repository = mockk<SyncPersistence>()
        val replica = SimulatedReplica("collection", stack, "epoch", "device")
        val peer = SimulatedReplica("collection", stack, "epoch", "peer")
        val scope = SyncScope("collection", "epoch", "device")

        val catA = replica.author(CreateCategory("a", "Action"))
        val catB = replica.author(CreateCategory("b", "Drama"))
        peer.receive(catA)
        peer.receive(catB)

        // Two conflicts: name of 'a' and name of 'b'
        val basisA = setOf(catA.operation.operationId)
        replica.author(EditCategory("a", "Action Local"), basisA)
        replica.receive(peer.author(EditCategory("a", "Action Remote"), basisA))

        val basisB = setOf(catB.operation.operationId)
        replica.author(EditCategory("b", "Drama Local"), basisB)
        replica.receive(peer.author(EditCategory("b", "Drama Remote"), basisB))

        val bindings = mapOf("a" to 1L, "b" to 2L)
        every { repository.scope } returns scope
        every { repository.organizationStack } returns stack
        coEvery { repository.state() } answers { replica.state }
        coEvery { repository.categoryBindings() } returns bindings
        coEvery { repository.previewOrganizationConflict(any(), any()) } answers {
            val field = firstArg<FieldRef>()
            val register = requireNotNull(replica.state.organization.registers[field])
            OrganizationConflictPreview(
                scope = scope,
                field = field,
                candidates = register.candidates.map { it.value },
                conflictId = requireNotNull(register.conflictId),
                basis = register.provenance,
                bindings = bindings,
                state = replica.state,
                context = replica.context(),
            )
        }
        coEvery { repository.resolveOrganizationConflict(any(), any(), any()) } answers {
            val command = secondArg<SyncCommand>()
            val context = replica.context()
            val sequence = (context[scope.deviceId] ?: 0L) + 1L
            val stored = StoredOperation.create(
                Operation(
                    collectionId = scope.collectionId,
                    stack = stack,
                    dataEpoch = scope.dataEpoch,
                    deviceId = scope.deviceId,
                    sequence = sequence,
                    operationId = command.operationId,
                    payload = command.payload,
                    context = context,
                    basis = command.basis,
                    origin = Origin.LOCAL_PUBLIC,
                ),
            )
            replica.receive(stored)
            val payload = command.payload as ResolveConflict
            val chosenName = (payload.choice as? aniyomi.domain.sync.causal.Value.TextValue)?.value
            val catId = payload.field.categoryId?.let { bindings[it] }
            if (chosenName != null && catId != null) {
                rows.value = rows.value.map { if (it.id == catId) it.copy(name = chosenName) else it }
            }
            stored
        }

        val base = mockk<BasePreferences>()
        val prefs = mockk<LibraryPreferences>(relaxed = true)
        every { base.incognitoMode().get() } answers { privacy.value }
        every { base.incognitoMode().changes() } returns privacy
        every { prefs.hideHiddenCategoriesSettings().get() } returns false

        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
        }

        val blocked = mutableListOf<String>()
        if (stack == Stack.MANGA) {
            val all = mockk<GetMangaCategories>()
            every { all.subscribe() } returns rows
            coEvery { all.await() } answers { rows.value }
            val model = MangaCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all, getVisibleCategories = mockk(), createCategoryWithName = mockk(),
                hideCategory = mockk(), deleteCategory = mockk(), reorderCategory = mockk(), renameCategory = mockk(),
                libraryPreferences = prefs,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ privacy.value }),
                onBlocked = { blocked += "blocked" },
            )
            try {
                runCurrent()
                val initial = model.state.value as MangaCategoryScreenState.Success
                initial.conflictCount shouldBe 2

                model.showConflicts(initial.observationId)
                val conflictsDialog =
                    (model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.Conflicts
                model.previewConflict(conflictsDialog, conflictsDialog.fields.first().first)
                runCurrent()

                val previewDialog = (model.state.value as MangaCategoryScreenState.Success)
                    .dialog as MangaCategoryDialog.ConflictPreview
                model.confirmConflict(previewDialog, previewDialog.preview.candidates.first())
                runCurrent()

                val afterFirst = model.state.value as MangaCategoryScreenState.Success
                blocked shouldBe emptyList()
                afterFirst.conflictCount shouldBe 1
                val secondPreview = afterFirst.dialog as MangaCategoryDialog.ConflictPreview
                secondPreview.resolvedCount shouldBe 1
                secondPreview.remainingCount shouldBe 1

                model.confirmConflict(secondPreview, secondPreview.preview.candidates.first())
                runCurrent()

                val afterSecond = model.state.value as MangaCategoryScreenState.Success
                afterSecond.conflictCount shouldBe 0
                afterSecond.dialog shouldBe null
            } finally {
                model.onDispose()
            }
        } else {
            val all = mockk<GetAnimeCategories>()
            every { all.subscribe() } returns rows
            coEvery { all.await() } answers { rows.value }
            val model = AnimeCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all, getVisibleCategories = mockk(), createCategoryWithName = mockk(),
                hideCategory = mockk(), deleteCategory = mockk(), reorderCategory = mockk(), renameCategory = mockk(),
                libraryPreferences = prefs,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ privacy.value }),
                onBlocked = { blocked += "blocked" },
            )
            try {
                runCurrent()
                val initial = model.state.value as AnimeCategoryScreenState.Success
                initial.conflictCount shouldBe 2

                model.showConflicts(initial.observationId)
                val conflictsDialog =
                    (model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.Conflicts
                model.previewConflict(conflictsDialog, conflictsDialog.fields.first().first)
                runCurrent()

                val previewDialog = (model.state.value as AnimeCategoryScreenState.Success)
                    .dialog as AnimeCategoryDialog.ConflictPreview
                model.confirmConflict(previewDialog, previewDialog.preview.candidates.first())
                runCurrent()

                val afterFirst = model.state.value as AnimeCategoryScreenState.Success
                blocked shouldBe emptyList()
                afterFirst.conflictCount shouldBe 1
                val secondPreview = afterFirst.dialog as AnimeCategoryDialog.ConflictPreview
                secondPreview.resolvedCount shouldBe 1
                secondPreview.remainingCount shouldBe 1

                model.confirmConflict(secondPreview, secondPreview.preview.candidates.first())
                runCurrent()

                val afterSecond = model.state.value as AnimeCategoryScreenState.Success
                afterSecond.conflictCount shouldBe 0
                afterSecond.dialog shouldBe null
            } finally {
                model.onDispose()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `resolving one membership conflict on a category with multiple conflicts auto-advances without blocking`(
        stack: Stack,
    ) = runTest {
        val categories = listOf(Category(1, "Comedia", 0, 0, false))
        val rows = MutableStateFlow(categories)
        val privacy = MutableStateFlow(false)
        val repository = mockk<SyncPersistence>()
        val replica = SimulatedReplica("collection", stack, "epoch", "device")
        val peer = SimulatedReplica("collection", stack, "epoch", "peer")
        val scope = SyncScope("collection", "epoch", "device")

        val cat = replica.author(CreateCategory("cat-comedia", "Comedia"))
        peer.receive(cat)
        val ed1 = EditionKey("collection", stack, 1L, "/title-1")
        val ed2 = EditionKey("collection", stack, 1L, "/title-2")
        val decl1 = replica.author(DeclareEdition(ed1, "Title 1", "Source"))
        val decl2 = replica.author(DeclareEdition(ed2, "Title 2", "Source"))
        peer.receive(decl1)
        peer.receive(decl2)

        val field1 = FieldRef(Field.MEMBERSHIP, editionId = ed1.id, categoryId = "cat-comedia")
        val field2 = FieldRef(Field.MEMBERSHIP, editionId = ed2.id, categoryId = "cat-comedia")
        val localImport = identityHash("imp-local", stack.name)
        val peerImport = identityHash("imp-peer", stack.name)
        replica.author(
            ImportDecision(localImport, "m-1", emptySet(), field1, Value.BooleanValue(true)),
            origin = Origin.IMPORT,
        )
        replica.receive(
            peer.author(
                ImportDecision(peerImport, "m-1", emptySet(), field1, Value.BooleanValue(false)),
                origin = Origin.IMPORT,
            ),
        )
        replica.author(
            ImportDecision(localImport, "m-2", emptySet(), field2, Value.BooleanValue(true)),
            origin = Origin.IMPORT,
        )
        replica.receive(
            peer.author(
                ImportDecision(peerImport, "m-2", emptySet(), field2, Value.BooleanValue(false)),
                origin = Origin.IMPORT,
            ),
        )

        val bindings = mapOf("cat-comedia" to 1L)
        every { repository.scope } returns scope
        every { repository.organizationStack } returns stack
        coEvery { repository.state() } answers { replica.state }
        coEvery { repository.categoryBindings() } returns bindings
        coEvery { repository.previewOrganizationConflict(any(), any()) } answers {
            val field = firstArg<FieldRef>()
            val register = requireNotNull(replica.state.organization.registers[field])
            OrganizationConflictPreview(
                scope = scope,
                field = field,
                candidates = register.candidates.map { it.value },
                conflictId = requireNotNull(register.conflictId),
                basis = register.provenance,
                bindings = bindings,
                state = replica.state,
                context = replica.context(),
                operationOrigins = replica.operations.associate {
                    it.operation.operationId to ConflictOperationOrigin(it.operation.deviceId, it.operation.origin)
                },
            )
        }
        coEvery { repository.resolveOrganizationConflict(any(), any(), any()) } answers {
            val command = secondArg<SyncCommand>()
            val context = replica.context()
            val sequence = (context[scope.deviceId] ?: 0L) + 1L
            val stored = StoredOperation.create(
                Operation(
                    collectionId = scope.collectionId,
                    stack = stack,
                    dataEpoch = scope.dataEpoch,
                    deviceId = scope.deviceId,
                    sequence = sequence,
                    operationId = command.operationId,
                    payload = command.payload,
                    context = context,
                    basis = command.basis,
                    origin = Origin.LOCAL_PUBLIC,
                ),
            )
            replica.receive(stored)
            stored
        }
        val batchCommandCounts = mutableListOf<Int>()
        coEvery { repository.resolveOrganizationConflictBatch(any(), any(), any()) } answers {
            val commands = secondArg<List<SyncCommand>>()
            batchCommandCounts += commands.size
            commands.map { command ->
                val context = replica.context()
                val sequence = (context[scope.deviceId] ?: 0L) + 1L
                val stored = StoredOperation.create(
                    Operation(
                        collectionId = scope.collectionId,
                        stack = stack,
                        dataEpoch = scope.dataEpoch,
                        deviceId = scope.deviceId,
                        sequence = sequence,
                        operationId = command.operationId,
                        payload = command.payload,
                        context = context,
                        basis = command.basis,
                        origin = Origin.LOCAL_PUBLIC,
                    ),
                )
                replica.receive(stored)
                stored
            }
        }

        val base = mockk<BasePreferences>()
        val prefs = mockk<LibraryPreferences>(relaxed = true)
        every { base.incognitoMode().get() } answers { privacy.value }
        every { base.incognitoMode().changes() } returns privacy
        every { prefs.hideHiddenCategoriesSettings().get() } returns false

        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
        }

        val blocked = mutableListOf<String>()
        if (stack == Stack.MANGA) {
            val all = mockk<GetMangaCategories>()
            every { all.subscribe() } returns rows
            coEvery { all.await() } answers { rows.value }
            val model = MangaCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all,
                getVisibleCategories = mockk(),
                createCategoryWithName = mockk(),
                hideCategory = mockk(),
                deleteCategory = mockk(),
                reorderCategory = mockk(),
                renameCategory = mockk(),
                libraryPreferences = prefs,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ privacy.value }),
                onBlocked = { blocked += "blocked" },
            )
            try {
                runCurrent()
                val initial = model.state.value as MangaCategoryScreenState.Success
                initial.conflictCount shouldBe 2

                model.showConflicts(initial.observationId)
                val conflictsDialog =
                    (model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.Conflicts
                model.previewConflict(conflictsDialog, conflictsDialog.fields.first().first)
                runCurrent()

                val firstPreview = (model.state.value as MangaCategoryScreenState.Success)
                    .dialog as MangaCategoryDialog.ConflictPreview
                model.confirmConflict(firstPreview, firstPreview.preview.candidates.first())
                runCurrent()

                val afterFirst = model.state.value as MangaCategoryScreenState.Success
                blocked shouldBe emptyList()
                afterFirst.conflictCount shouldBe 1
                val secondPreview = afterFirst.dialog as MangaCategoryDialog.ConflictPreview
                secondPreview.resolvedCount shouldBe 1
                secondPreview.remainingCount shouldBe 1
            } finally {
                model.onDispose()
            }
        } else {
            val all = mockk<GetAnimeCategories>()
            every { all.subscribe() } returns rows
            coEvery { all.await() } answers { rows.value }
            val model = AnimeCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all,
                getVisibleCategories = mockk(),
                createCategoryWithName = mockk(),
                hideCategory = mockk(),
                deleteCategory = mockk(),
                reorderCategory = mockk(),
                renameCategory = mockk(),
                libraryPreferences = prefs,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ privacy.value }),
                onBlocked = { blocked += "blocked" },
            )
            try {
                runCurrent()
                val initial = model.state.value as AnimeCategoryScreenState.Success
                initial.conflictCount shouldBe 2

                model.showConflicts(initial.observationId)
                val conflictsDialog =
                    (model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.Conflicts
                model.previewConflict(conflictsDialog, conflictsDialog.fields.first().first)
                runCurrent()

                val firstPreview = (model.state.value as AnimeCategoryScreenState.Success)
                    .dialog as AnimeCategoryDialog.ConflictPreview
                model.confirmConflict(firstPreview, firstPreview.preview.candidates.first())
                runCurrent()

                val afterFirst = model.state.value as AnimeCategoryScreenState.Success
                blocked shouldBe emptyList()
                afterFirst.conflictCount shouldBe 1
                val secondPreview = afterFirst.dialog as AnimeCategoryDialog.ConflictPreview
                secondPreview.resolvedCount shouldBe 1
                secondPreview.remainingCount shouldBe 1
            } finally {
                model.onDispose()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `transient category observation mismatch retries without dismissing the conflict wizard`(stack: Stack) =
        runTest {
            val categories = listOf(Category(1, "Action", 0, 0, false), Category(2, "Drama", 1, 0, false))
            val rows = MutableStateFlow(categories)
            val privacy = MutableStateFlow(false)
            val repository = mockk<SyncPersistence>()
            val replica = SimulatedReplica("collection", stack, "epoch", "device")
            val peer = SimulatedReplica("collection", stack, "epoch", "peer")
            val scope = SyncScope("collection", "epoch", "device")

            val catA = replica.author(CreateCategory("a", "Action"))
            val catB = replica.author(CreateCategory("b", "Drama"))
            peer.receive(catA)
            peer.receive(catB)

            val basisA = setOf(catA.operation.operationId)
            replica.author(EditCategory("a", "Action Local"), basisA)
            replica.receive(peer.author(EditCategory("a", "Action Remote"), basisA))

            val basisB = setOf(catB.operation.operationId)
            replica.author(EditCategory("b", "Drama Local"), basisB)
            replica.receive(peer.author(EditCategory("b", "Drama Remote"), basisB))

            val bindings = mapOf("a" to 1L, "b" to 2L)
            every { repository.scope } returns scope
            every { repository.organizationStack } returns stack
            coEvery { repository.state() } answers { replica.state }
            coEvery { repository.categoryBindings() } returns bindings
            coEvery { repository.previewOrganizationConflict(any(), any()) } answers {
                val field = firstArg<FieldRef>()
                val register = requireNotNull(replica.state.organization.registers[field])
                OrganizationConflictPreview(
                    scope = scope,
                    field = field,
                    candidates = register.candidates.map { it.value },
                    conflictId = requireNotNull(register.conflictId),
                    basis = register.provenance,
                    bindings = bindings,
                    state = replica.state,
                    context = replica.context(),
                )
            }
            coEvery { repository.resolveOrganizationConflict(any(), any(), any()) } answers {
                val command = secondArg<SyncCommand>()
                val context = replica.context()
                val sequence = (context[scope.deviceId] ?: 0L) + 1L
                val stored = StoredOperation.create(
                    Operation(
                        collectionId = scope.collectionId,
                        stack = stack,
                        dataEpoch = scope.dataEpoch,
                        deviceId = scope.deviceId,
                        sequence = sequence,
                        operationId = command.operationId,
                        payload = command.payload,
                        context = context,
                        basis = command.basis,
                        origin = Origin.LOCAL_PUBLIC,
                    ),
                )
                replica.receive(stored)
                val payload = command.payload as ResolveConflict
                val chosenName = (payload.choice as? Value.TextValue)?.value
                val catId = payload.field.categoryId?.let { bindings[it] }
                if (chosenName != null && catId != null) {
                    rows.value = rows.value.map { if (it.id == catId) it.copy(name = chosenName) else it }
                }
                stored
            }

            val base = mockk<BasePreferences>()
            val prefs = mockk<LibraryPreferences>(relaxed = true)
            every { base.incognitoMode().get() } answers { privacy.value }
            every { base.incognitoMode().changes() } returns privacy
            every { prefs.hideHiddenCategoriesSettings().get() } returns false

            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
            }

            // Simulate one stale await() response right after resolveConflict before catching up.
            var awaitCalls = 0
            val staleRows = categories
            if (stack == Stack.MANGA) {
                val all = mockk<GetMangaCategories>()
                every { all.subscribe() } returns rows
                coEvery { all.await() } answers {
                    awaitCalls += 1
                    if (awaitCalls == 1) staleRows else rows.value
                }
                val model = MangaCategoryScreenModel(
                    observedReferences = { emptyMap() },
                    affectedReferences = { emptyList() },
                    refreshReferences = { true },
                    getAllCategories = all,
                    getVisibleCategories = mockk(),
                    createCategoryWithName = mockk(),
                    hideCategory = mockk(),
                    deleteCategory = mockk(),
                    reorderCategory = mockk(),
                    renameCategory = mockk(),
                    libraryPreferences = prefs,
                    basePreferences = base,
                    mutationGate = SecondaryRouteGate({ privacy.value }),
                )
                try {
                    runCurrent()
                    val initial = model.state.value as MangaCategoryScreenState.Success
                    model.showConflicts(initial.observationId)
                    val conflicts =
                        (model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.Conflicts
                    model.previewConflict(conflicts, conflicts.fields.first().first)
                    runCurrent()

                    val firstPreview = (model.state.value as MangaCategoryScreenState.Success)
                        .dialog as MangaCategoryDialog.ConflictPreview
                    model.confirmConflict(firstPreview, firstPreview.preview.candidates.first())
                    runCurrent()

                    awaitCalls shouldBe 2
                    val afterFirst = model.state.value as MangaCategoryScreenState.Success
                    val secondPreview = afterFirst.dialog as MangaCategoryDialog.ConflictPreview
                    secondPreview.resolvedCount shouldBe 1
                    secondPreview.remainingCount shouldBe 1
                } finally {
                    model.onDispose()
                }
            } else {
                val all = mockk<GetAnimeCategories>()
                every { all.subscribe() } returns rows
                coEvery { all.await() } answers {
                    awaitCalls += 1
                    if (awaitCalls == 1) staleRows else rows.value
                }
                val model = AnimeCategoryScreenModel(
                    observedReferences = { emptyMap() },
                    affectedReferences = { emptyList() },
                    refreshReferences = { true },
                    getAllCategories = all,
                    getVisibleCategories = mockk(),
                    createCategoryWithName = mockk(),
                    hideCategory = mockk(),
                    deleteCategory = mockk(),
                    reorderCategory = mockk(),
                    renameCategory = mockk(),
                    libraryPreferences = prefs,
                    basePreferences = base,
                    mutationGate = SecondaryRouteGate({ privacy.value }),
                )
                try {
                    runCurrent()
                    val initial = model.state.value as AnimeCategoryScreenState.Success
                    model.showConflicts(initial.observationId)
                    val conflicts =
                        (model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.Conflicts
                    model.previewConflict(conflicts, conflicts.fields.first().first)
                    runCurrent()

                    val firstPreview = (model.state.value as AnimeCategoryScreenState.Success)
                        .dialog as AnimeCategoryDialog.ConflictPreview
                    model.confirmConflict(firstPreview, firstPreview.preview.candidates.first())
                    runCurrent()

                    awaitCalls shouldBe 2
                    val afterFirst = model.state.value as AnimeCategoryScreenState.Success
                    val secondPreview = afterFirst.dialog as AnimeCategoryDialog.ConflictPreview
                    secondPreview.resolvedCount shouldBe 1
                    secondPreview.remainingCount shouldBe 1
                } finally {
                    model.onDispose()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `resolveAllConflictsByOrigin resolves cross-device import conflicts, skips ambiguous, and never no-ops`(
        stack: Stack,
    ) = runTest {
        val categories = listOf(Category(1, "Comedia", 0, 0, false))
        val rows = MutableStateFlow(categories)
        val privacy = MutableStateFlow(false)
        val repository = mockk<SyncPersistence>()
        val replica = SimulatedReplica("collection", stack, "epoch", "device")
        val peer = SimulatedReplica("collection", stack, "epoch", "peer")
        val scope = SyncScope("collection", "epoch", "device")

        val cat = replica.author(CreateCategory("cat-comedia", "Comedia"))
        peer.receive(cat)
        val edAmbig = EditionKey("collection", stack, 1L, "/ambig")
        val ed1 = EditionKey("collection", stack, 1L, "/title-1")
        val ed2 = EditionKey("collection", stack, 1L, "/title-2")
        listOf(edAmbig, ed1, ed2).forEach { ed ->
            peer.receive(replica.author(DeclareEdition(ed, ed.url, "Source")))
        }

        val ambigField = FieldRef(Field.MEMBERSHIP, editionId = edAmbig.id, categoryId = "cat-comedia")
        val field1 = FieldRef(Field.MEMBERSHIP, editionId = ed1.id, categoryId = "cat-comedia")
        val field2 = FieldRef(Field.MEMBERSHIP, editionId = ed2.id, categoryId = "cat-comedia")
        val localImport = identityHash("imp-local-bulk", stack.name)
        val peerImport = identityHash("imp-peer-bulk", stack.name)
        val peerImportA = identityHash("imp-peer-a", stack.name)
        val peerImportB = identityHash("imp-peer-b", stack.name)

        // Ambiguous conflict: two remote imports from the same peer device -> 0 local matches, 2 remote matches
        replica.receive(
            peer.author(
                ImportDecision(peerImportA, "ambig-a", emptySet(), ambigField, Value.BooleanValue(true)),
                origin = Origin.IMPORT,
            ),
        )
        replica.receive(
            peer.author(
                ImportDecision(peerImportB, "ambig-b", emptySet(), ambigField, Value.BooleanValue(false)),
                origin = Origin.IMPORT,
            ),
        )

        // Two clear cross-device import conflicts on the same category
        replica.author(
            ImportDecision(localImport, "m-1", emptySet(), field1, Value.BooleanValue(true)),
            origin = Origin.IMPORT,
        )
        replica.receive(
            peer.author(
                ImportDecision(peerImport, "m-1", emptySet(), field1, Value.BooleanValue(false)),
                origin = Origin.IMPORT,
            ),
        )
        replica.author(
            ImportDecision(localImport, "m-2", emptySet(), field2, Value.BooleanValue(true)),
            origin = Origin.IMPORT,
        )
        replica.receive(
            peer.author(
                ImportDecision(peerImport, "m-2", emptySet(), field2, Value.BooleanValue(false)),
                origin = Origin.IMPORT,
            ),
        )

        val bindings = mapOf("cat-comedia" to 1L)
        every { repository.scope } returns scope
        every { repository.organizationStack } returns stack
        coEvery { repository.state() } answers { replica.state }
        coEvery { repository.categoryBindings() } returns bindings
        coEvery { repository.previewOrganizationConflict(any(), any()) } answers {
            val field = firstArg<FieldRef>()
            val register = requireNotNull(replica.state.organization.registers[field])
            OrganizationConflictPreview(
                scope = scope,
                field = field,
                candidates = register.candidates.map { it.value },
                conflictId = requireNotNull(register.conflictId),
                basis = register.provenance,
                bindings = bindings,
                state = replica.state,
                context = replica.context(),
                operationOrigins = replica.operations.associate {
                    it.operation.operationId to ConflictOperationOrigin(it.operation.deviceId, it.operation.origin)
                },
            )
        }
        coEvery { repository.resolveOrganizationConflict(any(), any(), any()) } answers {
            val command = secondArg<SyncCommand>()
            val context = replica.context()
            val sequence = (context[scope.deviceId] ?: 0L) + 1L
            val stored = StoredOperation.create(
                Operation(
                    collectionId = scope.collectionId,
                    stack = stack,
                    dataEpoch = scope.dataEpoch,
                    deviceId = scope.deviceId,
                    sequence = sequence,
                    operationId = command.operationId,
                    payload = command.payload,
                    context = context,
                    basis = command.basis,
                    origin = Origin.LOCAL_PUBLIC,
                ),
            )
            replica.receive(stored)
            stored
        }
        val batchCommandCounts = mutableListOf<Int>()
        coEvery { repository.resolveOrganizationConflictBatch(any(), any(), any()) } answers {
            val commands = secondArg<List<SyncCommand>>()
            batchCommandCounts += commands.size
            commands.map { command ->
                val context = replica.context()
                val sequence = (context[scope.deviceId] ?: 0L) + 1L
                val stored = StoredOperation.create(
                    Operation(
                        collectionId = scope.collectionId,
                        stack = stack,
                        dataEpoch = scope.dataEpoch,
                        deviceId = scope.deviceId,
                        sequence = sequence,
                        operationId = command.operationId,
                        payload = command.payload,
                        context = context,
                        basis = command.basis,
                        origin = Origin.LOCAL_PUBLIC,
                    ),
                )
                replica.receive(stored)
                stored
            }
        }

        val base = mockk<BasePreferences>()
        val prefs = mockk<LibraryPreferences>(relaxed = true)
        every { base.incognitoMode().get() } answers { privacy.value }
        every { base.incognitoMode().changes() } returns privacy
        every { prefs.hideHiddenCategoriesSettings().get() } returns false

        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
        }

        val blocked = mutableListOf<String>()
        if (stack == Stack.MANGA) {
            val all = mockk<GetMangaCategories>()
            every { all.subscribe() } returns rows
            coEvery { all.await() } answers { rows.value }
            val model = MangaCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all,
                getVisibleCategories = mockk(),
                createCategoryWithName = mockk(),
                hideCategory = mockk(),
                deleteCategory = mockk(),
                reorderCategory = mockk(),
                renameCategory = mockk(),
                libraryPreferences = prefs,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ privacy.value }),
                onBlocked = { blocked += "blocked" },
            )
            try {
                runCurrent()
                val initial = model.state.value as MangaCategoryScreenState.Success
                initial.conflictCount shouldBe 3

                model.showConflicts(initial.observationId)
                val conflicts =
                    (model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.Conflicts
                // Open the ambiguous conflict first to verify bulk-resolve skips it and resolves the other two.
                model.previewConflict(conflicts, ambigField)
                runCurrent()

                val previewDialog = (model.state.value as MangaCategoryScreenState.Success)
                    .dialog as MangaCategoryDialog.ConflictPreview
                model.resolveAllConflictsByOrigin(previewDialog, preferLocal = true)
                runCurrent()

                blocked shouldBe emptyList()
                val afterBulk = model.state.value as MangaCategoryScreenState.Success
                afterBulk.conflictCount shouldBe 1
                val remainingDialog = afterBulk.dialog as MangaCategoryDialog.ConflictPreview
                remainingDialog.preview.field shouldBe ambigField
                remainingDialog.resolvedCount shouldBe 2
                remainingDialog.remainingCount shouldBe 1
                remainingDialog.busy shouldBe false
                replica.state.organization.registers.getValue(field1).value shouldBe Value.BooleanValue(true)
                replica.state.organization.registers.getValue(field2).value shouldBe Value.BooleanValue(true)
                batchCommandCounts shouldBe listOf(2)
                coVerify(exactly = 1) { repository.resolveOrganizationConflictBatch(any(), any(), any()) }
                coVerify(exactly = 0) { repository.resolveOrganizationConflict(any(), any(), any()) }

                // Attempting bulk resolve when 0 conflicts match must notify instead of silently no-oping.
                model.resolveAllConflictsByOrigin(remainingDialog, preferLocal = true)
                runCurrent()
                blocked.size shouldBe 1
                ((model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.ConflictPreview)
                    .busy shouldBe false
            } finally {
                model.onDispose()
            }
        } else {
            val all = mockk<GetAnimeCategories>()
            every { all.subscribe() } returns rows
            coEvery { all.await() } answers { rows.value }
            val model = AnimeCategoryScreenModel(
                observedReferences = { emptyMap() },
                affectedReferences = { emptyList() },
                refreshReferences = { true },
                getAllCategories = all,
                getVisibleCategories = mockk(),
                createCategoryWithName = mockk(),
                hideCategory = mockk(),
                deleteCategory = mockk(),
                reorderCategory = mockk(),
                renameCategory = mockk(),
                libraryPreferences = prefs,
                basePreferences = base,
                mutationGate = SecondaryRouteGate({ privacy.value }),
                onBlocked = { blocked += "blocked" },
            )
            try {
                runCurrent()
                val initial = model.state.value as AnimeCategoryScreenState.Success
                initial.conflictCount shouldBe 3

                model.showConflicts(initial.observationId)
                val conflicts =
                    (model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.Conflicts
                model.previewConflict(conflicts, ambigField)
                runCurrent()

                val previewDialog = (model.state.value as AnimeCategoryScreenState.Success)
                    .dialog as AnimeCategoryDialog.ConflictPreview
                model.resolveAllConflictsByOrigin(previewDialog, preferLocal = true)
                runCurrent()

                blocked shouldBe emptyList()
                val afterBulk = model.state.value as AnimeCategoryScreenState.Success
                afterBulk.conflictCount shouldBe 1
                val remainingDialog = afterBulk.dialog as AnimeCategoryDialog.ConflictPreview
                remainingDialog.preview.field shouldBe ambigField
                remainingDialog.resolvedCount shouldBe 2
                remainingDialog.remainingCount shouldBe 1
                remainingDialog.busy shouldBe false
                replica.state.organization.registers.getValue(field1).value shouldBe Value.BooleanValue(true)
                replica.state.organization.registers.getValue(field2).value shouldBe Value.BooleanValue(true)
                batchCommandCounts shouldBe listOf(2)
                coVerify(exactly = 1) { repository.resolveOrganizationConflictBatch(any(), any(), any()) }
                coVerify(exactly = 0) { repository.resolveOrganizationConflict(any(), any(), any()) }

                model.resolveAllConflictsByOrigin(remainingDialog, preferLocal = true)
                runCurrent()
                blocked.size shouldBe 1
                ((model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.ConflictPreview)
                    .busy shouldBe false
            } finally {
                model.onDispose()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelling conflict dialog after mid-resolution observation mismatch refreshes listSession`(stack: Stack) =
        runTest {
            val categories = listOf(Category(1, "Comedia", 0, 0, false))
            val mismatchRows = listOf(Category(1, "StaleComedia", 0, 0, false))
            val rows = MutableStateFlow(categories)
            val privacy = MutableStateFlow(false)
            val repository = mockk<SyncPersistence>()
            val replica = SimulatedReplica("collection", stack, "epoch", "device")
            val peer = SimulatedReplica("collection", stack, "epoch", "peer")
            val scope = SyncScope("collection", "epoch", "device")

            val cat = replica.author(CreateCategory("cat-comedia", "Comedia"))
            peer.receive(cat)
            val edA = EditionKey("collection", stack, 1L, "/ambig-a")
            peer.receive(replica.author(DeclareEdition(edA, edA.url, "Source")))

            val ambigA = FieldRef(Field.MEMBERSHIP, editionId = edA.id, categoryId = "cat-comedia")
            val blockedDelete = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-comedia")
            val peerImport1 = identityHash("imp-peer-cancel-1", stack.name)
            val peerImport2 = identityHash("imp-peer-cancel-2", stack.name)
            replica.receive(
                peer.author(
                    ImportDecision(peerImport1, "a-0", emptySet(), ambigA, Value.BooleanValue(true)),
                    origin = Origin.IMPORT,
                ),
            )
            replica.receive(
                peer.author(
                    ImportDecision(peerImport2, "b-0", emptySet(), ambigA, Value.BooleanValue(false)),
                    origin = Origin.IMPORT,
                ),
            )
            val deleteBasis = setOf(cat.operation.operationId)
            replica.author(DeleteCategory("cat-comedia"), deleteBasis)
            replica.receive(peer.author(EditCategory("cat-comedia", "Comedia"), deleteBasis))

            val bindings = mapOf("cat-comedia" to 1L)
            val secondPreviewGate = CompletableDeferred<Unit>()
            every { repository.scope } returns scope
            every { repository.organizationStack } returns stack
            coEvery { repository.state() } answers { replica.state }
            coEvery { repository.categoryBindings() } returns bindings
            coEvery { repository.previewOrganizationConflict(any(), any()) } coAnswers {
                val field = firstArg<FieldRef>()
                if (field == blockedDelete) {
                    secondPreviewGate.await()
                }
                val register = requireNotNull(replica.state.organization.registers[field])
                OrganizationConflictPreview(
                    scope = scope,
                    field = field,
                    candidates = register.candidates.map { it.value },
                    conflictId = requireNotNull(register.conflictId),
                    basis = register.provenance,
                    bindings = bindings,
                    state = replica.state,
                    context = replica.context(),
                    categories = if (field == blockedDelete) {
                        listOf(AssociationCategory(1L, "Comedia", 0L, 0L, false, emptySet()))
                    } else {
                        emptyList()
                    },
                    operationOrigins = replica.operations.associate {
                        it.operation.operationId to ConflictOperationOrigin(it.operation.deviceId, it.operation.origin)
                    },
                )
            }

            val base = mockk<BasePreferences>()
            val prefs = mockk<LibraryPreferences>(relaxed = true)
            every { base.incognitoMode().get() } answers { privacy.value }
            every { base.incognitoMode().changes() } returns privacy
            every { prefs.hideHiddenCategoriesSettings().get() } returns false

            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
            }

            var settled = false
            val blocked = mutableListOf<String>()
            val refBlocked = mutableListOf<String>()
            if (stack == Stack.MANGA) {
                val all = mockk<GetMangaCategories>()
                every { all.subscribe() } returns rows
                coEvery { all.await() } answers { if (settled) categories else mismatchRows }
                val model = MangaCategoryScreenModel(
                    observedReferences = { emptyMap() },
                    affectedReferences = { ids -> if (1L in ids) listOf("default") else emptyList() },
                    refreshReferences = { true },
                    getAllCategories = all,
                    getVisibleCategories = mockk(),
                    createCategoryWithName = mockk(),
                    hideCategory = mockk(),
                    deleteCategory = mockk(),
                    reorderCategory = mockk(),
                    renameCategory = mockk(),
                    libraryPreferences = prefs,
                    basePreferences = base,
                    mutationGate = SecondaryRouteGate({ privacy.value }),
                    onBlocked = { blocked += "blocked" },
                    onReferencesBlocked = { refBlocked += "ref" },
                )
                try {
                    runCurrent()
                    val initial = model.state.value as MangaCategoryScreenState.Success
                    initial.conflictCount shouldBe 2

                    model.showConflicts(initial.observationId)
                    val conflicts =
                        (model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.Conflicts
                    model.previewConflict(conflicts, ambigA)
                    runCurrent()

                    val previewDialog = (model.state.value as MangaCategoryScreenState.Success)
                        .dialog as MangaCategoryDialog.ConflictPreview
                    model.resolveAllConflictsByOrigin(previewDialog, preferLocal = true)
                    runCurrent()

                    // Trigger observedMismatch while resolvingConflict == true.
                    rows.value = mismatchRows
                    runCurrent()

                    // Let bulk-resolve skip the blocked delete conflict and exit without observeNextConflictSession.
                    secondPreviewGate.complete(Unit)
                    runCurrent()

                    refBlocked.size shouldBe 1
                    val remainingDialog = (model.state.value as MangaCategoryScreenState.Success)
                        .dialog as MangaCategoryDialog.ConflictPreview

                    // DB settles without a new subscribe() emission; cancelling dialog must refresh listSession.
                    settled = true
                    model.dismissDialog(remainingDialog)
                    runCurrent()

                    val afterCancel = model.state.value as MangaCategoryScreenState.Success
                    afterCancel.dialog shouldBe null
                    afterCancel.conflictCount shouldBe 2
                    afterCancel.categories.single().name shouldBe "Comedia"

                    model.showConflicts(afterCancel.observationId)
                    blocked.size shouldBe 0
                    val reopened =
                        (model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.Conflicts
                    reopened.fields.size shouldBe 2
                } finally {
                    model.onDispose()
                }
            } else {
                val all = mockk<GetAnimeCategories>()
                every { all.subscribe() } returns rows
                coEvery { all.await() } answers { if (settled) categories else mismatchRows }
                val model = AnimeCategoryScreenModel(
                    observedReferences = { emptyMap() },
                    affectedReferences = { ids -> if (1L in ids) listOf("default") else emptyList() },
                    refreshReferences = { true },
                    getAllCategories = all,
                    getVisibleCategories = mockk(),
                    createCategoryWithName = mockk(),
                    hideCategory = mockk(),
                    deleteCategory = mockk(),
                    reorderCategory = mockk(),
                    renameCategory = mockk(),
                    libraryPreferences = prefs,
                    basePreferences = base,
                    mutationGate = SecondaryRouteGate({ privacy.value }),
                    onBlocked = { blocked += "blocked" },
                    onReferencesBlocked = { refBlocked += "ref" },
                )
                try {
                    runCurrent()
                    val initial = model.state.value as AnimeCategoryScreenState.Success
                    initial.conflictCount shouldBe 2

                    model.showConflicts(initial.observationId)
                    val conflicts =
                        (model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.Conflicts
                    model.previewConflict(conflicts, ambigA)
                    runCurrent()

                    val previewDialog = (model.state.value as AnimeCategoryScreenState.Success)
                        .dialog as AnimeCategoryDialog.ConflictPreview
                    model.resolveAllConflictsByOrigin(previewDialog, preferLocal = true)
                    runCurrent()

                    rows.value = mismatchRows
                    runCurrent()

                    secondPreviewGate.complete(Unit)
                    runCurrent()

                    refBlocked.size shouldBe 1
                    val remainingDialog = (model.state.value as AnimeCategoryScreenState.Success)
                        .dialog as AnimeCategoryDialog.ConflictPreview

                    settled = true
                    model.dismissDialog(remainingDialog)
                    runCurrent()

                    val afterCancel = model.state.value as AnimeCategoryScreenState.Success
                    afterCancel.dialog shouldBe null
                    afterCancel.conflictCount shouldBe 2
                    afterCancel.categories.single().name shouldBe "Comedia"

                    model.showConflicts(afterCancel.observationId)
                    blocked.size shouldBe 0
                    val reopened =
                        (model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.Conflicts
                    reopened.fields.size shouldBe 2
                } finally {
                    model.onDispose()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `resolveAllConflictsByOrigin batches non-delete conflicts and isolates CATEGORY_DELETED true`(stack: Stack) =
        runTest {
            val categories = listOf(
                Category(1, "Action", 0, 0, false),
                Category(2, "Removable", 1, 0, false),
                Category(3, "Referenced", 2, 0, false),
            )
            val rows = MutableStateFlow(categories)
            val privacy = MutableStateFlow(false)
            val repository = mockk<SyncPersistence>()
            val replica = SimulatedReplica("collection", stack, "epoch", "device")
            val peer = SimulatedReplica("collection", stack, "epoch", "peer")
            val scope = SyncScope("collection", "epoch", "device")

            val catA = replica.author(CreateCategory("cat-a", "Action"))
            val catB = replica.author(CreateCategory("cat-b", "Removable"))
            val catC = replica.author(CreateCategory("cat-c", "Referenced"))
            peer.receive(catA)
            peer.receive(catB)
            peer.receive(catC)
            val ed = EditionKey("collection", stack, 1L, "/title")
            peer.receive(replica.author(DeclareEdition(ed, "Title", "Source")))

            // Non-delete conflict 1: CATEGORY_NAME on cat-a
            val basisA = setOf(catA.operation.operationId)
            replica.author(EditCategory("cat-a", "Action Local"), basisA)
            replica.receive(peer.author(EditCategory("cat-a", "Action Remote"), basisA))

            // Non-delete conflict 2: MEMBERSHIP on (ed, cat-a)
            val membershipField = FieldRef(Field.MEMBERSHIP, editionId = ed.id, categoryId = "cat-a")
            val localImport = identityHash("imp-local-cat-batch", stack.name)
            val peerImport = identityHash("imp-peer-cat-batch", stack.name)
            replica.author(
                ImportDecision(localImport, "m-a", emptySet(), membershipField, Value.BooleanValue(true)),
                origin = Origin.IMPORT,
            )
            replica.receive(
                peer.author(
                    ImportDecision(peerImport, "m-a", emptySet(), membershipField, Value.BooleanValue(false)),
                    origin = Origin.IMPORT,
                ),
            )

            // Delete conflict 1: CATEGORY_DELETED=true on cat-b (unblocked -> resolved individually after batch)
            val basisB = setOf(catB.operation.operationId)
            replica.author(DeleteCategory("cat-b"), basisB)
            replica.receive(peer.author(EditCategory("cat-b", "Removable"), basisB))

            // Delete conflict 2: CATEGORY_DELETED=true on cat-c (blocked by affectedReferences -> skipped)
            val basisC = setOf(catC.operation.operationId)
            replica.author(DeleteCategory("cat-c"), basisC)
            replica.receive(peer.author(EditCategory("cat-c", "Referenced"), basisC))

            val nameFieldA = FieldRef(Field.CATEGORY_NAME, categoryId = "cat-a")
            val deleteFieldB = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-b")
            val deleteFieldC = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-c")
            val bindings = mapOf("cat-a" to 1L, "cat-b" to 2L, "cat-c" to 3L)

            every { repository.scope } returns scope
            every { repository.organizationStack } returns stack
            coEvery { repository.state() } answers { replica.state }
            coEvery { repository.categoryBindings() } answers {
                val deletedB = replica.state.organization.registers[deleteFieldB]?.value == Value.BooleanValue(true)
                if (deletedB) mapOf("cat-a" to 1L, "cat-c" to 3L) else bindings
            }
            coEvery { repository.previewOrganizationConflict(any(), any()) } answers {
                val field = firstArg<FieldRef>()
                val register = requireNotNull(replica.state.organization.registers[field])
                val currentBindings = if (
                    replica.state.organization.registers[deleteFieldB]?.value == Value.BooleanValue(true)
                ) {
                    mapOf("cat-a" to 1L, "cat-c" to 3L)
                } else {
                    bindings
                }
                val previewCategories = when (field.categoryId) {
                    "cat-b" -> listOf(AssociationCategory(2L, "Removable", 1L, 0L, false, emptySet()))
                    "cat-c" -> listOf(AssociationCategory(3L, "Referenced", 2L, 0L, false, emptySet()))
                    else -> emptyList()
                }
                OrganizationConflictPreview(
                    scope = scope,
                    field = field,
                    candidates = register.candidates.map { it.value },
                    conflictId = requireNotNull(register.conflictId),
                    basis = register.provenance,
                    bindings = currentBindings,
                    state = replica.state,
                    context = replica.context(),
                    categories = previewCategories,
                    operationOrigins = replica.operations.associate {
                        it.operation.operationId to ConflictOperationOrigin(it.operation.deviceId, it.operation.origin)
                    },
                )
            }
            val batchedFields = mutableListOf<List<FieldRef>>()
            coEvery { repository.resolveOrganizationConflictBatch(any(), any(), any()) } answers {
                val commands = secondArg<List<SyncCommand>>()
                batchedFields += commands.map { (it.payload as ResolveConflict).field }
                commands.map { command ->
                    val context = replica.context()
                    val sequence = (context[scope.deviceId] ?: 0L) + 1L
                    val stored = StoredOperation.create(
                        Operation(
                            collectionId = scope.collectionId,
                            stack = stack,
                            dataEpoch = scope.dataEpoch,
                            deviceId = scope.deviceId,
                            sequence = sequence,
                            operationId = command.operationId,
                            payload = command.payload,
                            context = context,
                            basis = command.basis,
                            origin = Origin.LOCAL_PUBLIC,
                        ),
                    )
                    replica.receive(stored)
                    val payload = command.payload as ResolveConflict
                    if (payload.field == nameFieldA) {
                        val chosenName = (payload.choice as Value.TextValue).value
                        rows.value = rows.value.map { if (it.id == 1L) it.copy(name = chosenName) else it }
                    }
                    stored
                }
            }
            val isolatedFields = mutableListOf<FieldRef>()
            coEvery { repository.resolveOrganizationConflict(any(), any(), any()) } answers {
                val command = secondArg<SyncCommand>()
                val payload = command.payload as ResolveConflict
                isolatedFields += payload.field
                val context = replica.context()
                val sequence = (context[scope.deviceId] ?: 0L) + 1L
                val stored = StoredOperation.create(
                    Operation(
                        collectionId = scope.collectionId,
                        stack = stack,
                        dataEpoch = scope.dataEpoch,
                        deviceId = scope.deviceId,
                        sequence = sequence,
                        operationId = command.operationId,
                        payload = command.payload,
                        context = context,
                        basis = command.basis,
                        origin = Origin.LOCAL_PUBLIC,
                    ),
                )
                replica.receive(stored)
                if (payload.field == deleteFieldB && payload.choice == Value.BooleanValue(true)) {
                    rows.value = rows.value.filterNot { it.id == 2L }
                }
                stored
            }

            val base = mockk<BasePreferences>()
            val prefs = mockk<LibraryPreferences>(relaxed = true)
            every { base.incognitoMode().get() } answers { privacy.value }
            every { base.incognitoMode().changes() } returns privacy
            every { prefs.hideHiddenCategoriesSettings().get() } returns false
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
            }

            val referenceChecks = mutableListOf<Set<Long>>()
            val blocked = mutableListOf<String>()
            if (stack == Stack.MANGA) {
                val all = mockk<GetMangaCategories>()
                every { all.subscribe() } returns rows
                coEvery { all.await() } answers { rows.value }
                val model = MangaCategoryScreenModel(
                    observedReferences = { emptyMap() },
                    affectedReferences = { ids ->
                        referenceChecks += ids
                        if (3L in ids) listOf("default_category") else emptyList()
                    },
                    refreshReferences = { true },
                    getAllCategories = all,
                    getVisibleCategories = mockk(),
                    createCategoryWithName = mockk(),
                    hideCategory = mockk(),
                    deleteCategory = mockk(),
                    reorderCategory = mockk(),
                    renameCategory = mockk(),
                    libraryPreferences = prefs,
                    basePreferences = base,
                    mutationGate = SecondaryRouteGate({ privacy.value }),
                    onBlocked = { blocked += "blocked" },
                )
                try {
                    runCurrent()
                    val initial = model.state.value as MangaCategoryScreenState.Success
                    initial.conflictCount shouldBe 4

                    model.showConflicts(initial.observationId)
                    val conflicts =
                        (model.state.value as MangaCategoryScreenState.Success).dialog as MangaCategoryDialog.Conflicts
                    model.previewConflict(conflicts, nameFieldA)
                    runCurrent()

                    val previewDialog = (model.state.value as MangaCategoryScreenState.Success)
                        .dialog as MangaCategoryDialog.ConflictPreview
                    model.resolveAllConflictsByOrigin(previewDialog, preferLocal = true)
                    runCurrent()

                    blocked shouldBe emptyList()
                    batchedFields.size shouldBe 1
                    batchedFields.single().toSet() shouldBe setOf(nameFieldA, membershipField)
                    isolatedFields shouldBe listOf(deleteFieldB)
                    (setOf(2L) in referenceChecks) shouldBe true
                    (setOf(3L) in referenceChecks) shouldBe true

                    val after = model.state.value as MangaCategoryScreenState.Success
                    after.conflictCount shouldBe 1
                    val remaining = after.dialog as MangaCategoryDialog.ConflictPreview
                    remaining.preview.field shouldBe deleteFieldC
                    remaining.resolvedCount shouldBe 3
                    remaining.remainingCount shouldBe 1
                    remaining.busy shouldBe false
                } finally {
                    model.onDispose()
                }
            } else {
                val all = mockk<GetAnimeCategories>()
                every { all.subscribe() } returns rows
                coEvery { all.await() } answers { rows.value }
                val model = AnimeCategoryScreenModel(
                    observedReferences = { emptyMap() },
                    affectedReferences = { ids ->
                        referenceChecks += ids
                        if (3L in ids) listOf("default_category") else emptyList()
                    },
                    refreshReferences = { true },
                    getAllCategories = all,
                    getVisibleCategories = mockk(),
                    createCategoryWithName = mockk(),
                    hideCategory = mockk(),
                    deleteCategory = mockk(),
                    reorderCategory = mockk(),
                    renameCategory = mockk(),
                    libraryPreferences = prefs,
                    basePreferences = base,
                    mutationGate = SecondaryRouteGate({ privacy.value }),
                    onBlocked = { blocked += "blocked" },
                )
                try {
                    runCurrent()
                    val initial = model.state.value as AnimeCategoryScreenState.Success
                    initial.conflictCount shouldBe 4

                    model.showConflicts(initial.observationId)
                    val conflicts =
                        (model.state.value as AnimeCategoryScreenState.Success).dialog as AnimeCategoryDialog.Conflicts
                    model.previewConflict(conflicts, nameFieldA)
                    runCurrent()

                    val previewDialog = (model.state.value as AnimeCategoryScreenState.Success)
                        .dialog as AnimeCategoryDialog.ConflictPreview
                    model.resolveAllConflictsByOrigin(previewDialog, preferLocal = true)
                    runCurrent()

                    blocked shouldBe emptyList()
                    batchedFields.size shouldBe 1
                    batchedFields.single().toSet() shouldBe setOf(nameFieldA, membershipField)
                    isolatedFields shouldBe listOf(deleteFieldB)
                    (setOf(2L) in referenceChecks) shouldBe true
                    (setOf(3L) in referenceChecks) shouldBe true

                    val after = model.state.value as AnimeCategoryScreenState.Success
                    after.conflictCount shouldBe 1
                    val remaining = after.dialog as AnimeCategoryDialog.ConflictPreview
                    remaining.preview.field shouldBe deleteFieldC
                    remaining.resolvedCount shouldBe 3
                    remaining.remainingCount shouldBe 1
                    remaining.busy shouldBe false
                } finally {
                    model.onDispose()
                }
            }
        }
}
