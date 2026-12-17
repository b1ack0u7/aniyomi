package eu.kanade.tachiyomi.ui.player

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerNativeLifetimeTest {
    @Test
    fun `replacement times out while the previous player is still closing`() = runTest {
        val lifetime = PlayerNativeLifetime(backgroundScope)
        val lease = checkNotNull(lifetime.acquire(5_000))
        val unblock = CompletableDeferred<Unit>()
        lease.destroyInBackground { unblock.await() }

        lifetime.acquire(5_000) shouldBe null
        unblock.complete(Unit)
        runCurrent()

        checkNotNull(lifetime.acquire(5_000)).release()
    }

    @Test
    fun `a cancelled replacement leaves the player available after teardown`() = runTest {
        val lifetime = PlayerNativeLifetime(backgroundScope)
        val lease = checkNotNull(lifetime.acquire(5_000))
        val unblock = CompletableDeferred<Unit>()
        lease.destroyInBackground { unblock.await() }

        val replacement = async { lifetime.acquire(5_000) }
        runCurrent()
        replacement.isCompleted shouldBe false
        replacement.cancelAndJoin()

        unblock.complete(Unit)
        runCurrent()

        checkNotNull(lifetime.acquire(5_000)).release()
    }
}
