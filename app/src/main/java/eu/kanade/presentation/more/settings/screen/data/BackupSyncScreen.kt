package eu.kanade.presentation.more.settings.screen.data

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.tachiyomi.data.backup.create.BackupCreateJob
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupRestoreJob
import eu.kanade.tachiyomi.sync.v3.LatteDailyBackupWorker
import eu.kanade.tachiyomi.ui.sync.navigateSync
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal const val BACKUP_MIME_TYPE = "application/vnd.aniyomi.backup"

internal object BackupScheduleScreen : SearchableSettings {
    @Composable
    @ReadOnlyComposable
    override fun getTitleRes() = AYMR.strings.sync_root_automatic_backups

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        var cloud by rememberSaveable { mutableStateOf(false) }
        Scaffold(topBar = {
            AppBar(title = stringResource(getTitleRes()), navigateUp = navigator::pop, scrollBehavior = it)
        }) { padding ->
            Column(Modifier.padding(padding)) {
                TabRow(selectedTabIndex = if (cloud) 1 else 0) {
                    Tab(selected = !cloud, onClick = { cloud = false }, text = {
                        Text(stringResource(AYMR.strings.sync_redesign_backup_on_device))
                    })
                    Tab(selected = cloud, onClick = { cloud = true }, text = {
                        Text(stringResource(AYMR.strings.sync_redesign_backup_in_cloud))
                    })
                }
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (cloud) {
                        item { CloudBackupScheduleSection(BackupScheduleScreen) }
                    } else {
                        item { LocalBackupScheduleSection() }
                    }
                }
            }
        }
    }

    @Composable
    private fun backupIntervals() = persistentMapOf(
        0 to stringResource(MR.strings.off),
        6 to stringResource(MR.strings.update_6hour),
        12 to stringResource(MR.strings.update_12hour),
        24 to stringResource(MR.strings.update_24hour),
        48 to stringResource(MR.strings.update_48hour),
        168 to stringResource(MR.strings.update_weekly),
    )

    @Composable
    private fun cloudBackupIntervals() = persistentMapOf(
        6 to stringResource(MR.strings.update_6hour),
        12 to stringResource(MR.strings.update_12hour),
        24 to stringResource(MR.strings.update_24hour),
        48 to stringResource(MR.strings.update_48hour),
        168 to stringResource(MR.strings.update_weekly),
    )

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val preferences = Injekt.get<BackupPreferences>()
        return persistentListOf(
            Preference.PreferenceGroup(
                title = stringResource(AYMR.strings.sync_redesign_backup_on_device),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.ListPreference(
                        preference = preferences.backupInterval(),
                        entries = backupIntervals(),
                        title = stringResource(MR.strings.pref_backup_interval),
                        onValueChanged = {
                            BackupCreateJob.setupTask(context, it)
                            true
                        },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(AYMR.strings.sync_redesign_backup_in_cloud),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = preferences.cloudBackupScheduled(),
                        title = stringResource(AYMR.strings.backup_schedule_enable),
                        subtitle = stringResource(AYMR.strings.backup_cloud_schedule_info),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = preferences.cloudBackupInterval(),
                        entries = cloudBackupIntervals(),
                        title = stringResource(MR.strings.pref_backup_interval),
                        onValueChanged = {
                            LatteDailyBackupWorker.schedule(context, enabled = true)
                            true
                        },
                    ),
                ),
            ),
        )
    }
}

@Composable
internal fun rememberRestoreBackupFile(fromOnboarding: Boolean = false): () -> Unit {
    val context = LocalContext.current
    val navigator = LocalNavigator.currentOrThrow
    val pickBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (ReviewedBackupRestoreJob.isAnyRestoreRunning(context)) {
                context.toast(MR.strings.restore_in_progress)
            } else {
                navigator.navigateSync(RestoreBackupScreen(uri.toString(), fromOnboarding = fromOnboarding))
            }
        }
    }
    return {
        if (ReviewedBackupRestoreJob.isAnyRestoreRunning(context)) {
            context.toast(MR.strings.restore_in_progress)
        } else {
            try {
                pickBackup.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                context.toast(MR.strings.file_picker_error)
            }
        }
    }
}

internal fun Navigator.reviewBackupFile(uri: Uri) {
    navigateSync(RestoreBackupScreen(uri.toString()))
}
