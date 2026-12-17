package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class SeasonConflictGuardTest {
    @AfterEach
    fun clearProvider() {
        ContentSessions.provider = null
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a callback resumed after dismissal cannot attach to a reopened dialog`() {
        runTest {
            val guard = SeasonConflictGuard()
            val original = guard.begin()
            val gate = CompletableDeferred<Unit>()
            val callback = async {
                gate.await()
                guard.current(original)
            }
            runCurrent()
            guard.invalidate()
            val reopened = guard.begin()
            gate.complete(Unit)
            callback.await() shouldBe false
            guard.current(reopened) shouldBe true
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `provider ABA invalidates a callback after its lookup`() {
        runTest {
            val provider = ContentSyncProvider { _, _, _ -> null }
            ContentSessions.provider = provider
            val guard = SeasonConflictGuard()
            val token = guard.begin()
            val gate = CompletableDeferred<Unit>()
            val callback = async {
                gate.await()
                guard.current(token)
            }
            runCurrent()
            ContentSessions.provider = null
            ContentSessions.provider = provider
            gate.complete(Unit)
            callback.await() shouldBe false
        }
    }
}
