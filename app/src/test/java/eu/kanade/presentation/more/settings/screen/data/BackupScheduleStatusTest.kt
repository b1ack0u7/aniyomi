package eu.kanade.presentation.more.settings.screen.data

import androidx.work.WorkInfo
import eu.kanade.tachiyomi.sync.v3.LatteDailyBackupWorker
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.i18n.aniyomi.AYMR

class BackupScheduleStatusTest {
    @Test
    fun `a cancelled or failed recent request is not hidden by an earlier successful copy`() {
        val completed = work(WorkInfo.State.SUCCEEDED, requested = 10, finished = 20)
        val cancelled = work(WorkInfo.State.CANCELLED, requested = 30)
        val failed = work(WorkInfo.State.FAILED, requested = 40, finished = 50)

        latestBackupWork(listOf(completed, cancelled)) shouldBe cancelled
        latestBackupWork(listOf(failed, completed, cancelled)) shouldBe failed
    }

    @Test
    fun `queued work takes precedence over a completed result and running takes precedence over queued`() {
        val completed = work(WorkInfo.State.SUCCEEDED, requested = 10, finished = 20)
        val queued = work(WorkInfo.State.ENQUEUED, requested = 30)
        val running = work(WorkInfo.State.RUNNING, requested = 25)

        latestBackupWork(listOf(completed, queued)) shouldBe queued
        latestBackupWork(listOf(completed, queued, running)) shouldBe running
        latestBackupWork(emptyList()) shouldBe null
    }

    @Test
    fun `failed cloud backup status reflects specific error kind when present`() {
        val conflict = work(WorkInfo.State.FAILED, requested = 10, errorKind = LatteDailyBackupWorker.ERROR_CONFLICT)
        val auth = work(WorkInfo.State.FAILED, requested = 10, errorKind = LatteDailyBackupWorker.ERROR_AUTH)
        val recovery = work(WorkInfo.State.FAILED, requested = 10, errorKind = LatteDailyBackupWorker.ERROR_RECOVERY)
        val generic = work(WorkInfo.State.FAILED, requested = 10, errorKind = LatteDailyBackupWorker.ERROR_GENERIC)
        val absent = work(WorkInfo.State.FAILED, requested = 10, errorKind = null)

        backupStatusMessage(conflict) shouldBe AYMR.strings.backup_schedule_cloud_conflict
        backupStatusMessage(auth) shouldBe AYMR.strings.backup_schedule_cloud_auth_error
        backupStatusMessage(recovery) shouldBe AYMR.strings.backup_schedule_cloud_recovery_needed
        backupStatusMessage(generic) shouldBe AYMR.strings.backup_schedule_failed
        backupStatusMessage(absent) shouldBe AYMR.strings.backup_schedule_failed
    }

    private fun work(
        state: WorkInfo.State,
        requested: Long,
        finished: Long = 0,
        errorKind: String? = null,
    ): WorkInfo = mockk {
        every { this@mockk.state } returns state
        every { tags } returns setOf("backup_requested_at:$requested")
        every { outputData.getLong("backup_finished_at", 0) } returns finished
        every { outputData.getString(LatteDailyBackupWorker.BACKUP_ERROR_KIND) } returns errorKind
    }
}
