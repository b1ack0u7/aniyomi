package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.v3.ServerScope
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test

class LatteSnapshotIntentsTest {
    private val scope = ServerScope("fixture", "recovery", "scope", "epoch", Stack.MANGA, 0)

    @Test
    fun `pending retries reuse an intent but reconnect and different cuts do not`() {
        val firstAdmission = LatteSnapshotIntents()
        val original = firstAdmission.request(scope, 10)
        firstAdmission.request(scope, 10) shouldBe original
        firstAdmission.request(scope, 11) shouldNotBe original
        firstAdmission.request(scope.copy(privacyGeneration = 1), 10) shouldNotBe original
        LatteSnapshotIntents().request(scope, 10) shouldNotBe original
    }

    @Test
    fun `failed job gets a fresh intent without stale failures evicting its replacement`() {
        val admission = LatteSnapshotIntents()
        val failed = admission.request(scope, 10)
        admission.failed(scope, 10, failed)
        val next = admission.request(scope, 10)
        next shouldNotBe failed
        admission.failed(scope, 10, failed)
        admission.request(scope, 10) shouldBe next
    }
}
