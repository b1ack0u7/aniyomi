package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.Stack
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class PublicNotificationActionsTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    private fun PublicNotificationActions.capture(scope: CoroutineScope, mode: MutableStateFlow<Boolean>) = capture(
        Stack.MANGA,
        7,
        1,
        "/public",
        { mode.value },
        mode,
        scope,
    )

    @Test
    fun `public token can be consumed only once`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        val origin = actions.take(token, Stack.MANGA, 7).shouldNotBeNull()
        origin.url shouldBe "/public"
        actions.take(token, Stack.MANGA, 7) shouldBe null
        origin.gate.close()
    }

    @Test
    fun `private notification does not retain an origin or publish after mode exit`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val mode = MutableStateFlow(true)
        val token = actions.capture(this, mode)
        token shouldBe null
        mode.value = false
        actions.take(token, Stack.MANGA, 7) shouldBe null
    }

    @Test
    fun `public notification closes after private transition and remains closed on exit`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val mode = MutableStateFlow(false)
        val token = actions.capture(this, mode).shouldNotBeNull()
        mode.value = true
        yield()
        mode.value = false
        yield()
        actions.take(token, Stack.MANGA, 7) shouldBe null
    }

    @Test
    fun `callback cannot move across stacks`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        actions.take(token, Stack.ANIME, 7) shouldBe null
        actions.take(token, Stack.MANGA, 7) shouldBe null
    }

    @Test
    fun `callback cannot move to another parent`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        actions.take(token, Stack.MANGA, 8) shouldBe null
    }

    @Test
    fun `process memory loss invalidates previous buttons`() = runBlocking<Unit> {
        val before = PublicNotificationActions()
        val token = before.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        PublicNotificationActions().take(token, Stack.MANGA, 7) shouldBe null
        before.take(token, Stack.MANGA, 7).shouldNotBeNull().gate.close()
    }

    @Test
    fun `provider change invalidates public notification even if changed back`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        actions.take(token, Stack.MANGA, 7) shouldBe null
    }

    @Test
    fun `pending scope does not capture a notification mutation token`() = runBlocking<Unit> {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        PublicNotificationActions().capture(this, MutableStateFlow(false)) shouldBe null
    }

    @Test
    fun `bounded eviction closes old origins without affecting the latest public token`() = runBlocking<Unit> {
        val actions = PublicNotificationActions(capacity = 1)
        val old = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        val current = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        actions.take(old, Stack.MANGA, 7) shouldBe null
        actions.take(current, Stack.MANGA, 7).shouldNotBeNull().gate.close()
    }

    @Test
    fun `notification effects follow a successful commit and are not duplicated`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        val origin = actions.take(token, Stack.MANGA, 7).shouldNotBeNull()
        val calls = mutableListOf<String>()
        origin.commit({ calls += "commit" }, { calls += "effect" }) shouldBe true
        origin.commit({ calls += "extra commit" }, { calls += "extra effect" }) shouldBe false
        calls shouldBe listOf("commit", "effect")
        origin.gate.close()
    }

    @Test
    fun `notification rollback never runs effects`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        val origin = actions.take(token, Stack.MANGA, 7).shouldNotBeNull()
        var effects = 0
        shouldThrow<IllegalStateException> {
            origin.commit({ error("rollback") }, { effects++ })
        }
        effects shouldBe 0
        origin.gate.close()
    }

    @Test
    fun `closed notification does not call persistence or effects`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        val origin = actions.take(token, Stack.MANGA, 7).shouldNotBeNull()
        origin.gate.close()
        var calls = 0
        origin.commit({ calls++ }, { calls++ }) shouldBe false
        calls shouldBe 0
    }

    @Test
    fun `mode invalidation during public write suppresses following effects`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val mode = MutableStateFlow(false)
        val token = actions.capture(this, mode).shouldNotBeNull()
        val origin = actions.take(token, Stack.MANGA, 7).shouldNotBeNull()
        var writes = 0
        var effects = 0
        origin.commit({
            writes++
            mode.value = true
        }, { effects++ }) shouldBe true
        writes shouldBe 1
        effects shouldBe 0
        origin.gate.close()
    }

    @Test
    fun `token rejects changed child selection or changed action`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val mode = MutableStateFlow(false)
        val first = actions.capture(
            Stack.ANIME, 8, 1, "/public", { mode.value }, mode, this, setOf("/episode1"), "seen",
        ).shouldNotBeNull()
        actions.take(first, Stack.ANIME, 8, setOf("/episode2"), "seen") shouldBe null
        val second = actions.capture(
            Stack.ANIME, 8, 1, "/public", { mode.value }, mode, this, setOf("/episode1"), "seen",
        ).shouldNotBeNull()
        actions.take(second, Stack.ANIME, 8, setOf("/episode1"), "download") shouldBe null
    }

    @Test
    fun `privacy epoch invalidates public notification without requiring a collector yield`() = runBlocking<Unit> {
        val actions = PublicNotificationActions()
        val token = actions.capture(this, MutableStateFlow(false)).shouldNotBeNull()
        ContentPrivacyBoundary.invalidate()
        actions.take(token, Stack.MANGA, 7) shouldBe null
    }
}
