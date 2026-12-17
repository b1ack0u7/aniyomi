package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import android.util.AtomicFile
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupRead
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.core.database.DatabaseInitializer
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID

class ReviewedBackupRestoreJob(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val notifier = BackupNotifier(context)

    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        Notifications.ID_RESTORE_PROGRESS,
        notifier.showRestoreProgress(),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
    )

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val requestFile = requestFile(applicationContext, id)
        if (resultFile(applicationContext, id).exists()) {
            result(applicationContext, id)
            releaseProtection(applicationContext, id)
            requestFile.delete()
            payloadFile(applicationContext, id).delete()
            payloadFile(applicationContext, id, cloud = true).delete()
            return@withContext Result.success()
        }
        val started = SystemClock.elapsedRealtime()
        var finished = false
        try {
            val stored = json.decodeFromString<ReviewedRestoreRequest>(
                AtomicFile(requestFile).readFully().decodeToString(),
            )
            val payload = parser.decodeFromByteArray(
                Backup.serializer(),
                AtomicFile(payloadFile(applicationContext, id)).readFully(),
            )
            val cloud = stored.cloudRead?.let { read ->
                CloudBackupRead(
                    parser.decodeFromByteArray(
                        Backup.serializer(),
                        AtomicFile(payloadFile(applicationContext, id, cloud = true)).readFully(),
                    ),
                    read.id,
                    read.identity,
                    read.includePrivateSettings,
                    read.includeExtensions,
                    read.observed,
                    read.permissionGenerations,
                )
            }
            val request = stored.copy(plan = stored.plan.withPayload(payload), cloudRead = cloud)
            check(authorization() == request.authorization) { "Restore authorization changed" }
            setForegroundSafely()
            Injekt.get<DatabaseInitializer>().awaitReady()
            LibrarySyncPlatform.runtime()?.let { runtime ->
                withTimeout(60_000) { runtime.state.first { it.ready && !it.switchingProfile } }
            }
            val restore = ReviewedBackupRestore(applicationContext)
            val plan = restore.attachBackgroundPlan(request.plan, request.context, request.session != session)
            request.cloudRead?.let { checkNotNull(LibrarySyncPlatform.cloudBackup()).validate(it) }
            val result = coroutineScope {
                val updates = Channel<ReviewedBackupProgress>(Channel.CONFLATED)
                val counts = mutableMapOf<ReviewedBackupSection, Int>()
                val total = request.plan.entries.count {
                    val choice = request.choices[it.id] ?: request.plan.retainedChoices[it.id]
                        ?: ReviewedBackupChoice.USE_BACKUP
                    choice == ReviewedBackupChoice.USE_BACKUP ||
                        choice == ReviewedBackupChoice.KEEP_DEVICE &&
                        it.section in setOf(ReviewedBackupSection.MANGA, ReviewedBackupSection.ANIME)
                }.coerceAtLeast(1)
                val reporter = launch {
                    var lastReport = 0L
                    var lastProgressAt = 0L
                    for (progress in updates) {
                        val now = SystemClock.elapsedRealtime()
                        fun record(section: ReviewedBackupProgress.Section) {
                            if (section.processed > counts.getOrDefault(section.section, 0)) {
                                lastProgressAt = System.currentTimeMillis()
                            }
                            counts[section.section] = section.processed
                        }
                        if (progress is ReviewedBackupProgress.Section) record(progress)
                        if (progress is ReviewedBackupProgress.Libraries) {
                            listOfNotNull(progress.anime.section, progress.manga.section).forEach(::record)
                        }
                        if (now - lastReport < 150 && progress != ReviewedBackupProgress.Finalizing) continue
                        lastReport = now
                        setProgress(
                            workDataOf(
                                PROGRESS to Json.encodeToString(progress),
                                LAST_PROGRESS_AT to lastProgressAt,
                            ),
                        )
                        val processed = if (progress == ReviewedBackupProgress.Finalizing) {
                            total
                        } else {
                            counts.values.sum().coerceAtMost(total)
                        }
                        notifier.showRestoreProgress(
                            applicationContext.stringResource(
                                AYMR.strings.backup_sync_progress_count,
                                processed,
                                total,
                            ),
                            processed,
                            total,
                        )
                    }
                }
                try {
                    restore.apply(
                        plan,
                        request.choices,
                        schedulePublication = true,
                        cloudRead = request.cloudRead,
                        background = true,
                        protection = request.protection,
                    ) { updates.trySend(it) }
                } finally {
                    updates.close()
                    reporter.join()
                }
            }
            currentCoroutineContext().ensureActive()
            check(result is ReviewedBackupResult.Applied)
            writeAtomic(resultFile(applicationContext, id), json.encodeToString(result).encodeToByteArray())
            if (request.fromOnboarding && result.canFinishOnboarding) {
                Injekt.get<BasePreferences>().shownOnboardingFlow().set(true)
            }
            notifier.showRestoreComplete(SystemClock.elapsedRealtime() - started, result.failed, null, null, false)
            finished = true
            Result.success()
        } catch (_: ReviewedBackupPublicationPending) {
            val reason = ReviewedBackupFailureReason.PUBLICATION_PENDING
            finished = true
            runCatching { writeAtomic(failureFile(applicationContext, id), reason.name.encodeToByteArray()) }
            runCatching {
                notifier.showRestoreError(applicationContext.stringResource(AYMR.strings.import_publication_pending))
            }
            Result.failure(workDataOf(FAILURE_REASON to reason.name))
        } catch (_: TimeoutCancellationException) {
            Result.retry()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            val reason = ReviewedBackupFailureReason.INTERRUPTED
            finished = true
            runCatching { writeAtomic(failureFile(applicationContext, id), reason.name.encodeToByteArray()) }
            runCatching {
                notifier.showRestoreError(applicationContext.stringResource(MR.strings.restoring_backup_error))
            }
            Result.failure(workDataOf(FAILURE_REASON to reason.name))
        } finally {
            applicationContext.cancelNotification(Notifications.ID_RESTORE_PROGRESS)
            if (finished) {
                releaseProtection(applicationContext, id)
                requestFile.delete()
                payloadFile(applicationContext, id).delete()
                payloadFile(applicationContext, id, cloud = true).delete()
            }
        }
    }

    internal companion object {
        const val NAME = "ReviewedBackupRestore"
        const val PROGRESS = "reviewed_progress"
        const val LAST_PROGRESS_AT = "reviewed_last_progress_at"
        const val FAILURE_REASON = "reviewed_failure_reason"
        private val lock = Mutex()
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val session = UUID.randomUUID().toString()
        private val parser = ProtoBuf
        private val json = Json { allowStructuredMapKeys = true }

        suspend fun enqueue(
            context: Context,
            plan: ReviewedBackupPlan,
            choices: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
            cloudRead: CloudBackupRead?,
            contents: ReviewedBackupContents? = null,
            fromOnboarding: Boolean = false,
            archivedRecoveryVolume: Boolean = false,
        ): UUID = withContext(Dispatchers.IO) {
            lock.withLock {
                cleanupFinished(context)
                check(context.workManager.getWorkInfosForUniqueWork(NAME).get().none { !it.state.isFinished }) {
                    context.stringResource(MR.strings.restore_in_progress)
                }
                val work = OneTimeWorkRequestBuilder<ReviewedBackupRestoreJob>().addTag(NAME).apply {
                    if (cloudRead != null) {
                        setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    }
                }.build()
                val manifest = ReviewedPreferenceRestoreGuard(
                    work.id.toString(),
                    emptyMap(),
                    plan.payload.backupSourcePreferences.associate { it.sourceKey to emptyMap() },
                )
                writeAtomic(protectionFile(context, work.id), json.encodeToString(manifest).encodeToByteArray())
                try {
                    val protection = ReviewedPreferenceRestoreGuard.capture(context, work.id.toString(), plan.payload)
                    val request = ReviewedRestoreRequest(
                        plan,
                        choices,
                        cloudRead,
                        ReviewedBackupRestore(context).backgroundContext(),
                        session,
                        protection,
                        authorization = authorization(),
                        fromOnboarding = fromOnboarding,
                        archivedRecoveryVolume = archivedRecoveryVolume,
                    )
                    writeAtomic(
                        payloadFile(context, work.id),
                        parser.encodeToByteArray(Backup.serializer(), plan.payload),
                    )
                    cloudRead?.let {
                        writeAtomic(
                            payloadFile(context, work.id, cloud = true),
                            parser.encodeToByteArray(Backup.serializer(), it.backup),
                        )
                    }
                    writeAtomic(requestFile(context, work.id), json.encodeToString(request).encodeToByteArray())
                    writeAtomic(
                        presentationFile(context, work.id),
                        json.encodeToString(
                            ReviewedBackupJobPresentation.from(
                                plan,
                                choices,
                                contents,
                                request.authorization,
                                request.context,
                                archivedRecoveryVolume = archivedRecoveryVolume,
                            ),
                        ).encodeToByteArray(),
                    )
                    context.workManager.enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, work).result.get()
                    work.id
                } catch (error: Exception) {
                    releaseProtection(context, work.id)
                    requestFile(context, work.id).delete()
                    payloadFile(context, work.id).delete()
                    payloadFile(context, work.id, cloud = true).delete()
                    presentationFile(context, work.id).delete()
                    throw error
                }
            }
        }

        fun isAnyRestoreRunning(context: Context): Boolean =
            BackupRestoreJob.isRunning(context) ||
                context.workManager.getWorkInfosForUniqueWork(NAME).get().any { !it.state.isFinished }

        suspend fun active(context: Context): UUID? = withContext(Dispatchers.IO) {
            context.workManager.getWorkInfosForUniqueWork(NAME).get().firstOrNull { !it.state.isFinished }?.id
        }

        suspend fun latest(context: Context): UUID? = withContext(Dispatchers.IO) {
            active(context)?.takeIf { presentation(context, it) != null } ?: directory(context).listFiles().orEmpty()
                .filter { it.extension == "presentation" }
                .sortedByDescending { it.lastModified() }
                .firstNotNullOfOrNull { file ->
                    runCatching { UUID.fromString(file.nameWithoutExtension) }.getOrNull()
                        ?.takeIf { presentation(context, it) != null }
                }
        }

        suspend fun presentation(context: Context, id: UUID): ReviewedBackupJobPresentation? =
            withContext(Dispatchers.IO) {
                val file = presentationFile(context, id)
                if (!file.exists()) return@withContext null
                if (ContentPrivacyBoundary.isChanging) {
                    return@withContext null
                }
                val privacy = ContentPrivacyBoundary.generation
                val provider = ContentSessions.providerGeneration
                val capturedAuthorization = authorization()
                val presentation = runCatching {
                    json.decodeFromString<ReviewedBackupJobPresentation>(AtomicFile(file).readFully().decodeToString())
                }.getOrNull() ?: return@withContext null
                if (presentation.authorization != capturedAuthorization) return@withContext null
                val currentContext = runCatching { ReviewedBackupRestore(context).backgroundContext() }.getOrNull()
                presentation.takeIf {
                    it.context == currentContext &&
                        privacy == ContentPrivacyBoundary.generation &&
                        !ContentPrivacyBoundary.isChanging &&
                        provider == ContentSessions.providerGeneration &&
                        capturedAuthorization == authorization()
                }
            }

        fun lastProgressAt(info: WorkInfo): Long? = info.progress.getLong(LAST_PROGRESS_AT, 0L).takeIf { it > 0 }

        suspend fun completed(context: Context, id: UUID): ReviewedBackupResult.Applied? =
            withContext(Dispatchers.IO) {
                if (resultFile(context, id).exists()) result(context, id) else null
            }

        suspend fun failureReason(context: Context, id: UUID): ReviewedBackupFailureReason? =
            withContext(Dispatchers.IO) {
                val file = failureFile(context, id)
                if (!file.exists()) return@withContext null
                ReviewedBackupFailureReason.fromName(
                    runCatching {
                        AtomicFile(file).readFully().decodeToString()
                    }.getOrNull(),
                )
            }

        fun progress(info: WorkInfo): ReviewedBackupProgress? = info.progress.getString(PROGRESS)?.let {
            Json.decodeFromString<ReviewedBackupProgress>(it)
        }

        suspend fun result(context: Context, id: UUID): ReviewedBackupResult.Applied = withContext(Dispatchers.IO) {
            json.decodeFromString(AtomicFile(resultFile(context, id)).readFully().decodeToString())
        }

        private fun authorization(): String =
            (Injekt.get<PreferenceStore>() as AndroidPreferenceStore).restoreAuthorization()

        fun invalidate(context: Context) {
            (Injekt.get<PreferenceStore>() as AndroidPreferenceStore).invalidateRestores()
            stop(context)
        }

        fun stop(context: Context) {
            val cancelled = context.workManager.cancelUniqueWork(NAME)
            cleanupScope.launch {
                cancelled.result.get()
                cleanup(context)
            }
        }

        suspend fun cleanup(context: Context) = withContext(Dispatchers.IO) {
            lock.withLock { cleanupFinished(context) }
        }

        private fun cleanupFinished(context: Context) {
            directory(context).listFiles().orEmpty().filter { it.extension == "protection" }.forEach { file ->
                val workId = runCatching { UUID.fromString(file.nameWithoutExtension) }.getOrNull() ?: return@forEach
                val info = context.workManager.getWorkInfoById(workId).get()
                if (info != null && !info.state.isFinished) return@forEach
                releaseProtection(context, workId)
                requestFile(context, workId).delete()
                payloadFile(context, workId).delete()
                payloadFile(context, workId, cloud = true).delete()
            }
        }

        private fun releaseProtection(context: Context, id: UUID) {
            val file = AtomicFile(protectionFile(context, id))
            if (!file.baseFile.exists()) return
            val guard = json.decodeFromString<ReviewedPreferenceRestoreGuard>(file.readFully().decodeToString())
            guard.release(context)
            file.delete()
        }

        private fun directory(context: Context) = File(context.noBackupFilesDir, "reviewed-restore-jobs").apply {
            mkdirs()
        }

        private fun requestFile(context: Context, id: UUID) = File(directory(context), "$id.request")
        private fun resultFile(context: Context, id: UUID) = File(directory(context), "$id.result")
        private fun failureFile(context: Context, id: UUID) = File(directory(context), "$id.failure")
        private fun presentationFile(context: Context, id: UUID) = File(directory(context), "$id.presentation")
        private fun protectionFile(context: Context, id: UUID) = File(directory(context), "$id.protection")

        private fun payloadFile(context: Context, id: UUID, cloud: Boolean = false) =
            File(directory(context), if (cloud) "$id.cloud" else "$id.backup")

        private fun writeAtomic(file: File, bytes: ByteArray) {
            val atomic = AtomicFile(file)
            val stream = atomic.startWrite()
            try {
                stream.write(bytes)
                atomic.finishWrite(stream)
            } catch (error: Exception) {
                atomic.failWrite(stream)
                throw error
            }
        }
    }
}

@Serializable
internal data class ReviewedBackupJobPresentation(
    val contents: ReviewedBackupContents,
    val entries: List<ReviewedBackupEntry>,
    val plan: ReviewedBackupPlan? = null,
    val authorization: String = "",
    val context: String = "",
    val mangaSources: Set<Long> = emptySet(),
    val animeSources: Set<Long> = emptySet(),
    val archivedRecoveryVolume: Boolean = false,
) {
    companion object {
        fun from(
            plan: ReviewedBackupPlan,
            choices: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
            contents: ReviewedBackupContents?,
            authorization: String,
            context: String,
            archivedRecoveryVolume: Boolean = false,
        ) = ReviewedBackupJobPresentation(
            contents = contents ?: ReviewedBackupContents.from(plan.payload),
            entries = plan.entries.filter {
                (choices[it.id] ?: plan.retainedChoices[it.id]) != ReviewedBackupChoice.SKIP
            },
            plan = ReviewedBackupPlan(
                isLegacy = plan.isLegacy,
                entries = emptyList(),
                retainedChoices = emptyMap(),
                observations = emptyMap(),
                identity = plan.identity,
                completed = emptySet(),
                providerGeneration = plan.providerGeneration,
                privacyGeneration = plan.privacyGeneration,
                includeOutsideLibrary = plan.includeOutsideLibrary,
                omittedProgressTitleCount = plan.omittedProgressTitleCount,
                omittedExtensionNames = plan.omittedExtensionNames,
                globalIncognitoActive = plan.globalIncognitoActive,
                unresolvedSourceNames = plan.unresolvedSourceNames,
                unresolvedSourceTitleCount = plan.unresolvedSourceTitleCount,
                omittedMangaSources = plan.omittedMangaSources,
                omittedAnimeSources = plan.omittedAnimeSources,
            ),
            authorization = authorization,
            context = context,
            mangaSources = plan.payload.backupManga.mapTo(hashSetOf()) { it.source }
                .takeIf { (contents?.manga ?: plan.payload.backupManga.size) > 0 }.orEmpty(),
            animeSources = plan.payload.backupAnime.mapTo(hashSetOf()) { it.source }
                .takeIf { (contents?.anime ?: plan.payload.backupAnime.size) > 0 }.orEmpty(),
            archivedRecoveryVolume = archivedRecoveryVolume,
        )
    }
}

@Serializable
internal data class ReviewedRestoreRequest(
    val plan: ReviewedBackupPlan,
    val choices: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
    val cloudRead: CloudBackupRead?,
    val context: String,
    val session: String,
    val protection: ReviewedPreferenceRestoreGuard,
    val authorization: String = "",
    val fromOnboarding: Boolean = false,
    val archivedRecoveryVolume: Boolean = false,
)
