package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.domain.sync.LibrarySyncState
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class ReviewedBackupPublicationJobTest {
    @Test
    fun `cold WorkManager wake reconnects account and awaits authenticated runtime state`() = runBlocking<Unit> {
        val stateFlow = MutableStateFlow(LibrarySyncState(enabled = true, ready = true, authenticated = false))
        val runtime = mockk<LibrarySyncRuntime> {
            every { state } returns stateFlow
        }
        val reconnectCalls = AtomicInteger(0)
        val ready = prepareRuntimeForRestorePublication(
            runtime = runtime,
            reconnect = {
                reconnectCalls.incrementAndGet()
                launch {
                    delay(20)
                    stateFlow.value = stateFlow.value.copy(authenticated = true)
                }
            },
            hasActiveOrResumableAccount = { true },
            timeoutMs = 2_000L,
        )
        ready shouldBe true
        reconnectCalls.get() shouldBe 1
    }

    @Test
    fun `already authenticated runtime skips redundant reconnect`() = runBlocking<Unit> {
        val stateFlow = MutableStateFlow(LibrarySyncState(enabled = true, ready = true, authenticated = true))
        val runtime = mockk<LibrarySyncRuntime> {
            every { state } returns stateFlow
        }
        val reconnectCalls = AtomicInteger(0)
        val ready = prepareRuntimeForRestorePublication(
            runtime = runtime,
            reconnect = { reconnectCalls.incrementAndGet() },
            hasActiveOrResumableAccount = { true },
            timeoutMs = 2_000L,
        )
        ready shouldBe true
        reconnectCalls.get() shouldBe 0
    }

    @Test
    fun `missing resumable session returns false immediately without waiting 60 seconds`() = runBlocking<Unit> {
        val stateFlow = MutableStateFlow(LibrarySyncState(enabled = true, ready = true, authenticated = false))
        val runtime = mockk<LibrarySyncRuntime> {
            every { state } returns stateFlow
        }
        val startedAt = System.nanoTime()
        val ready = prepareRuntimeForRestorePublication(
            runtime = runtime,
            reconnect = {},
            hasActiveOrResumableAccount = { false },
            timeoutMs = 60_000L,
        )
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
        ready shouldBe false
        (elapsedMs < 1_000L) shouldBe true
    }

    @Test
    fun `disabled ready profile proceeds so stale journal can be invalidated while unloaded profile retries`() =
        runBlocking<Unit> {
            val disabledFlow = MutableStateFlow(LibrarySyncState(enabled = false, ready = true, authenticated = false))
            val disabledRuntime = mockk<LibrarySyncRuntime> {
                every { state } returns disabledFlow
            }
            prepareRuntimeForRestorePublication(
                runtime = disabledRuntime,
                reconnect = {},
                hasActiveOrResumableAccount = { false },
                timeoutMs = 2_000L,
            ) shouldBe true

            val unloadedFlow = MutableStateFlow(LibrarySyncState(enabled = false, ready = false, authenticated = false))
            val unloadedRuntime = mockk<LibrarySyncRuntime> {
                every { state } returns unloadedFlow
            }
            prepareRuntimeForRestorePublication(
                runtime = unloadedRuntime,
                reconnect = {},
                hasActiveOrResumableAccount = { false },
                timeoutMs = 2_000L,
            ) shouldBe false
        }
}
