package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.SecondaryContentBatch
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

class SecondaryCallbackRaceTest {
    enum class Transition { GLOBAL, SOURCE, PROVIDER }

    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @MethodSource("transitions")
    fun `a public callback suspended across renewal cannot prepare in the replacement context`(
        stack: Stack,
        transition: Transition,
    ) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.identity)) shouldBe true
        val old = f.context.capture(listOf(f.identity))!!
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var prepared: SecondaryContentBatch? = null
        val callback = async(start = CoroutineStart.UNDISPATCHED) {
            f.context.mutate(old) {
                entered.complete(Unit)
                resume.await()
                prepared = f.context.prepare(old, listOf(SecondaryContentMutation(f.identity, bookmark = true)))
                prepared?.let { f.context.commit(it) }
            }
        }
        entered.await()
        when (transition) {
            Transition.GLOBAL -> ContentPrivacyBoundary.change {
                f.global.value = true
                f.global.value = false
            }
            Transition.SOURCE -> ContentPrivacyBoundary.change {
                f.source.value = true
                f.source.value = false
            }
            Transition.PROVIDER -> {
                ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
                ContentSessions.provider = null
            }
        }
        f.context.observe(listOf(f.identity)) shouldBe true
        val fresh = f.context.capture(listOf(f.identity))!!
        resume.complete(Unit)
        callback.await()
        prepared shouldBe null
        f.writes shouldBe 0
        f.context.current(fresh) shouldBe true
        val publicControl = f.context.prepare(fresh, listOf(SecondaryContentMutation(f.identity, bookmark = true)))!!
        f.context.commit(publicControl) shouldBe true
        f.writes shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an old callback cannot observe new children or invalidate a freshly rendered owner`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.identity)) shouldBe true
        val old = f.context.capture(listOf(f.identity))!!
        ContentPrivacyBoundary.change {
            f.global.value = true
            f.global.value = false
        }
        f.context.observe(listOf(f.identity)) shouldBe true
        val fresh = f.context.capture(listOf(f.identity))!!
        val newChild = f.identity.copy(itemId = 32, itemUrl = "/new-child")
        f.context.observeFor(old, listOf(newChild)) shouldBe false
        f.context.capture(listOf(newChild)) shouldBe null
        f.context.current(fresh) shouldBe true
        f.context.observeFor(fresh, listOf(newChild)) shouldBe true
        f.context.capture(listOf(newChild))!!.isPrivate shouldBe false
        f.writes shouldBe 0
    }

    private class Fixture(stack: Stack, scope: CoroutineScope) {
        val identity = SecondaryContentIdentity(30, 1, "/parent", 31, "/child")
        val global = MutableStateFlow(false)
        val source = MutableStateFlow(false)
        var writes = 0
        val context = SecondaryContentContext(
            stack,
            scope,
            { id -> global.value || id != null && source.value },
            { id -> combine(global, source) { global, source -> global || id != null && source } },
            onBlocked = {},
            legacyWriter = {
                SecondaryContentWriter { _, current ->
                    check(current())
                    writes++
                }
            },
        )
    }

    companion object {
        @JvmStatic
        fun transitions(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            Transition.entries.map { Arguments.of(stack, it) }
        }.stream()
    }
}
