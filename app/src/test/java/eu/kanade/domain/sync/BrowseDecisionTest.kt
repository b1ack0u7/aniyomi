package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.model.Category

class BrowseDecisionTest {
    @BeforeEach
    fun prepare() {
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { SecondaryContentRows.historyObservationsCurrent(any(), any()) } returns true
        coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns mapOf(9L to "category-life")
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        unmockkObject(SecondaryContentRows)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `replacement page rejects old decision even if the same result URL returns`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val old = f.action()
        f.results.replace()
        val fresh = f.action()
        old.confirm(setOf(9), true, f.categories) shouldBe false
        old.cancel()
        fresh.isCurrent shouldBe true
        fresh.confirm(setOf(9), true, f.categories) shouldBe true
        f.writes.size shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `removal and empty category selection are one public intent without fresh activity`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val action = f.action(favorite = true)
        action.confirm(setOf(0), false, f.categories) shouldBe true
        action.confirm(emptySet(), false, f.categories) shouldBe false
        val mutation = f.writes.single().single()
        mutation.favorite shouldBe false
        mutation.memberships shouldBe emptySet()
        mutation.favoriteAddedAtUtcMs shouldBe null
        mutation.completion shouldBe null
        mutation.bookmark shouldBe null
        mutation.filler shouldBe null
        action.allowsLegacyEffects shouldBe true
        f.results.close()
        action.allowsLegacyEffects shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private chooser persists favorite and memberships durably and mode ABA invalidates old action`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack, backgroundScope, private = true)
        val action = f.action()
        action.confirm(setOf(9), true, f.categories) shouldBe true
        f.writes.size shouldBe 1
        f.writes.single().single().let { mutation ->
            mutation.favorite shouldBe true
            mutation.memberships shouldBe setOf(9L)
            mutation.completion shouldBe null
            mutation.bookmark shouldBe null
            mutation.filler shouldBe null
        }
        action.allowsLegacyEffects shouldBe true
        ContentPrivacyBoundary.change { f.private.value = false }
        ContentPrivacyBoundary.change { f.private.value = true }
        action.allowsLegacyEffects shouldBe false
        action.confirm(setOf(9), true, f.categories) shouldBe false
        f.writes.size shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `page replacement while physical validation waits rejects durable write`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope, private = true)
        val action = f.action()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { SecondaryContentRows.current(stack, any()) } coAnswers {
            entered.complete(Unit)
            resume.await()
            true
        }
        val confirming = async(start = CoroutineStart.UNDISPATCHED) {
            action.confirm(setOf(9), true, f.categories)
        }
        entered.await()
        f.results.replace()
        resume.complete(Unit)
        confirming.await() shouldBe false
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unknown chooser ID rejects the original selection rather than filtering it`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val action = f.action()
        action.confirm(setOf(0, 9, 999), true, f.categories) shouldBe false
        f.writes shouldBe emptyList()
        f.context.project(f.identity) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `writer retry retains exact mutation and rejects a changed favorite decision`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val action = f.action()
        f.fail = true
        assertThrows<IllegalStateException> { action.confirm(setOf(9), true, f.categories) }
        action.allowsLegacyEffects shouldBe false
        action.confirm(emptySet(), false, f.categories) shouldBe false
        f.fail = false
        action.confirm(setOf(9), true, f.categories) shouldBe true
        f.writes.size shouldBe 2
        f.writes[0] shouldBe f.writes[1]
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA cannot restore an old result owner or cancel a fresh owner`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val old = f.action()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        val fresh = f.action()
        old.confirm(setOf(9), true, f.categories) shouldBe false
        old.cancel()
        fresh.isCurrent shouldBe true
        fresh.confirm(setOf(9), true, f.categories) shouldBe true
        f.writes.size shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an active collection without the catalog title target cannot use public legacy persistence`(
        stack: Stack,
    ) = runTest {
        installProvider(stack, active = true)
        val f = Fixture(stack, backgroundScope)
        val action = f.action()
        action.confirm(setOf(9), true, f.categories) shouldBe false
        action.allowsLegacyEffects shouldBe false
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a private catalog title in an active collection without target cannot use legacy persistence`(
        stack: Stack,
    ) = runTest {
        installProvider(stack, active = true)
        val f = Fixture(stack, backgroundScope, private = true)
        val action = f.action()
        action.confirm(setOf(9), true, f.categories) shouldBe false
        action.allowsLegacyEffects shouldBe false
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a provider without a collection for this stack preserves validated legacy positive`(stack: Stack) = runTest {
        installProvider(stack, active = false)
        val f = Fixture(stack, backgroundScope)
        f.action().confirm(setOf(9), true, f.categories) shouldBe true
        f.writes.size shouldBe 1
        f.writes.single().single().favorite shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scope changing during the first target await cannot replace the organization scope already observed`(
        stack: Stack,
    ) = runTest {
        var scope = SyncScope("collection", "observed-epoch", "device")
        val repository = mockk<SyncPersistence>()
        every { repository.scope } answers { scope }
        coEvery { repository.state() } returns SyncReducer.reduce(emptyList())
        coEvery { repository.categoryBindings() } returns emptyMap()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget {
                entered.complete(Unit)
                resume.await()
                return ContentSyncTarget(repository, EditionKey("collection", stack, 1, "/title"))
            }
        }
        val f = Fixture(stack, backgroundScope)
        val observing = async(start = CoroutineStart.UNDISPATCHED) { f.context.observe(listOf(f.identity)) }
        entered.await()
        scope = scope.copy(dataEpoch = "replacement-epoch")
        resume.complete(Unit)
        observing.await() shouldBe false
        f.context.capture(listOf(f.identity)) shouldBe null
        f.context.project(f.identity) shouldBe null
        f.writes shouldBe emptyList()
    }

    private fun installProvider(stack: Stack, active: Boolean) {
        val repository = mockk<SyncPersistence>()
        every { repository.scope } returns SyncScope("collection", "epoch", "device")
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(requested: Stack): SyncPersistence? =
                repository.takeIf { active && requested == stack }
        }
    }

    private class Fixture(val stack: Stack, scope: CoroutineScope, private: Boolean = false) {
        val private = MutableStateFlow(private)
        val results = BrowseResultLifetime()
        private var lease = results.replace()
        val identity = SecondaryContentIdentity(7, 1, "/title", editionGeneration = 3)
        val categories = listOf(Category(9, "Shown category", 1, 41, true, "reference"))
        val writes = mutableListOf<List<SecondaryContentMutation>>()
        var fail = false
        val context = SecondaryContentContext(
            stack,
            scope,
            { this.private.value },
            { this.private },
            onBlocked = {},
            legacyWriter = {
                SecondaryContentWriter { mutations, current ->
                    check(current())
                    writes += mutations
                    check(!fail) { "rollback" }
                }
            },
        )

        suspend fun action(favorite: Boolean = false): BrowseLibraryAction {
            if (!lease.isCurrent) lease = results.replace()
            val observation = lease
            context.observe(listOf(identity)) shouldBe true
            return BrowseLibraryAction(
                context, requireNotNull(context.capture(listOf(identity))), stack, categories,
                mapOf(9L to "category-life"), emptySet(), favorite, null, -1,
                { observation.isCurrent },
            )
        }
    }
}
