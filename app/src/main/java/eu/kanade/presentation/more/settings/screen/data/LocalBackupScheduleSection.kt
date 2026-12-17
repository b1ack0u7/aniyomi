package eu.kanade.presentation.more.settings.screen.data

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.screen.SettingsDataScreen
import eu.kanade.presentation.more.settings.widget.InfoWidget
import eu.kanade.presentation.more.settings.widget.ListPreferenceWidget
import eu.kanade.presentation.more.settings.widget.SwitchPreferenceWidget
import eu.kanade.tachiyomi.data.backup.create.BackupCreateJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Composable
internal fun LocalBackupScheduleSection() {
    val context = LocalContext.current
    val preferences = Injekt.get<BackupPreferences>()
    val interval by preferences.backupInterval().collectAsState()
    val savedInterval by preferences.localBackupFrequency().collectAsState()
    val last by preferences.lastLocalBackupTimestamp().collectAsState()
    val automaticLast by preferences.lastAutoBackupTimestamp().collectAsState()
    val work by remember(context) { BackupCreateJob.observe(context) }.collectAsState(initial = emptyList())
    val busy = work.any { !it.state.isFinished }
    val storagePreferences = Injekt.get<StoragePreferences>()
    val directory by storagePreferences.baseStorageDirectory().collectAsState()
    val destinationAvailable by produceState(false, directory) {
        value = withContext(Dispatchers.IO) {
            runCatching { Injekt.get<StorageManager>().getAutomaticBackupsDirectory()?.canWrite() == true }
                .getOrDefault(false)
        }
    }
    val chooseDirectory = SettingsDataScreen.storageLocationPicker(storagePreferences.baseStorageDirectory())
    val entries = linkedMapOf(
        6 to stringResource(MR.strings.update_6hour),
        12 to stringResource(MR.strings.update_12hour),
        24 to stringResource(MR.strings.update_24hour),
        48 to stringResource(MR.strings.update_48hour),
        168 to stringResource(MR.strings.update_weekly),
    )
    Column {
        SwitchPreferenceWidget(
            title = stringResource(AYMR.strings.backup_schedule_enable),
            checked = interval > 0,
            onCheckedChanged = { enabled ->
                if (interval > 0) preferences.localBackupFrequency().set(interval)
                val selected = if (enabled) savedInterval else 0
                preferences.backupInterval().set(selected)
                BackupCreateJob.setupTask(context, selected)
            },
        )
        ListPreferenceWidget(
            value = if (interval > 0) interval else savedInterval,
            title = stringResource(MR.strings.pref_backup_interval),
            subtitle = entries[if (interval > 0) interval else savedInterval],
            icon = null,
            entries = entries,
            enabled = interval > 0,
            onValueChange = {
                preferences.localBackupFrequency().set(it)
                preferences.backupInterval().set(it)
                BackupCreateJob.setupTask(context, it)
            },
        )
        Button(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            enabled = !busy,
            onClick = {
                if (destinationAvailable) BackupCreateJob.startScheduledNow(context) else chooseDirectory.launch(null)
            },
        ) {
            Text(stringResource(AYMR.strings.backup_schedule_create_now))
        }
        BackupScheduleStatus(work, maxOf(last, automaticLast))
        InfoWidget(stringResource(AYMR.strings.sync_redesign_backup_local_schedule))
        InfoWidget(stringResource(AYMR.strings.backup_schedule_clock_local))
    }
}
