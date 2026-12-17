package eu.kanade.tachiyomi.data.backup.models

import eu.kanade.tachiyomi.data.backup.cloud.SharedSettingsPolicy
import tachiyomi.core.common.preference.Preference

internal fun isPortableBackupPreference(key: String): Boolean =
    !Preference.isAppState(key) &&
        key !in SharedSettingsPolicy.deviceHardwareKeys &&
        key !in SharedSettingsPolicy.legacyDeviceStateKeys
