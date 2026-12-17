package eu.kanade.domain.sync

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class LibrarySyncRetryTest {
    @Test
    fun `repeated navigation and outbox wakeups cannot bypass an outage deadline`() {
        val retry = LibrarySyncRetry { it }
        retry.failed(1_000, retryAfterSeconds = 60) shouldBe 60_000
        for (now in 1_000L..60_999L step 350) {
            (retry.remaining(now) > 0) shouldBe true
        }
        retry.remaining(61_000) shouldBe 0
        retry.failed(61_000) shouldBe 10_000
    }

    @Test
    fun `jitter spreads retries with a bounded exponential ceiling`() {
        val earliest = LibrarySyncRetry { 0 }
        val latest = LibrarySyncRetry { it }
        earliest.failed(0) shouldBe 2_500
        latest.failed(0) shouldBe 5_000
        repeat(20) {
            earliest.failed(0)
            latest.failed(0)
        }
        earliest.failed(0) shouldBe 150_000
        latest.failed(0) shouldBe 300_000
    }

    @Test
    fun `successful reconciliation resets failure history without depending on wall time`() {
        val retry = LibrarySyncRetry { it }
        repeat(10) { retry.failed(500) }
        retry.succeeded()
        retry.remaining(501) shouldBe 0
        retry.failed(501) shouldBe 5_000
    }

    @Test
    fun `resetClientBackoff clears exponential backoff while preserving server Retry-After deadline`() {
        val retry = LibrarySyncRetry { it }
        repeat(5) { retry.failed(1_000) }
        (retry.remaining(1_000) > 5_000) shouldBe true

        retry.resetClientBackoff()
        retry.remaining(1_000) shouldBe 0
        retry.failed(1_000) shouldBe 5_000

        retry.failed(2_000, retryAfterSeconds = 60) shouldBe 60_000
        retry.resetClientBackoff()
        retry.remaining(2_000) shouldBe 60_000
        retry.remaining(32_000) shouldBe 30_000
        retry.remaining(62_000) shouldBe 0
        retry.failed(62_000) shouldBe 5_000
    }
}
