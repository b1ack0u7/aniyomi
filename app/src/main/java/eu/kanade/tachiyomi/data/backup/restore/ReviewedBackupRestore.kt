package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.net.Uri
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.tachiyomi.data.backup.BackupDecoder
import eu.kanade.tachiyomi.data.backup.BackupEntryType
import eu.kanade.tachiyomi.data.backup.MAX_REVIEW_DECODED_BYTES
import eu.kanade.tachiyomi.data.backup.MAX_REVIEW_FILE_BYTES
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupRead
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.create.creators.AnimeCategoriesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.AnimeExtensionStoreBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.CustomButtonBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.ExtensionsBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaCategoriesBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.MangaExtensionStoreBackupCreator
import eu.kanade.tachiyomi.data.backup.importer.BackupImportReader
import eu.kanade.tachiyomi.data.backup.limitBackupBytes
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.isPortableBackupPreference
import eu.kanade.tachiyomi.data.backup.restore.restorers.AnimeCategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.AnimeExtensionStoreRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.AnimeRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.CustomButtonRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreOutcome
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreState
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionsRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaCategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaExtensionStoreRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.sync.ExtensionInstallQueue
import eu.kanade.tachiyomi.extension.sync.ExtensionSyncRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import okio.HashingSource
import okio.buffer
import okio.source
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.Date

class ReviewedBackupRestore(private val context: Context) {
    private val preferences: BasePreferences = Injekt.get()
    private val decoder = BackupDecoder(context)
    private val creator = BackupCreator(context, isAutoBackup = false)
    private val parser: ProtoBuf = Injekt.get()
    private val planner = ReviewedBackupPlanner(parser)
    private val mangaRestorer = MangaRestorer()
    private val animeRestorer = AnimeRestorer()
    private val preferenceRestorer = PreferenceRestorer(context)
    private val animeHandler: AnimeDatabaseHandler = Injekt.get()
    private val mangaHandler: MangaDatabaseHandler = Injekt.get()
    private fun journal(identity: ReviewedBackupIdentity, includeOutsideLibrary: Boolean): ReviewedBackupJournal =
        ReviewedBackupJournal.open(context, identity, includeOutsideLibrary)

    internal suspend fun inspectSourceContents(uri: Uri): ReviewedBackupContents = withContext(Dispatchers.IO) {
        ReviewedBackupContents.from(decode(uri, includeExtensions = false).first)
    }

    suspend fun preview(
        uri: Uri,
        includePrivateSettings: Boolean = false,
        includeExtensions: Boolean = false,
        includeOutsideLibrary: Boolean = true,
        includedSections: Set<ReviewedBackupSection>? = null,
        onSourceContents: (ReviewedBackupContents) -> Unit = {},
    ): ReviewedBackupPlan = withContext(Dispatchers.IO) {
        val providerGeneration = ContentSessions.providerGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        requireCurrent(providerGeneration, privacyGeneration)
        val (backup, isLegacy, fileHash) = decode(uri, includeExtensions)
        onSourceContents(ReviewedBackupContents.from(backup))
        preview(
            backup,
            isLegacy,
            fileHash,
            includePrivateSettings,
            includeExtensions,
            includeOutsideLibrary,
            providerGeneration,
            privacyGeneration,
            includedSections,
        )
    }

    suspend fun preview(
        backup: Backup,
        sourceId: String,
        includePrivateSettings: Boolean = false,
        includeExtensions: Boolean = false,
        includeOutsideLibrary: Boolean = true,
        includedSections: Set<ReviewedBackupSection>? = null,
        onSourceContents: (ReviewedBackupContents) -> Unit = {},
    ): ReviewedBackupPlan = withContext(Dispatchers.IO) {
        require(BACKUP_HASH.matches(sourceId))
        val providerGeneration = ContentSessions.providerGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        requireCurrent(providerGeneration, privacyGeneration)
        onSourceContents(ReviewedBackupContents.from(backup))
        preview(
            backup,
            false,
            sourceId,
            includePrivateSettings,
            includeExtensions,
            includeOutsideLibrary,
            providerGeneration,
            privacyGeneration,
            includedSections = includedSections,
        )
    }

    suspend fun preview(
        bytes: ByteArray,
        includePrivateSettings: Boolean = false,
        includeExtensions: Boolean = false,
        includeOutsideLibrary: Boolean = true,
        includedSections: Set<ReviewedBackupSection>? = null,
        includeHistory: Boolean = true,
        onSourceContents: (ReviewedBackupContents) -> Unit = {},
    ): ReviewedBackupPlan = withContext(Dispatchers.IO) {
        val providerGeneration = ContentSessions.providerGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        requireCurrent(providerGeneration, privacyGeneration)
        val (decoded, isLegacy, fileHash) = decode(bytes, includeExtensions)
        val backup = if (includeHistory) decoded else decoded.withoutHistory()
        onSourceContents(ReviewedBackupContents.from(backup))
        val effectiveHash = if (includeHistory) {
            fileHash
        } else {
            "$fileHash:no-history".encodeToByteArray().backupHash()
        }
        preview(
            backup,
            isLegacy,
            effectiveHash,
            includePrivateSettings,
            includeExtensions,
            includeOutsideLibrary,
            providerGeneration,
            privacyGeneration,
            includedSections,
        )
    }

    private suspend fun preview(
        backup: Backup,
        isLegacy: Boolean,
        fileHash: String,
        includePrivateSettings: Boolean,
        includeExtensions: Boolean,
        includeOutsideLibrary: Boolean,
        providerGeneration: Long,
        privacyGeneration: Long,
        includedSections: Set<ReviewedBackupSection>? = null,
    ): ReviewedBackupPlan {
        val sync = repositories()
        val scopedHash = if (sync.isEmpty()) {
            fileHash
        } else {
            listOf(fileHash, *sync.values.map { it.scope.toString() }.toTypedArray())
                .joinToString("\n").encodeToByteArray().backupHash()
        }
        val identity =
            ReviewedBackupIdentity(scopedHash, includePrivateSettings, includeExtensions, includedSections?.toSet())
        val (selected, excludedAnimeParentIds) = if (includeOutsideLibrary) {
            backup to emptySet()
        } else {
            backup.libraryEntriesOnly()
        }
        val rawIncoming = selected.copy(
            backupPreferences = backup.backupPreferences.filter {
                isPortableBackupPreference(it.key) && it.included(includePrivateSettings)
            },
            backupSourcePreferences = backup.backupSourcePreferences
                .filter { SOURCE_SCOPE.matches(it.sourceKey) }
                .map { source -> source.copy(prefs = source.prefs.filter { it.included(includePrivateSettings) }) },
            backupExtensions = backup.backupExtensions.takeIf { includeExtensions }.orEmpty().distinctBy { it.pkgName },
        )
        val prepared = prepareIncognitoBackup(rawIncoming)
        val incoming = prepared.backup
        val checkpoint = applyLock.withLock { journal(identity, includeOutsideLibrary).read(identity) }
        val completed = checkpoint?.completed.orEmpty()
        val observed = observe(
            incoming,
            identity,
            completed,
            sync.mapValues { (_, repo) ->
                ReviewedBackupSync(repo, scopedHash) { requireCurrent(providerGeneration, privacyGeneration) }
            },
            prepared.omittedMangaSources,
            prepared.omittedAnimeSources,
        )
        val entries = observed.entries
        val observations = observed.observations
        val retained = entries.mapNotNull { entry ->
            checkpoint?.decisions?.get(entry.id.checkpointKey())
                ?.takeIf { it.observation == observations[entry.id] }
                ?.let { entry.id to it.choice }
        }.toMap()
        requireCurrent(providerGeneration, privacyGeneration)
        return ReviewedBackupPlan(
            isLegacy,
            entries,
            retained,
            incoming,
            observations,
            identity,
            completed,
            providerGeneration,
            privacyGeneration,
            excludedAnimeParentIds = excludedAnimeParentIds,
            includeOutsideLibrary = includeOutsideLibrary,
            publicationPending = checkpoint?.backgroundPublication != null ||
                checkpoint?.publication.orEmpty().isNotEmpty() ||
                ReviewedBackupJournal.pendingInOtherSelection(context, identity),
            comparisons = observed.comparisons,
            omittedProgressTitleCount = prepared.omittedProgressTitleCount,
            omittedExtensionNames = prepared.omittedExtensionNames,
            globalIncognitoActive = prepared.globalIncognitoActive,
            unresolvedSourceNames = prepared.unresolvedSourceNames,
            unresolvedSourceTitleCount = prepared.unresolvedSourceTitleCount,
            omittedMangaSources = prepared.omittedMangaSources,
            omittedAnimeSources = prepared.omittedAnimeSources,
        )
    }

    internal suspend fun apply(
        plan: ReviewedBackupPlan,
        choices: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
        deferPublication: Boolean = false,
        schedulePublication: Boolean = false,
        cloudRead: CloudBackupRead? = null,
        background: Boolean = false,
        protection: ReviewedPreferenceRestoreGuard? = null,
        onProgress: (ReviewedBackupProgress) -> Unit = {},
    ): ReviewedBackupResult = withContext(Dispatchers.IO) {
        applyLock.withLock {
            val journal = journal(plan.identity, plan.includeOutsideLibrary)
            var expectedPrivacyGeneration = plan.privacyGeneration
            val guard = { requireCurrent(plan.providerGeneration, expectedPrivacyGeneration) }
            guard()
            if (ReviewedBackupJournal.pendingInOtherSelection(context, plan.identity)) {
                throw ReviewedBackupPublicationPending()
            }
            val sync = repositories()
            val writes = sync.mapValues { (_, repository) ->
                ReviewedBackupSync(repository, plan.identity.fileHash, guard)
            }
            guard()
            val saved = journal.read(plan.identity)
            if (schedulePublication && saved?.backgroundPublication != null) {
                ReviewedBackupPublicationJob.enqueue(context)
                return@withLock ReviewedBackupResult.Applied(
                    saved.completed.size,
                    0,
                    syncPending = true,
                    localRestoreComplete = saved.localRestoreComplete || saved.hasCompletedLibraryEntries(plan.payload),
                    extensions = saved.extensions,
                )
            }
            val completed = plan.completed + saved?.completed.orEmpty()
            val pending = saved?.publication.orEmpty()
            if ((deferPublication || schedulePublication) && pending.isNotEmpty()) {
                val latest = observe(
                    plan.payload,
                    plan.identity,
                    emptySet(),
                    writes,
                    plan.omittedMangaSources,
                    plan.omittedAnimeSources,
                )
                val changed = pending.keys.filterTo(hashSetOf()) { key ->
                    latest.observationsByKey[key] != pending[key]
                }
                guard()
                if (changed.isEmpty()) {
                    val accepted = latest.allIds.filterTo(hashSetOf()) { it.checkpointKey() in pending }
                    val queued = schedulePublication &&
                        queuePublication(
                            journal,
                            checkNotNull(saved),
                            plan,
                            accepted,
                            cloudRead,
                            guard,
                        )
                    return@withLock ReviewedBackupResult.Applied(
                        accepted.size,
                        0,
                        accepted,
                        syncPending = queued,
                        localRestoreComplete = localRestoreCompleted(accepted, emptySet()),
                        extensions = saved?.extensions.orEmpty(),
                    )
                }
                val remaining = completed - changed
                journal.write(checkNotNull(saved).copy(completed = remaining, publication = emptyMap()))
                val refreshed = observe(
                    plan.payload,
                    plan.identity,
                    remaining,
                    writes,
                    plan.omittedMangaSources,
                    plan.omittedAnimeSources,
                )
                return@withLock refreshed(plan, refreshed, choices, remaining, expectedPrivacyGeneration)
            }
            val observed = observe(
                plan.payload,
                plan.identity,
                completed,
                writes,
                plan.omittedMangaSources,
                plan.omittedAnimeSources,
            )
            val observations = observed.observations
            val requestedDecisions = plan.retainedChoices + choices
            val preserved = saved?.preserved.orEmpty().toMutableSet()
            val changed = observations.keys.filterTo(hashSetOf()) { observations[it] != plan.observations[it] }
            val decisions = if (background) {
                changed.mapTo(preserved) { it.checkpointKey() }
                requestedDecisions + changed.associateWith { ReviewedBackupChoice.SKIP }
            } else {
                requestedDecisions
            }
            guard()
            if (!background && observations != plan.observations) {
                return@withLock refreshed(plan, observed, decisions, completed, expectedPrivacyGeneration)
            }
            val confirmed = observed.entries.associate { entry ->
                val decision = if (plan.identity.sections?.let { entry.section !in it } == true) {
                    ReviewedBackupChoice.SKIP
                } else {
                    decisions[entry.id] ?: if (entry.kind == ReviewedBackupKind.ADDITION) {
                        ReviewedBackupChoice.USE_BACKUP
                    } else {
                        error("Every conflict needs a decision")
                    }
                }
                entry.id to decision
            }
            val durable = confirmed
                .filterKeys { it.section != ReviewedBackupSection.EXTENSIONS }
                .map { (id, choice) ->
                    id.checkpointKey() to ReviewedBackupCheckpointDecision(observations[id], choice)
                }.toMap()
            val extensionResults = saved?.extensions.orEmpty().toMutableMap()
            val checkpoint = ReviewedBackupCheckpoint(
                plan.identity,
                durable,
                completed,
                preserved = preserved,
                extensions = extensionResults.toMap(),
            )
            journal.write(checkpoint)
            val finished = (completed + preserved).toMutableSet()
            var lastSaved = finished.size
            onProgress(ReviewedBackupProgress.Applying)
            val result = try {
                restore(
                    plan.payload,
                    confirmed,
                    observed,
                    plan.identity.fileHash,
                    writes,
                    guard,
                    onProgress,
                    plan.excludedAnimeParentIds,
                    background,
                    protection,
                    includeExtensions = plan.identity.includeExtensions &&
                        (plan.identity.sections == null || ReviewedBackupSection.EXTENSIONS in plan.identity.sections),
                    omittedMangaSources = plan.omittedMangaSources,
                    omittedAnimeSources = plan.omittedAnimeSources,
                    expectedPrivacyGeneration = { expectedPrivacyGeneration },
                    onPrivacyGenerationReanchored = { expectedPrivacyGeneration = it },
                    onPreserved = { ids ->
                        ids.mapTo(preserved) { it.checkpointKey() }
                    },
                    onExtensionResult = { pkg, outcome ->
                        extensionResults[pkg] = outcome
                        journal.write(
                            checkpoint.copy(
                                completed = finished,
                                preserved = preserved,
                                extensions = extensionResults.toMap(),
                            ),
                        )
                    },
                ) { ids ->
                    ids.filter { it.section != ReviewedBackupSection.EXTENSIONS }
                        .mapTo(finished) { it.checkpointKey() }
                    if (finished.size - lastSaved >= CHECKPOINT_BATCH_SIZE) {
                        journal.write(
                            checkpoint.copy(
                                completed = finished,
                                preserved = preserved,
                                extensions = extensionResults.toMap(),
                            ),
                        )
                        lastSaved = finished.size
                    }
                }
            } catch (error: ReviewedUnitChanged) {
                onProgress(ReviewedBackupProgress.Finalizing)
                journal.write(
                    checkpoint.copy(completed = finished, preserved = preserved, extensions = extensionResults.toMap()),
                )
                guard()
                val latest = observe(
                    plan.payload,
                    plan.identity,
                    finished,
                    writes,
                    plan.omittedMangaSources,
                    plan.omittedAnimeSources,
                )
                guard()
                return@withLock refreshed(
                    plan,
                    latest,
                    (decisions + confirmed) - error.ids,
                    finished,
                    expectedPrivacyGeneration,
                )
            } catch (error: Exception) {
                if (lastSaved != finished.size) {
                    runCatching {
                        journal.write(
                            checkpoint.copy(
                                completed = finished,
                                preserved = preserved,
                                extensions = extensionResults.toMap(),
                            ),
                        )
                    }.exceptionOrNull()?.let(error::addSuppressed)
                }
                throw error
            }
            onProgress(ReviewedBackupProgress.Finalizing)
            val accepted = observed.allIds.filterTo(hashSetOf()) {
                it.checkpointKey() in finished && it.checkpointKey() !in preserved
            }
            val localComplete = localRestoreCompleted(accepted, result.incidents)
            val finalized = checkpoint.copy(
                completed = finished,
                preserved = preserved,
                localRestoreComplete = localComplete,
                extensions = extensionResults.toMap(),
            )
            val background = result.failed == 0 &&
                schedulePublication &&
                accepted.isNotEmpty() &&
                queuePublication(journal, finalized, plan, accepted, cloudRead, guard)
            if (!background && result.failed == 0 && deferPublication && accepted.isNotEmpty()) {
                val latest = observe(
                    plan.payload,
                    plan.identity,
                    emptySet(),
                    writes,
                    plan.omittedMangaSources,
                    plan.omittedAnimeSources,
                )
                val publication = accepted.associate { it.checkpointKey() to latest.observations[it] }
                guard()
                journal.write(finalized.copy(publication = publication))
            } else if (!background && result.failed == 0) {
                journal.clear()
            } else if (!background && (lastSaved != finished.size || extensionResults.isNotEmpty())) {
                journal.write(finalized)
            }
            result.copy(
                accepted = accepted,
                syncPending = background,
                localRestoreComplete = localComplete,
                extensions = extensionResults.toMap(),
                preserved = observed.allIds.filterTo(hashSetOf()) { it.checkpointKey() in preserved },
            )
        }
    }

    private suspend fun queuePublication(
        journal: ReviewedBackupJournal,
        checkpoint: ReviewedBackupCheckpoint,
        plan: ReviewedBackupPlan,
        accepted: Set<ReviewedBackupEntryId>,
        cloudRead: CloudBackupRead?,
        guard: () -> Unit,
    ): Boolean {
        val cut = LibrarySyncPlatform.runtime()?.restoredCut {
            guard()
            true
        } ?: return false
        val selection = if (LibrarySyncPlatform.cloudBackupConfigured) {
            ReviewedBackupPublicationSelection.forRestore(plan, accepted, cloudRead)
        } else {
            null
        }
        val pending = ReviewedBackupPublication(
            cut,
            selection,
            capturePending = selection != null,
            createdAt = System.currentTimeMillis(),
        )
        journal.write(checkpoint.copy(publication = emptyMap(), backgroundPublication = pending))
        try {
            if (selection != null) {
                val captured = selection.captureVersions(
                    context,
                    cloudRead,
                    supportsExtensionStore = LibrarySyncPlatform.cloudBackup()?.supportsExtensionStore ?: false,
                )
                guard()
                journal.finishPublication(
                    pending,
                    pending.copy(selection = captured.takeIf { it.components.isNotEmpty() }, capturePending = false),
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logcat(LogPriority.WARN, error) { "Reviewed backup component review will resume from the journal" }
        } finally {
            ReviewedBackupPublicationJob.enqueue(context)
        }
        return true
    }

    internal suspend fun backgroundPublication(plan: ReviewedBackupPlan): ReviewedBackupPublication? =
        withContext(Dispatchers.IO) {
            journal(plan.identity, plan.includeOutsideLibrary).read()?.backgroundPublication
        }

    private fun refreshed(
        plan: ReviewedBackupPlan,
        observed: Observation,
        decisions: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
        completed: Set<String>,
        privacyGeneration: Long = plan.privacyGeneration,
    ): ReviewedBackupResult.ReviewChanged {
        val retained = decisions.filterKeys { id ->
            id in observed.observations && observed.observations[id] == plan.observations[id]
        }
        return ReviewedBackupResult.ReviewChanged(
            ReviewedBackupPlan(
                plan.isLegacy,
                observed.entries,
                retained,
                plan.payload,
                observed.observations,
                plan.identity,
                completed,
                plan.providerGeneration,
                privacyGeneration,
                excludedAnimeParentIds = plan.excludedAnimeParentIds,
                includeOutsideLibrary = plan.includeOutsideLibrary,
                comparisons = observed.comparisons,
                omittedProgressTitleCount = plan.omittedProgressTitleCount,
                omittedExtensionNames = plan.omittedExtensionNames,
                globalIncognitoActive = plan.globalIncognitoActive,
                unresolvedSourceNames = plan.unresolvedSourceNames,
                unresolvedSourceTitleCount = plan.unresolvedSourceTitleCount,
                omittedMangaSources = plan.omittedMangaSources,
                omittedAnimeSources = plan.omittedAnimeSources,
            ),
        )
    }

    private suspend fun decode(uri: Uri, includeExtensions: Boolean): Triple<Backup, Boolean, String> =
        decode(includeExtensions) {
            val source = context.contentResolver.openInputStream(uri)?.source()
                ?: throw IOException("Cannot open backup")
            HashingSource.sha256(source.limitBackupBytes(MAX_REVIEW_FILE_BYTES))
        }

    private suspend fun decode(bytes: ByteArray, includeExtensions: Boolean): Triple<Backup, Boolean, String> =
        decode(includeExtensions) {
            HashingSource.sha256(bytes.inputStream().source().limitBackupBytes(MAX_REVIEW_FILE_BYTES))
        }

    private suspend fun decode(
        includeExtensions: Boolean,
        openInput: () -> HashingSource,
    ): Triple<Backup, Boolean, String> {
        val first = openInput()
        val summary = decoder.openReader(
            first.buffer().inputStream(),
            legacy = false,
            collectMetadata = true,
            maxDecodedBytes = MAX_REVIEW_DECODED_BYTES,
            collectExtensions = includeExtensions,
        ).use { it.readSummary() }
        val manga = mutableListOf<BackupManga>()
        val anime = mutableListOf<BackupAnime>()
        val second = openInput()
        decoder.openReader(
            second.buffer().inputStream(),
            summary.isLegacy,
            collectMetadata = false,
            maxDecodedBytes = MAX_REVIEW_DECODED_BYTES,
        ).use { reader ->
            while (true) {
                currentCoroutineContext().ensureActive()
                when (reader.nextEntry()) {
                    BackupEntryType.MANGA -> manga += reader.readMangaEntry()
                    BackupEntryType.ANIME -> anime += reader.readAnimeEntry()
                    null -> break
                }
            }
        }
        val fileHash = first.hash
        if (fileHash != second.hash) throw IOException("Backup changed while it was being read")
        return Triple(summary.metadata.copy(backupAnime = anime, backupManga = manga), summary.isLegacy, fileHash.hex())
    }

    private suspend fun observe(
        incoming: Backup,
        identity: ReviewedBackupIdentity,
        completed: Set<String>,
        sync: Map<Stack, ReviewedBackupSync>,
        omittedMangaSources: Set<Long> = emptySet(),
        omittedAnimeSources: Set<Long> = emptySet(),
    ): Observation {
        val options = BackupOptions(
            categories = incoming.needsCategoryReferences(),
            appSettings = incoming.backupPreferences.isNotEmpty(),
            extensionRepoSettings = incoming.backupMangaExtensionRepo.isNotEmpty() ||
                incoming.backupAnimeExtensionRepo.isNotEmpty(),
            customButton = incoming.backupCustomButton.isNotEmpty(),
            sourceSettings = false,
            privateSettings = identity.includePrivateSettings,
            extensions = identity.includeExtensions && incoming.backupExtensions.isNotEmpty(),
        )
        val local = creator.captureForReview(incoming, options).copy(
            backupSourcePreferences = preferenceRestorer.captureSourceForReview(incoming.backupSourcePreferences),
        )
        val localForDiff = if (omittedMangaSources.isEmpty() && omittedAnimeSources.isEmpty()) {
            local
        } else {
            local.copy(
                backupManga = local.backupManga.map {
                    if (it.source in omittedMangaSources) it.withoutProgressAndHistory() else it
                },
                backupAnime = local.backupAnime.map {
                    if (it.source in omittedAnimeSources) it.withoutProgressAndHistory() else it
                },
            )
        }
        val (entries, localObservations) = planner.review(localForDiff, incoming)
        val syncWitnesses = buildMap {
            sync[Stack.MANGA]?.let { writer ->
                val witnesses = writer.witnesses(incoming.backupManga.map { it.source to it.url })
                incoming.backupManga.forEach { title ->
                    witnesses[title.source to title.url]?.let { put(title.reviewId(), it) }
                }
            }
            sync[Stack.ANIME]?.let { writer ->
                val witnesses = writer.witnesses(incoming.backupAnime.map { it.source to it.url })
                incoming.backupAnime.forEach { title ->
                    witnesses[title.source to title.url]?.let { put(title.reviewId(), it) }
                }
            }
        }
        val observations = localObservations.mapValues { (id, fingerprint) ->
            syncWitnesses[id]?.let { "${fingerprint.orEmpty()}:$it" } ?: fingerprint
        }
        val remaining = if (completed.isEmpty()) {
            observations
        } else {
            observations.filterKeys { it.checkpointKey() !in completed }
        }
        val witnesses = buildMap {
            val mangaIds = local.backupCategories.associate { it.order to it.id }
            val animeIds = local.backupAnimeCategories.associate { it.order to it.id }
            local.backupManga.forEach {
                put(it.reviewId(), mangaWitness(it.copy(categories = it.categories.mapNotNull(mangaIds::get))))
            }
            local.backupAnime.forEach {
                put(it.reviewId(), animeWitness(it.copy(categories = it.categories.mapNotNull(animeIds::get))))
            }
        }
        val localItems = buildMap {
            local.backupManga.forEach {
                put(
                    it.reviewId(),
                    (
                        it.chapters.map { child -> child.url } +
                            it.history.map { child -> child.url }
                        ).toSet(),
                )
            }
            local.backupAnime.forEach {
                put(
                    it.reviewId(),
                    (
                        it.episodes.map { child -> child.url } +
                            it.history.map { child -> child.url }
                        ).toSet(),
                )
            }
        }
        val preferences = buildMap {
            local.backupPreferences.forEach { put(ReviewedBackupSection.APP_SETTINGS.id(it.key), it) }
            local.backupSourcePreferences.forEach { source ->
                source.prefs.forEach { put(ReviewedBackupSection.SOURCE_SETTINGS.id(it.key, source.sourceKey), it) }
            }
        }
        return Observation(
            entries.filter { it.id in remaining },
            remaining,
            witnesses,
            preferences,
            localItems,
            syncWitnesses,
            observations.keys,
            reviewedTitleComparisons(local, incoming),
        )
    }

    private fun mangaWitness(entry: BackupManga) =
        parser.encodeToByteArray(
            BackupManga.serializer(),
            entry.copy(categories = entry.categories.filter { it != 0L }.sorted()),
        ).backupHash()

    private fun animeWitness(entry: BackupAnime) =
        parser.encodeToByteArray(
            BackupAnime.serializer(),
            entry.copy(categories = entry.categories.filter { it != 0L }.sorted()),
        ).backupHash()

    private fun Backup.needsCategoryReferences() =
        backupCategories.isNotEmpty() || backupAnimeCategories.isNotEmpty() || backupPreferences.isNotEmpty()

    private suspend fun restore(
        backup: Backup,
        decisions: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
        observed: Observation,
        sourceId: String,
        sync: Map<Stack, ReviewedBackupSync>,
        guard: () -> Unit,
        onProgress: (ReviewedBackupProgress) -> Unit,
        excludedAnimeParentIds: Set<Long>,
        background: Boolean,
        protection: ReviewedPreferenceRestoreGuard?,
        includeExtensions: Boolean,
        omittedMangaSources: Set<Long>,
        omittedAnimeSources: Set<Long>,
        expectedPrivacyGeneration: () -> Long,
        onPrivacyGenerationReanchored: (Long) -> Unit,
        onPreserved: (Set<ReviewedBackupEntryId>) -> Unit,
        onExtensionResult: (String, ExtensionRestoreOutcome) -> Unit,
        onComplete: (Set<ReviewedBackupEntryId>) -> Unit,
    ): ReviewedBackupResult.Applied {
        var applied = 0
        var failed = 0
        var cancelledExtensions = 0
        val extensionResults = mutableMapOf<String, ExtensionRestoreOutcome>()
        val incidents = mutableSetOf<ReviewedBackupEntryId>()
        val selected = decisions.filterValues { it == ReviewedBackupChoice.USE_BACKUP }.keys
        val progress = ReviewedBackupProgressReporter(decisions, onProgress)
        val includeCategories = backup.needsCategoryReferences()
        val intents = if (sync.isEmpty()) {
            null
        } else {
            BackupImportReader(parser).fromBackup(backup, sourceId)
        }
        val animeIntents = intents?.anime?.titles.orEmpty().associateBy {
            ReviewedBackupSection.ANIME.id(it.url, it.sourceId.toString())
        }
        val mangaIntents = intents?.manga?.titles.orEmpty().associateBy {
            ReviewedBackupSection.MANGA.id(it.url, it.sourceId.toString())
        }

        fun BackupImportTitle.accepted(id: ReviewedBackupEntryId, choice: ReviewedBackupChoice): BackupImportTitle {
            if (choice == ReviewedBackupChoice.USE_BACKUP) return this
            return copy(
                includeFavorite = false,
                includeSeason = false,
                items = items.filterNot { it.url in observed.localItems[id].orEmpty() },
            )
        }

        suspend fun ReviewedBackupSync.memberships(
            orders: List<Long>,
            categories: List<BackupCategory>,
            localCategories: List<BackupCategory>,
        ): Set<String> {
            val local = localCategories.associateBy { it.name }
            val names = categories.groupBy { it.order }
            return orders.mapNotNull { names[it]?.singleOrNull()?.name }.distinct().mapNotNull { name ->
                local[name]?.let { category(name, it.id) }
            }.toSet()
        }

        fun requireSameTitle(id: ReviewedBackupEntryId, witness: String?) {
            if (observed.titleWitnesses[id] != witness) {
                throw ReviewedUnitChanged(setOf(id))
            }
        }

        fun requireSameSyncTitle(id: ReviewedBackupEntryId, witness: String?) {
            if (observed.syncWitnesses[id] != witness) throw ReviewedUnitChanged(setOf(id))
        }

        fun requireSamePreference(id: ReviewedBackupEntryId, current: BackupPreference?) {
            guard()
            if (observed.preferences[id] != current) throw ReviewedUnitChanged(setOf(id))
        }

        fun requireSameMetadata(ids: Set<ReviewedBackupEntryId>, current: Backup) {
            guard()
            val changed = planner.fingerprints(current).let { fingerprints ->
                ids.filterTo(hashSetOf()) { observed.observations[it] != fingerprints[it] }
            }
            if (changed.isNotEmpty()) throw ReviewedUnitChanged(changed)
        }

        val completionLock = Mutex()

        class Work(
            private val checkRunning: () -> Unit = {},
        ) {
            suspend fun units(
                ids: Set<ReviewedBackupEntryId>,
                skipFailure: () -> Boolean = { false },
                block: suspend () -> Boolean,
            ) {
                if (ids.isEmpty()) return
                currentCoroutineContext().ensureActive()
                guard()
                completionLock.withLock {
                    checkRunning()
                    progress.start(ids.first())
                }
                var preservedChange = false
                val success = try {
                    block()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: ReviewedUnitChanged) {
                    if (!background) throw error
                    preservedChange = true
                    true
                } catch (error: PreferenceChangedDuringRestore) {
                    if (!background) throw error
                    preservedChange = true
                    true
                } catch (_: Exception) {
                    false
                }
                withContext(NonCancellable) {
                    completionLock.withLock {
                        if (success) {
                            if (preservedChange) onPreserved(ids) else applied += ids.size
                            onComplete(ids)
                        } else if (skipFailure()) {
                            cancelledExtensions += ids.size
                        } else {
                            failed += ids.size
                            incidents.addAll(ids)
                        }
                        progress.finish(ids)
                    }
                }
            }

            suspend fun unit(
                id: ReviewedBackupEntryId,
                skipFailure: () -> Boolean = { false },
                block: suspend () -> Boolean,
            ) = units(setOf(id), skipFailure, block)

            suspend fun invalid(ids: List<ReviewedBackupEntryId>) {
                if (ids.isEmpty()) return
                completionLock.withLock {
                    failed += ids.size
                    incidents.addAll(ids)
                    progress.finish(ids.toSet())
                }
            }
        }

        suspend fun Work.restoreAnime(animeSync: ReviewedBackupSync?) {
            val animeCategories = backup.backupAnimeCategories
                .selected(ReviewedBackupSection.ANIME_CATEGORIES, selected)
            val selectedAnimeCategories = animeCategories.mapTo(hashSetOf()) {
                ReviewedBackupSection.ANIME_CATEGORIES.id(it.name)
            }
            units(selectedAnimeCategories) {
                animeHandler.await(inTransaction = true) {
                    requireSameMetadata(
                        selectedAnimeCategories,
                        Backup(backupAnimeCategories = AnimeCategoriesBackupCreator()()),
                    )
                    AnimeCategoriesRestorer()(animeCategories, reviewed = true)
                    if (animeSync != null) {
                        val local = AnimeCategoriesBackupCreator()().associateBy { it.name }
                        animeCategories.forEach { category ->
                            animeSync.category(category.name, local.getValue(category.name).id)
                        }
                    }
                    guard()
                    true
                }
            }
            val animeIndexes = backup.backupAnime.mapIndexed { index, title ->
                BackupRestoreStore.Index(
                    index.toLong(),
                    0,
                    title.source,
                    title.url,
                    title.title,
                    title.lastModifiedAt,
                    false,
                    title.id,
                    title.parentId,
                )
            }
            val animeOrder = orderAnimeRestore(animeIndexes)
            val parentCandidates = backup.backupAnime.filter { it.id != null }.groupBy { it.id }
            for (index in animeOrder.ordered) {
                val anime = backup.backupAnime[index.offset.toInt()]
                val id = anime.reviewId()
                val choice = decisions[id] ?: continue
                if (choice == ReviewedBackupChoice.SKIP) continue
                unit(id) {
                    val parent = parentCandidates[anime.parentId]?.singleOrNull()
                    val keepDevice = choice == ReviewedBackupChoice.KEEP_DEVICE
                    val preserveParent = anime.parentId in excludedAnimeParentIds
                    val parentId = parent?.takeUnless { keepDevice || preserveParent }?.let {
                        animeRestorer.findLocalId(it.source, it.url)
                    }
                    if (!keepDevice && anime.parentId != null && parentId == null && !preserveParent) return@unit false
                    var missingHistory = false
                    val omitProgress = anime.source in omittedAnimeSources
                    animeRestorer.restoreReviewed(
                        anime,
                        backup.backupAnimeCategories,
                        parentId,
                        choice,
                        guard,
                        revalidate = { current, episodes ->
                            requireSameTitle(
                                id,
                                creator.captureForReview(current, episodes, includeCategories)?.let(::animeWitness),
                            )
                        },
                        onWarning = { missingHistory = true },
                        preserveParent = preserveParent,
                        syncWrite = animeSync?.let { writer ->
                            { localId, children ->
                                if (anime.source != 0L) {
                                    val intent = animeIntents.getValue(id).accepted(id, choice)
                                    val history = if (omitProgress) {
                                        emptyList()
                                    } else {
                                        animeHandler.await {
                                            val edition = ItemKey("fingerprint", anime.url).urlHash
                                            intent.items.map { child ->
                                                if (child.historyUtcMs.isEmpty()) return@map child
                                                val blocked = anime_historyQueries.legacyRestoreHistoryBlocked(
                                                    anime.source,
                                                    edition,
                                                    ItemKey("fingerprint", child.url).urlHash,
                                                ).executeAsOne()
                                                val reset = anime_historyQueries
                                                    .getHistoryByEpisodeUrl(localId, child.url)
                                                    .executeAsOneOrNull()?.last_seen?.time == 0L
                                                if (blocked || reset) child.copy(historyUtcMs = emptyList()) else child
                                            }
                                        }
                                    }
                                    val restored = writer.restore(
                                        intent.copy(
                                            items = history,
                                            includeSeason = intent.includeSeason && !preserveParent,
                                        ),
                                        localId,
                                        children,
                                        writer.memberships(
                                            anime.categories,
                                            backup.backupAnimeCategories,
                                            AnimeCategoriesBackupCreator()(),
                                        ),
                                        omitProgress = omitProgress,
                                    ) { requireSameSyncTitle(id, it) }
                                    if (!omitProgress) {
                                        animeHandler.await {
                                            for ((url, at) in restored) {
                                                val current = anime_historyQueries.getHistoryByEpisodeUrl(localId, url)
                                                    .executeAsOneOrNull()?.last_seen?.time ?: 0
                                                anime_historyQueries.upsert(
                                                    children.getValue(url),
                                                    Date(maxOf(at, current)),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        preserveExistingProgressOnly = omitProgress,
                    )
                    !missingHistory
                }
            }
            val invalidAnime = animeOrder.invalid.mapNotNull { offset ->
                val id = backup.backupAnime[offset.toInt()].reviewId()
                id.takeIf { decisions[id] != null && decisions[id] != ReviewedBackupChoice.SKIP }
            }
            invalid(invalidAnime)
        }

        suspend fun Work.restoreManga(mangaSync: ReviewedBackupSync?) {
            val mangaCategories = backup.backupCategories.selected(ReviewedBackupSection.MANGA_CATEGORIES, selected)
            val selectedMangaCategories = mangaCategories.mapTo(hashSetOf()) {
                ReviewedBackupSection.MANGA_CATEGORIES.id(it.name)
            }
            units(selectedMangaCategories) {
                mangaHandler.await(inTransaction = true) {
                    requireSameMetadata(
                        selectedMangaCategories,
                        Backup(backupCategories = MangaCategoriesBackupCreator()()),
                    )
                    MangaCategoriesRestorer()(mangaCategories, reviewed = true)
                    if (mangaSync != null) {
                        val local = MangaCategoriesBackupCreator()().associateBy { it.name }
                        mangaCategories.forEach { category ->
                            mangaSync.category(category.name, local.getValue(category.name).id)
                        }
                    }
                    guard()
                    true
                }
            }

            for (manga in backup.backupManga) {
                val id = manga.reviewId()
                val choice = decisions[id] ?: continue
                if (choice == ReviewedBackupChoice.SKIP) continue
                unit(id) {
                    var missingHistory = false
                    val omitProgress = manga.source in omittedMangaSources
                    mangaRestorer.restoreReviewed(
                        manga,
                        backup.backupCategories,
                        choice,
                        guard,
                        revalidate = { current, chapters ->
                            requireSameTitle(
                                id,
                                creator.captureForReview(current, chapters, includeCategories)?.let(::mangaWitness),
                            )
                        },
                        onWarning = { missingHistory = true },
                        syncWrite = mangaSync?.let { writer ->
                            { localId, children ->
                                if (manga.source != 0L) {
                                    val intent = mangaIntents.getValue(id).accepted(id, choice)
                                    val hiddenHistory = if (omitProgress) {
                                        emptySet()
                                    } else {
                                        manga.history.groupBy { it.url }.filterValues { records ->
                                            records.none { it.lastRead > 0 }
                                        }.keys.filterTo(hashSetOf()) { it in children }
                                    }
                                    val allowedHistory = if (omitProgress) {
                                        emptySet()
                                    } else {
                                        mangaHandler.await {
                                            val edition = ItemKey("fingerprint", manga.url).urlHash
                                            val urls = intent.items
                                                .filter { it.historyUtcMs.isNotEmpty() }
                                                .map { it.url } + hiddenHistory
                                            urls.distinct().filterTo(hashSetOf()) { url ->
                                                val blocked = historyQueries.legacyRestoreHistoryBlocked(
                                                    manga.source,
                                                    edition,
                                                    ItemKey("fingerprint", url).urlHash,
                                                ).executeAsOne()
                                                val previous = historyQueries.getHistoryByChapterUrl(localId, url)
                                                    .executeAsOneOrNull()
                                                !blocked &&
                                                    previous?.last_read?.time != 0L &&
                                                    (choice != ReviewedBackupChoice.KEEP_DEVICE || previous == null)
                                            }
                                        }
                                    }
                                    val history = if (omitProgress) {
                                        emptyList()
                                    } else {
                                        intent.items.map { child ->
                                            if (child.url in allowedHistory) {
                                                child
                                            } else {
                                                child.copy(historyUtcMs = emptyList())
                                            }
                                        }
                                    }
                                    val restored = writer.restore(
                                        intent.copy(items = history),
                                        localId,
                                        children,
                                        writer.memberships(
                                            manga.categories,
                                            backup.backupCategories,
                                            MangaCategoriesBackupCreator()(),
                                        ),
                                        localHistoryUrls = hiddenHistory.intersect(allowedHistory),
                                        omitProgress = omitProgress,
                                    ) { requireSameSyncTitle(id, it) }
                                    if (!omitProgress) {
                                        val durations = manga.history.groupBy { it.url }
                                        mangaHandler.await {
                                            for ((url, at) in restored) {
                                                val previous = historyQueries.getHistoryByChapterUrl(localId, url)
                                                    .executeAsOneOrNull()
                                                val currentDuration = previous?.time_read ?: 0
                                                val incoming = durations[url].orEmpty()
                                                    .maxOfOrNull { it.readDuration } ?: 0
                                                historyQueries.upsert(
                                                    children.getValue(url),
                                                    Date(maxOf(at, previous?.last_read?.time ?: 0)),
                                                    (incoming - currentDuration).coerceAtLeast(0),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        preserveExistingProgressOnly = omitProgress,
                    )
                    !missingHistory
                }
            }
        }

        progress.startLibraries()
        restoreReviewedLibraries { stack, checkRunning ->
            val work = Work(checkRunning)
            when (stack) {
                Stack.ANIME -> work.restoreAnime(sync[stack])
                Stack.MANGA -> work.restoreManga(sync[stack])
            }
            completionLock.withLock { progress.finishLibrary(stack) }
        }
        progress.startSettings()
        val settings = Work()
        for (preference in backup.backupPreferences) {
            val id = ReviewedBackupSection.APP_SETTINGS.id(preference.key)
            if (id !in selected) continue
            settings.unit(id) {
                val expectedGeneration = expectedPrivacyGeneration()
                val expectsPrivacyChange = expectsSelfOriginatedPrivacyChange(
                    preferenceKey = preference.key,
                    currentPreference = observed.preferences[id],
                    incomingPreference = preference,
                )
                val (succeeded, nextPrivacyGeneration) = reanchorSelfOriginatedPrivacyChange(
                    preferenceKey = preference.key,
                    currentExpectedGeneration = expectedGeneration,
                    expectsPrivacyChange = expectsPrivacyChange,
                ) {
                    preferenceRestorer.restoreApp(
                        listOf(preference),
                        backup.backupCategories,
                        backup.backupAnimeCategories,
                        beforeWrite = { current -> requireSamePreference(id, current) },
                        scheduleTasks = false,
                        protection = protection,
                    ).isEmpty()
                }
                if (nextPrivacyGeneration != expectedGeneration) {
                    onPrivacyGenerationReanchored(nextPrivacyGeneration)
                }
                succeeded
            }
        }
        if (selected.any { it.section == ReviewedBackupSection.APP_SETTINGS }) preferenceRestorer.scheduleTasks()
        for (source in backup.backupSourcePreferences) {
            for (preference in source.prefs) {
                val id = ReviewedBackupSection.SOURCE_SETTINGS.id(preference.key, source.sourceKey)
                if (id !in selected) continue
                settings.unit(id) {
                    preferenceRestorer.restoreSource(
                        listOf(source.copy(prefs = listOf(preference))),
                        protection = protection,
                    ) { current ->
                        requireSamePreference(id, current)
                    }.isEmpty()
                }
            }
        }
        for (store in backup.backupMangaExtensionRepo) {
            val normalized = store.normalized()
            val id = ReviewedBackupSection.MANGA_EXTENSION_REPOS.id(normalized.indexUrl)
            if (id !in selected) continue
            settings.unit(id) {
                mangaHandler.await(inTransaction = true) {
                    requireSameMetadata(
                        setOf(id),
                        Backup(backupMangaExtensionRepo = MangaExtensionStoreBackupCreator()()),
                    )
                    MangaExtensionStoreRestorer()(normalized, reviewed = true)
                    guard()
                    true
                }
            }
        }
        for (store in backup.backupAnimeExtensionRepo) {
            val normalized = store.normalized()
            val id = ReviewedBackupSection.ANIME_EXTENSION_REPOS.id(normalized.indexUrl)
            if (id !in selected) continue
            settings.unit(id) {
                animeHandler.await(inTransaction = true) {
                    requireSameMetadata(
                        setOf(id),
                        Backup(backupAnimeExtensionRepo = AnimeExtensionStoreBackupCreator()()),
                    )
                    AnimeExtensionStoreRestorer()(normalized, reviewed = true)
                    guard()
                    true
                }
            }
        }
        val buttons = backup.backupCustomButton.filter { ReviewedBackupSection.CUSTOM_BUTTONS.id(it.name) in selected }
        val buttonIds = buttons.mapTo(hashSetOf()) { ReviewedBackupSection.CUSTOM_BUTTONS.id(it.name) }
        settings.units(buttonIds) {
            animeHandler.await(inTransaction = true) {
                requireSameMetadata(buttonIds, Backup(backupCustomButton = CustomButtonBackupCreator()()))
                CustomButtonRestorer()(buttons, reviewed = true)
                guard()
                true
            }
        }
        val extensionsBackupCreator = ExtensionsBackupCreator(context)
        val extensionsRestorer = ExtensionsRestorer(context)
        val hasSelectedExtensions = backup.backupExtensions.any {
            ReviewedBackupSection.EXTENSIONS.id(it.pkgName) in selected
        }
        if (hasSelectedExtensions) {
            ExtensionInstallQueue.withInstallBatch {
                for (extension in backup.backupExtensions) {
                    val id = ReviewedBackupSection.EXTENSIONS.id(extension.pkgName)
                    if (id !in selected) continue
                    settings.unit(
                        id,
                        skipFailure = { extensionResults[extension.pkgName]?.state == ExtensionRestoreState.CANCELLED },
                    ) {
                        requireSameMetadata(
                            setOf(id),
                            Backup(
                                backupExtensions = extensionsBackupCreator.captureForReview(listOf(extension.pkgName)),
                            ),
                        )
                        val outcome = extensionsRestorer.requestInstall(extension, guard) {
                            val requested = ExtensionRestoreOutcome(ExtensionRestoreState.INSTALLATION_REQUESTED)
                            extensionResults[extension.pkgName] = requested
                            onExtensionResult(extension.pkgName, requested)
                        }
                        extensionResults[extension.pkgName] = outcome
                        onExtensionResult(extension.pkgName, outcome)
                        outcome.confirmed
                    }
                }
            }
        }
        if (includeExtensions && backup.backupExtensions.isNotEmpty()) {
            collectPendingTrustForMatchedExtensions(
                backupExtensions = backup.backupExtensions,
                decisions = decisions,
                observations = observed.observations,
                remoteFingerprints = planner.fingerprints(Backup(backupExtensions = backup.backupExtensions)),
                extensionResults = extensionResults,
                guard = guard,
                checkInstalledTrust = { pkgName -> extensionsRestorer.checkInstalledTrust(pkgName) },
                onExtensionResult = onExtensionResult,
            )
        }
        guard()
        return ReviewedBackupResult.Applied(
            applied = applied,
            failed = failed,
            skipped = decisions.values.count { it == ReviewedBackupChoice.SKIP } + cancelledExtensions,
            incidents = incidents,
            extensions = extensionResults,
        )
    }

    internal suspend fun backgroundContext(): String = repositories().entries.sortedBy { it.key.name }
        .joinToString("\n") { (stack, repository) ->
            "$stack:${ContentSessions.provider?.historyIntentOwner(stack)}:${repository.scope}"
        }.ifEmpty { "legacy" }

    internal suspend fun attachBackgroundPlan(
        plan: ReviewedBackupPlan,
        expectedContext: String,
        restarted: Boolean,
    ): ReviewedBackupPlan {
        check(backgroundContext() == expectedContext) { "Restore owner or storage changed" }
        if (!restarted) requireCurrent(plan.providerGeneration, plan.privacyGeneration)
        val generation = ContentSessions.providerGeneration
        val privacy = ContentPrivacyBoundary.generation
        requireCurrent(generation, privacy)
        return ReviewedBackupPlan(
            plan.isLegacy,
            plan.entries,
            plan.retainedChoices,
            plan.payload,
            plan.observations,
            plan.identity,
            plan.completed,
            generation,
            privacy,
            plan.excludedAnimeParentIds,
            plan.includeOutsideLibrary,
            plan.publicationPending,
            plan.comparisons,
            plan.omittedProgressTitleCount,
            plan.omittedExtensionNames,
            plan.globalIncognitoActive,
            plan.unresolvedSourceNames,
            plan.unresolvedSourceTitleCount,
            plan.omittedMangaSources,
            plan.omittedAnimeSources,
        )
    }

    private fun prepareIncognitoBackup(backup: Backup): RestoreIncognitoPreparation {
        val globalIncognito = preferences.incognitoMode().get()
        val sourcePreferences = Injekt.get<SourcePreferences>()
        val mangaExtensionManager = Injekt.get<MangaExtensionManager>()
        val animeExtensionManager = Injekt.get<AnimeExtensionManager>()
        val mangaSourceManager = Injekt.get<MangaSourceManager>()
        val animeSourceManager = Injekt.get<AnimeSourceManager>()
        return prepareRestoreIncognito(
            backup = backup,
            globalIncognito = globalIncognito,
            privateMangaPackages = sourcePreferences.incognitoMangaExtensions().get(),
            privateAnimePackages = sourcePreferences.incognitoAnimeExtensions().get(),
            installedMangaPackage = mangaExtensionManager::getExtensionPackage,
            installedAnimePackage = animeExtensionManager::getExtensionPackage,
            registryMangaPackageBySource = buildRegistryAndAvailableSourcePackageMap(Stack.MANGA),
            registryAnimePackageBySource = buildRegistryAndAvailableSourcePackageMap(Stack.ANIME),
            mangaExtensionNamesByPackage = buildExtensionNamesByPackage(Stack.MANGA),
            animeExtensionNamesByPackage = buildExtensionNamesByPackage(Stack.ANIME),
            mangaSourceName = { mangaSourceManager.get(it)?.name },
            animeSourceName = { animeSourceManager.get(it)?.name },
        )
    }

    private suspend fun repositories(): Map<Stack, SyncPersistence> = buildMap {
        val provider = ContentSessions.provider
        val anime = provider?.organizationTarget(Stack.ANIME)
        val manga = provider?.organizationTarget(Stack.MANGA)
        if (anime == null) animeRestorer.requireLegacyState() else put(Stack.ANIME, anime)
        if (manga == null) mangaRestorer.requireLegacyState() else put(Stack.MANGA, manga)
    }

    private fun requireCurrent(providerGeneration: Long, privacyGeneration: Long) {
        check(
            ContentSessions.providerGeneration == providerGeneration &&
                !ContentPrivacyBoundary.isChanging &&
                ContentPrivacyBoundary.generation == privacyGeneration,
        ) { "Restore context changed" }
    }

    private fun BackupPreference.included(includePrivate: Boolean) =
        !Preference.isAppState(key) && (includePrivate || !Preference.isPrivate(key))

    private fun List<BackupCategory>.selected(section: ReviewedBackupSection, selected: Set<ReviewedBackupEntryId>) =
        filter { section.id(it.name) in selected }

    private data class Observation(
        val entries: List<ReviewedBackupEntry>,
        val observations: Map<ReviewedBackupEntryId, String?>,
        val titleWitnesses: Map<ReviewedBackupEntryId, String>,
        val preferences: Map<ReviewedBackupEntryId, BackupPreference>,
        val localItems: Map<ReviewedBackupEntryId, Set<String>>,
        val syncWitnesses: Map<ReviewedBackupEntryId, String>,
        val allIds: Set<ReviewedBackupEntryId>,
        val comparisons: Map<ReviewedBackupEntryId, ReviewedBackupComparison>,
    ) {
        val observationsByKey by lazy { observations.mapKeys { it.key.checkpointKey() } }
    }

    internal companion object {
        val applyLock = Mutex()
        private const val CHECKPOINT_BATCH_SIZE = 32
        private val SOURCE_SCOPE = Regex("source_-?[0-9]+")
        private val BACKUP_HASH = Regex("[0-9a-f]{64}")
    }
}

internal class ReviewedUnitChanged(val ids: Set<ReviewedBackupEntryId>) : IllegalStateException()

internal fun Backup.withoutHistory(): Backup = copy(
    backupManga = backupManga.map { it.copy(history = emptyList()) },
    backupAnime = backupAnime.map { it.copy(history = emptyList()) },
)

internal enum class SourceIncognitoResolution {
    PUBLIC,
    INCOGNITO,
    UNRESOLVED,
}

internal data class SourceIncognitoEvaluation(
    val resolution: SourceIncognitoResolution,
    val packageName: String? = null,
    val displayName: String? = null,
) {
    val omitProgress: Boolean
        get() = resolution != SourceIncognitoResolution.PUBLIC
}

internal data class RestoreIncognitoPreparation(
    val backup: Backup,
    val omittedProgressTitleCount: Int,
    val omittedExtensionNames: List<String>,
    val globalIncognitoActive: Boolean,
    val unresolvedSourceNames: List<String>,
    val unresolvedSourceTitleCount: Int,
    val omittedMangaSources: Set<Long>,
    val omittedAnimeSources: Set<Long>,
)

internal val PRIVACY_EXTENSION_PREFERENCE_KEYS = setOf(
    SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
    SourcePreferences.INCOGNITO_ANIME_EXTENSIONS,
)

internal fun expectsSelfOriginatedPrivacyChange(
    preferenceKey: String,
    currentPreference: BackupPreference?,
    incomingPreference: BackupPreference,
): Boolean {
    if (preferenceKey !in PRIVACY_EXTENSION_PREFERENCE_KEYS) return false
    val incomingSet = (incomingPreference.value as? StringSetPreferenceValue)?.value ?: return false
    val currentValue = currentPreference?.value
    if (currentValue != null && currentValue !is StringSetPreferenceValue) return false
    val currentSet = (currentValue as? StringSetPreferenceValue)?.value.orEmpty()
    return currentSet != incomingSet
}

internal inline fun reanchorSelfOriginatedPrivacyChange(
    preferenceKey: String,
    currentExpectedGeneration: Long,
    expectsPrivacyChange: Boolean = true,
    readGeneration: () -> Long = { ContentPrivacyBoundary.generation },
    isChanging: () -> Boolean = { ContentPrivacyBoundary.isChanging },
    action: () -> Boolean,
): Pair<Boolean, Long> {
    if (preferenceKey !in PRIVACY_EXTENSION_PREFERENCE_KEYS || !expectsPrivacyChange) {
        return action() to currentExpectedGeneration
    }
    val before = readGeneration()
    val succeeded = action()
    val after = readGeneration()
    val reanchored = if (
        succeeded &&
        !isChanging() &&
        before == currentExpectedGeneration &&
        after == before + 2L
    ) {
        after
    } else {
        currentExpectedGeneration
    }
    return succeeded to reanchored
}

internal fun BackupManga.withoutProgressAndHistory(): BackupManga = copy(
    chapters = chapters.filter { it.catalogAvailable }.map {
        it.copy(read = false, bookmark = false, lastPageRead = 0)
    },
    history = emptyList(),
)

internal fun BackupAnime.withoutProgressAndHistory(): BackupAnime = copy(
    episodes = episodes.filter { it.catalogAvailable }.map {
        it.copy(seen = false, bookmark = false, lastSecondSeen = 0, totalSeconds = 0, fillermark = false)
    },
    history = emptyList(),
)

internal fun evaluateSourceIncognito(
    sourceId: Long,
    globalIncognito: Boolean,
    privatePackages: Set<String>,
    installedPackage: (Long) -> String?,
    registryPackageBySource: Map<Long, String> = emptyMap(),
    backupExtensionPackageBySource: Map<Long, String> = emptyMap(),
    extensionNamesByPackage: Map<String, String> = emptyMap(),
    sourceName: (Long) -> String? = { null },
    backupSourceName: (Long) -> String? = { null },
): SourceIncognitoEvaluation {
    val resolvedPackage = if (sourceId == 0L) {
        null
    } else {
        installedPackage(sourceId)
            ?: registryPackageBySource[sourceId]
            ?: backupExtensionPackageBySource[sourceId]
    }
    val resolvedName = resolvedPackage?.let { pkg ->
        extensionNamesByPackage[pkg]?.takeIf { it.isNotBlank() }
            ?: sourceName(sourceId)?.takeIf { it.isNotBlank() }
            ?: backupSourceName(sourceId)?.takeIf { it.isNotBlank() }
            ?: pkg
    } ?: sourceName(sourceId)?.takeIf { it.isNotBlank() }
        ?: backupSourceName(sourceId)?.takeIf { it.isNotBlank() }
        ?: sourceId.toString()

    if (globalIncognito) {
        return SourceIncognitoEvaluation(
            resolution = SourceIncognitoResolution.INCOGNITO,
            packageName = resolvedPackage,
            displayName = resolvedName.takeIf { sourceId != 0L },
        )
    }
    if (sourceId == 0L || privatePackages.isEmpty()) {
        return SourceIncognitoEvaluation(
            resolution = SourceIncognitoResolution.PUBLIC,
            packageName = resolvedPackage,
            displayName = resolvedName,
        )
    }
    if (resolvedPackage != null) {
        val resolution = if (resolvedPackage in privatePackages) {
            SourceIncognitoResolution.INCOGNITO
        } else {
            SourceIncognitoResolution.PUBLIC
        }
        return SourceIncognitoEvaluation(
            resolution = resolution,
            packageName = resolvedPackage,
            displayName = resolvedName,
        )
    }
    return SourceIncognitoEvaluation(
        resolution = SourceIncognitoResolution.UNRESOLVED,
        packageName = null,
        displayName = resolvedName,
    )
}

internal fun prepareRestoreIncognito(
    backup: Backup,
    globalIncognito: Boolean,
    privateMangaPackages: Set<String>,
    privateAnimePackages: Set<String>,
    installedMangaPackage: (Long) -> String?,
    installedAnimePackage: (Long) -> String?,
    registryMangaPackageBySource: Map<Long, String> = emptyMap(),
    registryAnimePackageBySource: Map<Long, String> = emptyMap(),
    backupMangaExtensionPackageBySource: Map<Long, String> = emptyMap(),
    backupAnimeExtensionPackageBySource: Map<Long, String> = emptyMap(),
    mangaExtensionNamesByPackage: Map<String, String> = emptyMap(),
    animeExtensionNamesByPackage: Map<String, String> = emptyMap(),
    mangaSourceName: (Long) -> String? = { null },
    animeSourceName: (Long) -> String? = { null },
): RestoreIncognitoPreparation {
    val mangaBackupNames = backup.backupSources.associate { it.sourceId to it.name }
    val animeBackupNames = backup.backupAnimeSources.associate { it.sourceId to it.name }
    val backupExtensionNames = backup.backupExtensions.associate { it.pkgName to it.pkgName }
    val mergedMangaNames = backupExtensionNames + mangaExtensionNamesByPackage
    val mergedAnimeNames = backupExtensionNames + animeExtensionNamesByPackage

    val omittedMangaSources = hashSetOf<Long>()
    val omittedAnimeSources = hashSetOf<Long>()
    val omittedExtensions = linkedSetOf<String>()
    val unresolvedSources = linkedSetOf<String>()
    var omittedTitles = 0
    var unresolvedTitles = 0

    val mangaEvaluations = hashMapOf<Long, SourceIncognitoEvaluation>()
    val preparedManga = backup.backupManga.map { title ->
        val evaluation = mangaEvaluations.getOrPut(title.source) {
            evaluateSourceIncognito(
                sourceId = title.source,
                globalIncognito = globalIncognito,
                privatePackages = privateMangaPackages,
                installedPackage = installedMangaPackage,
                registryPackageBySource = registryMangaPackageBySource,
                backupExtensionPackageBySource = backupMangaExtensionPackageBySource,
                extensionNamesByPackage = mergedMangaNames,
                sourceName = mangaSourceName,
                backupSourceName = mangaBackupNames::get,
            )
        }
        if (evaluation.omitProgress) {
            omittedMangaSources += title.source
            when (evaluation.resolution) {
                SourceIncognitoResolution.INCOGNITO -> {
                    omittedTitles++
                    if (!globalIncognito) {
                        evaluation.displayName?.let(omittedExtensions::add)
                    }
                }
                SourceIncognitoResolution.UNRESOLVED -> {
                    unresolvedTitles++
                    evaluation.displayName?.let(unresolvedSources::add)
                }
                SourceIncognitoResolution.PUBLIC -> Unit
            }
            title.withoutProgressAndHistory()
        } else {
            title
        }
    }

    val animeEvaluations = hashMapOf<Long, SourceIncognitoEvaluation>()
    val preparedAnime = backup.backupAnime.map { title ->
        val evaluation = animeEvaluations.getOrPut(title.source) {
            evaluateSourceIncognito(
                sourceId = title.source,
                globalIncognito = globalIncognito,
                privatePackages = privateAnimePackages,
                installedPackage = installedAnimePackage,
                registryPackageBySource = registryAnimePackageBySource,
                backupExtensionPackageBySource = backupAnimeExtensionPackageBySource,
                extensionNamesByPackage = mergedAnimeNames,
                sourceName = animeSourceName,
                backupSourceName = animeBackupNames::get,
            )
        }
        if (evaluation.omitProgress) {
            omittedAnimeSources += title.source
            when (evaluation.resolution) {
                SourceIncognitoResolution.INCOGNITO -> {
                    omittedTitles++
                    if (!globalIncognito) {
                        evaluation.displayName?.let(omittedExtensions::add)
                    }
                }
                SourceIncognitoResolution.UNRESOLVED -> {
                    unresolvedTitles++
                    evaluation.displayName?.let(unresolvedSources::add)
                }
                SourceIncognitoResolution.PUBLIC -> Unit
            }
            title.withoutProgressAndHistory()
        } else {
            title
        }
    }

    return RestoreIncognitoPreparation(
        backup = backup.copy(backupManga = preparedManga, backupAnime = preparedAnime),
        omittedProgressTitleCount = omittedTitles,
        omittedExtensionNames = omittedExtensions.sorted(),
        globalIncognitoActive = globalIncognito,
        unresolvedSourceNames = unresolvedSources.sorted(),
        unresolvedSourceTitleCount = unresolvedTitles,
        omittedMangaSources = omittedMangaSources,
        omittedAnimeSources = omittedAnimeSources,
    )
}

internal fun shouldOmitProgressForSource(stack: Stack, sourceId: Long): Boolean {
    val globalIncognito = Injekt.get<BasePreferences>().incognitoMode().get()
    if (globalIncognito) return true
    if (sourceId == 0L) return false
    val sourcePreferences = Injekt.get<SourcePreferences>()
    val privatePackages = when (stack) {
        Stack.MANGA -> sourcePreferences.incognitoMangaExtensions().get()
        Stack.ANIME -> sourcePreferences.incognitoAnimeExtensions().get()
    }
    if (privatePackages.isEmpty()) return false
    val installedPackage = when (stack) {
        Stack.MANGA -> Injekt.get<MangaExtensionManager>().getExtensionPackage(sourceId)
        Stack.ANIME -> Injekt.get<AnimeExtensionManager>().getExtensionPackage(sourceId)
    }
    if (installedPackage != null) return installedPackage in privatePackages
    val resolvedPackage = findRegistryOrAvailableExtensionPackage(stack, sourceId)
    return resolvedPackage == null || resolvedPackage in privatePackages
}

private fun findRegistryOrAvailableExtensionPackage(stack: Stack, sourceId: Long): String? {
    ExtensionSyncRegistry.candidates.value.firstOrNull { candidate ->
        stack in candidate.stacks && candidate.sources.any { it.id == sourceId }
    }?.let { return it.packageName }
    return when (stack) {
        Stack.MANGA -> Injekt.get<MangaExtensionManager>().availableExtensionsFlow.value.firstOrNull { ext ->
            ext.sources.any { it.id == sourceId }
        }?.pkgName
        Stack.ANIME -> Injekt.get<AnimeExtensionManager>().availableExtensionsFlow.value.firstOrNull { ext ->
            ext.sources.any { it.id == sourceId }
        }?.pkgName
    }
}

private fun buildRegistryAndAvailableSourcePackageMap(stack: Stack): Map<Long, String> = buildMap {
    when (stack) {
        Stack.MANGA -> {
            Injekt.get<MangaExtensionManager>().availableExtensionsFlow.value.forEach { ext ->
                ext.sources.forEach { source -> put(source.id, ext.pkgName) }
            }
        }
        Stack.ANIME -> {
            Injekt.get<AnimeExtensionManager>().availableExtensionsFlow.value.forEach { ext ->
                ext.sources.forEach { source -> put(source.id, ext.pkgName) }
            }
        }
    }
    ExtensionSyncRegistry.candidates.value.forEach { candidate ->
        if (stack in candidate.stacks) {
            candidate.sources.forEach { source -> put(source.id, candidate.packageName) }
        }
    }
}

private fun buildExtensionNamesByPackage(stack: Stack): Map<String, String> = buildMap {
    when (stack) {
        Stack.MANGA -> {
            val manager = Injekt.get<MangaExtensionManager>()
            manager.availableExtensionsFlow.value.forEach { put(it.pkgName, it.name) }
            ExtensionSyncRegistry.candidates.value.forEach {
                if (stack in it.stacks) put(it.packageName, it.name)
            }
            manager.installedExtensionsFlow.value.forEach { put(it.pkgName, it.name) }
        }
        Stack.ANIME -> {
            val manager = Injekt.get<AnimeExtensionManager>()
            manager.availableExtensionsFlow.value.forEach { put(it.pkgName, it.name) }
            ExtensionSyncRegistry.candidates.value.forEach {
                if (stack in it.stacks) put(it.packageName, it.name)
            }
            manager.installedExtensionsFlow.value.forEach { put(it.pkgName, it.name) }
        }
    }
}

internal suspend fun collectPendingTrustForMatchedExtensions(
    backupExtensions: List<BackupExtension>,
    decisions: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
    observations: Map<ReviewedBackupEntryId, String?>,
    remoteFingerprints: Map<ReviewedBackupEntryId, String>,
    extensionResults: MutableMap<String, ExtensionRestoreOutcome>,
    guard: () -> Unit,
    checkInstalledTrust: suspend (String) -> ExtensionRestoreOutcome?,
    onExtensionResult: (String, ExtensionRestoreOutcome) -> Unit,
) {
    for (extension in backupExtensions) {
        val id = ReviewedBackupSection.EXTENSIONS.id(extension.pkgName)
        if (id in decisions || extension.pkgName in extensionResults) continue
        val remoteFingerprint = remoteFingerprints[id] ?: continue
        if (observations[id] != remoteFingerprint) continue
        guard()
        val pendingTrust = checkInstalledTrust(extension.pkgName) ?: continue
        extensionResults[extension.pkgName] = pendingTrust
        onExtensionResult(extension.pkgName, pendingTrust)
    }
}
