package eu.kanade.tachiyomi.ui.player

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PlayerSurfaceActionsTest {
    @Test
    fun `native supplier waits until a surface is ready`() {
        var ready = false
        var queries = 0
        val actions = PlayerSurfaceActions { ready }
        actions.request(PlayerSurfaceActions.Update.PIP) {
            check(ready)
            queries++
        }
        actions.flush()
        queries shouldBe 0
        ready = true
        actions.flush()
        queries shouldBe 1
    }

    @Test
    fun `volume only reset flushes once without any PiP request`() {
        var ready = false
        var resets = 0
        val actions = PlayerSurfaceActions { ready }
        actions.request(PlayerSurfaceActions.Update.VOLUME) { resets++ }
        actions.flush()
        resets shouldBe 0
        ready = true
        actions.flush()
        actions.flush()
        resets shouldBe 1
    }

    @Test
    fun `new presentation replaces an older deferred presentation`() {
        var ready = false
        val rendered = mutableListOf<String>()
        val actions = PlayerSurfaceActions { ready }
        actions.request(PlayerSurfaceActions.Update.PIP) { rendered += "old" }
        actions.request(PlayerSurfaceActions.Update.PIP) { rendered += "current" }
        ready = true
        actions.flush()
        rendered shouldBe listOf("current")
    }

    @Test
    fun `clear drops deferred native work`() {
        var ready = false
        var calls = 0
        val actions = PlayerSurfaceActions { ready }
        actions.request(PlayerSurfaceActions.Update.PIP) { calls++ }
        actions.request(PlayerSurfaceActions.Update.VOLUME) { calls++ }
        actions.clear()
        ready = true
        actions.flush()
        calls shouldBe 0
    }

    @Test
    fun `destroyed owner never applies a late update`() {
        var ready = false
        var calls = 0
        val actions = PlayerSurfaceActions { ready }
        actions.request(PlayerSurfaceActions.Update.VOLUME) { calls++ }
        actions.close()
        ready = true
        actions.request(PlayerSurfaceActions.Update.PIP) { calls++ }
        actions.flush()
        calls shouldBe 0
    }

    @Test
    fun `replacement closes old work while a new owner can update`() {
        var ready = false
        var oldCalls = 0
        var newCalls = 0
        val previous = PlayerSurfaceActions { ready }
        previous.request(PlayerSurfaceActions.Update.VOLUME) { oldCalls++ }
        previous.close()
        val replacement = PlayerSurfaceActions { ready }
        replacement.request(PlayerSurfaceActions.Update.VOLUME) { newCalls++ }
        ready = true
        previous.flush()
        replacement.flush()
        oldCalls shouldBe 0
        newCalls shouldBe 1
    }

    @Test
    fun `surface lost during one update defers remaining native work`() {
        var ready = false
        var resets = 0
        val actions = PlayerSurfaceActions { ready }
        actions.request(PlayerSurfaceActions.Update.PIP) { ready = false }
        actions.request(PlayerSurfaceActions.Update.VOLUME) { resets++ }
        ready = true
        actions.flush()
        resets shouldBe 0
        ready = true
        actions.flush()
        actions.flush()
        resets shouldBe 1
    }

    @Test
    fun `closing owner inside update prevents remaining work`() {
        var ready = false
        var resets = 0
        val actions = PlayerSurfaceActions { ready }
        actions.request(PlayerSurfaceActions.Update.PIP) { actions.close() }
        actions.request(PlayerSurfaceActions.Update.VOLUME) { resets++ }
        ready = true
        actions.flush()
        resets shouldBe 0
    }

    @Test
    fun `a ready surface updates immediately without leaving a duplicate`() {
        var calls = 0
        val actions = PlayerSurfaceActions { true }
        actions.request(PlayerSurfaceActions.Update.PIP) { calls++ }
        actions.flush()
        calls shouldBe 1
    }
}
