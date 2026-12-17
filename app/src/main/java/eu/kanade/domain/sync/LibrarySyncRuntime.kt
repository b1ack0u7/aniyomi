package eu.kanade.domain.sync

import android.util.Log
import aniyomi.data.sync.causal.AnimeSyncRepository
import aniyomi.data.sync.causal.LibrarySyncBindings
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.CatalogProjectionChanges
import aniyomi.domain.sync.causal.ContentCaptureReadiness
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.SyncConflictSummary
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncEpochReentryPreview
import aniyomi.domain.sync.causal.SyncPriorDeliveryArchive
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupService
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsResolution
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus
import eu.kanade.tachiyomi.data.backup.restore.shouldOmitProgressForSource
import eu.kanade.tachiyomi.sync.v3.LatteCloudBackupService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import java.io.File
import java.util.concurrent.ConcurrentHashMap

private const val PUBLICATION_DEBOUNCE_MS = 75L

internal data class LibrarySyncWaitCursor(
    val stack: Stack,
    val knownRevision: Long,
    val knownPrivacyGeneration: Long,
    val knownMigrationRevision: Long,
    val knownEpoch: String,
)

internal data class LibrarySyncWaitHint(
    val stack: Stack,
    val changed: Boolean,
    val scopeId: String,
    val head: Long,
    val epoch: String,
    val dataEpoch: String,
    val privacyGeneration: Long,
    val migrationRevision: Long,
)

internal data class LibrarySyncWaitResult(
    val timedOut: Boolean,
    val stacks: Map<Stack, LibrarySyncWaitHint>,
)

internal interface LibrarySyncConnection {
    val accountId: String
    val collectionId: String
    val receiptVerifier: PrivacyReceiptVerifier
    val supportsLongPollWait: Boolean get() = false
    fun isCurrent(): Boolean
    fun resetConnections(cancelLongPoll: Boolean = true) = Unit
    fun evictIdleConnections() = Unit
    fun cloudBackup(runtime: LibrarySyncRuntime): CloudBackupService? = null
    fun extensions(runtime: LibrarySyncRuntime): eu.kanade.tachiyomi.sync.v3.LatteExtensionSyncService? = null
    suspend fun open(stack: Stack, isCurrent: () -> Boolean): LibrarySyncStream

    suspend fun waitForChanges(
        cursors: List<LibrarySyncWaitCursor>,
        timeoutSeconds: Int,
        isCurrent: () -> Boolean,
    ): LibrarySyncWaitResult = throw UnsupportedOperationException("Long-poll wait is not supported")
}

internal data class LibrarySyncPass(val appliedRevision: Long, val caughtUp: Boolean)
internal class LibrarySyncPending(
    val health: LibrarySyncHealth = LibrarySyncHealth.RETRYING,
    val phase: LibrarySyncPhase? = null,
    val retryAt: Long? = null,
) : Exception()

internal class LibrarySyncEpochReviewRequired(val preview: SyncEpochReentryPreview) : Exception()

internal class LibrarySyncManualServerReviewRequired : Exception()

internal sealed interface LibrarySyncReview {
    data class Epoch(val preview: SyncEpochReentryPreview) : LibrarySyncReview
    data class Pending(val preview: SyncPriorDeliveryArchive) : LibrarySyncReview
}

internal interface LibrarySyncStream {
    val scope: SyncScope
    fun waitCursor(knownRevision: Long): LibrarySyncWaitCursor? = null
    suspend fun sync(repository: SyncDeliveryPersistence, publish: Boolean, isCurrent: () -> Boolean): LibrarySyncPass

    suspend fun sync(
        repository: SyncDeliveryPersistence,
        publish: Boolean,
        isCurrent: () -> Boolean,
        progress: (LibrarySyncProgressUpdate) -> Unit,
    ): LibrarySyncPass = sync(repository, publish, isCurrent)

    suspend fun sync(
        repository: SyncDeliveryPersistence,
        publish: Boolean,
        isCurrent: () -> Boolean,
        waitHint: LibrarySyncWaitHint?,
        progress: (LibrarySyncProgressUpdate) -> Unit,
    ): LibrarySyncPass = sync(repository, publish, isCurrent, progress)
}

internal enum class LibrarySyncStatus { WAITING, INCORPORATE, REVIEW_PENDING, CURRENT, FAILED }

internal data class LibrarySyncState(
    val settingsSync: CloudSettingsSyncStatus = CloudSettingsSyncStatus(),
    val lastSyncAt: Long? = null,
    val authenticated: Boolean = false,
    val enabled: Boolean = false,
    val ready: Boolean = false,
    val differentProfileOwner: Boolean = false,
    val profileReadFailed: Boolean = false,
    val capturingOffline: Boolean = false,
    val switchingProfile: Boolean = false,
    val stacks: Map<Stack, LibrarySyncStatus> = Stack.entries.associateWith { LibrarySyncStatus.WAITING },
    val deliveryReviews: Map<Stack, LibrarySyncReview> = emptyMap(),
    val progress: Map<Stack, LibrarySyncProgress> = Stack.entries.associateWith { LibrarySyncProgress() },
    val settingsSyncChecking: Boolean = false,
    val globalIncognito: Boolean = false,
    val catalogueGeneration: Long = 0,
    val conflictSummary: SyncConflictSummary = SyncConflictSummary(),
)

internal class LibrarySyncRuntime(
    private val scope: CoroutineScope,
    private val manga: MangaDatabaseHandler,
    private val anime: AnimeDatabaseHandler,
    private val preferences: BasePreferences,
    private val sources: SourcePreferences,
    noBackupDirectory: File,
    private val isForeground: () -> Boolean,
    private val isOnline: () -> Boolean = { true },
    private val hasLocalAuthorization: () -> Boolean = { true },
    private val authorizationRevision: () -> Long = { 0 },
    private val validateRestoredProfile: suspend (LibrarySyncProfile) -> Boolean = { true },
    private val onRestoreScopeInvalidated: (String) -> Unit = {},
    private val holdSettingsForRestore: suspend (CloudBackupService) -> Boolean = { false },
    private val onRemoteMaterialized: (Stack) -> Unit = {},
) {
    private val runtimeLock = Any()
    private val profileManager = LibrarySyncProfileManager(noBackupDirectory)
    private val status = LibrarySyncStatusAggregator()
    private val bindings = LibrarySyncBindings(manga, anime)
    private val localProjections = Stack.entries.associateWith { Mutex() }
    private val conflictRefreshLock = Any()
    private val dirtyConflictStacks = LinkedHashSet<Stack>()
    private val conflictRefreshes = Channel<Unit>(Channel.CONFLATED)
    private val captureLoaded = CompletableDeferred<Unit>()
    private val captureRepositories = ConcurrentHashMap<Stack, SyncDeliveryPersistence>()
    private val transportFence = LibrarySyncTransportFence()
    private val mutableRemoteMaterializations = MutableSharedFlow<Stack>(extraBufferCapacity = 16)

    val state = status.state
    val remoteMaterializations: SharedFlow<Stack> = mutableRemoteMaterializations.asSharedFlow()

    @Volatile
    private var connection: LibrarySyncConnection? = null

    @Volatile
    private var backupService: CloudBackupService? = null

    private val incognitoBootstrapLock = Mutex()

    @Volatile
    private var bootstrappedBackupService: CloudBackupService? = null

    private data class StackProjectionKey(
        val scope: SyncScope,
        val captureGeneration: Long,
        val authorizationRevision: Long,
    )

    @Volatile
    private var extensionService: eu.kanade.tachiyomi.sync.v3.LatteExtensionSyncService? = null
    private val projectionBackfills = mutableMapOf<Stack, Pair<StackProjectionKey, Job>>()
    private var publicationObserver: Job? = null
    private val conflictObservers = mutableMapOf<Stack, Pair<SyncScope, Job>>()
    private val catalogObservers = mutableMapOf<Stack, Pair<StackProjectionKey, Job>>()
    private val observedCatalogVersions = ConcurrentHashMap<Stack, Long>()

    @Volatile
    private var installedProvider: LibrarySyncProvider? = null

    @Volatile
    private var captureGeneration = 0L

    private val startupGuard = object : ContentSyncProvider, ContentCaptureReadiness {
        override suspend fun awaitCaptureReady() = captureLoaded.await()

        override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
            captureLoaded.await().let { installedProvider?.target(stack, editionId, itemId) }

        override suspend fun organizationTarget(stack: Stack) =
            captureLoaded.await().let { installedProvider?.organizationTarget(stack) }
    }
    private val switchingGuard = object : ContentSyncProvider {
        override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
            error("Library profile is switching")

        override suspend fun organizationTarget(stack: Stack) = error("Library profile is switching")
    }

    private val incorporationRunner = LibrarySyncIncorporationRunner(
        scope = scope,
        repositoryFor = { captureRepositories[it] },
        captureGeneration = { captureGeneration },
        authorizationRevision = authorizationRevision,
        captureAllowed = ::captureAllowed,
        isPrivate = { ContentPrivacyBoundary.isChanging },
        inReview = { stack, block -> inReview(stack, block) },
        onCompleted = ::refreshConflictSummary,
    )

    val localIncorporationState: StateFlow<Map<Stack, LocalIncorporationRunState>> = incorporationRunner.state

    private val coordinator: LibrarySyncCoordinator = LibrarySyncCoordinator(
        scope = scope,
        preferences = preferences,
        bindings = bindings,
        profileManager = profileManager,
        status = status,
        transportFence = transportFence,
        isForeground = isForeground,
        isOnline = isOnline,
        authorizationRevision = authorizationRevision,
        isPrivate = { ContentPrivacyBoundary.isChanging },
        captureAllowed = ::captureAllowed,
        captureGeneration = { captureGeneration },
        captureLoaded = captureLoaded,
        captureRepositories = captureRepositories,
        connection = { connection },
        cloudBackup = ::cloudBackup,
        ownsCloudBackup = ::ownsCloudBackup,
        holdSettingsForRestore = holdSettingsForRestore,
        createRepository = ::repository,
        onMountCapture = ::mountCapture,
        onParkCapture = ::parkCapture,
        onBumpCaptureGeneration = { captureGeneration++ },
        onRefreshConflictSummary = { refreshConflictSummary(it) },
        onReconcile = ::reconcile,
        onRemoteMaterialized = { stack ->
            mutableRemoteMaterializations.tryEmit(stack)
            onRemoteMaterialized(stack)
        },
        invalidationToken = ::invalidationToken,
    )

    init {
        if (profileManager.hasSavedProfile() && hasLocalAuthorization() && ContentSessions.provider == null) {
            ContentSessions.provider = startupGuard
        }
        scope.launch(Dispatchers.IO) {
            for (signal in conflictRefreshes) {
                while (true) {
                    val stacks = synchronized(conflictRefreshLock) {
                        if (dirtyConflictStacks.isEmpty()) {
                            emptyList()
                        } else {
                            dirtyConflictStacks.toList().also { dirtyConflictStacks.clear() }
                        }
                    }
                    if (stacks.isEmpty()) break
                    for (stack in stacks) {
                        val summary = computeStackConflictSummary(stack)
                        if (summary != null) {
                            status.updateStackConflictSummary(stack, summary)
                        }
                    }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                profileManager.profile = profileManager.readProfile()
                restoreCapture()
                profileManager.profileLoaded = true
                reconcile()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                parkCapture()
                status.markProfileReadFailed()
            } finally {
                if (ContentSessions.provider === startupGuard) ContentSessions.provider = null
                captureLoaded.complete(Unit)
            }
        }
        scope.launch(Dispatchers.IO) {
            var previousPrivacy: Triple<Boolean, Set<String>, Set<String>>? = null
            combine(
                ContentPrivacyBoundary.changes,
                preferences.incognitoMode().changes(),
                sources.incognitoMangaExtensions().changes(),
                sources.incognitoAnimeExtensions().changes(),
            ) { _, _, _, _ -> Unit }.collect {
                val globalIncognito = preferences.incognitoMode().get()
                val nextPrivacy = Triple(
                    globalIncognito,
                    sources.incognitoMangaExtensions().get(),
                    sources.incognitoAnimeExtensions().get(),
                )
                status.updateGlobalIncognito(globalIncognito)
                val prior = previousPrivacy
                previousPrivacy = nextPrivacy
                if (prior != null && prior != nextPrivacy) {
                    Stack.entries.forEach { CatalogProjectionChanges.changed(it) }
                    refreshConflictSummary()
                    requestSync()
                }
            }
        }
    }

    fun extensions() = extensionService.takeIf { connection?.isCurrent() == true }
    fun ownsExtensions(service: eu.kanade.tachiyomi.sync.v3.LatteExtensionSyncService) = extensionService === service
    fun cloudBackup(): CloudBackupService? = backupService.takeIf { connection?.isCurrent() == true }
    fun ownsCloudBackup(service: CloudBackupService): Boolean = backupService === service
    internal fun isForeground(): Boolean = isForeground.invoke()
    internal fun isOnline(): Boolean = isOnline.invoke()

    internal suspend fun ensureIncognitoExtensionsBootstrapped(): Boolean {
        val raw = cloudBackup() ?: return false
        val service = raw as? LatteCloudBackupService ?: return true
        if (bootstrappedBackupService === service) return true
        return incognitoBootstrapLock.withLock {
            val currentRaw = cloudBackup() ?: return@withLock false
            val current = currentRaw as? LatteCloudBackupService ?: return@withLock true
            if (bootstrappedBackupService === current) return@withLock true
            val completed = current.bootstrapIncognitoExtensions { ownsCloudBackup(current) }
            if (completed && cloudBackup() === current) {
                bootstrappedBackupService = current
            }
            completed
        }
    }

    fun refreshConflictSummary() {
        synchronized(conflictRefreshLock) {
            dirtyConflictStacks.addAll(Stack.entries)
        }
        conflictRefreshes.trySend(Unit)
    }

    fun refreshConflictSummary(stack: Stack) {
        synchronized(conflictRefreshLock) {
            dirtyConflictStacks.add(stack)
        }
        conflictRefreshes.trySend(Unit)
    }

    suspend fun conflictSummary(stack: Stack): StackConflictSummary? {
        val current = transportFence.capture()
        val privacy = ContentPrivacyBoundary.generation
        val capture = captureGeneration
        val authorization = authorizationRevision()
        val available = {
            val visible = state.value
            current() &&
                capture == captureGeneration &&
                authorization == authorizationRevision() &&
                captureAllowed() &&
                privacy == ContentPrivacyBoundary.generation &&
                !ContentPrivacyBoundary.isChanging &&
                !visible.profileReadFailed &&
                !visible.differentProfileOwner &&
                !visible.switchingProfile
        }
        if (!available()) return null
        val repository = captureRepositories[stack] ?: return StackConflictSummary.empty(stack)
        val result = repository.conflictSummary(available)
        return result.takeIf { available() }?.also { summary ->
            status.updateStackConflictSummary(stack, summary)
        }
    }

    suspend fun summary(stack: Stack): LibrarySyncSummary? {
        val current = transportFence.capture()
        val privacy = ContentPrivacyBoundary.generation
        val available = {
            val visible = state.value
            current() &&
                privacy == ContentPrivacyBoundary.generation &&
                !ContentPrivacyBoundary.isChanging &&
                !visible.profileReadFailed &&
                !visible.differentProfileOwner &&
                !visible.switchingProfile
        }
        if (!available()) return null
        val result = when (stack) {
            Stack.MANGA -> manga.await {
                syncProgressQueries.localSummary(::LibrarySyncSummary).executeAsOne()
            }
            Stack.ANIME -> anime.await {
                syncProgressQueries.localSummary(::LibrarySyncSummary).executeAsOne()
            }
        }
        return result.takeIf { available() }
    }

    fun connect(next: LibrarySyncConnection?) {
        val started = synchronized(runtimeLock) {
            if (transportFence.closed || next === connection) return
            coordinator.stopTransport()
            extensionService?.close()
            connection = next
            backupService = next?.cloudBackup(this)
            bootstrappedBackupService = null
            extensionService = next?.extensions(this)
            val pinned = profileManager.profile
            if (next != null && pinned != null && profileManager.ownerKey(next) != pinned.owner) {
                onRestoreScopeInvalidated(pinned.owner)
                parkCapture()
            }
            reconcile()
            extensionService
        }
        started?.start()
    }

    fun detach(): Job {
        val shouldPersist = synchronized(runtimeLock) {
            if (transportFence.closed) return CompletableDeferred(Unit)
            profileManager.detached = true
            profileManager.profile?.owner?.let(onRestoreScopeInvalidated)
            coordinator.stopTransport()
            parkCapture()
            connection = null
            backupService = null
            bootstrappedBackupService = null
            extensionService?.close()
            extensionService = null
            reconcile()
            true
        }
        if (!shouldPersist) return CompletableDeferred(Unit)
        return scope.launch(Dispatchers.IO) {
            try {
                profileManager.profileWrites.withLock {
                    if (profileManager.hasSavedProfile() && !profileManager.persistDetachment()) {
                        status.markProfileReadFailed()
                        return@withLock
                    }
                    profileManager.profile?.takeIf { it.enabled }?.let {
                        profileManager.saveProfile(it.copy(enabled = false, restoringEmptyLibraries = false))
                    }
                }
                reconcile()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                profileManager.profileLoaded = false
                status.markProfileReadFailed()
            }
        }
    }

    fun enable(enabled: Boolean, recoverEmptyDevice: Boolean = false) {
        val (current, owner, selectedCapture) = synchronized(runtimeLock) {
            if (transportFence.closed || !profileManager.profileLoaded || profileManager.saving) return
            val activeConnection = connection
            val resolvedOwner = if (enabled) {
                if (activeConnection == null || !activeConnection.isCurrent()) return
                profileManager.ownerKey(activeConnection)
            } else {
                profileManager.profile?.owner ?: return
            }
            if (profileManager.profile?.owner?.let { it != resolvedOwner } == true) return
            profileManager.saving = true
            coordinator.stopTransport()
            parkCapture()
            if (!enabled) {
                profileManager.detached = true
                onRestoreScopeInvalidated(resolvedOwner)
            }
            Triple(activeConnection, resolvedOwner, captureGeneration)
        }
        scope.launch(Dispatchers.IO) {
            try {
                profileManager.profileWrites.withLock {
                    if (!enabled && !profileManager.persistDetachment()) {
                        status.markProfileReadFailed()
                        return@withLock
                    }
                    val previous = profileManager.profile ?: LibrarySyncProfile(owner, enabled)
                    profileManager.saveProfile(
                        previous.copy(enabled = enabled, restoringEmptyLibraries = enabled && recoverEmptyDevice),
                    )
                }
                if (enabled &&
                    captureGeneration == selectedCapture &&
                    connection === current &&
                    current?.isCurrent() == true
                ) {
                    profileManager.clearDetachmentMarker()
                    restoreCapture()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                profileManager.profileLoaded = false
                status.markProfileReadFailed()
            } finally {
                profileManager.saving = false
            }
            reconcile()
        }
    }

    suspend fun <T> withBackgroundCloudBackup(block: suspend (CloudBackupService) -> T): T =
        coordinator.withBackgroundCloudBackup(block)

    suspend fun awaitCloudBackupSync() = coordinator.awaitCloudBackupSync()

    suspend fun restoredCut(isCurrent: () -> Boolean): LibrarySyncRestoreCut? = withContext(
        Dispatchers.Main.immediate,
    ) {
        captureLoaded.await()
        val pinned = profileManager.profile?.takeIf { it.enabled && !it.restoringEmptyLibraries && captureAllowed() }
            ?: return@withContext null
        val account = pinned.accountId ?: return@withContext null
        val generation = captureGeneration
        val eligible = { isCurrent() && generation == captureGeneration && captureAllowed() }
        val repositories = captureRepositories.toMap()
        if (repositories.isEmpty()) return@withContext null
        val collection = repositories.values.first().scope.collectionId
        val stacks = repositories.mapValues { (_, repository) ->
            val scope = repository.scope
            check(eligible() && scope.collectionId == collection)
            LibrarySyncRestoreCut.WriterCut(
                scope.dataEpoch,
                scope.deviceId,
                repository.localPublicationSequence(eligible),
            )
        }
        check(eligible())
        LibrarySyncRestoreCut(account, collection, stacks)
    }

    suspend fun <T> publishRestoreInBackground(
        cut: LibrarySyncRestoreCut,
        publish: suspend (CloudBackupService?, () -> Boolean) -> T,
    ): T = coordinator.publishRestoreInBackground(cut, publish)

    suspend fun confirmCloudBackupCut(
        heads: Map<Stack, Pair<String, Long>>,
        restoreCut: LibrarySyncRestoreCut? = null,
    ) = coordinator.confirmCloudBackupCut(heads, restoreCut)

    suspend fun pendingOutboxCounts(): Map<Stack, Long> {
        captureLoaded.await()
        val repositories = captureRepositories.toMap()
        if (repositories.isEmpty()) return emptyMap()
        return buildMap {
            for ((stack, repository) in repositories) {
                val pending = runCatching {
                    repository.publicationProgress { !ContentPrivacyBoundary.isChanging }?.pending
                }.getOrNull() ?: continue
                if (pending > 0L) put(stack, pending)
            }
        }
    }

    fun requestSync(stack: Stack? = null, userInitiated: Boolean = false): Unit =
        coordinator.requestSync(stack, userInitiated)

    fun requestDetailSync(stack: Stack): Unit = coordinator.requestDetailSync(stack)

    fun requestSettingsSync(): Unit = coordinator.requestSettingsSync()

    fun onForegroundChanged(foreground: Boolean) {
        if (foreground) {
            coordinator.requestSync()
            extensionService?.refresh()
        } else {
            coordinator.onLifecycleOrNetworkChanged()
            connection?.evictIdleConnections()
        }
    }

    fun onNetworkChanged(online: Boolean, networkSwitched: Boolean = false) {
        if (online) {
            if (networkSwitched) {
                coordinator.onNetworkSwitched()
                connection?.resetConnections(cancelLongPoll = true)
            } else {
                connection?.resetConnections(cancelLongPoll = true)
                coordinator.requestSync()
            }
            extensionService?.refresh()
        } else {
            coordinator.onLifecycleOrNetworkChanged()
            connection?.resetConnections(cancelLongPoll = true)
        }
    }

    suspend fun hasProtectedServerRecoveryDrafts(): Boolean {
        captureLoaded.await()
        val pinned = profileManager.profile ?: return false
        val account = pinned.accountId ?: return false
        return pinned.stacks.any { (stack, scope) ->
            repository(stack, account, scope, PrivacyReceiptVerifier.Reject).retainedVolume { true }.protectedPending
        }
    }

    fun fenceForProfileSwitch(): Unit = synchronized(runtimeLock) {
        profileManager.profile?.owner?.let(onRestoreScopeInvalidated)
        transportFence.close()
        coordinator.stopTransport()
        parkCapture()
        ContentSessions.provider = switchingGuard
        connection = null
        backupService = null
        bootstrappedBackupService = null
        status.markSwitchingProfile()
    }

    fun confirmDeliveryReview(stack: Stack, requested: LibrarySyncReview) =
        coordinator.confirmDeliveryReview(stack, requested)

    fun startLocalIncorporation(stack: Stack, preview: LocalIncorporationPreview): Boolean =
        incorporationRunner.start(stack, preview)

    fun resumeLocalIncorporation(stack: Stack, job: LocalIncorporationJob): Boolean =
        incorporationRunner.resume(stack, job)

    fun clearLocalIncorporationFailure(stack: Stack) = incorporationRunner.clearFailure(stack)

    suspend fun <T> inReview(stack: Stack, block: suspend () -> T): T {
        check(!transportFence.closed) { "Library profile is switching" }
        val review = status.beginReview(stack)
        return try {
            block()
        } finally {
            status.endReview(stack, review)
            requestSync(stack)
        }
    }

    fun settingsSyncAllowed(): Boolean = coordinator.settingsSyncAllowed()

    suspend fun resolveSettings(resolution: CloudSettingsResolution) = coordinator.resolveSettings(resolution)

    private fun parkCapture(): Unit = synchronized(runtimeLock) {
        incorporationRunner.cancelAll()
        synchronized(catalogObservers) {
            catalogObservers.values.forEach { (_, job) -> job.cancel() }
            catalogObservers.clear()
        }
        observedCatalogVersions.clear()
        publicationObserver?.cancel()
        publicationObserver = null
        synchronized(conflictObservers) {
            conflictObservers.values.forEach { (_, job) -> job.cancel() }
            conflictObservers.clear()
        }
        synchronized(projectionBackfills) {
            projectionBackfills.values.forEach { (_, job) -> job.cancel() }
            projectionBackfills.clear()
        }
        captureGeneration++
        if (installedProvider === ContentSessions.provider && installedProvider != null) {
            ContentSessions.provider = null
        }
        installedProvider = null
        captureRepositories.clear()
        status.updateConflictSummary(StackConflictSummary.empty(Stack.MANGA), StackConflictSummary.empty(Stack.ANIME))
    }

    private suspend fun restoreCapture() {
        val pinned = profileManager.profile?.takeIf { it.enabled && captureAllowed() } ?: return
        val account = pinned.accountId ?: return
        val capture = captureGeneration
        val authorization = authorizationRevision()
        val current = {
            captureGeneration == capture && authorizationRevision() == authorization && captureAllowed()
        }
        if (!validateRestoredProfile(pinned) || !current()) return
        val restored = pinned.stacks.mapValues { (stack, savedScope) ->
            check(!bindings.hasForeignProjection(stack, savedScope))
            repository(stack, account, savedScope, PrivacyReceiptVerifier.Reject).also {
                checkNotNull(it.deliveryRevision(current))
            }
        }
        if (!current()) return
        captureRepositories.putAll(restored)
        mountCapture(pinned.owner)
    }

    @OptIn(FlowPreview::class)
    private fun mountCapture(owner: String): Unit = synchronized(runtimeLock) {
        val capture = captureGeneration
        val authorization = authorizationRevision()
        val provider = installedProvider?.takeIf { it.extend(owner, captureRepositories) }
            ?: LibrarySyncProvider(owner, bindings, captureRepositories.toMap()) {
                captureGeneration == capture && authorizationRevision() == authorization && captureAllowed()
            }
        check(ContentSessions.provider === installedProvider || ContentSessions.provider === startupGuard)
        if (ContentSessions.provider !== provider) ContentSessions.provider = provider
        installedProvider = provider
        status.markCapturingOffline(true)
        publicationObserver?.cancel()
        val repositoriesSnapshot = captureRepositories.toMap()
        val pendingChanges = repositoriesSnapshot.map { (stack, repository) ->
            val saved = repository.scope
            when (stack) {
                Stack.MANGA -> manga.subscribeToOneOrNull {
                    syncQueries.getScope(saved.collectionId, saved.dataEpoch, saved.deviceId)
                }.map { it?.next_sequence }
                Stack.ANIME -> anime.subscribeToOneOrNull {
                    syncQueries.getScope(saved.collectionId, saved.dataEpoch, saved.deviceId)
                }.map { it?.next_sequence }
            }.distinctUntilChanged().drop(1).debounce(PUBLICATION_DEBOUNCE_MS).map { stack }
        }
        publicationObserver = scope.launch(Dispatchers.IO) {
            merge(*pendingChanges.toTypedArray()).collect { stack -> requestSync(stack) }
        }
        synchronized(conflictObservers) {
            val staleStacks = conflictObservers.filter { (stack, entry) ->
                repositoriesSnapshot[stack]?.scope != entry.first || !entry.second.isActive
            }.keys.toList()
            for (stack in staleStacks) {
                conflictObservers.remove(stack)?.second?.cancel()
            }
            for ((stack, repository) in repositoriesSnapshot) {
                if (stack in conflictObservers) continue
                val saved = repository.scope
                val triggers = when (stack) {
                    Stack.MANGA -> listOf(
                        manga.subscribeToChanges {
                            syncIncorporationQueries.invalidationRevision(saved.collectionId, saved.dataEpoch)
                        },
                        manga.subscribeToChanges { syncQueries.legacyRestoreBlocked() },
                        manga.subscribeToChanges { syncQueries.getControls(saved.collectionId, saved.dataEpoch) },
                        manga.subscribeToChanges { syncOrganizationQueries.getBoundCategoryCount() },
                        manga.subscribeToChanges { syncMigrationQueries.hasPositionReview("") },
                        manga.subscribeToChanges { syncMigrationQueries.hasContinuityLinks("") },
                    )
                    Stack.ANIME -> listOf(
                        anime.subscribeToChanges {
                            syncIncorporationQueries.invalidationRevision(saved.collectionId, saved.dataEpoch)
                        },
                        anime.subscribeToChanges { syncQueries.legacyRestoreBlocked() },
                        anime.subscribeToChanges { syncQueries.getControls(saved.collectionId, saved.dataEpoch) },
                        anime.subscribeToChanges { syncOrganizationQueries.getBoundCategoryCount() },
                        anime.subscribeToChanges { syncMigrationQueries.hasPositionReview("") },
                        anime.subscribeToChanges { syncMigrationQueries.hasContinuityLinks("") },
                    )
                }
                val job = scope.launch(Dispatchers.IO) {
                    merge(*triggers.toTypedArray()).debounce(100).collect { refreshConflictSummary(stack) }
                }
                conflictObservers[stack] = saved to job
            }
        }
        refreshConflictSummary()
        synchronized(catalogObservers) {
            val staleCatalogStacks = catalogObservers.filter { (stack, entry) ->
                val repo = repositoriesSnapshot[stack]
                repo == null ||
                    entry.first != StackProjectionKey(repo.scope, capture, authorization) ||
                    !entry.second.isActive
            }.keys.toList()
            for (stack in staleCatalogStacks) {
                catalogObservers.remove(stack)?.second?.cancel()
            }
            for ((stack, repository) in repositoriesSnapshot) {
                val key = StackProjectionKey(repository.scope, capture, authorization)
                if (catalogObservers[stack]?.first == key && catalogObservers[stack]?.second?.isActive == true) {
                    continue
                }
                val initialVersion = observedCatalogVersions.computeIfAbsent(stack) {
                    CatalogProjectionChanges.changes.value[stack] ?: 0L
                }
                val stackMutex = localProjections.getValue(stack)
                val job = scope.launch(Dispatchers.IO) {
                    var observed = initialVersion
                    CatalogProjectionChanges.changes.debounce(350).collect { next ->
                        val nextVersion = next[stack] ?: 0L
                        if (nextVersion == observed) return@collect
                        observed = nextVersion
                        observedCatalogVersions[stack] = nextVersion
                        stackMutex.withLock {
                            val parents = CatalogProjectionChanges.takeParents(stack)
                            val current = {
                                captureGeneration == capture &&
                                    authorizationRevision() == authorization &&
                                    captureAllowed() &&
                                    !ContentPrivacyBoundary.isChanging
                            }
                            try {
                                if (parents == null) {
                                    repository.reconcileCatalogProjection(current)
                                } else if (parents.isNotEmpty()) {
                                    repository.reconcileCatalogProjection(parents, current)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                logcat(LogPriority.WARN, error) { "Local catalogue state needs another pass" }
                            }
                        }
                    }
                }
                catalogObservers[stack] = key to job
            }
        }
        synchronized(projectionBackfills) {
            val staleBackfillStacks = projectionBackfills.filter { (stack, entry) ->
                val repo = repositoriesSnapshot[stack]
                repo == null || entry.first != StackProjectionKey(repo.scope, capture, authorization)
            }.keys.toList()
            for (stack in staleBackfillStacks) {
                projectionBackfills.remove(stack)?.second?.cancel()
            }
            for ((stack, repository) in repositoriesSnapshot) {
                val key = StackProjectionKey(repository.scope, capture, authorization)
                if (projectionBackfills[stack]?.first == key) continue
                val stackMutex = localProjections.getValue(stack)
                val job = scope.launch(Dispatchers.IO) {
                    val eligible = {
                        check(
                            captureGeneration == capture &&
                                authorizationRevision() == authorization &&
                                captureAllowed(),
                        )
                    }
                    try {
                        stackMutex.withLock {
                            while (!repository.prepareReviewedBackupProjection(512, eligible)) yield()
                            val current = {
                                captureGeneration == capture &&
                                    authorizationRevision() == authorization &&
                                    captureAllowed() &&
                                    !ContentPrivacyBoundary.isChanging
                            }
                            repository.reconcileCatalogProjection(current)
                            if (current() &&
                                !status.reviews.getValue(stack).active &&
                                bindings.hasApprovedIncorporation(stack, repository.scope)
                            ) {
                                val materialized = materializeReceivedLibrary(
                                    repository = repository,
                                    pass = LibrarySyncPass(appliedRevision = 0L, caughtUp = true),
                                    incorporated = true,
                                    epochChanged = false,
                                    isCurrent = { current() && !status.reviews.getValue(stack).active },
                                ) {}
                                if (materialized != null && materialized.applied > 0) {
                                    refreshConflictSummary(stack)
                                }
                                if (materialized != null && materialized.editionsCreated > 0 && materialized.complete) {
                                    mutableRemoteMaterializations.tryEmit(stack)
                                    onRemoteMaterialized(stack)
                                }
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        logcat(LogPriority.WARN, error) {
                            "Sync projection backfill will resume from its last committed batch"
                        }
                    }
                }
                projectionBackfills[stack] = key to job
            }
        }
    }

    private fun shouldClearConflictSummary(stack: Stack): Boolean {
        val current = state.value
        return !current.enabled ||
            !captureAllowed() ||
            current.profileReadFailed ||
            current.differentProfileOwner ||
            current.switchingProfile ||
            captureRepositories[stack] == null
    }

    private suspend fun computeStackConflictSummary(stack: Stack): StackConflictSummary? {
        if (shouldClearConflictSummary(stack)) return StackConflictSummary.empty(stack)
        val capture = captureGeneration
        val authorization = authorizationRevision()
        val privacy = ContentPrivacyBoundary.generation
        val repository = captureRepositories[stack] ?: return StackConflictSummary.empty(stack)
        val eligible = {
            val current = state.value
            captureGeneration == capture &&
                authorizationRevision() == authorization &&
                captureAllowed() &&
                ContentPrivacyBoundary.generation == privacy &&
                !ContentPrivacyBoundary.isChanging &&
                !current.profileReadFailed &&
                !current.differentProfileOwner &&
                !current.switchingProfile
        }
        if (!eligible()) {
            return if (shouldClearConflictSummary(stack)) StackConflictSummary.empty(stack) else null
        }
        return try {
            val summary = repository.conflictSummary(eligible)
            when {
                eligible() -> summary
                shouldClearConflictSummary(stack) -> StackConflictSummary.empty(stack)
                else -> null
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (shouldClearConflictSummary(stack)) {
                StackConflictSummary.empty(stack)
            } else {
                runCatching { Log.w("LibrarySync", "Could not refresh sync conflict summary for ${stack.name}", error) }
                null
            }
        }
    }

    private fun captureAllowed() = !transportFence.closed && !profileManager.detached && hasLocalAuthorization()

    private fun reconcile() {
        synchronized(runtimeLock) {
            if (transportFence.closed) return
            val current = connection?.takeIf { it.isCurrent() }
            val owner = current?.let(profileManager::ownerKey)
            val sameOwner = profileManager.profile?.let { it.owner == owner } ?: true
            val enabled = !profileManager.detached && profileManager.profile?.enabled == true
            status.reconcileSnapshot(
                globalIncognito = preferences.incognitoMode().get(),
                authenticated = current != null,
                enabled = enabled,
                ready = profileManager.profileLoaded && !profileManager.saving,
                differentProfileOwner = owner != null && !sameOwner,
                capturingOffline = installedProvider != null,
            )
            refreshConflictSummary()
            if (!profileManager.profileLoaded ||
                profileManager.saving ||
                !enabled ||
                !sameOwner ||
                current == null ||
                owner == null
            ) {
                return
            }
            coordinator.startTransport(current, owner)
            if (backupService is LatteCloudBackupService && bootstrappedBackupService !== backupService) {
                scope.launch(Dispatchers.IO) {
                    runCatching { ensureIncognitoExtensionsBootstrapped() }
                }
            }
        }
    }

    private suspend fun invalidationToken(stack: Stack, scope: SyncScope): String = when (stack) {
        Stack.MANGA -> manga.awaitOne {
            syncIncorporationQueries.invalidationRevision(scope.collectionId, scope.dataEpoch) { nativeRev, syncRev ->
                "$nativeRev:$syncRev"
            }
        }
        Stack.ANIME -> anime.awaitOne {
            syncIncorporationQueries.invalidationRevision(scope.collectionId, scope.dataEpoch) { nativeRev, syncRev ->
                "$nativeRev:$syncRev"
            }
        }
    }

    private fun shouldOmitProgress(stack: Stack, sourceId: Long): Boolean {
        if (preferences.incognitoMode().get()) return true
        if (sourceId == 0L) return false
        val privatePackages = when (stack) {
            Stack.MANGA -> sources.incognitoMangaExtensions().get()
            Stack.ANIME -> sources.incognitoAnimeExtensions().get()
        }
        if (privatePackages.isEmpty()) return false
        return shouldOmitProgressForSource(stack, sourceId)
    }

    private fun repository(
        stack: Stack,
        account: String,
        scope: SyncScope,
        verifier: PrivacyReceiptVerifier,
    ): SyncDeliveryPersistence =
        when (stack) {
            Stack.MANGA -> MangaSyncRepository(
                manga,
                scope,
                controlAccountId = account,
                receiptVerifier = verifier,
                omitProgressForSource = { shouldOmitProgress(stack, it) },
            )
            Stack.ANIME -> AnimeSyncRepository(
                anime,
                scope,
                controlAccountId = account,
                receiptVerifier = verifier,
                omitProgressForSource = { shouldOmitProgress(stack, it) },
            )
        }
}
