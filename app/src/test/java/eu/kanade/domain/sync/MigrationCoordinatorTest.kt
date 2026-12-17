package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.MigrationAssociation
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.MigrationPlan
import aniyomi.domain.sync.causal.MigrationResult
import aniyomi.domain.sync.causal.MigrationSnapshot
import aniyomi.domain.sync.causal.MigrationTitle
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.Preference

class MigrationCoordinatorTest {
    private fun snapshot(stack: Stack): MigrationSnapshot {
        fun title(id: Long) = MigrationTitle(
            SecondaryContentIdentity(
                id,
                id + 30,
                "/$id",
                editionGeneration = id,
                editionBindings = emptySet(),
            ),
            "Title $id", false, 0, 0, 0, emptyList(), emptySet(), emptyList(), "$id",
        )
        return MigrationSnapshot(stack, title(1), title(2), emptyMap(), emptyMap(), "snapshot")
    }

    private class Store(val snapshot: MigrationSnapshot) : MigrationPersistence {
        var observations = 0
        var commits = 0
        var afterCommit: () -> Unit = {}
        override suspend fun observeMigration(sourceId: Long, destinationId: Long, isCurrent: () -> Boolean) =
            snapshot.also {
                check(isCurrent())
                observations++
            }
        override suspend fun planMigration(
            snapshot: MigrationSnapshot,
            choices: MigrationChoices,
            isCurrent: () -> Boolean,
        ) = MigrationPlan("plan", snapshot, choices, null, null).also { check(isCurrent()) }
        override suspend fun commitMigration(
            plan: MigrationPlan,
            recoverHistory: Set<String>,
            isCurrent: () -> Boolean,
        ) = MigrationResult(plan.id, true).also {
            check(isCurrent())
            commits++
            afterCommit()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing entry cannot adopt current row or start catalog HTTP`(stack: Stack) = runBlocking<Unit> {
        val store = Store(snapshot(stack))
        val model = MigrationCoordinator(stack, { false }, { store })
        var http = 0
        model.observe(1, 2, null) { _, _, _ -> http++ }
        http shouldBe 0
        store.observations shouldBe 0
        model.state.value.rejected shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private source rejects before reading SQL or starting catalog`(stack: Stack) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val store = Store(snapshot)
        val model = MigrationCoordinator(stack, { it == snapshot.source.identity.sourceId }, { store })
        val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
        var http = 0
        model.observe(1, 2, entry) { _, _, _ -> http++ }
        http shouldBe 0
        store.observations shouldBe 0
        model.state.value.rejected shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA during HTTP invalidates the response before catalog write and preview`(stack: Stack) =
        runBlocking<Unit> {
            ContentSessions.provider = null
            val snapshot = snapshot(stack)
            val store = Store(snapshot)
            val model = MigrationCoordinator(stack, { false }, { store })
            val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
            model.observe(1, 2, entry) { _, _, _ -> ContentSessions.provider = null }
            model.state.value.rejected shouldBe true
            model.state.value.snapshot shouldBe null
            store.observations shouldBe 1
            store.commits shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old dialog callback cannot confirm after owner was closed`(stack: Stack) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val store = Store(snapshot)
        val model = MigrationCoordinator(stack, { false }, { store })
        val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
        model.observe(1, 2, entry) { _, _, _ -> }
        model.review(MigrationChoices(true))
        model.close()
        model.confirm(emptySet())
        store.commits shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `positive public transfer needs preview and explicit confirm without unrelated private source blocking`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val store = Store(snapshot)
        val model = MigrationCoordinator(stack, { it == 999L }, { store })
        val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
        model.observe(1, 2, entry) { _, _, _ -> }
        store.commits shouldBe 0
        model.review(MigrationChoices(true))
        store.commits shouldBe 0
        model.confirm(emptySet())
        model.state.value.complete shouldBe true
        store.commits shouldBe 1
        model.confirm(emptySet())
        store.commits shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `account ABA after observing association rejects selected transfer without reading credentials`(stack: Stack) =
        runBlocking<Unit> {
            val initial = snapshot(stack)
            val snapshot = initial.copy(
                source = initial.source.copy(
                    associations = listOf(
                        MigrationAssociation(1, 7, "Existing association", "binding"),
                    ),
                ),
            )
            val store = Store(snapshot)
            val delegate = mockk<Preference<String>>()
            every { delegate.set(any()) } returns Unit
            val credential = TrackerIncomingAccounts.protect(7, delegate)
            val model = MigrationCoordinator(stack, { false }, { store })
            val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
            model.observe(1, 2, entry) { _, _, _ ->
                credential.set("B")
                credential.set("A")
            }
            model.review(MigrationChoices(false, associations = true))
            model.state.value.rejected shouldBe true
            store.commits shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `account change without association choice does not block public transfer`(stack: Stack) = runBlocking<Unit> {
        val initial = snapshot(stack)
        val snapshot = initial.copy(
            source = initial.source.copy(
                associations = listOf(
                    MigrationAssociation(1, 7, "Existing association", "binding"),
                ),
            ),
        )
        val store = Store(snapshot)
        val delegate = mockk<Preference<String>>()
        every { delegate.set(any()) } returns Unit
        val credential = TrackerIncomingAccounts.protect(7, delegate)
        val model = MigrationCoordinator(stack, { false }, { store })
        val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
        model.observe(1, 2, entry) { _, _, _ ->
            credential.set("B")
            credential.set("A")
        }
        model.review(MigrationChoices(false))
        model.confirm(emptySet())
        model.state.value.complete shouldBe true
        store.commits shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `idle privacy transition clears observed payload and plan from RAM`(stack: Stack) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val store = Store(snapshot)
        var private = false
        val changes = MutableStateFlow(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val model = MigrationCoordinator(stack, { private }, { store }, scope, { changes })
            val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
            model.observe(1, 2, entry) { _, _, _ -> }
            model.review(MigrationChoices(false))
            model.state.value.plan?.id shouldBe "plan"
            private = true
            changes.value = true
            model.state.value.snapshot shouldBe null
            model.state.value.plan shouldBe null
            model.state.value.rejected shouldBe true
            store.commits shouldBe 0
        } finally {
            scope.cancel()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `inspect callback losing its exact owner during validation cannot navigate`(stack: Stack) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val store = Store(snapshot)
        val model = MigrationCoordinator(stack, { false }, { store })
        var owner = true
        var replaceOwnerDuringValidation = false
        val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { owner }, {
            if (replaceOwnerDuringValidation) owner = false
            true
        })
        model.observe(1, 2, entry) { _, _, _ -> }
        replaceOwnerDuringValidation = true
        var navigations = 0
        model.inspect { navigations++ }
        navigations shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `confirmed receipt tolerates its own prebinding expiration without granting unproved navigation`(stack: Stack) =
        runBlocking<Unit> {
            val snapshot = snapshot(stack)
            val store = Store(snapshot)
            val model = MigrationCoordinator(stack, { false }, { store })
            var prebinding = true
            val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, {
                prebinding
            }, { true })
                .ownedBy { true }
            model.observe(1, 2, entry) { _, _, _ -> }
            model.review(MigrationChoices(false))
            store.afterCommit = { prebinding = false }
            model.confirm(emptySet())
            model.state.value.complete shouldBe true
            var navigations = 0
            var receipts = 0
            model.completeNavigation({ navigations++ }, { receipts++ })
            navigations shouldBe 0
            receipts shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `source specific association rejects transfer before planning or tracker effects`(stack: Stack) =
        runBlocking<Unit> {
            val initial = snapshot(stack)
            val snapshot = initial.copy(
                source = initial.source.copy(
                    associations = listOf(
                        MigrationAssociation(1, 6, "Source specific association", "binding"),
                    ),
                ),
            )
            val store = Store(snapshot)
            var checks = 0
            val model = MigrationCoordinator(stack, { false }, { store }, copyAssociationsAllowed = { services ->
                checks++
                services shouldBe setOf(6L)
                false
            })
            val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
            model.observe(1, 2, entry) { _, _, _ -> }
            model.review(MigrationChoices(false, associations = true))
            checks shouldBe 1
            model.state.value.rejected shouldBe true
            model.state.value.plan shouldBe null
            store.commits shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent inspect calls serialize on mutex so closing on first blocks second`(stack: Stack) =
        runBlocking<Unit> {
            val snapshot = snapshot(stack)
            val store = Store(snapshot)
            val model = MigrationCoordinator(stack, { false }, { store })
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var gateInspect = false
            var inspectValidations = 0
            val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, {
                if (gateInspect) {
                    inspectValidations++
                    if (inspectValidations == 1) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
                true
            })
            model.observe(1, 2, entry) { _, _, _ -> }
            gateInspect = true
            var navigations = 0
            val first = async {
                model.inspect {
                    navigations++
                    model.close()
                }
            }
            withTimeout(5_000) { entered.await() }
            val second = async {
                model.inspect {
                    navigations++
                }
            }
            release.complete(Unit)
            awaitAll(first, second)
            navigations shouldBe 1
            inspectValidations shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `completeNavigation invokes its navigation callback at most once`(stack: Stack) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val store = Store(snapshot)
        val model = MigrationCoordinator(stack, { false }, { store })
        val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
        model.observe(1, 2, entry) { _, _, _ -> }
        model.review(MigrationChoices(false))
        model.confirm(emptySet())
        model.state.value.complete shouldBe true

        var destinations = 0
        var receipts = 0
        val first = async { model.completeNavigation({ destinations++ }, { receipts++ }) }
        val second = async { model.completeNavigation({ destinations++ }, { receipts++ }) }
        awaitAll(first, second)
        model.completeNavigation({ destinations++ }, { receipts++ })

        destinations shouldBe 0
        receipts shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `submit auto-commits clean plans and holds reviewable plans without committing`(stack: Stack) =
        runBlocking<Unit> {
            val snapshot = snapshot(stack)
            val store = Store(snapshot)
            val model = MigrationCoordinator(stack, { false }, { store })
            val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })
            model.observe(1, 2, entry) { _, _, _ -> }

            model.submit(MigrationChoices(replace = false)) { false }
            model.state.value.complete shouldBe false
            model.state.value.plan?.id shouldBe "plan"
            store.commits shouldBe 0

            model.submit(MigrationChoices(replace = true)) { true }
            model.state.value.complete shouldBe true
            store.commits shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `observe classifies catalog failures separately from privacy or provider invalidation`(stack: Stack) =
        runBlocking<Unit> {
            val snapshot = snapshot(stack)
            val store = Store(snapshot)
            val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })

            val catalogFailure = MigrationCoordinator(stack, { false }, { store })
            catalogFailure.observe(1, 2, entry) { _, _, _ -> error("network timeout") }
            catalogFailure.state.value.rejected shouldBe true
            catalogFailure.state.value.rejectionReason shouldBe MigrationCoordinator.RejectionReason.CATALOG_LOAD_FAILED

            ContentSessions.provider = null
            val providerAba = MigrationCoordinator(stack, { false }, { store })
            providerAba.observe(1, 2, entry) { _, _, _ ->
                ContentSessions.provider = null
                error("aborted after provider change")
            }
            providerAba.state.value.rejected shouldBe true
            providerAba.state.value.rejectionReason shouldBe MigrationCoordinator.RejectionReason.PRIVATE_OR_CHANGED
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `observe classifies local source and incompatible anime shape rejections`(stack: Stack) = runBlocking<Unit> {
        val snapshot = snapshot(stack)
        val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })

        val localStore = object : MigrationPersistence {
            override suspend fun observeMigration(sourceId: Long, destinationId: Long, isCurrent: () -> Boolean) =
                throw IllegalArgumentException("Local editions are outside migration sync")
        }
        val localModel = MigrationCoordinator(stack, { false }, { localStore })
        localModel.observe(1, 2, entry) { _, _, _ -> }
        localModel.state.value.rejectionReason shouldBe MigrationCoordinator.RejectionReason.LOCAL_SOURCE

        val shapeStore = object : MigrationPersistence {
            override suspend fun observeMigration(sourceId: Long, destinationId: Long, isCurrent: () -> Boolean) =
                throw IllegalArgumentException("Different anime catalog shapes")
        }
        val shapeModel = MigrationCoordinator(stack, { false }, { shapeStore })
        shapeModel.observe(1, 2, entry) { _, _, _ -> }
        shapeModel.state.value.rejectionReason shouldBe MigrationCoordinator.RejectionReason.INCOMPATIBLE_ANIME_SHAPE
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `close marks state closed without rejected error while privacy watcher still rejects`(stack: Stack) =
        runBlocking<Unit> {
            val snapshot = snapshot(stack)
            val store = Store(snapshot)
            val entry = MigrationEntry(snapshot.source.identity, snapshot.destination.identity, { true }, { true })

            val closedModel = MigrationCoordinator(stack, { false }, { store })
            closedModel.observe(1, 2, entry) { _, _, _ -> }
            closedModel.submit(MigrationChoices(replace = true)) { true }
            closedModel.state.value.complete shouldBe true

            closedModel.close()
            closedModel.state.value.closed shouldBe true
            closedModel.state.value.rejected shouldBe false
            closedModel.state.value.rejectionReason shouldBe null
            closedModel.state.value.snapshot shouldBe null
            closedModel.state.value.plan shouldBe null

            val incognito = kotlinx.coroutines.flow.MutableStateFlow(false)
            val watcherScope = kotlinx.coroutines.CoroutineScope(
                kotlin.coroutines.EmptyCoroutineContext + kotlinx.coroutines.SupervisorJob(),
            )
            try {
                val watchedModel = MigrationCoordinator(
                    stack,
                    { incognito.value },
                    { store },
                    scope = watcherScope,
                    privateChanges = { incognito },
                )
                watchedModel.observe(1, 2, entry) { _, _, _ -> }
                incognito.value = true
                withTimeout(5_000) { watchedModel.state.first { it.rejected } }
                watchedModel.state.value.closed shouldBe false
                watchedModel.state.value.rejected shouldBe true
                watchedModel.state.value.rejectionReason shouldBe
                    MigrationCoordinator.RejectionReason.PRIVATE_OR_CHANGED
            } finally {
                watcherScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }
}
