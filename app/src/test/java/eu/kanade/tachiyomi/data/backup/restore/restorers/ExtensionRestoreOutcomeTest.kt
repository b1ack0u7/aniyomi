package eu.kanade.tachiyomi.data.backup.restore.restorers

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ExtensionRestoreOutcomeTest {
    private val incoming = ExtensionRestoreArtifact(10, setOf("old"), "same-apk")

    @Test
    fun `the exact installed APK is confirmed without launching an installer`() {
        existingExtensionRestoreOutcome(incoming, incoming, trusted = true) shouldBe
            ExtensionRestoreOutcome(ExtensionRestoreState.ALREADY_INSTALLED)
    }

    @Test
    fun `an installed APK without trust is a confirmed installation requiring local review`() {
        val result = existingExtensionRestoreOutcome(incoming, incoming, trusted = false)
        result shouldBe ExtensionRestoreOutcome(ExtensionRestoreState.PENDING_TRUST, pendingTrust = true)
        result?.confirmed shouldBe true
    }

    @Test
    fun `a newer compatible installed version is preserved instead of downgraded`() {
        val installed = incoming.copy(versionCode = 11, sha256 = "newer-apk")
        existingExtensionRestoreOutcome(incoming, installed, trusted = true) shouldBe
            ExtensionRestoreOutcome(ExtensionRestoreState.KEPT_NEWER_VERSION)
    }

    @Test
    fun `a newer installed signing lineage can preserve an older backup signer`() {
        val installed = incoming.copy(versionCode = 11, signatures = setOf("old", "rotated"), sha256 = "newer-apk")
        existingExtensionRestoreOutcome(incoming, installed, trusted = false) shouldBe
            ExtensionRestoreOutcome(ExtensionRestoreState.KEPT_NEWER_VERSION, pendingTrust = true)
    }

    @Test
    fun `a newer installed version with an unsupported API is preserved but reported as incompatible`() {
        val installed = incoming.copy(versionCode = 11, sha256 = "newer-apk", usable = false)
        existingExtensionRestoreOutcome(incoming, installed, trusted = true) shouldBe ExtensionRestoreOutcome(
            ExtensionRestoreState.INCOMPATIBLE,
            failure = ExtensionRestoreFailure.UNSUPPORTED_EXTENSION,
        )
    }

    @Test
    fun `a supported upgrade can replace an older installed version that cannot currently load`() {
        val upgrade = incoming.copy(versionCode = 11, sha256 = "upgrade")
        existingExtensionRestoreOutcome(upgrade, incoming.copy(usable = false), trusted = true) shouldBe null
    }

    @Test
    fun `a shared certificate ancestor does not make divergent signing lineages compatible`() {
        val backup = incoming.copy(signatures = setOf("ancestor", "branch-one"))
        val installed = incoming.copy(versionCode = 11, signatures = setOf("ancestor", "branch-two"), sha256 = "other")
        existingExtensionRestoreOutcome(backup, installed, trusted = true) shouldBe ExtensionRestoreOutcome(
            ExtensionRestoreState.INCOMPATIBLE,
            failure = ExtensionRestoreFailure.SIGNATURE_MISMATCH,
        )
    }

    @Test
    fun `same version and signing identity with different bytes remains an incompatibility`() {
        val installed = incoming.copy(sha256 = "different")
        existingExtensionRestoreOutcome(incoming, installed, trusted = true) shouldBe ExtensionRestoreOutcome(
            ExtensionRestoreState.INCOMPATIBLE,
            failure = ExtensionRestoreFailure.SAME_VERSION_DIFFERENT_APK,
        )
    }

    @Test
    fun `a package signed by another key is never accepted as already installed`() {
        val installed = incoming.copy(signatures = setOf("other"))
        existingExtensionRestoreOutcome(incoming, installed, trusted = true)?.confirmed shouldBe false
    }

    @Test
    fun `upgrade needs installation and requires the incoming lineage to include the installed signer`() {
        val upgrade = incoming.copy(versionCode = 11, signatures = setOf("old", "rotated"), sha256 = "new-apk")
        existingExtensionRestoreOutcome(upgrade, incoming, trusted = true) shouldBe null
        existingExtensionRestoreOutcome(incoming, null, trusted = false) shouldBe null
        existingExtensionRestoreOutcome(
            upgrade.copy(signatures = emptySet()),
            incoming,
            trusted = true,
        )?.confirmed shouldBe
            false
    }

    @Test
    fun `requested cancelled and failed outcomes cannot claim an installed APK`() {
        listOf(
            ExtensionRestoreState.INSTALLATION_REQUESTED,
            ExtensionRestoreState.CANCELLED,
            ExtensionRestoreState.INCOMPATIBLE,
            ExtensionRestoreState.FAILED,
        ).forEach { ExtensionRestoreOutcome(it).confirmed shouldBe false }
    }
}
