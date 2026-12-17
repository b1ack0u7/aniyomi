package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSnapshots
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SecondaryContentContextTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private lists admit RAM observations but block public mutations and fallback sink`(
        stack: Stack,
    ) = runTest {
        val fixture = Fixture(stack, backgroundScope, private = true)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        fixture.open()
        fixture.context.observe(listOf(fixture.identity)) shouldBe true
        fixture.context.prepare(listOf(SecondaryContentMutation(fixture.identity, completion = true))) shouldBe null
        fixture.blocked shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public legacy lists commit once and replay does not repeat sink or effects`(stack: Stack) = runTest {
        val fixture = Fixture(stack, backgroundScope)
        fixture.context.observe(listOf(fixture.identity)) shouldBe true
        val batch = fixture.context.prepare(listOf(SecondaryContentMutation(fixture.identity, bookmark = true)))!!
        var writes = 0
        var effects = 0
        if (batch.commit { writes++ }) effects++
        if (batch.commit { writes++ }) effects++
        writes shouldBe 1
        effects shouldBe 1
        batch.isLegacy shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `mode roundtrip invalidates prepared list callback before flow collection`(stack: Stack) = runTest {
        val fixture = Fixture(stack, backgroundScope)
        fixture.context.observe(listOf(fixture.identity))
        val batch = fixture.context.prepare(listOf(SecondaryContentMutation(fixture.identity, completion = true)))!!
        ContentPrivacyBoundary.change {
            fixture.mode.value = true
            fixture.mode.value = false
        }
        var writes = 0
        assertThrows<IllegalStateException> { batch.commit { writes++ } }
        writes shouldBe 0
        batch.permitsEffects shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider roundtrip invalidates prepared legacy callback rather than adopting sync`(stack: Stack) = runTest {
        val fixture = Fixture(stack, backgroundScope)
        fixture.context.observe(listOf(fixture.identity))
        val batch = fixture.context.prepare(listOf(SecondaryContentMutation(fixture.identity, completion = true)))!!
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("stale callback queried provider") }
        ContentSessions.provider = null
        var writes = 0
        assertThrows<IllegalStateException> { batch.commit { writes++ } }
        writes shouldBe 0
        batch.permitsEffects shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `identity reuse closes view and cannot transfer an old decision to replacement`(stack: Stack) = runTest {
        val fixture = Fixture(stack, backgroundScope)
        fixture.context.observe(listOf(fixture.identity))
        val batch = fixture.context.prepare(listOf(SecondaryContentMutation(fixture.identity, completion = true)))!!
        fixture.context.observe(listOf(fixture.identity.copy(url = "/replacement"))) shouldBe false
        var writes = 0
        assertThrows<IllegalStateException> { batch.commit { writes++ } }
        writes shouldBe 0
        fixture.context.allow(listOf(fixture.identity)) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private extension allows durable parent organization while item progress writes remain gated`(
        stack: Stack,
    ) = runTest {
        val fixture = Fixture(stack, backgroundScope, privateSource = true)
        val parent = fixture.identity.copy(itemId = -1, itemUrl = null)
        fixture.expectedIdentity = parent
        fixture.context.observe(listOf(parent, fixture.identity)) shouldBe true
        fixture.context.prepare(listOf(SecondaryContentMutation(fixture.identity, completion = true))) shouldBe null
        fixture.blocked shouldBe 1
        val orgBatch = fixture.context.prepare(listOf(SecondaryContentMutation(parent, favorite = false)))
        (orgBatch != null) shouldBe true
        fixture.context.commit(orgBatch!!) shouldBe true
        fixture.checkedWrites shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed legacy writer stays uncommitted and cannot authorize postcommit effects`(stack: Stack) = runTest {
        val fixture = Fixture(stack, backgroundScope)
        fixture.context.observe(listOf(fixture.identity))
        val batch = fixture.context.prepare(listOf(SecondaryContentMutation(fixture.identity, favorite = false)))!!
        assertThrows<IllegalStateException> { batch.commit { error("rollback") } }
        batch.permitsEffects shouldBe false
        var writes = 0
        batch.commit { writes++ } shouldBe true
        writes shouldBe 1
        batch.permitsEffects shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `production legacy entry delegates the captured mutations to its checked writer once`(stack: Stack) = runTest {
        val fixture = Fixture(stack, backgroundScope)
        fixture.context.observe(listOf(fixture.identity))
        val batch = fixture.context.prepare(listOf(SecondaryContentMutation(fixture.identity, favorite = false)))!!
        fixture.context.commit(batch) shouldBe true
        fixture.context.commit(batch) shouldBe false
        fixture.checkedWrites shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unrelated public revision preserves a private overlay and its navigation owner`(stack: Stack) = runTest {
        val repository = mockk<SyncPersistence>()
        val syncScope = SyncScope("collection", "epoch", "writer")
        every { repository.scope } returns syncScope
        var revision = 1L
        var reads = 0
        val publicKey = EditionKey(syncScope.collectionId, stack, 1, "/public")
        val declaration = Operation(
            "collection", stack, "epoch", "remote", 1, "declaration",
            DeclareEdition(publicKey, "Public", "Source"), emptyMap(), origin = Origin.REMOTE,
        )
        val remoteFavorite = declaration.copy(
            sequence = 2,
            operationId = "new-favorite",
            payload = SetFavorite(publicKey.id, false),
            context = mapOf("remote" to 1L),
        )
        coEvery { repository.secondaryContentWitness(any()) } answers {
            SecondaryContentWitness(syncScope, revision, revision, emptyMap())
        }
        coEvery { repository.categoryBindings() } returns emptyMap()
        coEvery { repository.state() } answers {
            reads++
            SyncReducer.reduce(if (revision == 1L) listOf(declaration) else listOf(declaration, remoteFavorite))
        }
        coEvery { repository.authorBatch(any(), any()) } returns emptyList()
        val publicRow = SecondaryContentIdentity(1, 1, "/public")
        val privateRow = SecondaryContentIdentity(2, 2, "/private")
        val privateChild = privateRow.copy(itemId = 20, itemUrl = "/private-child")
        val rows = listOf(publicRow, privateRow, privateChild)
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget {
                val row = rows.first { it.editionId == editionId }
                val edition = EditionKey(syncScope.collectionId, stack, row.sourceId, row.url)
                val item = if (itemId == -1L) null else aniyomi.domain.sync.causal.ItemKey(edition.id, "/private-child")
                return ContentSyncTarget(repository, edition, item)
            }
            override suspend fun organizationTarget(stack: Stack) = repository
        }
        val view = SecondaryContentContext(
            stack,
            backgroundScope,
            { it == 2L },
            { MutableStateFlow(it == 2L) },
            onBlocked = { error("Unexpected rejection") },
            deferContent = true,
        )
        view.observe(rows) shouldBe true
        view.usesDeferredLibraryContent shouldBe false
        val selectedPrivate = requireNotNull(view.capture(listOf(privateChild)))
        val selectedPublic = requireNotNull(view.capture(listOf(publicRow)))
        view.mutatePrivate(selectedPrivate, listOf(SecondaryContentMutation(privateChild, completion = true))) shouldBe
            true
        coVerify(exactly = 0) { repository.authorBatch(any(), any()) }
        val stamp = LibraryContentObservation.capture(stack)
        revision++
        stamp.isCurrent() shouldBe false
        assertThrows<SecondaryContentSnapshotExpiredException> { stamp.requireCurrent(view) }
        view.observe(rows) shouldBe true
        view.current(selectedPrivate) shouldBe true
        view.project(privateChild)?.completion shouldBe true
        reads shouldBe 1
        val edit =
            requireNotNull(view.prepare(selectedPublic, listOf(SecondaryContentMutation(publicRow, favorite = true))))
        edit.commit() shouldBe true
        coVerify {
            repository.authorBatch(match { it.single().payload is SetFavorite && it.single().basis.isEmpty() }, any())
        }
        view.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `first mixed rows cannot pair older category selection with newer public membership basis`(stack: Stack) =
        runTest {
            val scope = SyncScope("collection", "epoch", "phone")
            val bindings = mapOf("X" to 11L, "Y" to 12L, "Z" to 13L)
            val publicRow = SecondaryContentIdentity(1, 1, "/public")
            val privateRow = SecondaryContentIdentity(2, 2, "/private")
            val privateChild = privateRow.copy(itemId = 20, itemUrl = "/private-child")
            val rows = listOf(publicRow, privateRow, privateChild)
            val edition = EditionKey(scope.collectionId, stack, publicRow.sourceId, publicRow.url)
            val journal = mutableListOf<Operation>()
            fun append(id: String, payload: Payload) {
                val previous = journal.size.toLong()
                journal += Operation(
                    scope.collectionId, stack, scope.dataEpoch, "remote", previous + 1, id, payload,
                    if (previous == 0L) emptyMap() else mapOf("remote" to previous), origin = Origin.REMOTE,
                )
            }
            append("public", DeclareEdition(edition, "Public", "Source"))
            bindings.keys.forEach { append("category-$it", CreateCategory(it, it)) }
            append("selected-X", SetMembership(edition.id, "X", true))
            val repository = mockk<SyncPersistence>()
            val authored = mutableListOf<SyncCommand>()
            every { repository.scope } returns scope
            coEvery { repository.categoryBindings() } returns bindings
            coEvery { repository.secondaryContentWitness(any()) } answers {
                val revision = journal.size.toLong()
                SecondaryContentWitness(scope, revision, revision, bindings)
            }
            coEvery { repository.state() } answers { SyncReducer.reduce(journal) }
            coEvery { repository.authorBatch(any(), any()) } answers {
                authored.addAll(firstArg<List<SyncCommand>>())
                emptyList()
            }
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? =
                    if (editionId == publicRow.editionId) ContentSyncTarget(repository, edition) else null

                override suspend fun organizationTarget(stack: Stack) = repository

                override suspend fun captureSecondary(
                    stack: Stack,
                    repository: SyncPersistence,
                    editions: Set<EditionKey>,
                    isCurrent: () -> Boolean,
                ): SecondaryContentSnapshots {
                    check(isCurrent())
                    if (journal.last().operationId == "selected-X") {
                        append("incoming-Y", SetMembership(edition.id, "Y", true))
                    }
                    val snapshot = repository.state()
                    return SecondaryContentSnapshots(scope, editions.associate { it.id to snapshot }, bindings)
                }
            }
            val view = SecondaryContentContext(
                stack,
                backgroundScope,
                { it == 2L },
                { MutableStateFlow(it == 2L) },
                onBlocked = { error("Unexpected rejection") },
                deferContent = true,
            )
            view.observe(listOf(privateRow, privateChild)) shouldBe true
            val privateSelection = requireNotNull(view.capture(listOf(privateChild)))
            view.mutatePrivate(
                privateSelection,
                listOf(SecondaryContentMutation(privateChild, completion = true)),
            ) shouldBe true
            val published = mutableListOf<Set<Long>>()
            suspend fun render() {
                val window = LibraryContentObservation.capture(stack)
                val selected = repository.state().organization.memberships(edition.id).mapTo(mutableSetOf()) {
                    bindings.getValue(it)
                }
                view.observe(rows) shouldBe true
                window.requireCurrent(view)
                published += selected
            }
            assertThrows<SecondaryContentSnapshotExpiredException> { render() }
            published.isEmpty() shouldBe true
            authored.isEmpty() shouldBe true
            view.current(privateSelection) shouldBe true
            view.project(privateChild)?.completion shouldBe true
            render()
            published shouldBe listOf(setOf(11L, 12L))
            val selection = requireNotNull(view.capture(listOf(publicRow)))
            val mutation = SecondaryContentMutation(publicRow, memberships = published.single() + 13L)
            requireNotNull(view.prepare(selection, listOf(mutation))).commit() shouldBe true
            authored.single().payload shouldBe SetMemberships(edition.id, setOf("X", "Y", "Z"))
            authored.single().basis shouldBe setOf("selected-X", "incoming-Y")
            view.close()
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `clearing categories then re-adding includes empty SetMemberships in basis and uses batched targets`(
        stack: Stack,
    ) = runTest {
        val scope = SyncScope("collection", "epoch", "phone")
        val bindings = mapOf("X" to 11L, "Y" to 12L)
        val row = SecondaryContentIdentity(1, 1, "/public")
        val edition = EditionKey(scope.collectionId, stack, row.sourceId, row.url)
        val journal = listOf(
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "remote",
                1,
                "declare",
                DeclareEdition(edition, "Public", "Source"),
                emptyMap(),
                origin = Origin.REMOTE,
            ),
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "remote",
                2,
                "cat-X",
                CreateCategory("X", "X"),
                mapOf("remote" to 1L),
                origin = Origin.REMOTE,
            ),
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "remote",
                3,
                "clear-all",
                SetMemberships(edition.id, emptySet()),
                mapOf("remote" to 2L),
                origin = Origin.REMOTE,
            ),
        )
        val repository = mockk<SyncPersistence>()
        val authored = mutableListOf<SyncCommand>()
        every { repository.scope } returns scope
        coEvery { repository.categoryBindings() } returns bindings
        coEvery { repository.secondaryContentWitness(any()) } returns SecondaryContentWitness(scope, 3L, 3L, bindings)
        coEvery { repository.state() } answers { SyncReducer.reduce(journal) }
        coEvery { repository.authorBatch(any(), any()) } answers {
            authored.addAll(firstArg<List<SyncCommand>>())
            emptyList()
        }
        var batchCalls = 0
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget =
                error("Expected batched targets() call")

            override suspend fun targets(
                stack: Stack,
                identities: List<SecondaryContentIdentity>,
                isCurrent: () -> Boolean,
            ): List<ContentSyncTarget?> {
                batchCalls++
                return identities.map { ContentSyncTarget(repository, edition) }
            }

            override suspend fun organizationTarget(stack: Stack) = repository

            override suspend fun captureSecondary(
                stack: Stack,
                repository: SyncPersistence,
                editions: Set<EditionKey>,
                isCurrent: () -> Boolean,
            ): SecondaryContentSnapshots {
                val snapshot = repository.state()
                return SecondaryContentSnapshots(scope, editions.associate { it.id to snapshot }, bindings)
            }
        }
        val view = SecondaryContentContext(
            stack,
            backgroundScope,
            { false },
            { MutableStateFlow(false) },
            onBlocked = { error("Unexpected rejection") },
        )
        view.observe(listOf(row)) shouldBe true
        val selection = requireNotNull(view.capture(listOf(row)))
        val mutation = SecondaryContentMutation(row, memberships = setOf(11L))
        requireNotNull(view.prepare(selection, listOf(mutation))).commit() shouldBe true
        authored.single().payload shouldBe SetMemberships(edition.id, setOf("X"))
        authored.single().basis shouldBe setOf("clear-all")
        (batchCalls > 0) shouldBe true
        view.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private progress creation does not bump updates cancels watcher on invalidation and tracks changes`(
        stack: Stack,
    ) = runTest {
        val fixture = Fixture(stack, backgroundScope, private = true)
        val parent = SecondaryContentIdentity(7, 1, "/title")
        val child = fixture.identity
        fixture.context.observe(listOf(parent, child)) shouldBe true
        val selection = requireNotNull(fixture.context.capture(listOf(parent, child)))
        val before = fixture.context.updates.value
        val jobsBeforeProgress = backgroundScope.coroutineContext[Job]!!.children.toSet()

        val progress = requireNotNull(fixture.context.progress(selection, parent))
        runCurrent()
        val progressWatchers = backgroundScope.coroutineContext[Job]!!.children.toSet() - jobsBeforeProgress
        progressWatchers.size shouldBe 1
        progressWatchers.single().isActive shouldBe true
        fixture.context.updates.value shouldBe before
        fixture.context.hasPrivateItemChanges(parent.editionId) shouldBe false

        progress.completion(child.itemId, true)
        runCurrent()
        fixture.context.updates.value shouldBe before + 1L
        fixture.context.hasPrivateItemChanges(parent.editionId) shouldBe true

        val beforeClose = fixture.context.updates.value
        fixture.context.close()
        runCurrent()
        fixture.context.updates.value shouldBe beforeClose + 1L
        progressWatchers.single().isCancelled shouldBe true
        fixture.context.hasPrivateItemChanges(parent.editionId) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `global private item observation skips captureSecondary while still validating targets and bindings`(
        stack: Stack,
    ) = runTest {
        val scope = SyncScope("collection", "epoch", "phone")
        val row = SecondaryContentIdentity(1, 1, "/private", itemId = 10L, itemUrl = "/ch-1")
        val edition = EditionKey(scope.collectionId, stack, row.sourceId, row.url)
        val itemKey = ItemKey(edition.id, "/ch-1")
        val repository = mockk<SyncPersistence>()
        var currentBindings: Map<String, Long?> = mapOf("cat-a" to 11L)
        var target: ContentSyncTarget? = ContentSyncTarget(repository, edition, itemKey)
        var captureCalls = 0
        var targetCalls = 0
        every { repository.scope } returns scope
        coEvery { repository.categoryBindings() } answers { currentBindings }
        coEvery { repository.state() } answers { error("Private observation must not read full state") }
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget =
                error("Expected batched targets() call")

            override suspend fun targets(
                stack: Stack,
                identities: List<SecondaryContentIdentity>,
                isCurrent: () -> Boolean,
            ): List<ContentSyncTarget?> {
                check(isCurrent())
                targetCalls++
                return identities.map { target }
            }

            override suspend fun organizationTarget(stack: Stack) = repository

            override suspend fun captureSecondary(
                stack: Stack,
                repository: SyncPersistence,
                editions: Set<EditionKey>,
                isCurrent: () -> Boolean,
            ): SecondaryContentSnapshots {
                captureCalls++
                error("Private observation must not call captureSecondary")
            }
        }
        val view = SecondaryContentContext(
            stack,
            backgroundScope,
            { true },
            { MutableStateFlow(true) },
            onBlocked = { error("Unexpected rejection") },
            deferContent = true,
        )
        view.usesDeferredLibraryContent shouldBe false
        view.observe(listOf(row)) shouldBe true
        captureCalls shouldBe 0
        targetCalls shouldBe 1

        view.observe(listOf(row)) shouldBe true
        captureCalls shouldBe 0
        targetCalls shouldBe 1

        val selection = requireNotNull(view.capture(listOf(row)))
        view.validate(selection) shouldBe true
        targetCalls shouldBe 2

        currentBindings = mapOf("cat-b" to 11L)
        view.validate(selection) shouldBe false
        view.current(selection) shouldBe false

        view.observe(listOf(row)) shouldBe true
        val renewed = requireNotNull(view.capture(listOf(row)))
        target = null
        view.validate(renewed) shouldBe false
        view.current(renewed) shouldBe false
        captureCalls shouldBe 0
        view.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `mixed mode observing enrolled private row first still captures category organization for public membership`(
        stack: Stack,
    ) = runTest {
        val scope = SyncScope("collection", "epoch", "phone")
        val bindings = mapOf("X" to 11L, "Y" to 12L)
        val publicRow = SecondaryContentIdentity(1, 1, "/public")
        val privateRow = SecondaryContentIdentity(2, 2, "/private")
        val publicEdition = EditionKey(scope.collectionId, stack, publicRow.sourceId, publicRow.url)
        val privateEdition = EditionKey(scope.collectionId, stack, privateRow.sourceId, privateRow.url)
        val journal = listOf(
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "remote",
                1,
                "declare-public",
                DeclareEdition(publicEdition, "Public", "Source"),
                emptyMap(),
                origin = Origin.REMOTE,
            ),
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "remote",
                2,
                "declare-private",
                DeclareEdition(privateEdition, "Private", "Source"),
                mapOf("remote" to 1L),
                origin = Origin.REMOTE,
            ),
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "remote",
                3,
                "cat-X",
                CreateCategory("X", "X"),
                mapOf("remote" to 2L),
                origin = Origin.REMOTE,
            ),
        )
        val repository = mockk<SyncPersistence>()
        val authored = mutableListOf<SyncCommand>()
        val capturedEditions = mutableListOf<Set<EditionKey>>()
        every { repository.scope } returns scope
        coEvery { repository.categoryBindings() } returns bindings
        coEvery { repository.state() } answers { SyncReducer.reduce(journal) }
        coEvery { repository.authorBatch(any(), any()) } answers {
            authored.addAll(firstArg<List<SyncCommand>>())
            emptyList()
        }
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget =
                when (editionId) {
                    publicRow.editionId -> ContentSyncTarget(repository, publicEdition)
                    privateRow.editionId -> ContentSyncTarget(repository, privateEdition)
                    else -> error("Unexpected edition $editionId")
                }

            override suspend fun organizationTarget(stack: Stack) = repository

            override suspend fun captureSecondary(
                stack: Stack,
                repository: SyncPersistence,
                editions: Set<EditionKey>,
                isCurrent: () -> Boolean,
            ): SecondaryContentSnapshots {
                check(isCurrent())
                capturedEditions += editions
                val snapshot = repository.state()
                return SecondaryContentSnapshots(scope, editions.associate { it.id to snapshot }, bindings)
            }
        }
        val view = SecondaryContentContext(
            stack,
            backgroundScope,
            { it == 2L },
            { MutableStateFlow(it == 2L) },
            onBlocked = { error("Unexpected rejection") },
            deferContent = true,
        )
        view.observe(listOf(privateRow)) shouldBe true
        view.usesDeferredLibraryContent shouldBe false
        capturedEditions shouldBe listOf(setOf(privateEdition))

        view.observe(listOf(publicRow)) shouldBe true
        capturedEditions shouldBe listOf(setOf(privateEdition), setOf(publicEdition))

        val publicSelection = requireNotNull(view.capture(listOf(publicRow)))
        val mutation = SecondaryContentMutation(publicRow, memberships = setOf(11L))
        requireNotNull(view.prepare(publicSelection, listOf(mutation))).commit() shouldBe true
        authored.single().payload shouldBe SetMemberships(publicEdition.id, setOf("X"))
        view.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `mutatePrivate batches items with single PrivateProgressSession update and evicts closed session`(
        stack: Stack,
    ) = runTest {
        val fixture = Fixture(stack, backgroundScope, private = true)
        val items = (1L..25L).map { id -> SecondaryContentIdentity(7, 1, "/title", id, "/item-$id") }
        fixture.context.observe(items) shouldBe true
        val selection = requireNotNull(fixture.context.capture(items))
        val session = requireNotNull(fixture.context.progress(selection, items.first()))
        val revisionBefore = session.updates.value
        val mutations = items.map { identity ->
            SecondaryContentMutation(identity, completion = true, bookmark = true)
        }
        fixture.context.mutatePrivate(selection, mutations) shouldBe true
        // Batch emits once on PrivateProgressSession instead of once per item/mark.
        session.updates.value shouldBe revisionBefore + 1L
        items.forEach { identity ->
            val projected = requireNotNull(fixture.context.project(identity))
            projected.completion shouldBe true
            projected.bookmark shouldBe true
        }

        // Closing the cached session directly (simulating a skipped prune during isChanging) must be evicted cleanly.
        session.close()
        session.isClosed shouldBe true
        val reopened = requireNotNull(fixture.context.progress(selection, items.first()))
        (reopened !== session) shouldBe true
        reopened.isClosed shouldBe false
        reopened.isCurrent shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `mutatePrivate rejects batch if privacy boundary generation changes roundtrip`(stack: Stack) = runTest {
        val fixture = Fixture(stack, backgroundScope, private = true)
        val item = SecondaryContentIdentity(7, 1, "/title", 1L, "/item-1")
        fixture.context.observe(listOf(item)) shouldBe true
        val selection = requireNotNull(fixture.context.capture(listOf(item)))
        ContentPrivacyBoundary.change {
            fixture.mode.value = false
            fixture.mode.value = true
        }
        fixture.context.mutatePrivate(
            selection,
            listOf(SecondaryContentMutation(item, completion = true)),
        ) shouldBe false
    }

    private class Fixture(
        val stack: Stack,
        val scope: CoroutineScope,
        private: Boolean = false,
        privateSource: Boolean = false,
    ) {
        val mode = MutableStateFlow(private)
        private val source = MutableStateFlow(privateSource)
        var blocked = 0
        var checkedWrites = 0
        val identity = SecondaryContentIdentity(7, 1, "/title", 8, "/item")
        var expectedIdentity = identity
        lateinit var context: SecondaryContentContext

        init {
            open()
        }

        fun open() {
            context = SecondaryContentContext(
                stack,
                scope,
                { id -> mode.value || (id != null && source.value) },
                { id -> if (id == null) mode else combine(mode, source) { global, scoped -> global || scoped } },
                onBlocked = { blocked++ },
                legacyWriter = {
                    SecondaryContentWriter { mutations, current ->
                        check(current())
                        mutations.single().identity shouldBe expectedIdentity
                        checkedWrites++
                    }
                },
            )
        }
    }
}
