package eu.kanade.presentation.more.settings.screen.data

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.util.relativeTimeSpanString
import eu.kanade.tachiyomi.data.backup.create.BACKUP_FINISHED_AT
import eu.kanade.tachiyomi.data.backup.create.BACKUP_REQUESTED_AT
import eu.kanade.tachiyomi.sync.v3.LatteDailyBackupWorker
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun BackupScheduleStatus(work: List<WorkInfo>, lastCompleted: Long) {
    val latest = latestBackupWork(work)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (latest != null) {
            Text(stringResource(backupStatusMessage(latest)))
            if (!latest.state.isFinished) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Text(
            if (lastCompleted > 0) {
                stringResource(AYMR.strings.backup_schedule_last, relativeTimeSpanString(lastCompleted))
            } else {
                stringResource(AYMR.strings.backup_schedule_no_copy)
            },
        )
    }
}

internal fun backupStatusMessage(workInfo: WorkInfo): StringResource = when (workInfo.state) {
    WorkInfo.State.RUNNING -> AYMR.strings.backup_schedule_running
    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> AYMR.strings.backup_schedule_waiting
    WorkInfo.State.SUCCEEDED -> AYMR.strings.backup_schedule_complete
    WorkInfo.State.FAILED -> LatteDailyBackupWorker.cloudBackupErrorMessage(
        workInfo.outputData.getString(LatteDailyBackupWorker.BACKUP_ERROR_KIND),
    ) ?: AYMR.strings.backup_schedule_failed
    WorkInfo.State.CANCELLED -> AYMR.strings.backup_schedule_cancelled
}

internal fun latestBackupWork(work: List<WorkInfo>): WorkInfo? =
    work.firstOrNull { it.state == WorkInfo.State.RUNNING }
        ?: work.firstOrNull { !it.state.isFinished }
        ?: work.maxByOrNull { info ->
            maxOf(
                info.outputData.getLong(BACKUP_FINISHED_AT, 0),
                info.tags.mapNotNull { tag ->
                    tag.takeIf { it.startsWith(BACKUP_REQUESTED_AT) }?.removePrefix(BACKUP_REQUESTED_AT)?.toLongOrNull()
                }.maxOrNull() ?: 0,
            )
        }
