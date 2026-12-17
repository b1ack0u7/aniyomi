package eu.kanade.tachiyomi.sync.v3

import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.workDataOf
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupConflict
import eu.kanade.tachiyomi.data.backup.create.BACKUP_FINISHED_AT
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.create.mergeBackupWorkInfos
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.i18n.aniyomi.AYMR
import java.io.IOException
import java.util.UUID

class LatteDailyBackupWorkerTest {
    @Test
    fun `cloud backup conflict does not retry automatic periodic backup`() {
        val result = LatteDailyBackupWorker.classifyDailyBackupFailure(
            CloudBackupConflict(),
            manual = false,
            finishedAt = 1234L,
        )
        val failure = result.shouldBeInstanceOf<ListenableWorker.Result.Failure>()
        failure.outputData.getLong(BACKUP_FINISHED_AT, 0L) shouldBe 1234L
        failure.outputData.getString(LatteDailyBackupWorker.BACKUP_ERROR_KIND) shouldBe
            LatteDailyBackupWorker.ERROR_CONFLICT
    }

    @Test
    fun `permanent sync failures do not retry automatic periodic backup`() {
        val cases = listOf(
            "forbidden" to LatteDailyBackupWorker.ERROR_AUTH,
            "installation-revoked" to LatteDailyBackupWorker.ERROR_AUTH,
            "session-revoked" to LatteDailyBackupWorker.ERROR_AUTH,
            "writer-revoked" to LatteDailyBackupWorker.ERROR_AUTH,
            "unauthenticated" to LatteDailyBackupWorker.ERROR_AUTH,
            "recent-auth-required" to LatteDailyBackupWorker.ERROR_AUTH,
            "fresh-auth-required" to LatteDailyBackupWorker.ERROR_AUTH,
            "recovery-review-required" to LatteDailyBackupWorker.ERROR_RECOVERY,
            "reviewed-reincorporation-required" to LatteDailyBackupWorker.ERROR_RECOVERY,
            "generation-changed" to LatteDailyBackupWorker.ERROR_RECOVERY,
            "epoch-changed" to LatteDailyBackupWorker.ERROR_RECOVERY,
        )
        for ((code, expectedKind) in cases) {
            val result = LatteDailyBackupWorker.classifyDailyBackupFailure(
                LatteSyncFailure(code, 403),
                manual = false,
                finishedAt = 5678L,
            )
            val failure = result.shouldBeInstanceOf<ListenableWorker.Result.Failure>()
            failure.outputData.getString(LatteDailyBackupWorker.BACKUP_ERROR_KIND) shouldBe expectedKind
        }
    }

    @Test
    fun `transient errors retry automatic backup and fail manual backup`() {
        LatteDailyBackupWorker.classifyDailyBackupFailure(
            IOException("network timeout"),
            manual = false,
        ).shouldBeInstanceOf<ListenableWorker.Result.Retry>()

        val manualFailure = LatteDailyBackupWorker.classifyDailyBackupFailure(
            IOException("network timeout"),
            manual = true,
            finishedAt = 9999L,
        ).shouldBeInstanceOf<ListenableWorker.Result.Failure>()
        manualFailure.outputData.getString(LatteDailyBackupWorker.BACKUP_ERROR_KIND) shouldBe
            LatteDailyBackupWorker.ERROR_GENERIC
    }

    @Test
    fun `cloudBackupErrorNotificationMessage notifies manual generic failures and non-retryable automatic failures`() {
        LatteDailyBackupWorker.cloudBackupErrorNotificationMessage(
            IOException("network timeout"),
            manual = false,
        ) shouldBe null

        LatteDailyBackupWorker.cloudBackupErrorNotificationMessage(
            IOException("network timeout"),
            manual = true,
        ) shouldBe AYMR.strings.backup_sync_cloud_error

        LatteDailyBackupWorker.cloudBackupErrorNotificationMessage(
            null,
            manual = true,
        ) shouldBe AYMR.strings.backup_sync_cloud_error

        LatteDailyBackupWorker.cloudBackupErrorNotificationMessage(
            LatteSyncFailure("recent-auth-required", httpStatus = 403),
            manual = false,
        ) shouldBe AYMR.strings.backup_schedule_cloud_auth_error

        LatteDailyBackupWorker.cloudBackupErrorNotificationMessage(
            LatteSyncFailure("generation-changed", httpStatus = 409),
            manual = false,
        ) shouldBe AYMR.strings.backup_schedule_cloud_recovery_needed

        LatteDailyBackupWorker.cloudBackupErrorNotificationMessage(
            CloudBackupConflict(),
            manual = true,
        ) shouldBe AYMR.strings.backup_schedule_cloud_conflict
    }

    @Test
    fun `mergeBackupWorkInfos ignores idle enqueued periodic work while keeping running and finished periodic work`() {
        val manualDone = work(WorkInfo.State.SUCCEEDED)
        val periodicIdle = work(WorkInfo.State.ENQUEUED)
        val periodicRunning = work(WorkInfo.State.RUNNING)
        val periodicFailed = work(WorkInfo.State.FAILED)

        mergeBackupWorkInfos(listOf(manualDone), listOf(periodicIdle)) shouldBe listOf(manualDone)
        mergeBackupWorkInfos(listOf(manualDone), listOf(periodicRunning)) shouldBe listOf(manualDone, periodicRunning)
        mergeBackupWorkInfos(listOf(manualDone), listOf(periodicFailed)) shouldBe listOf(manualDone, periodicFailed)
    }

    @Test
    fun `resolveManualOptions round trips serialized BackupOptions and ignores absent or malformed payloads`() {
        val custom = BackupOptions(
            libraryEntries = true,
            categories = false,
            chapters = true,
            tracking = false,
            history = false,
            readEntries = false,
            appSettings = true,
            extensionRepoSettings = false,
            customButton = false,
            sourceSettings = true,
            privateSettings = true,
            extensions = true,
        )
        LatteDailyBackupWorker.resolveManualOptions(workDataOf()) shouldBe null
        LatteDailyBackupWorker.resolveManualOptions(workDataOf("options" to booleanArrayOf(true))) shouldBe null
        LatteDailyBackupWorker.resolveManualOptions(workDataOf("options" to custom.asBooleanArray())) shouldBe custom
    }

    private fun work(state: WorkInfo.State): WorkInfo = mockk {
        val workId = UUID.randomUUID()
        every { id } returns workId
        every { this@mockk.state } returns state
    }
}
