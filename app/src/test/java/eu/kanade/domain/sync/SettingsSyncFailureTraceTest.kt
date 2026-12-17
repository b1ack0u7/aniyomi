package eu.kanade.domain.sync

import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncException
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncPhase
import eu.kanade.tachiyomi.sync.v3.LatteSyncFailure
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class SettingsSyncFailureTraceTest {
    @Test
    fun `failure diagnostics retain stage class and server code without exception messages`() {
        val trace = settingsSyncFailureTrace(
            CloudSettingsSyncException(
                CloudSettingsSyncPhase.REVALIDATE,
                LatteSyncFailure("privacy-changed", retryable = false, httpStatus = 409),
            ),
        )
        trace.contains("phase=REVALIDATE") shouldBe true
        trace.contains("exception=LatteSyncFailure") shouldBe true
        trace.contains("code=privacy-changed") shouldBe true
        trace.contains("http=409") shouldBe true
        val secret = "https://private.invalid?token=secret-preference-value"
        settingsSyncFailureTrace(IllegalArgumentException(secret)).contains(secret) shouldBe false
    }

    @Test
    fun `unrecognized server codes cannot write values or multiline content to the log`() {
        val secret = "token=secret\nprivate preference"
        val trace = settingsSyncFailureTrace(LatteSyncFailure(secret))
        trace.contains(secret) shouldBe false
        trace.contains("code=unclassified") shouldBe true
        trace.contains('\n') shouldBe false
    }
}
