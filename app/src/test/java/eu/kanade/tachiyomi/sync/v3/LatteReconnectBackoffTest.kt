package eu.kanade.tachiyomi.sync.v3

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class LatteReconnectBackoffTest {
    @Test
    fun `retries back off and respect the server deadline`() {
        val policy = LatteReconnectBackoff { it }
        policy.canAttempt(0, eligible = true, recoverable = true) shouldBe true
        policy.attempted(0)
        policy.canAttempt(4_999, eligible = true, recoverable = true) shouldBe false
        policy.canAttempt(5_000, eligible = true, recoverable = true) shouldBe true
        policy.attempted(5_000, retryAfterSeconds = 60)
        policy.canAttempt(64_999, eligible = true, recoverable = true) shouldBe false
        policy.canAttempt(65_000, eligible = true, recoverable = true) shouldBe true
    }

    @Test
    fun `network or foreground recovery preserves the server retry deadline`() {
        val policy = LatteReconnectBackoff { it }
        policy.attempted(0, retryAfterSeconds = 60)
        policy.canAttempt(1, eligible = false, recoverable = true) shouldBe false
        policy.canAttempt(2, eligible = true, recoverable = true) shouldBe false
        policy.canAttempt(60_000, eligible = true, recoverable = true) shouldBe true
        policy.canAttempt(3, eligible = true, recoverable = false) shouldBe false
    }

    @Test
    fun `repeated failures stop increasing delay after five minutes`() {
        val policy = LatteReconnectBackoff { it }
        repeat(20) { policy.attempted(0) }
        policy.canAttempt(299_999, eligible = true, recoverable = true) shouldBe false
        policy.canAttempt(300_000, eligible = true, recoverable = true) shouldBe true
    }

    @Test
    fun `temporary backgrounding preserves exponential backoff instead of resetting it`() {
        val policy = LatteReconnectBackoff { it }
        policy.attempted(0)
        policy.attempted(5_000)
        policy.canAttempt(6_000, eligible = false, recoverable = true) shouldBe false
        policy.canAttempt(14_999, eligible = true, recoverable = true) shouldBe false
        policy.remaining(10_000) shouldBe 5_000L
        policy.canAttempt(15_000, eligible = true, recoverable = true) shouldBe true
    }

    @Test
    fun `network recovery resets client backoff while preserving server Retry-After deadline`() {
        val clientOnly = LatteReconnectBackoff { it }
        repeat(10) { clientOnly.attempted(0) }
        clientOnly.remaining(1_000) shouldBe 299_000L
        clientOnly.onNetworkOnline()
        clientOnly.remaining(1_000) shouldBe 0L
        clientOnly.canAttempt(1_000, eligible = true, recoverable = true) shouldBe true
        clientOnly.attempted(1_000)
        clientOnly.remaining(1_000) shouldBe 5_000L

        val rateLimited = LatteReconnectBackoff { it }
        repeat(10) { rateLimited.attempted(0) }
        rateLimited.attempted(0, retryAfterSeconds = 60)
        rateLimited.onNetworkOnline()
        rateLimited.remaining(10_000) shouldBe 50_000L
        rateLimited.canAttempt(59_999, eligible = true, recoverable = true) shouldBe false
        rateLimited.canAttempt(60_000, eligible = true, recoverable = true) shouldBe true
    }
}
