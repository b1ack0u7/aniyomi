package tachiyomi.domain.backup.service

import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

class BackupPreferences(
    private val preferenceStore: PreferenceStore,
) {

    fun backupInterval() = preferenceStore.getInt("backup_interval", 12)

    fun localBackupFrequency() = preferenceStore.getInt(Preference.appStateKey("local_backup_frequency"), 12)

    fun cloudBackupInterval() = preferenceStore.getInt(Preference.appStateKey("cloud_backup_interval"), 24)

    fun lastAutoBackupTimestamp() = preferenceStore.getLong(Preference.appStateKey("last_auto_backup_timestamp"), 0L)

    fun lastLocalBackupTimestamp() = preferenceStore.getLong(Preference.appStateKey("last_local_backup_timestamp"), 0L)

    fun lastCloudBackupTimestamp() = preferenceStore.getLong(Preference.appStateKey("last_cloud_backup_timestamp"), 0L)

    fun cloudBackupScheduled() = preferenceStore.getBoolean(Preference.appStateKey("cloud_backup_scheduled"), false)

    fun backupFlags() = preferenceStore.getStringSet(
        "backup_flags",
        setOf(FLAG_CATEGORIES, FLAG_CHAPTERS, FLAG_HISTORY, FLAG_TRACK),
    )
}
