package eu.kanade.tachiyomi.data.backup.restore.restorers

import kotlinx.serialization.Serializable

@Serializable
enum class ExtensionRestoreState {
    ALREADY_INSTALLED,
    INSTALLED,
    PENDING_TRUST,
    KEPT_NEWER_VERSION,
    INSTALLATION_REQUESTED,
    CANCELLED,
    INCOMPATIBLE,
    FAILED,
}

@Serializable
enum class ExtensionRestoreFailure {
    INVALID_APK,
    UNSUPPORTED_EXTENSION,
    SIGNATURE_MISMATCH,
    SAME_VERSION_DIFFERENT_APK,
    INSTALLATION_FAILED,
    INSTALLATION_BUSY,
}

@Serializable
data class ExtensionRestoreOutcome(
    val state: ExtensionRestoreState,
    val pendingTrust: Boolean = false,
    val failure: ExtensionRestoreFailure? = null,
) {
    val confirmed: Boolean
        get() = state in setOf(
            ExtensionRestoreState.ALREADY_INSTALLED,
            ExtensionRestoreState.INSTALLED,
            ExtensionRestoreState.PENDING_TRUST,
            ExtensionRestoreState.KEPT_NEWER_VERSION,
        )
}

internal data class ExtensionRestoreArtifact(
    val versionCode: Long,
    val signatures: Set<String>,
    val sha256: String,
    val usable: Boolean = true,
)

internal fun existingExtensionRestoreOutcome(
    incoming: ExtensionRestoreArtifact,
    installed: ExtensionRestoreArtifact?,
    trusted: Boolean,
): ExtensionRestoreOutcome? {
    if (installed == null) return null
    val compatible = incoming.signatures.isNotEmpty() &&
        installed.signatures.isNotEmpty() &&
        if (installed.versionCode > incoming.versionCode) {
            installed.signatures.containsAll(incoming.signatures)
        } else {
            incoming.signatures.containsAll(installed.signatures)
        }
    if (!compatible) {
        return ExtensionRestoreOutcome(
            ExtensionRestoreState.INCOMPATIBLE,
            failure = ExtensionRestoreFailure.SIGNATURE_MISMATCH,
        )
    }
    if (installed.versionCode > incoming.versionCode) {
        if (!installed.usable) {
            return ExtensionRestoreOutcome(
                ExtensionRestoreState.INCOMPATIBLE,
                failure = ExtensionRestoreFailure.UNSUPPORTED_EXTENSION,
            )
        }
        return ExtensionRestoreOutcome(ExtensionRestoreState.KEPT_NEWER_VERSION, pendingTrust = !trusted)
    }
    if (installed.versionCode == incoming.versionCode) {
        if (installed.sha256 != incoming.sha256) {
            return ExtensionRestoreOutcome(
                ExtensionRestoreState.INCOMPATIBLE,
                failure = ExtensionRestoreFailure.SAME_VERSION_DIFFERENT_APK,
            )
        }
        if (!installed.usable) {
            return ExtensionRestoreOutcome(
                ExtensionRestoreState.INCOMPATIBLE,
                failure = ExtensionRestoreFailure.UNSUPPORTED_EXTENSION,
            )
        }
        return ExtensionRestoreOutcome(
            if (trusted) ExtensionRestoreState.ALREADY_INSTALLED else ExtensionRestoreState.PENDING_TRUST,
            pendingTrust = !trusted,
        )
    }
    return null
}
