package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus

internal class CloudSettingsReadChanged : Exception()

internal fun requireStableSettingsComponent(
    ref: CloudBackupComponentRef,
    observed: LatteComponentState,
    latest: LatteComponentState,
) {
    val stack = when (ref.kind) {
        CloudBackupKind.MANGA_ENTRY,
        CloudBackupKind.MANGA_ITEM,
        CloudBackupKind.MANGA_CATEGORY,
        CloudBackupKind.MANGA_TRACKING,
        CloudBackupKind.MANGA_ACTIVITY,
        -> Stack.MANGA
        CloudBackupKind.ANIME_ENTRY,
        CloudBackupKind.ANIME_ITEM,
        CloudBackupKind.ANIME_CATEGORY,
        CloudBackupKind.ANIME_TRACKING,
        CloudBackupKind.ANIME_ACTIVITY,
        CloudBackupKind.ANIME_SEASON,
        -> Stack.ANIME
        else -> null
    }
    if ((stack != null && observed.scope(stack) != latest.scope(stack)) ||
        observed.enabled(ref.kind) != latest.enabled(ref.kind) ||
        observed.permission(ref.kind) != latest.permission(ref.kind)
    ) {
        throw LatteSyncFailure("privacy-changed")
    }
    if (observed.descriptors[ref] != latest.descriptors[ref]) throw CloudSettingsReadChanged()
}

internal suspend fun retryCloudSettingsSync(
    isCurrent: () -> Boolean,
    sync: suspend () -> CloudSettingsSyncStatus,
): CloudSettingsSyncStatus {
    repeat(3) {
        check(isCurrent())
        try {
            return sync().also { check(isCurrent()) }
        } catch (_: CloudSettingsReadChanged) {
            check(isCurrent())
        }
    }
    return CloudSettingsSyncStatus(retryPending = true)
}
