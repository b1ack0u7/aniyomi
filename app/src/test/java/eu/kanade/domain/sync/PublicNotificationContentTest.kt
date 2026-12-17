package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class PublicNotificationContentTest {
    @BeforeEach
    fun setup() {
        ContentSessions.provider = null
        mockkObject(SecondaryContentRows, NotificationContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { NotificationContentRows.eligible(any(), any()) } returns true
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(SecondaryContentRows, NotificationContentRows)
        ContentSessions.provider = null
    }

    private fun items() = (8L..9L).map {
        SecondaryContentIdentity(7, 1, "/title", it, "/item/$it", 10, it + 10, emptySet(), emptySet())
    }

    private suspend fun PublicNotificationActions.capture(
        stack: Stack,
        scope: CoroutineScope,
        mode: MutableStateFlow<Boolean> = MutableStateFlow(false),
        write: (List<SecondaryContentMutation>) -> Unit = {},
    ) = captureContent(
        stack, 7, 1, "/title", { mode.value }, mode, scope, items(), "complete",
        legacyWriter = {
            SecondaryContentWriter { mutations, current ->
                check(current())
                write(mutations)
            }
        },
    )

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `completion retains full original selection and consumes effects once`(stack: Stack) =
        runBlocking<Unit> {
            val actions = PublicNotificationActions()
            val writes = mutableListOf<List<SecondaryContentMutation>>()
            val token = actions.capture(stack, this, write = { writes += it }).shouldNotBeNull()
            val origin = actions.take(token, stack, 7, items().map { it.itemUrl!! }.toSet(), "complete")
                .shouldNotBeNull()
            val batch = origin.complete(listOf(items().first())).shouldNotBeNull()
            var effects = 0
            origin.commit({ origin.context!!.commit(batch) }, { if (batch.permitsEffects) effects++ }) shouldBe true
            origin.commit({ error("duplicate commit") }, { effects++ }) shouldBe false
            writes shouldBe listOf(
                listOf(
                    SecondaryContentMutation(
                        items().first(),
                        completion = true,
                        observedNotificationSelection = items(),
                    ),
                ),
            )
            effects shouldBe 1
            actions.take(token, stack, 7, items().map { it.itemUrl!! }.toSet(), "complete") shouldBe null
            origin.close()
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `changed original no-op member rejects before preparing remaining member`(stack: Stack) = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(stack, this).shouldNotBeNull()
        val origin = actions.take(token, stack, 7, items().map { it.itemUrl!! }.toSet(), "complete")
            .shouldNotBeNull()
        coEvery { SecondaryContentRows.current(stack, items()) } returns false
        origin.complete(listOf(items().first())) shouldBe null
        origin.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `replacement closes previous nonce and cancellation closes current nonce`(stack: Stack) = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val first = actions.capture(stack, this).shouldNotBeNull()
        val second = actions.capture(stack, this).shouldNotBeNull()
        (first == second) shouldBe false
        actions.take(first, stack, 7, items().map { it.itemUrl!! }.toSet(), "complete") shouldBe null
        actions.cancel(second)
        actions.take(second, stack, 7, items().map { it.itemUrl!! }.toSet(), "complete") shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy epoch invalidates physical origin without collector scheduling`(stack: Stack) = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(stack, this).shouldNotBeNull()
        ContentPrivacyBoundary.invalidate()
        actions.take(token, stack, 7, items().map { it.itemUrl!! }.toSet(), "complete") shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private capture replaces public token without retaining private payload`(stack: Stack) = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val first = actions.capture(stack, this).shouldNotBeNull()
        actions.capture(stack, this, MutableStateFlow(true)) shouldBe null
        actions.take(first, stack, 7, items().map { it.itemUrl!! }.toSet(), "complete") shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `process memory loss never fabricates physical context`(stack: Stack) = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(stack, this).shouldNotBeNull()
        PublicNotificationActions().take(
            token,
            stack,
            7,
            items().map { it.itemUrl!! }.toSet(),
            "complete",
        ) shouldBe null
        actions.cancel(token)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `notification replacement expires omitted actions and old owners cannot capture`(stack: Stack) =
        runBlocking<Unit> {
            val actions = PublicNotificationActions()
            val owner = actions.beginNotification(stack, 7)
            val download = actions.captureContent(
                stack, 7, 1, "/title", { false }, MutableStateFlow(false), this, items(), "download",
                captureCurrent = { actions.current(owner) },
            ).shouldNotBeNull()
            val next = actions.beginNotification(stack, 7)
            actions.take(download, stack, 7, items().map { it.itemUrl!! }.toSet(), "download") shouldBe null
            actions.captureContent(
                stack, 7, 1, "/title", { false }, MutableStateFlow(false), this, items(), "complete",
                captureCurrent = { actions.current(owner) },
            ) shouldBe null
            val mark = actions.captureContent(
                stack, 7, 1, "/title", { false }, MutableStateFlow(false), this, items(), "complete",
                captureCurrent = { actions.current(next) },
            ).shouldNotBeNull()
            actions.currentTokens(stack, 7, owner).toList() shouldBe emptyList()
            actions.currentTokens(stack, 7, next).toList() shouldBe listOf(mark)
            actions.cancel(mark)
        }
}
