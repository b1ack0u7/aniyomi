package eu.kanade.tachiyomi.sync.v3

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test

class LatteBindingIntentsTest {
    private fun fence(generation: String, environment: String = "validation") = buildJsonObject {
        put("environment", environment)
        put("recoveryGeneration", generation)
    }

    @Test
    fun `lost bind response retries the same intent within its admission despite advanced inventory`() {
        val admission = fence("generation-one")
        val initial = LatteBindingIntents.select(null, admission, "phone", "enroll", 0) { "initial-request" }
        val retry = LatteBindingIntents.select(initial, admission, "phone", "reconnect", 1) {
            error("The original request must be retained for this admission")
        }
        retry shouldBe initial
        retry.string("requestId") shouldBe "initial-request"
        retry.string("mode") shouldBe "enroll"
        retry.long("expectedBindingVersion") shouldBe 0L
    }

    @Test
    fun `fresh OAuth after a lost response creates reconnect from authoritative inventory`() {
        val admission = fence("generation-one")
        val pending = LatteBindingIntents.select(null, admission, "phone", "enroll", 0) { "old-family-request" }
        val record = buildJsonObject {
            put("installationId", "phone")
            put("bound", false)
            put("bindingIntent", pending)
        }.toMutableMap()
        LatteBindingIntents.beginOAuth(record)
        record.containsKey("bindingIntent") shouldBe false
        record.getValue("installationId") shouldBe pending.getValue("installationId")
        record.getValue("bound").toString() shouldBe "false"
        val reconnect = LatteBindingIntents.select(null, admission, "phone", "reconnect", 1) { "new-family-request" }
        reconnect.string("requestId") shouldBe "new-family-request"
        reconnect.string("mode") shouldBe "reconnect"
        reconnect.long("expectedBindingVersion") shouldBe 1L
    }

    @Test
    fun `pending initial bind from an older recovery generation cannot poison first open`() {
        val pending = LatteBindingIntents.select(null, fence("old-generation"), "phone", "enroll", 0) { "old-request" }
        val current = fence("new-generation")
        val selected = LatteBindingIntents.select(pending, current, "phone", "enroll", 0) { "new-request" }
        selected.string("requestId") shouldBe "new-request"
        selected.getValue("fence") shouldBe current
        selected.string("installationId") shouldBe "phone"
    }

    @Test
    fun `pending intent cannot cross environments or installations`() {
        val pending = LatteBindingIntents.select(null, fence("generation"), "phone", "enroll", 0) { "old-request" }
        val changedEnvironment = LatteBindingIntents.select(
            pending,
            fence("generation", "another-validation"),
            "phone",
            "enroll",
            0,
        ) {
            "different-environment-request"
        }
        changedEnvironment.string("requestId") shouldBe "different-environment-request"
        val changedInstallation = LatteBindingIntents.select(
            pending,
            fence("generation"),
            "another-phone",
            "enroll",
            0,
        ) {
            "different-installation-request"
        }
        changedInstallation.string("requestId") shouldBe "different-installation-request"
    }
}
