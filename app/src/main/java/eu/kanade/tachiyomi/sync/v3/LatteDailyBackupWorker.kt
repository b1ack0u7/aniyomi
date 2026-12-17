package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncV3Platform
import eu.kanade.presentation.more.settings.screen.data.invalidateCloudBackupOverview
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupConflict
import eu.kanade.tachiyomi.data.backup.create.BACKUP_FINISHED_AT
import eu.kanade.tachiyomi.data.backup.create.BACKUP_REQUESTED_AT
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.create.mergeBackupWorkInfos
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.domain.backup.service.BackupScheduleClock
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

class LatteDailyBackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        try {
            LibrarySyncV3Platform.account?.reconnectAutomatically()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return unsuccessful(error)
        }
        val runtime = withContext(Dispatchers.Main.immediate) {
            val runtime = LibrarySyncPlatform.runtime() ?: return@withContext null
            withTimeoutOrNull(60_000) { runtime.state.first { it.enabled && it.authenticated } }
                ?: return@withContext null
            runtime
        } ?: return unsuccessful()
        return try {
            val manual = inputData.getBoolean(MANUAL, false)
            val manualOptions = resolveManualOptions(inputData)
            var created = false
            runtime.withBackgroundCloudBackup { service ->
                val options = if (manualOptions != null) {
                    manualOptions
                } else {
                    val overview = service.list()
                    if (!overview.daily && !manual) return@withBackgroundCloudBackup
                    BackupOptions(
                        sourceSettings = overview.privateSettings,
                        privateSettings = overview.privateSettings,
                        extensions = overview.extensions,
                    )
                }
                service.create(options)
                created = true
            }
            if (created) invalidateCloudBackupOverview()
            Result.success(workDataOf(BACKUP_FINISHED_AT to System.currentTimeMillis()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val code = (error as? LatteSyncFailure)?.code
            logcat(LogPriority.WARN) {
                "Daily cloud backup failed (${error::class.simpleName}${code?.let { ":$it" }.orEmpty()})"
            }
            unsuccessful(error)
        }
    }

    private fun unsuccessful(error: Throwable? = null): Result {
        val manual = inputData.getBoolean(MANUAL, false)
        val result = classifyDailyBackupFailure(error, manual = manual)
        if (result is Result.Failure) {
            cloudBackupErrorNotificationMessage(error, manual = manual)?.let { messageRes ->
                BackupNotifier(applicationContext).showCloudBackupError(
                    applicationContext.stringResource(messageRes),
                )
            }
        }
        return result
    }

    companion object {
        const val BACKUP_ERROR_KIND = "backup_error_kind"
        const val ERROR_CONFLICT = "conflict"
        const val ERROR_AUTH = "auth"
        const val ERROR_RECOVERY = "recovery"
        const val ERROR_GENERIC = "generic"

        private const val NAME = "latte-sync-v3-user-daily-backup"
        private const val MANUAL = "manual"
        private const val OPTIONS_KEY = "options"
        private const val MANUAL_NAME = "$NAME:manual"
        private val AUTH_FAILURE_CODES = setOf(
            "forbidden",
            "installation-revoked",
            "session-revoked",
            "writer-revoked",
            "unauthenticated",
            "recent-auth-required",
            "fresh-auth-required",
        )
        private val RECOVERY_FAILURE_CODES = setOf(
            "recovery-review-required",
            "reviewed-reincorporation-required",
            "generation-changed",
            "epoch-changed",
        )
        private val NON_RETRYABLE_CODES = AUTH_FAILURE_CODES + RECOVERY_FAILURE_CODES

        internal fun isNonRetryableFailure(error: Throwable?): Boolean = when (error) {
            is CloudBackupConflict -> true
            is LatteSyncFailure -> error.code in NON_RETRYABLE_CODES
            else -> false
        }

        internal fun classifyBackupErrorKind(error: Throwable?): String = when {
            error is CloudBackupConflict -> ERROR_CONFLICT
            error is LatteSyncFailure && error.code in AUTH_FAILURE_CODES -> ERROR_AUTH
            error is LatteSyncFailure && error.code in RECOVERY_FAILURE_CODES -> ERROR_RECOVERY
            else -> ERROR_GENERIC
        }

        internal fun cloudBackupErrorMessage(errorKind: String?): StringResource? = when (errorKind) {
            ERROR_CONFLICT -> AYMR.strings.backup_schedule_cloud_conflict
            ERROR_AUTH -> AYMR.strings.backup_schedule_cloud_auth_error
            ERROR_RECOVERY -> AYMR.strings.backup_schedule_cloud_recovery_needed
            else -> null
        }

        internal fun cloudBackupErrorNotificationMessage(error: Throwable?, manual: Boolean): StringResource? {
            val specific = cloudBackupErrorMessage(classifyBackupErrorKind(error))
            return when {
                manual -> specific ?: AYMR.strings.backup_sync_cloud_error
                isNonRetryableFailure(error) -> specific
                else -> null
            }
        }

        internal fun classifyDailyBackupFailure(
            error: Throwable?,
            manual: Boolean,
            finishedAt: Long = System.currentTimeMillis(),
        ): Result =
            if (manual || isNonRetryableFailure(error)) {
                Result.failure(
                    workDataOf(
                        BACKUP_FINISHED_AT to finishedAt,
                        BACKUP_ERROR_KIND to classifyBackupErrorKind(error),
                    ),
                )
            } else {
                Result.retry()
            }

        internal fun resolveManualOptions(inputData: Data): BackupOptions? {
            val serialized = inputData.getBooleanArray(OPTIONS_KEY) ?: return null
            if (serialized.size != BackupOptions().asBooleanArray().size) return null
            return BackupOptions.fromBooleanArray(serialized)
        }

        fun isManualJobRunning(context: Context): Boolean =
            context.workManager.getWorkInfosForUniqueWork(MANUAL_NAME).get().any { !it.state.isFinished }

        fun startNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<LatteDailyBackupWorker>()
                .addTag("$BACKUP_REQUESTED_AT${System.currentTimeMillis()}")
                .setInputData(workDataOf(MANUAL to true))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            context.workManager.enqueueUniqueWork(MANUAL_NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun startManual(context: Context, options: BackupOptions) {
            val request = OneTimeWorkRequestBuilder<LatteDailyBackupWorker>()
                .addTag("$BACKUP_REQUESTED_AT${System.currentTimeMillis()}")
                .setInputData(
                    workDataOf(
                        MANUAL to true,
                        OPTIONS_KEY to options.asBooleanArray(),
                    ),
                )
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            context.workManager.enqueueUniqueWork(MANUAL_NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun observe(context: Context): Flow<List<WorkInfo>> = combine(
            context.workManager.getWorkInfosForUniqueWorkFlow(MANUAL_NAME),
            context.workManager.getWorkInfosForUniqueWorkFlow(NAME),
        ) { manual, periodic ->
            mergeBackupWorkInfos(manual, periodic)
        }

        fun completed(context: Context) {
            val preferences = Injekt.get<BackupPreferences>()
            BackupScheduleClock(
                preferences,
            ).completed(BackupScheduleClock.Destination.CLOUD, System.currentTimeMillis())
            if (preferences.cloudBackupScheduled().get()) schedule(context, enabled = true)
        }

        fun schedule(context: Context, enabled: Boolean) {
            val preferences = Injekt.get<BackupPreferences>()
            preferences.cloudBackupScheduled().set(enabled)
            if (!enabled) {
                context.workManager.cancelUniqueWork(NAME)
                return
            }
            val hours = preferences.cloudBackupInterval().get()
                .takeIf { it in setOf(6, 12, 24, 48, 168) } ?: 24
            val request = PeriodicWorkRequestBuilder<LatteDailyBackupWorker>(hours.toLong(), TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true).build(),
                )
                .apply {
                    BackupScheduleClock(preferences).next(
                        BackupScheduleClock.Destination.CLOUD,
                        hours,
                        System.currentTimeMillis(),
                    )?.let { setNextScheduleTimeOverride(it) }
                }
                .build()
            context.workManager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
