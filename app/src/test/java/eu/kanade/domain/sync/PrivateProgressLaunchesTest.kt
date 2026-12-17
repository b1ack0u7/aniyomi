package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class PrivateProgressLaunchesTest {
    private val sessions = mutableListOf<PrivateProgressSession>()
    private val first = PrivateProgressSession.Item(12, 31, "/first")
    private val second = PrivateProgressSession.Item(13, 31, "/second")

    @AfterEach
    fun detach() {
        sessions.forEach(PrivateProgressSession::close)
        Stack.entries.forEach { PrivateProgressLaunches.consume(it) }
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `one pending launch per stack keeps the original request and consumption cannot replay it`(stack: Stack) {
        val session = session(stack)
        val offered = PrivateProgressLaunches.offer(session, first)
        offered.titleId shouldBe 31L
        offered.itemId shouldBe 12L
        (offered.session === session) shouldBe true
        assertThrows<IllegalStateException> { PrivateProgressLaunches.offer(session, second) }
        (PrivateProgressLaunches.consume(stack) === offered) shouldBe true
        PrivateProgressLaunches.consume(stack) shouldBe null
        val next = PrivateProgressLaunches.offer(session, second)
        (PrivateProgressLaunches.consume(stack) === next) shouldBe true
        next.itemId shouldBe 13L
    }

    @Test
    fun `manga and anime have independent pending lanes and preserve their own session reference`() {
        val manga = PrivateProgressLaunches.offer(session(Stack.MANGA), first)
        val anime = PrivateProgressLaunches.offer(session(Stack.ANIME), second)
        (PrivateProgressLaunches.consume(Stack.ANIME) === anime) shouldBe true
        PrivateProgressLaunches.consume(Stack.ANIME) shouldBe null
        (PrivateProgressLaunches.consume(Stack.MANGA) === manga) shouldBe true
        PrivateProgressLaunches.consume(Stack.MANGA) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `consuming the wrong activity stack does not drain another stack request`(stack: Stack) {
        val request = PrivateProgressLaunches.offer(session(stack), first)
        val other = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA
        PrivateProgressLaunches.consume(other) shouldBe null
        (PrivateProgressLaunches.consume(stack) === request) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `another valid session cannot overwrite an existing pending launch`(stack: Stack) {
        val original = session(stack)
        val replacement = session(stack)
        val old = PrivateProgressLaunches.offer(original, first)
        assertThrows<IllegalStateException> { PrivateProgressLaunches.offer(replacement, second) }
        old.isCurrent shouldBe true
        (PrivateProgressLaunches.consume(stack) === old) shouldBe true
        val next = PrivateProgressLaunches.offer(replacement, second)
        (PrivateProgressLaunches.consume(stack) === next) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `canceling a consumed request cannot cancel a newer request in the same lane`(stack: Stack) {
        val session = session(stack)
        val old = PrivateProgressLaunches.offer(session, first)
        (PrivateProgressLaunches.consume(stack) === old) shouldBe true
        val next = PrivateProgressLaunches.offer(session, second)
        PrivateProgressLaunches.cancel(old)
        (PrivateProgressLaunches.consume(stack) === next) shouldBe true
        PrivateProgressLaunches.consume(stack) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit cancel removes only its pending request and allows a later launch`(stack: Stack) {
        val session = session(stack)
        val request = PrivateProgressLaunches.offer(session, first)
        PrivateProgressLaunches.cancel(request)
        PrivateProgressLaunches.consume(stack) shouldBe null
        val next = PrivateProgressLaunches.offer(session, first)
        (PrivateProgressLaunches.consume(stack) === next) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `closing RAM makes its pending launch unconsumable and a new session inherits current public state`(
        stack: Stack,
    ) {
        val old = session(stack)
        old.cycle(first)
        old.reset(old.preview(first.id))
        val request = PrivateProgressLaunches.offer(old, first)
        old.close()
        request.isCurrent shouldBe false
        PrivateProgressLaunches.consume(stack) shouldBe null
        val replacement = session(stack)
        replacement.project(first, 155, true) shouldBe PrivateProgressSession.Progress(155, true)
        replacement.isCurrent(request.cycle) shouldBe false
        replacement.checkpoint(request.cycle, 999, true) shouldBe false
        val next = PrivateProgressLaunches.offer(replacement, first)
        (PrivateProgressLaunches.consume(stack) === next) shouldBe true
        PrivateProgressLaunches.consume(stack) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a reset after offering a launch invalidates that old cycle before activity consumption`(stack: Stack) {
        val session = session(stack)
        val request = PrivateProgressLaunches.offer(session, first)
        session.reset(session.preview(first.id))
        request.isCurrent shouldBe false
        PrivateProgressLaunches.consume(stack) shouldBe null
        val fresh = PrivateProgressLaunches.offer(session, first)
        fresh.isCurrent shouldBe true
        (fresh.cycle != request.cycle) shouldBe true
        (PrivateProgressLaunches.consume(stack) === fresh) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired pending origin blocks replacement until its empty action is consumed`(stack: Stack) {
        var oldPrivate = true
        val old = session(stack) { oldPrivate }
        val request = PrivateProgressLaunches.offer(old, first)
        oldPrivate = false
        val replacement = session(stack)
        assertThrows<IllegalStateException> { PrivateProgressLaunches.offer(replacement, second) }
        request.isCurrent shouldBe false
        PrivateProgressLaunches.consume(stack) shouldBe null
        val fresh = PrivateProgressLaunches.offer(replacement, second)
        (PrivateProgressLaunches.consume(stack) === fresh) shouldBe true
        oldPrivate = true
        request.isCurrent shouldBe false
        PrivateProgressLaunches.consume(stack) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA invalidates pending launch without observing the intermediate provider`(stack: Stack) {
        val provider = ContentSyncProvider { _, _, _ -> error("Private launch must not query provider") }
        ContentSessions.provider = provider
        val request = PrivateProgressLaunches.offer(session(stack), first)
        ContentSessions.provider = null
        ContentSessions.provider = provider
        PrivateProgressLaunches.consume(stack) shouldBe null
        request.isCurrent shouldBe false
        PrivateProgressLaunches.consume(stack) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `effective privacy exit makes a pending launch unconsumable while unrelated boundary bump preserves it`(
        stack: Stack,
    ) {
        var private = true
        val request = PrivateProgressLaunches.offer(session(stack) { private }, first)
        ContentPrivacyBoundary.change { Unit }
        request.isCurrent shouldBe true
        ContentPrivacyBoundary.change { private = false }
        PrivateProgressLaunches.consume(stack) shouldBe null
        request.isCurrent shouldBe false
        PrivateProgressLaunches.consume(stack) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `two concurrent offers have exactly one winner and activity consumption remains single use`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val session = session(stack)
        val start = CompletableDeferred<Unit>()
        val offers = List(2) {
            async(Dispatchers.Default) {
                start.await()
                runCatching { PrivateProgressLaunches.offer(session, first) }
            }
        }
        start.complete(Unit)
        val results = offers.awaitAll()
        results.count { it.isSuccess } shouldBe 1
        results.count { it.isFailure } shouldBe 1
        val winner = results.single { it.isSuccess }.getOrThrow()
        (PrivateProgressLaunches.consume(stack) === winner) shouldBe true
        PrivateProgressLaunches.consume(stack) shouldBe null
    }

    private fun session(stack: Stack, privateNow: () -> Boolean = { true }) =
        PrivateProgressSession(stack, 31, 5, "/title", privateNow).also { sessions += it }
}
