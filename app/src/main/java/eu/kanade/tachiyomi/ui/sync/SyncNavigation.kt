package eu.kanade.tachiyomi.ui.sync

import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.presentation.more.settings.screen.data.BackupScheduleScreen
import eu.kanade.presentation.more.settings.screen.data.CloudBackupRestoreReviewScreen
import eu.kanade.presentation.more.settings.screen.data.CloudBackupScreen
import eu.kanade.presentation.more.settings.screen.data.CloudSettingsReviewScreen
import eu.kanade.presentation.more.settings.screen.data.CreateBackupScreen

interface SyncDestination {
    val syncDestination: String

    fun selectSyncDestination(destination: SyncDestination) = Unit
}

internal fun Screen.syncDestinationId(): String? = (this as? SyncDestination)?.syncDestination ?: when (this) {
    is ManageLibrarySyncScreen -> "sync-overview"
    is SyncExtensionsScreen -> "sync-extensions"
    is SyncBackupsScreen -> "sync-backups"
    is CloudSettingsReviewScreen -> "sync-settings"
    is CloudBackupScreen -> "sync-cloud-copies"
    is CloudBackupRestoreReviewScreen -> "sync-cloud-restore-review"
    is CreateBackupScreen -> "sync-create-copy"
    is MigrationContinuityScreen -> "sync-migration-continuity"
    is HistoryClearScreen -> "sync-history-clear"
    BackupScheduleScreen -> "sync-backup-schedule"
    else -> null
}

internal fun Navigator.navigateSync(destination: Screen) {
    val route = destination.syncDestinationId()
    val existing = route?.let { target -> items.lastOrNull { it.syncDestinationId() == target } }
    if (existing == null) {
        push(destination)
    } else {
        if (existing is SyncDestination && destination is SyncDestination) {
            existing.selectSyncDestination(destination)
        }
        popUntil { it.key == existing.key }
    }
}
