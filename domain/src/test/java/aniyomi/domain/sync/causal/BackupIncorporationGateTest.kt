package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class BackupIncorporationGateTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `ordinary legacy backup restore remains available without an integration`() {
        BackupIncorporationGate().requireLegacy()
    }

    @Test
    fun `installed sync cannot enter a legacy importer without preview`() {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        runCatching { BackupIncorporationGate().requireLegacy() }.isFailure shouldBe true
    }

    @Test
    fun `provider installed during decoding blocks import before the next write`() {
        val gate = BackupIncorporationGate()
        gate.requireLegacy()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        runCatching { gate.requireLegacy() }.isFailure shouldBe true
    }

    @Test
    fun `removing an intervening provider cannot revive a captured legacy import context`() {
        val gate = BackupIncorporationGate()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        runCatching { gate.requireLegacy() }.isFailure shouldBe true
    }
}
