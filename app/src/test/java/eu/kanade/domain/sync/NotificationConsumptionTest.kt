package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.nulls.shouldNotBeNull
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class NotificationConsumptionTest {
    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        mockkObject(SecondaryContentRows, NotificationContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { NotificationContentRows.eligible(any(), any()) } returns true
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        unmockkObject(SecondaryContentRows, NotificationContentRows)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late older capture cannot replace or invalidate the newest button`(stack: Stack) = runTest {
        val actions = PublicNotificationActions()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var checks = 0
        coEvery { SecondaryContentRows.current(stack, any()) } coAnswers {
            if (++checks == 1) {
                entered.complete(Unit)
                resume.await()
            }
            true
        }
        val older = async(start = CoroutineStart.UNDISPATCHED) { actions.capture(stack, backgroundScope) }
        entered.await()
        val latest = actions.capture(stack, backgroundScope).shouldNotBeNull()
        resume.complete(Unit)
        older.await() shouldBe null
        val origin = actions.take(latest, stack, 7, setOf("/first", "/second"), "complete").shouldNotBeNull()
        origin.validate() shouldBe true
        origin.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `two concurrent receivers cannot consume or commit the same public origin twice`(stack: Stack) = runTest {
        val actions = PublicNotificationActions()
        val token = actions.capture(stack, backgroundScope).shouldNotBeNull()
        val first = async { actions.take(token, stack, 7, setOf("/first", "/second"), "complete") }
        val second = async { actions.take(token, stack, 7, setOf("/first", "/second"), "complete") }
        val received = listOfNotNull(first.await(), second.await())
        received.size shouldBe 1
        val origin = received.single()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var writes = 0
        var effects = 0
        val commit = async(start = CoroutineStart.UNDISPATCHED) {
            origin.commit({
                writes++
                entered.complete(Unit)
                resume.await()
            }, { effects++ })
        }
        entered.await()
        val duplicate = async { origin.commit({ writes++ }, { effects++ }) }
        resume.complete(Unit)
        commit.await() shouldBe true
        duplicate.await() shouldBe false
        writes shouldBe 1
        effects shouldBe 1
        origin.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA while capture physical validation waits cannot publish a new origin`(stack: Stack) = runTest {
        val actions = PublicNotificationActions()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { SecondaryContentRows.current(stack, any()) } coAnswers {
            entered.complete(Unit)
            resume.await()
            true
        }
        val capturing = async(start = CoroutineStart.UNDISPATCHED) { actions.capture(stack, backgroundScope) }
        entered.await()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        resume.complete(Unit)
        capturing.await() shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new action cannot add an unobserved child to the original set`(stack: Stack) = runTest {
        val actions = PublicNotificationActions()
        val token = actions.capture(stack, backgroundScope).shouldNotBeNull()
        val origin = actions.take(token, stack, 7, setOf("/first", "/second"), "complete").shouldNotBeNull()
        origin.complete(listOf(identities().first().copy(itemId = 999, itemUrl = "/unobserved"))) shouldBe null
        origin.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled nonce cannot consume a fresh replacement or another action`(stack: Stack) = runTest {
        val actions = PublicNotificationActions()
        val old = actions.capture(stack, backgroundScope).shouldNotBeNull()
        val replacement = actions.capture(stack, backgroundScope).shouldNotBeNull()
        val download = actions.capture(stack, backgroundScope, "download").shouldNotBeNull()
        actions.cancel(old)
        actions.take(old, stack, 7, setOf("/first", "/second"), "complete") shouldBe null
        actions.take(replacement, stack, 7, setOf("/first", "/second"), "complete").shouldNotBeNull().close()
        actions.take(download, stack, 7, setOf("/first", "/second"), "download").shouldNotBeNull().close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `active collection cannot mint a mark or download button for an unincorporated catalog title`(
        stack: Stack,
    ) = runTest {
        unmockkObject(NotificationContentRows)
        val repository = mockk<SyncPersistence>()
        every { repository.scope } returns SyncScope("collection", "epoch", "device")
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(requested: Stack): SyncPersistence? =
                repository.takeIf { requested == stack }
        }
        val actions = PublicNotificationActions()
        actions.capture(stack, backgroundScope, "complete") shouldBe null
        actions.capture(stack, backgroundScope, "download") shouldBe null
    }

    private suspend fun PublicNotificationActions.capture(
        stack: Stack,
        scope: CoroutineScope,
        action: String = "complete",
    ): String? {
        val mode = MutableStateFlow(false)
        return captureContent(
            stack, 7, 1, "/title", { mode.value }, mode, scope, identities(), action,
            legacyWriter = { SecondaryContentWriter { _, current -> check(current()) } },
        )
    }

    private fun identities() = listOf("/first", "/second").mapIndexed { index, url ->
        SecondaryContentIdentity(7, 1, "/title", index + 8L, url, 10, index + 18L, emptySet(), emptySet())
    }
}
