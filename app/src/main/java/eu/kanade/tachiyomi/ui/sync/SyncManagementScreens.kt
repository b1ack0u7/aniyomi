package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.domain.sync.settingsLibrariesReady
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.data.BackupScheduleScreen
import eu.kanade.presentation.more.settings.screen.data.CloudBackupScreen
import eu.kanade.presentation.more.settings.screen.data.CreateBackupScreen
import eu.kanade.presentation.more.settings.screen.data.RestoreBackupScreen
import eu.kanade.presentation.more.settings.screen.data.rememberRestoreBackupFile
import eu.kanade.presentation.more.settings.widget.InfoWidget
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupRestoreJob
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import java.util.UUID

internal class SyncBackupsScreen : Screen() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val openBackupFile = rememberRestoreBackupFile()
        val restoreWork by remember(context) {
            context.workManager.getWorkInfosForUniqueWorkFlow(ReviewedBackupRestoreJob.NAME)
        }.collectAsState(initial = emptyList())
        val activeRestore = restoreWork.firstOrNull { !it.state.isFinished }
        val latestRestore by produceState<UUID?>(null, restoreWork) {
            value = try {
                ReviewedBackupRestoreJob.latest(context)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        }
        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(AYMR.strings.sync_overhaul_copies),
                    navigateUp = navigator::pop,
                    scrollBehavior = it,
                )
            },
        ) { padding ->
            LazyColumn(contentPadding = padding) {
                val retainedRestore = latestRestore
                if (activeRestore != null) {
                    item(key = "restore-banner") {
                        SyncSection {
                            Text(
                                text = stringResource(AYMR.strings.sync_overhaul_import_active),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Button(
                                onClick = {
                                    navigator.navigateSync(
                                        RestoreBackupScreen(null, jobId = activeRestore.id.toString()),
                                    )
                                },
                            ) { Text(stringResource(AYMR.strings.sync_overhaul_view_import)) }
                        }
                    }
                } else if (retainedRestore != null) {
                    item(key = "restore-banner") {
                        SyncSection(highlighted = false) {
                            Text(
                                text = stringResource(AYMR.strings.sync_overhaul_last_import),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(AYMR.strings.sync_overhaul_last_import_summary),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            OutlinedButton(
                                onClick = {
                                    navigator.navigateSync(
                                        RestoreBackupScreen(null, jobId = retainedRestore.toString()),
                                    )
                                },
                            ) { Text(stringResource(AYMR.strings.sync_overhaul_view_import)) }
                        }
                    }
                }
                item {
                    PreferenceGroupHeader(stringResource(AYMR.strings.sync_overhaul_copies))
                }
                item {
                    TextPreferenceWidget(
                        title = stringResource(AYMR.strings.backup_sync_from_file),
                        subtitle = stringResource(AYMR.strings.sync_redesign_backup_file_independent),
                        icon = Icons.Outlined.Restore,
                        onPreferenceClick = {
                            if (activeRestore != null) {
                                navigator.navigateSync(
                                    RestoreBackupScreen(null, jobId = activeRestore.id.toString()),
                                )
                            } else {
                                openBackupFile()
                            }
                        },
                    )
                }
                item {
                    TextPreferenceWidget(
                        title = stringResource(AYMR.strings.backup_sync_from_cloud),
                        subtitle = stringResource(AYMR.strings.sync_redesign_backup_cloud_read),
                        icon = Icons.Outlined.CloudDownload,
                        onPreferenceClick = { navigator.navigateSync(CloudBackupScreen()) },
                    )
                }
                item {
                    TextPreferenceWidget(
                        title = stringResource(MR.strings.pref_create_backup),
                        subtitle = stringResource(AYMR.strings.sync_overhaul_create_copy_summary),
                        icon = Icons.Outlined.Backup,
                        onPreferenceClick = { navigator.navigateSync(CreateBackupScreen()) },
                    )
                }
                item {
                    TextPreferenceWidget(
                        title = stringResource(AYMR.strings.sync_overhaul_automatic_copies),
                        subtitle = stringResource(AYMR.strings.sync_overhaul_automatic_copies_summary),
                        icon = Icons.Outlined.Schedule,
                        onPreferenceClick = { navigator.navigateSync(BackupScheduleScreen) },
                    )
                }
                if (LibrarySyncPlatform.hasArchivedEpochImport) {
                    item {
                        PreferenceGroupHeader(stringResource(MR.strings.pref_category_advanced))
                    }
                    item {
                        TextPreferenceWidget(
                            title = stringResource(AYMR.strings.sync_backup_archived_volume),
                            subtitle = stringResource(AYMR.strings.sync_backup_archived_volume_summary),
                            onPreferenceClick = {
                                navigator.navigateSync(RestoreBackupScreen(uri = null, archivedRecoveryVolume = true))
                            },
                        )
                    }
                }
                item {
                    InfoWidget(stringResource(AYMR.strings.sync_redesign_backup_local_explained))
                }
            }
        }
    }
}

@Composable
internal fun syncSettingsSummary(runtime: LibrarySyncRuntime, state: LibrarySyncState): String = when {
    !state.connected ->
        stringResource(AYMR.strings.sync_manage_settings_waiting)
    runtime.cloudBackup() == null -> stringResource(AYMR.strings.sync_overhaul_settings_unavailable)
    !runtime.settingsSyncAllowed() || !state.settingsLibrariesReady ->
        stringResource(AYMR.strings.sync_manage_settings_waiting)
    state.settingsSyncChecking -> stringResource(AYMR.strings.sync_manage_settings_checking)
    state.settingsSync.retryPending -> stringResource(AYMR.strings.sync_manage_settings_checking)
    state.settingsSync.failed -> stringResource(AYMR.strings.sync_manage_settings_failed)
    state.settingsSync.conflicts.isNotEmpty() -> pluralStringResource(
        AYMR.plurals.sync_manage_settings_differences,
        state.settingsSync.conflicts.size,
        state.settingsSync.conflicts.size,
    )
    state.settingsSync.checked -> stringResource(AYMR.strings.sync_manage_current)
    else -> stringResource(AYMR.strings.sync_manage_settings_checking)
}
