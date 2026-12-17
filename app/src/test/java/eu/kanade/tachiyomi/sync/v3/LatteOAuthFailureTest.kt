package eu.kanade.tachiyomi.sync.v3

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class LatteOAuthFailureTest {
    @Test
    fun `transient token endpoint errors preserve the session and are retryable`() {
        listOf(408, 429, 500, 502, 503, 504).forEach {
            latteOAuthFailure(it, null) shouldBe "connection-temporarily-unavailable"
            latteOAuthFailureRetryable(it) shouldBe true
        }
    }

    @Test
    fun `only rejected refresh credentials require a new login and are non-retryable`() {
        latteOAuthFailure(400, "invalid_grant") shouldBe "unauthenticated"
        latteOAuthFailureRetryable(400) shouldBe false
        latteOAuthFailure(400, "invalid_client") shouldBe "oauth-configuration-error"
        latteOAuthFailure(403, null) shouldBe "oauth-configuration-error"
        latteOAuthFailureRetryable(403) shouldBe false
    }
}
