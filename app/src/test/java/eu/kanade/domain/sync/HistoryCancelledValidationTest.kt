package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.model.Category

class HistoryCancelledValidationTest {
    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { SecondaryContentRows.categoryLifetimes(any()) } returns emptyMap()
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        unmockkObject(SecondaryContentRows)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled validator resuming after category await cannot expire another titles newer owner`(stack: Stack) =
        runTest {
            val privacy = MutableStateFlow(false)
            val context = SecondaryContentContext(stack, backgroundScope, { false }, { privacy }, onBlocked = {})
            val oldIdentity = SecondaryContentIdentity(1, 31, "/old", editionGeneration = 1)
            val newIdentity = SecondaryContentIdentity(2, 32, "/new", editionGeneration = 2)
            context.observe(listOf(oldIdentity, newIdentity)) shouldBe true
            fun action(identity: SecondaryContentIdentity) = HistoryLibraryAction(
                context, requireNotNull(context.capture(listOf(identity))), stack, emptyList<Category>(),
                emptyMap(), emptySet(), false, null, -1,
            )
            val obsolete = action(oldIdentity)
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            coEvery { SecondaryContentRows.categoryLifetimes(stack) } coAnswers {
                entered.complete(Unit)
                resume.await()
                emptyMap()
            }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { obsolete.validate(emptyList()) }
            entered.await()
            obsolete.cancel()
            val current = action(newIdentity)
            current.isCurrent shouldBe true
            coEvery { SecondaryContentRows.current(stack, listOf(oldIdentity)) } returns false
            resume.complete(Unit)
            pending.await() shouldBe false
            current.isCurrent shouldBe true
            context.current(current.selection) shouldBe true
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled validator cannot expire another title after an awaited physical check fails`(stack: Stack) =
        runTest {
            val privacy = MutableStateFlow(false)
            val context = SecondaryContentContext(stack, backgroundScope, { false }, { privacy }, onBlocked = {})
            val oldIdentity = SecondaryContentIdentity(1, 31, "/old", editionGeneration = 1)
            val newIdentity = SecondaryContentIdentity(2, 32, "/new", editionGeneration = 2)
            context.observe(listOf(oldIdentity, newIdentity)) shouldBe true
            fun action(identity: SecondaryContentIdentity) = HistoryLibraryAction(
                context, requireNotNull(context.capture(listOf(identity))), stack, emptyList<Category>(),
                emptyMap(), emptySet(), false, null, -1,
            )
            val obsolete = action(oldIdentity)
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            coEvery { SecondaryContentRows.current(stack, listOf(oldIdentity)) } coAnswers {
                entered.complete(Unit)
                resume.await()
                false
            }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { obsolete.validate(emptyList()) }
            entered.await()
            obsolete.cancel()
            val current = action(newIdentity)
            current.isCurrent shouldBe true
            resume.complete(Unit)
            pending.await() shouldBe false
            current.isCurrent shouldBe true
            context.current(current.selection) shouldBe true
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled confirmation preparing its batch cannot expire another titles newer owner`(
        stack: Stack,
    ) = runTest {
        val privacy = MutableStateFlow(false)
        val context = SecondaryContentContext(stack, backgroundScope, { false }, { privacy }, onBlocked = {})
        val oldIdentity = SecondaryContentIdentity(1, 31, "/old", editionGeneration = 1)
        val newIdentity = SecondaryContentIdentity(2, 32, "/new", editionGeneration = 2)
        context.observe(listOf(oldIdentity, newIdentity)) shouldBe true
        fun action(identity: SecondaryContentIdentity) = HistoryLibraryAction(
            context, requireNotNull(context.capture(listOf(identity))), stack, emptyList<Category>(),
            emptyMap(), emptySet(), false, null, -1,
        )
        val obsolete = action(oldIdentity)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var checks = 0
        coEvery { SecondaryContentRows.current(stack, listOf(oldIdentity)) } coAnswers {
            if (++checks == 2) {
                entered.complete(Unit)
                resume.await()
                false
            } else {
                true
            }
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { obsolete.confirm(emptySet(), emptyList()) }
        entered.await()
        obsolete.cancel()
        val current = action(newIdentity)
        current.isCurrent shouldBe true
        resume.complete(Unit)
        pending.await() shouldBe false
        current.isCurrent shouldBe true
        context.current(current.selection) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `current validator still checks its physical identity after category await`(stack: Stack) = runTest {
        val privacy = MutableStateFlow(false)
        val context = SecondaryContentContext(stack, backgroundScope, { false }, { privacy }, onBlocked = {})
        val identity = SecondaryContentIdentity(1, 31, "/old", editionGeneration = 1)
        context.observe(listOf(identity)) shouldBe true
        val action = HistoryLibraryAction(
            context, requireNotNull(context.capture(listOf(identity))), stack, emptyList(), emptyMap(), emptySet(),
            false, null, -1,
        )
        action.validate(emptyList()) shouldBe true
        coEvery { SecondaryContentRows.current(stack, listOf(identity)) } returns false
        action.validate(emptyList()) shouldBe false
        action.isCurrent shouldBe false
    }
}
