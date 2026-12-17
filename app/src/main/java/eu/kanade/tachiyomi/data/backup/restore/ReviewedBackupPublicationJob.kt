package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.domain.sync.LibrarySyncV3Platform
import eu.kanade.domain.sync.RestorePublicationInvalidated
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

internal suspend fun prepareRuntimeForRestorePublication(
    runtime: LibrarySyncRuntime,
    reconnect: suspend () -> Unit = { LibrarySyncV3Platform.account?.reconnectAutomatically() },
    hasActiveOrResumableAccount: () -> Boolean = {
        val account = LibrarySyncV3Platform.account
        account == null || account.connection.value != null || account.hasResumableSession
    },
    timeoutMs: Long = 60_000L,
): Boolean {
    if (!runtime.state.value.authenticated) {
        reconnect()
    }
    val ready = withTimeoutOrNull(timeoutMs) {
        runtime.state.first { state ->
            state.authenticated ||
                (state.ready && (!state.enabled || state.differentProfileOwner || state.profileReadFailed)) ||
                !hasActiveOrResumableAccount()
        }
    } ?: return false
    return ready.authenticated || (ready.ready && (!ready.enabled || ready.differentProfileOwner))
}

class ReviewedBackupPublicationJob(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val runtime = LibrarySyncPlatform.runtime() ?: return@withContext Result.success()
        val pending = ReviewedBackupRestore.applyLock.withLock { ReviewedBackupJournal.pending(applicationContext) }
        if (pending.none { it.second.requiresReview.isEmpty() }) {
            return@withContext Result.success()
        }
        val ready = try {
            prepareRuntimeForRestorePublication(runtime)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logcat(LogPriority.WARN, error) { "Reviewed backup publication reconnect will retry" }
            return@withContext Result.retry()
        }
        if (!ready) {
            return@withContext Result.retry()
        }
        var retry = false
        for ((journal, publication) in pending) {
            if (publication.requiresReview.isNotEmpty()) continue
            try {
                val updated = runtime.publishRestoreInBackground(publication.cut) { cloud, eligible ->
                    val selection = publication.selection
                    when {
                        selection == null -> null
                        publication.capturePending -> {
                            val captured = withContext(Dispatchers.IO) {
                                selection.captureVersions(
                                    applicationContext,
                                    supportsExtensionStore = cloud?.supportsExtensionStore ?: false,
                                )
                            }
                            val review = captured.components.mapTo(hashSetOf()) { it.ref }
                            publication.copy(selection = captured, requiresReview = review, capturePending = false)
                                .takeIf { review.isNotEmpty() }
                        }
                        else -> {
                            val review = checkNotNull(cloud).publishRestored(publication, eligible)
                            publication.copy(requiresReview = review).takeIf { review.isNotEmpty() }
                        }
                    }
                }
                journal.finishPublication(publication, updated)
            } catch (error: CancellationException) {
                throw error
            } catch (_: RestorePublicationInvalidated) {
                journal.finishPublication(publication, null)
            } catch (error: Exception) {
                logcat(LogPriority.WARN, error) { "Reviewed backup publication will retry" }
                retry = true
            } finally {
                changes.update { it + 1 }
            }
        }
        if (retry) Result.retry() else Result.success()
    }

    internal companion object {
        private const val NAME = "ReviewedBackupPublication"
        private val changes = MutableStateFlow(0L)
        val journalChanges = changes.asStateFlow()

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<ReviewedBackupPublicationJob>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            try {
                context.workManager.enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            } catch (error: IllegalStateException) {
                logcat(LogPriority.WARN, error) { "Reviewed backup publication will be scheduled from the journal" }
            }
            changes.update { it + 1 }
        }

        fun recover(context: Context) {
            if (LibrarySyncPlatform.runtime() != null &&
                ReviewedBackupJournal.pending(context).any {
                    it.second.requiresReview.isEmpty()
                }
            ) {
                enqueue(context)
            }
        }
    }
}
