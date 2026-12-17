package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class NotificationHandoffTest {
    private val tokens = mutableListOf<String>()

    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        mockkObject(SecondaryContentRows, NotificationContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { NotificationContentRows.eligible(any(), any()) } returns true
    }

    @AfterEach
    fun cleanup() {
        tokens.forEach(NotificationMutationOrigins.actions::cancel)
        ContentSessions.provider = null
        unmockkObject(SecondaryContentRows, NotificationContentRows)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `replacement while a validated dispatch waits for its caller queue cannot open the new physical row`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack)
        val token = f.capture(backgroundScope)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var physical = true
        coEvery { NotificationContentRows.dispatchCurrent(stack, any(), any()) } coAnswers {
            secondArg<List<SecondaryContentIdentity>>() shouldBe listOf(f.identity)
            physical && thirdArg<() -> Boolean>().invoke()
        }
        var opened = 0
        val dispatch = async(start = CoroutineStart.UNDISPATCHED) {
            NotificationNavigation.dispatch(token, f.action) { origin ->
                entered.complete(Unit)
                resume.await()
                NotificationNavigation.handoff(origin, { true }) {
                    opened++
                    true
                }
            }
        }
        entered.await()
        physical = false
        resume.complete(Unit)
        dispatch.await() shouldBe false
        opened shouldBe 0
        coVerify(exactly = 1) { NotificationContentRows.dispatchCurrent(stack, listOf(f.identity), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `final SQL validation uses IO but Activity liveness and exact public open remain on the caller thread`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack, title = true)
        val token = f.capture(backgroundScope)
        val caller = Thread.currentThread()
        coEvery { NotificationContentRows.dispatchCurrent(stack, any(), any()) } coAnswers {
            (Thread.currentThread() === caller) shouldBe false
            secondArg<List<SecondaryContentIdentity>>() shouldBe listOf(f.identity)
            thirdArg<() -> Boolean>().invoke() shouldBe true
            true
        }
        var aliveChecks = 0
        var opened = 0
        NotificationNavigation.dispatch(token, f.action) { origin ->
            NotificationNavigation.handoff(
                origin,
                isAlive = {
                    Thread.currentThread() shouldBe caller
                    aliveChecks++
                    true
                },
            ) {
                Thread.currentThread() shouldBe caller
                origin.selection?.identities shouldBe listOf(f.identity)
                opened++
                true
            }
        } shouldBe true
        (aliveChecks >= 2) shouldBe true
        opened shouldBe 1
        coVerify(exactly = 1) { NotificationContentRows.dispatchCurrent(stack, listOf(f.identity), any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy changing after the SQL guard began rejects before public Activity handoff`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val token = f.capture(backgroundScope)
        coEvery { NotificationContentRows.dispatchCurrent(stack, any(), any()) } coAnswers {
            thirdArg<() -> Boolean>().invoke() shouldBe true
            ContentPrivacyBoundary.change { f.private.value = true }
            true
        }
        var opened = 0
        NotificationNavigation.dispatch(token, f.action) { origin ->
            NotificationNavigation.handoff(origin, { true }) {
                opened++
                true
            }
        } shouldBe false
        opened shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `Activity destroyed during the SQL guard cannot open after that guard completes`(stack: Stack) = runTest {
        val f = Fixture(stack)
        val token = f.capture(backgroundScope)
        val caller = Thread.currentThread()
        var alive = true
        coEvery { NotificationContentRows.dispatchCurrent(stack, any(), any()) } coAnswers {
            thirdArg<() -> Boolean>().invoke() shouldBe true
            alive = false
            true
        }
        var opened = 0
        NotificationNavigation.dispatch(token, f.action) { origin ->
            NotificationNavigation.handoff(
                origin,
                isAlive = {
                    Thread.currentThread() shouldBe caller
                    alive
                },
            ) {
                opened++
                true
            }
        } shouldBe false
        opened shouldBe 0
    }

    private inner class Fixture(val stack: Stack, title: Boolean = false) {
        val private = MutableStateFlow(false)
        val action = if (title) NotificationNavigation.OPEN_TITLE else NotificationNavigation.OPEN_ITEM
        val identity = if (title) {
            SecondaryContentIdentity(7017, 1, "/title", editionGeneration = 10, editionBindings = emptySet())
        } else {
            SecondaryContentIdentity(7017, 1, "/title", 8017, "/item", 10, 20, emptySet(), emptySet())
        }

        suspend fun capture(scope: CoroutineScope): String = NotificationMutationOrigins.actions.captureNavigation(
            stack, identity.editionId, identity.sourceId, identity.url, { private.value }, private, scope,
            identity, action,
        ).shouldNotBeNull().also { tokens += it }
    }
}
