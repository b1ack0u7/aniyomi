package eu.kanade.tachiyomi.data.backup.cloud

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import tachiyomi.core.common.preference.Preference

internal object SharedSettingsPolicy {
    val deviceSecurityKeys = setOf(
        "use_biometric_lock",
        "lock_app_after",
        "secure_screen_v2",
        "hide_notification_content",
    )

    val deviceScheduleKeys = setOf("backup_interval")

    // Populated from the device GPU limit on startup; unsafe and noisy to transfer across devices.
    val deviceHardwareKeys = setOf("pref_hardware_bitmap_threshold")

    // Older backups and legacy getters can reintroduce the keys migrated by NoAppStateMigration.
    val legacyDeviceStateKeys = setOf(
        "pref_download_only",
        "incognito_mode",
        "last_catalogue_source",
        "last_anime_catalogue_source",
        "trusted_signatures",
        "last_app_closed",
        "library_update_last_timestamp",
        "library_unread_updates_count",
        "library_unseen_updates_count",
        "library_random_anime_sort_seed",
        "library_random_manga_sort_seed",
        "last_used_category",
        "last_used_anime_category",
        "last_app_check",
        "last_ext_check",
        "ext_updates_count",
        "animeext_updates_count",
        "last_version_code",
        "storage_dir",
        "pref_display_profile_key",
        "extension_installer",
    )

    fun allows(key: String): Boolean =
        key !in DevicePlaybackSettings.keys &&
            key !in deviceSecurityKeys &&
            key !in deviceScheduleKeys &&
            key !in deviceHardwareKeys &&
            key !in legacyDeviceStateKeys &&
            !Preference.isAppState(key) &&
            !Preference.isPrivate(key)

    fun excludedReferences(codec: CloudBackupCodec): Set<CloudBackupComponentRef> =
        (
            DevicePlaybackSettings.keys + deviceSecurityKeys + deviceScheduleKeys +
                deviceHardwareKeys + legacyDeviceStateKeys + legacyDeviceStateKeys.map {
                    Preference.appStateKey(it)
                }
            ).mapTo(mutableSetOf()) {
            CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey(it))
        }
}

internal fun Backup.forAutomaticSharedSettings(): Backup = copy(
    backupPreferences = backupPreferences.filter { SharedSettingsPolicy.allows(it.key) },
)

internal enum class SettingsTransfer { AGREE, PUBLISH, APPLY, REVIEW }

internal fun settingsTransfer(
    local: List<String>,
    remote: List<String>,
    agreed: List<String>?,
    remoteDeleted: Boolean,
): SettingsTransfer = when {
    local == remote -> SettingsTransfer.AGREE
    agreed == null && remoteDeleted -> SettingsTransfer.REVIEW
    local == (agreed ?: emptyList<String>()) -> SettingsTransfer.APPLY
    remote == (agreed ?: emptyList<String>()) -> SettingsTransfer.PUBLISH
    else -> SettingsTransfer.REVIEW
}

internal data class CloudSettingsConflict(
    val token: String,
    val label: String,
    val device: String?,
    val cloud: String?,
    val isExtensionStore: Boolean = false,
)

internal data class CloudSettingsSyncStatus(
    val conflicts: List<CloudSettingsConflict> = emptyList(),
    val failed: Boolean = false,
    val checked: Boolean = false,
    val retryPending: Boolean = false,
)

internal data class CloudSettingsResolution(val token: String, val choice: ReviewedBackupChoice)

internal enum class CloudSettingsSyncPhase {
    INVENTORY,
    CAPTURE,
    COMPARE,
    PUBLISH,
    DOWNLOAD,
    REVALIDATE,
    APPLY,
    CHECKPOINT,
}

internal class CloudSettingsSyncException(val phase: CloudSettingsSyncPhase, cause: Exception) :
    Exception("Settings sync failed during ${phase.name}", cause)
