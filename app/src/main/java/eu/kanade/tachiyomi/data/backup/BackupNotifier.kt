package eu.kanade.tachiyomi.data.backup

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import androidx.core.app.NotificationCompat
import aniyomi.domain.sync.causal.Stack
import com.hippo.unifile.UniFile
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.util.concurrent.TimeUnit

class BackupNotifier(private val context: Context) {

    private val preferences: SecurityPreferences by injectLazy()

    private val progressNotificationBuilder = context.notificationBuilder(
        Notifications.CHANNEL_BACKUP_RESTORE_PROGRESS,
    ) {
        setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
        setSmallIcon(R.drawable.ic_ani)
        setAutoCancel(false)
        setOngoing(true)
        setOnlyAlertOnce(true)
    }

    private val completeNotificationBuilder = context.notificationBuilder(
        Notifications.CHANNEL_BACKUP_RESTORE_COMPLETE,
    ) {
        setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
        setSmallIcon(R.drawable.ic_ani)
        setAutoCancel(false)
    }

    private fun NotificationCompat.Builder.show(id: Int) {
        context.notify(id, build())
    }

    fun showBackupProgress(): NotificationCompat.Builder {
        val builder = with(progressNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.creating_backup))

            setProgress(0, 0, true)
        }

        builder.show(Notifications.ID_BACKUP_PROGRESS)

        return builder
    }

    fun showBackupError(error: String?) {
        context.cancelNotification(Notifications.ID_BACKUP_PROGRESS)

        with(completeNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.creating_backup_error))
            setContentText(error)

            show(Notifications.ID_BACKUP_COMPLETE)
        }
    }

    fun showCloudBackupError(message: String) {
        context.notify(
            ID_CLOUD_BACKUP_ERROR,
            Notifications.CHANNEL_BACKUP_RESTORE_COMPLETE,
        ) {
            setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
            setSmallIcon(R.drawable.ic_ani)
            setContentTitle(context.stringResource(AYMR.strings.backup_schedule_cloud_failed_title))
            setContentText(message)
            setStyle(NotificationCompat.BigTextStyle().bigText(message))
            setContentIntent(openMainActivityPendingIntent(ID_CLOUD_BACKUP_ERROR))
            setAutoCancel(true)
        }
    }

    fun showAutoBackupError(message: String) {
        context.cancelNotification(Notifications.ID_BACKUP_PROGRESS)

        context.notify(
            Notifications.ID_BACKUP_COMPLETE,
            Notifications.CHANNEL_BACKUP_RESTORE_COMPLETE,
        ) {
            setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
            setSmallIcon(R.drawable.ic_ani)
            setContentTitle(context.stringResource(AYMR.strings.backup_schedule_local_failed_title))
            setContentText(message)
            setStyle(NotificationCompat.BigTextStyle().bigText(message))
            setContentIntent(openMainActivityPendingIntent(Notifications.ID_BACKUP_COMPLETE))
            setAutoCancel(true)
        }
    }

    private fun openMainActivityPendingIntent(requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun showBackupComplete(file: UniFile) {
        context.cancelNotification(Notifications.ID_BACKUP_PROGRESS)

        with(completeNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.backup_created))
            setContentText(file.displayablePath)

            clearActions()
            addAction(
                R.drawable.ic_share_24dp,
                context.stringResource(MR.strings.action_share),
                NotificationReceiver.shareBackupPendingBroadcast(context, file.uri),
            )

            show(Notifications.ID_BACKUP_COMPLETE)
        }
    }

    @Synchronized
    fun showRestoreProgress(
        content: String = "",
        progress: Int = 0,
        maxAmount: Int = 100,
        sync: Boolean = false,
    ): Notification {
        val notification = with(progressNotificationBuilder) {
            val contentTitle = if (sync) {
                context.stringResource(MR.strings.syncing_library)
            } else {
                context.stringResource(MR.strings.restoring_backup)
            }
            setContentTitle(contentTitle)

            if (!preferences.hideNotificationContent().get()) {
                setContentText(content)
            }

            setProgress(maxAmount, progress, false)
            setOnlyAlertOnce(true)

            clearActions()
            addAction(
                R.drawable.ic_close_24dp,
                context.stringResource(MR.strings.action_cancel),
                NotificationReceiver.cancelRestorePendingBroadcast(
                    context,
                    Notifications.ID_RESTORE_PROGRESS,
                ),
            )
            build()
        }

        context.notify(Notifications.ID_RESTORE_PROGRESS, notification)

        return notification
    }

    fun showRestoreError(error: String?) {
        context.cancelNotification(Notifications.ID_RESTORE_PROGRESS)

        with(completeNotificationBuilder) {
            setContentTitle(context.stringResource(MR.strings.restoring_backup_error))
            setContentText(error)

            show(Notifications.ID_RESTORE_COMPLETE)
        }
    }

    fun showRestoreComplete(
        time: Long,
        errorCount: Int,
        path: String?,
        file: String?,
        sync: Boolean,
        localReferences: Map<Stack, LocalCategoryReferences.InspectionStatus> = emptyMap(),
    ) {
        val contentTitle = if (sync) {
            context.stringResource(MR.strings.library_sync_complete)
        } else {
            context.stringResource(MR.strings.restore_completed)
        }

        context.cancelNotification(Notifications.ID_RESTORE_PROGRESS)

        val timeString = context.stringResource(
            MR.strings.restore_duration,
            TimeUnit.MILLISECONDS.toMinutes(time),
            TimeUnit.MILLISECONDS.toSeconds(time) - TimeUnit.MINUTES.toSeconds(
                TimeUnit.MILLISECONDS.toMinutes(time),
            ),
        )

        with(completeNotificationBuilder) {
            setContentTitle(contentTitle)
            val baseMessage = context.resources.getQuantityString(
                R.plurals.restore_completed_message,
                errorCount,
                timeString,
                errorCount,
            )
            val completionMessage = restoreCompletionText(
                baseMessage,
                localReferences,
                { stack ->
                    context.stringResource(
                        if (stack ==
                            Stack.MANGA
                        ) {
                            AYMR.strings.label_manga
                        } else {
                            AYMR.strings.label_anime
                        },
                    )
                },
                context.stringResource(AYMR.strings.sync_reference_review_pending),
                context.stringResource(AYMR.strings.sync_reference_status_unavailable),
                context.stringResource(AYMR.strings.sync_reference_restore_route),
            )
            setContentText(completionMessage)
            setStyle(
                if (completionMessage ==
                    baseMessage
                ) {
                    null
                } else {
                    NotificationCompat.BigTextStyle().bigText(completionMessage)
                },
            )

            clearActions()
            if (errorCount > 0 && !path.isNullOrEmpty() && !file.isNullOrEmpty()) {
                val destFile = File(path, file)
                val uri = destFile.getUriCompat(context)

                val errorLogIntent = NotificationReceiver.openErrorLogPendingActivity(context, uri)
                setContentIntent(errorLogIntent)
                addAction(
                    R.drawable.ic_folder_24dp,
                    context.stringResource(MR.strings.action_show_errors),
                    errorLogIntent,
                )
            }

            show(Notifications.ID_RESTORE_COMPLETE)
        }
    }

    companion object {
        private const val ID_CLOUD_BACKUP_ERROR = -505

        internal fun restoreCompletionText(
            base: String,
            localReferences: Map<Stack, LocalCategoryReferences.InspectionStatus>,
            stackLabel: (Stack) -> String,
            pending: String,
            unavailable: String,
            route: String,
        ): String {
            val notices = localReferences.filterValues { it != LocalCategoryReferences.InspectionStatus.VALID }
            if (notices.isEmpty()) return base
            val details = notices.map { (stack, status) ->
                val message = if (status == LocalCategoryReferences.InspectionStatus.PENDING) pending else unavailable
                "${stackLabel(stack)}: $message"
            }
            return (listOf(base) + details + route).joinToString("\n")
        }
    }
}
