package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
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

class HistoryLibraryActionTest {
    @BeforeEach
    fun prepare() {
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { SecondaryContentRows.historyObservationsCurrent(any(), any()) } returns true
        coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns mapOf(9L to "observed-life")
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        unmockkObject(SecondaryContentRows)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public confirmation writes one combined intention and repeated callback has no effect`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack, backgroundScope)
        val action = f.action()
        action.confirm(setOf(9), f.categories) shouldBe true
        f.writes.size shouldBe 1
        f.writes.single().single().let { mutation ->
            mutation.identity shouldBe f.identity
            mutation.favorite shouldBe true
            mutation.memberships shouldBe setOf(9L)
            mutation.completion shouldBe null
            mutation.favoriteAddedAtUtcMs?.let { it > 0 } shouldBe true
        }
        action.confirm(setOf(9), f.categories) shouldBe false
        f.writes.size shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private favorite and membership edits persist durably and privacy ABA invalidates old action`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack, backgroundScope, private = true)
        val action = f.action()
        action.confirm(setOf(9), f.categories) shouldBe true
        f.writes.size shouldBe 1
        f.writes.single().single().let { mutation ->
            mutation.identity shouldBe f.identity
            mutation.favorite shouldBe true
            mutation.memberships shouldBe setOf(9L)
            mutation.favoriteAddedAtUtcMs?.let { it > 0 } shouldBe true
        }
        ContentPrivacyBoundary.change { f.private.value = false }
        action.confirm(setOf(9), f.categories) shouldBe false
        f.writes.size shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `changed displayed category values reject even an already favorite row`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val action = f.action(favorite = true)
        val changed = f.categories.map { it.copy(name = "renamed after preview") }
        action.confirm(setOf(9), changed) shouldBe false
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same category ID from a new physical life rejects the entire favorite confirmation`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val action = f.action()
        coEvery { SecondaryContentRows.categoryLifetimes(stack) } returns mapOf(9L to "replacement-life")
        action.confirm(setOf(9), f.categories) shouldBe false
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an unknown selected category is rejected before filtering and does not add favorite`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val action = f.action()
        action.confirm(setOf(0, 9, 999), f.categories) shouldBe false
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending default references cannot authorize an automatic category decision`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val references = mockk<CategoryReferenceUse>()
        every { references.isCurrent() } returns false
        val action = f.action(references = references)
        action.confirm(setOf(9), f.categories, usingDefault = true) shouldBe false
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `writer rollback keeps the same combined mutation for the exact retry`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val action = f.action()
        f.fail = true
        assertThrows<IllegalStateException> { action.confirm(setOf(9), f.categories) }
        f.writes.size shouldBe 1
        f.fail = false
        action.confirm(setOf(9), f.categories) shouldBe true
        f.writes.size shouldBe 2
        f.writes[0] shouldBe f.writes[1]
        action.confirm(emptySet(), f.categories) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a provider ABA action cannot consume or invalidate a freshly observed owner`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val old = f.action()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        val fresh = f.action()
        old.confirm(setOf(9), f.categories) shouldBe false
        fresh.isCurrent shouldBe true
        fresh.confirm(setOf(9), f.categories) shouldBe true
        f.writes.size shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelling during private revalidation cannot publish the discarded confirmation`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope, private = true)
        val action = f.action()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var checks = 0
        coEvery { SecondaryContentRows.current(stack, any()) } coAnswers {
            if (++checks == 2) {
                entered.complete(Unit)
                resume.await()
            }
            true
        }
        val confirmation = async(start = CoroutineStart.UNDISPATCHED) { action.confirm(setOf(9), f.categories) }
        entered.await()
        action.cancel()
        resume.complete(Unit)
        confirmation.await() shouldBe false
        f.context.project(f.identity) shouldBe null
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `default witness invalidated while writer waits rejects the entire combined write`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        var referencesCurrent = true
        val references = mockk<CategoryReferenceUse>()
        every { references.isCurrent() } answers { referencesCurrent }
        val action = f.action(references = references)
        f.beforeWrite = { referencesCurrent = false }
        assertThrows<IllegalStateException> {
            action.confirm(setOf(9), f.categories, usingDefault = true)
        }
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late displayed category changes reject private confirmation before writing`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope, private = true)
        val action = f.action()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { SecondaryContentRows.categoryLifetimes(stack) } coAnswers {
            entered.complete(Unit)
            resume.await()
            mapOf(9L to "replacement-life")
        }
        val confirmation = async(start = CoroutineStart.UNDISPATCHED) { action.confirm(setOf(9), f.categories) }
        entered.await()
        f.writes shouldBe emptyList()
        resume.complete(Unit)
        confirmation.await() shouldBe false
        f.writes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `renewal waits for an old private physical check and its late callback cannot affect the new owner`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack, backgroundScope, private = true)
        val child = f.identity.copy(itemId = 11, itemUrl = "/child")
        f.context.observe(listOf(f.identity, child)) shouldBe true
        val old = f.action()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var checks = 0
        coEvery { SecondaryContentRows.current(stack, any()) } coAnswers {
            if (++checks == 1) {
                entered.complete(Unit)
                resume.await()
                false
            } else {
                true
            }
        }
        val oldMutation = async(start = CoroutineStart.UNDISPATCHED) {
            f.context.mutatePrivate(
                old.selection,
                listOf(SecondaryContentMutation(child, completion = true)),
            )
        }
        entered.await()
        ContentPrivacyBoundary.change { Unit }
        val renewal = async(start = CoroutineStart.UNDISPATCHED) { f.action() }
        renewal.isCompleted shouldBe false
        resume.complete(Unit)
        oldMutation.await() shouldBe false
        val fresh = renewal.await()
        fresh.confirm(setOf(9), f.categories) shouldBe true
        old.confirm(setOf(9), f.categories) shouldBe false
        fresh.isCurrent shouldBe true
        f.writes.size shouldBe 1
        f.writes.single().single().favorite shouldBe true
    }

    private class Fixture(val stack: Stack, scope: CoroutineScope, private: Boolean = false) {
        val private = MutableStateFlow(private)
        val identity = SecondaryContentIdentity(7, 1, "/observed-title", editionGeneration = 4)
        val categories = listOf(Category(9, "Shown category", 1, 41, true, "reference"))
        val writes = mutableListOf<List<SecondaryContentMutation>>()
        var fail = false
        var beforeWrite: () -> Unit = {}
        val context = SecondaryContentContext(
            stack,
            scope,
            { this.private.value },
            { this.private },
            onBlocked = {},
            legacyWriter = {
                SecondaryContentWriter { mutations, current ->
                    beforeWrite()
                    check(current())
                    writes += mutations
                    check(!fail) { "transaction rolled back" }
                }
            },
        )

        suspend fun action(
            favorite: Boolean = false,
            references: CategoryReferenceUse? = null,
        ): HistoryLibraryAction {
            context.observe(listOf(identity)) shouldBe true
            return HistoryLibraryAction(
                context,
                requireNotNull(context.capture(listOf(identity))),
                stack,
                categories,
                mapOf(9L to "observed-life"),
                emptySet(),
                favorite,
                references,
                9,
            )
        }
    }
}
