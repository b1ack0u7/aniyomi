package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import io.kotest.matchers.shouldBe
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class SecondaryRouteGateTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `public legacy route is available without installing sync state`() {
        val generation = ContentSessions.providerGeneration
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
        gate.allow() shouldBe true
        ContentSessions.provider shouldBe null
        ContentSessions.providerGeneration shouldBe generation
    }

    @Test
    fun `private origin never becomes public when mode is disabled`() {
        var private = true
        var blocked = 0
        val gate = SecondaryRouteGate(privateNow = { private }, onBlocked = { blocked++ })
        gate.allow() shouldBe false
        private = false
        gate.allow() shouldBe false
        blocked shouldBe 2
    }

    @Test
    fun `public view closes permanently when private mode changes twice`() = runBlocking<Unit> {
        val mode = MutableStateFlow(false)
        val gate = SecondaryRouteGate(privateNow = { mode.value }, onBlocked = {}).watch(this, mode)
        mode.value = true
        yield()
        mode.value = false
        yield()
        gate.allow() shouldBe false
        gate.close()
    }

    @Test
    fun `closed view rejects late callbacks`() {
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
        gate.close()
        gate.allow() shouldBe false
    }

    @Test
    fun `pending route rejects installed provider even when no target would be returned`() {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
        gate.allow() shouldBe false
    }

    @Test
    fun `provider transition back to null does not resurrect callback`() {
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
        ContentSessions.provider = mockk<ContentSyncProvider>()
        ContentSessions.provider = null
        gate.allow() shouldBe false
    }

    @Test
    fun `connected route may use provider but rejects a changed generation`() {
        ContentSessions.provider = mockk<ContentSyncProvider>()
        val gate = SecondaryRouteGate(privateNow = { false }, allowScoped = true, onBlocked = {})
        gate.allow() shouldBe true
        ContentSessions.provider = ContentSessions.provider
        gate.allow() shouldBe false
    }

    @Test
    fun `reused parent id with different url closes permanently`() {
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
        gate.observeIdentity(3, 1, "/a") shouldBe true
        gate.observeIdentity(3, 1, "/b") shouldBe false
        gate.observeIdentity(3, 1, "/a") shouldBe false
        gate.allow() shouldBe false
    }

    @Test
    fun `reused parent id with different source closes permanently`() {
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
        gate.observeIdentity(3, 1, "/a") shouldBe true
        gate.observeIdentity(3, 2, "/a") shouldBe false
        gate.allow() shouldBe false
    }

    @Test
    fun `public refresh with same identity keeps route available`() {
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
        repeat(3) { gate.observeIdentity(3, 1, "/a") shouldBe true }
        gate.allow() shouldBe true
    }

    @Test
    fun `private source intent cannot use an otherwise public view`() {
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
        gate.allow(privateIntent = true) shouldBe false
    }

    @Test
    fun `privacy epoch closes callbacks even when conflated mode currently equals initial mode`() {
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
        ContentPrivacyBoundary.invalidate()
        gate.allow() shouldBe false
    }

    @Test
    fun `default dispatch reports stale before incognito and sync route`() {
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        try {
            justRun { showStaleViewBlocked() }
            justRun { showIncognitoBlocked() }
            justRun { showSyncRouteBlocked() }
            justRun { showSecondaryRouteBlocked() }

            val closedGate = SecondaryRouteGate(privateNow = { false })
            closedGate.close()
            closedGate.allow() shouldBe false
            verify(exactly = 1) { showStaleViewBlocked() }

            var flippedPrivate = true
            val flippedGate = SecondaryRouteGate(privateNow = { flippedPrivate })
            flippedPrivate = false
            flippedGate.allow() shouldBe false
            verify(exactly = 2) { showStaleViewBlocked() }
            verify(exactly = 0) { showIncognitoBlocked() }

            val privateGate = SecondaryRouteGate(privateNow = { true })
            privateGate.allow() shouldBe false
            verify(exactly = 1) { showIncognitoBlocked() }

            val publicGate = SecondaryRouteGate(privateNow = { false })
            publicGate.allow(privateIntent = true) shouldBe false
            verify(exactly = 2) { showIncognitoBlocked() }

            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            val syncGate = SecondaryRouteGate(privateNow = { false }, allowScoped = false)
            syncGate.allow() shouldBe false
            verify(exactly = 1) { showSyncRouteBlocked() }
            verify(exactly = 0) { showSecondaryRouteBlocked() }
        } finally {
            unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        }
    }

    @Test
    fun `allowCommitted survives screen disposal when context is unchanged but rejects context drift`() {
        mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        try {
            justRun { showStaleViewBlocked() }
            justRun { showIncognitoBlocked() }
            justRun { showSyncRouteBlocked() }

            var privateNow = false
            val gate = SecondaryRouteGate(privateNow = { privateNow })
            gate.allow() shouldBe true
            gate.close()
            gate.allowCommitted() shouldBe true

            privateNow = true
            gate.allowCommitted() shouldBe false
            verify(exactly = 1) { showStaleViewBlocked() }

            val epochGate = SecondaryRouteGate(privateNow = { false })
            epochGate.allow() shouldBe true
            epochGate.close()
            ContentPrivacyBoundary.invalidate()
            epochGate.allowCommitted() shouldBe false
            verify(exactly = 2) { showStaleViewBlocked() }

            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            val syncGate = SecondaryRouteGate(privateNow = { false }, allowScoped = false)
            syncGate.allowCommitted() shouldBe false
            verify(exactly = 1) { showSyncRouteBlocked() }
        } finally {
            unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
        }
    }
}
