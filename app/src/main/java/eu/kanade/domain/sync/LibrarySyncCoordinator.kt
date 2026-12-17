package eu.kanade.domain.sync

import android.os.SystemClock
import aniyomi.data.sync.causal.LibrarySyncBindings
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RemoteLibraryMaterialization
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupService
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsResolution
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncException
import eu.kanade.tachiyomi.sync.v3.LatteSyncFailure
import eu.kanade.tachiyomi.sync.v3.LatteSyncTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import logcat.LogPriority
import logcat.asLog
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val IDLE_SYNC_INTERVAL_MS = 30_000L
private const val CONTINUATION_SYNC_INTERVAL_MS = 250L
private const val PENDING_SYNC_INTERVAL_MS = 1_000L
private const val MIN_SYNC_SLEEP_MS = 100L
internal const val SETTINGS_SYNC_INTERVAL_MS = 5 * 60_000L
private const val LONG_POLL_TIMEOUT_SECONDS = 25
private const val MIN_LONG_POLL_SLEEP_MS = 1_000L
private const val LONG_POLL_SUBSET_COALESCE_MS = 2_500L
private const val NON_TRANSIENT_CIRCUIT_BREAKER_THRESHOLD = 3
internal const val HALF_OPEN_CIRCUIT_PROBE_INTERVAL_MS = 20 * 60_000L

internal fun nextStackSleepMillis(
    now: Long,
    active: Boolean,
    nextEligibleAt: Long,
    retry: LibrarySyncRetry,
): Long {
    if (!active) return IDLE_SYNC_INTERVAL_MS
    val dueAt = maxOf(nextEligibleAt, now + retry.remaining(now))
    return (dueAt - now).coerceIn(MIN_SYNC_SLEEP_MS, IDLE_SYNC_INTERVAL_MS)
}

internal fun nextCoordinatorSleepMillis(
    now: Long,
    active: Boolean,
    nextEligibleAt: Map<Stack, Long>,
    retries: Map<Stack, LibrarySyncRetry>,
): Long {
    if (!active) return IDLE_SYNC_INTERVAL_MS
    return Stack.entries.minOf { stack ->
        val dueAt = maxOf(
            nextEligibleAt.getValue(stack),
            now + retries.getValue(stack).remaining(now),
        )
        (dueAt - now).coerceAtLeast(0L)
    }.coerceIn(MIN_SYNC_SLEEP_MS, IDLE_SYNC_INTERVAL_MS)
}

internal class LibrarySyncCoordinator(
    private val scope: CoroutineScope,
    private val preferences: BasePreferences,
    private val bindings: LibrarySyncBindings,
    private val profileManager: LibrarySyncProfileManager,
    private val status: LibrarySyncStatusAggregator,
    private val transportFence: LibrarySyncTransportFence,
    private val isForeground: () -> Boolean,
    private val isOnline: () -> Boolean,
    private val authorizationRevision: () -> Long,
    private val isPrivate: (Stack) -> Boolean = { false },
    private val captureAllowed: () -> Boolean,
    private val captureGeneration: () -> Long,
    private val captureLoaded: CompletableDeferred<Unit>,
    private val captureRepositories: MutableMap<Stack, SyncDeliveryPersistence>,
    private val connection: () -> LibrarySyncConnection?,
    private val cloudBackup: () -> CloudBackupService?,
    private val ownsCloudBackup: (CloudBackupService) -> Boolean,
    private val holdSettingsForRestore: suspend (CloudBackupService) -> Boolean,
    private val createRepository: (Stack, String, SyncScope, PrivacyReceiptVerifier) -> SyncDeliveryPersistence,
    private val onMountCapture: (owner: String) -> Unit,
    private val onParkCapture: () -> Unit,
    private val onBumpCaptureGeneration: () -> Unit,
    private val onRefreshConflictSummary: (Stack) -> Unit,
    private val onReconcile: () -> Unit,
    private val onRemoteMaterialized: (Stack) -> Unit = {},
    private val invalidationToken: suspend (Stack, SyncScope) -> String? = { _, _ -> null },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val transportLock = Any()
    private val signalLock = Any()
    private val settingsUpdates = Mutex()
    private val stackRetries = Stack.entries.associateWith { LibrarySyncRetry() }
    private val longPollRetry = LibrarySyncRetry()
    private val settingsRetry = LibrarySyncRetry()
    private val stackChannels = Stack.entries.associateWith { Channel<Unit>(Channel.CONFLATED) }
    private val settingsChannel = Channel<Unit>(Channel.CONFLATED)
    private val longPollChannel = Channel<Unit>(Channel.CONFLATED)
    private val pendingStacks = LinkedHashSet<Stack>()
    private val stackWaitHints = mutableMapOf<Stack, LibrarySyncWaitHint>()
    private val stackSignaled = Stack.entries.associateWith { false }.toMutableMap()
    private var settingsRequested = true
    private var settingsBackingOff = false
    private var wasOnline = isOnline()
    private data class AutoRestoreBlock(
        val scope: SyncScope,
        val token: String?,
        val appliedRevision: Long,
    )

    private data class NonTransientFailureKey(
        val exceptionClass: String,
        val failureCode: String?,
    )

    private data class NonTransientFailureStreak(
        val key: NonTransientFailureKey,
        val count: Int,
    )

    private enum class OpenCircuitMode(
        val allowsLongPoll: Boolean,
        val allowsHalfOpenProbe: Boolean,
        val clearedOnNetworkChange: Boolean,
    ) {
        TERMINAL(allowsLongPoll = false, allowsHalfOpenProbe = false, clearedOnNetworkChange = false),
        CLIENT_REJECTED(allowsLongPoll = false, allowsHalfOpenProbe = false, clearedOnNetworkChange = true),
        RECOVERABLE(allowsLongPoll = true, allowsHalfOpenProbe = true, clearedOnNetworkChange = true),
    }

    private data class OpenCircuit(
        val mode: OpenCircuitMode,
        val nextProbeAt: Long,
    ) {
        val allowsLongPoll: Boolean get() = mode.allowsLongPoll
        val allowsHalfOpenProbe: Boolean get() = mode.allowsHalfOpenProbe
    }

    private val stackNextEligibleAt = ConcurrentHashMap<Stack, Long>()
    private val stackBusy = ConcurrentHashMap<Stack, Boolean>()
    private val stackNonTransientFailures = ConcurrentHashMap<Stack, NonTransientFailureStreak>()
    private val stackCircuitOpen = ConcurrentHashMap<Stack, OpenCircuit>()
    private val activeLongPollStacks = ConcurrentHashMap.newKeySet<Stack>()
    private val autoRestoreBlocked = ConcurrentHashMap<Stack, AutoRestoreBlock>()
    private val stackSessions = ConcurrentHashMap<Stack, Pair<LibrarySyncStream, SyncDeliveryPersistence>>()
    private val stackPassCompletions = Stack.entries.associateWith { AtomicLong(0L) }
    private val completedBackupPassByStack = ConcurrentHashMap<Stack, Long>()

    @Volatile
    private var nextSettingsSyncAt = 0L
    private val requestedBackupPass = AtomicLong(0L)
    private val completedBackupPass = MutableStateFlow(0L)
    private val transportRevision = MutableStateFlow(0L)
    private val circuitRevision = MutableStateFlow(0L)
    private val networkEpoch = AtomicLong(0L)
    private val restorePublications = AtomicInteger(0)
    private val backgroundBackups = AtomicInteger(0)
    private var worker: Job? = null

    private fun isHalfOpenProbeDue(openCircuit: OpenCircuit, now: Long): Boolean =
        openCircuit.allowsHalfOpenProbe && isForeground() && now >= openCircuit.nextProbeAt

    fun requestSync(stack: Stack? = null, userInitiated: Boolean = false) {
        checkOnlineTransition()
        val now = clock()
        if (userInitiated) {
            if (stack == null) {
                autoRestoreBlocked.clear()
            } else {
                autoRestoreBlocked.remove(stack)
            }
            clearNonTransientCircuit(stack, includeTerminal = true)
            resetClientBackoffs(stack, forceImmediate = true)
        }
        val requestedTargets = stack?.let(::listOf) ?: Stack.entries
        val targets = if (userInitiated) {
            requestedTargets
        } else {
            requestedTargets.filter { target ->
                val openCircuit = stackCircuitOpen[target]
                openCircuit == null || isHalfOpenProbeDue(openCircuit, now)
            }
        }
        if (targets.isEmpty() && stack != null) return
        synchronized(signalLock) {
            targets.forEach { target ->
                pendingStacks.add(target)
                stackSignaled[target] = true
            }
            if (stack == null) {
                settingsRequested = true
            }
        }
        targets.forEach { stackChannels.getValue(it).trySend(Unit) }
        if (stack == null) {
            settingsChannel.trySend(Unit)
        }
        if (targets.isNotEmpty()) {
            longPollChannel.trySend(Unit)
        }
    }

    fun requestDetailSync(stack: Stack) {
        checkOnlineTransition()
        val openCircuit = stackCircuitOpen[stack]
        if (openCircuit != null && !isHalfOpenProbeDue(openCircuit, clock())) return
        if (stack !in activeLongPollStacks) {
            requestSync(stack)
            return
        }
        val repo = stackSessions[stack]?.second ?: captureRepositories[stack]
        if (repo == null) {
            requestSync(stack)
            return
        }
        val selected = transportFence.capture()
        scope.launch(Dispatchers.IO) {
            if (!selected()) return@launch
            val circuit = stackCircuitOpen[stack]
            if (circuit != null && !isHalfOpenProbeDue(circuit, clock())) return@launch
            if (stack !in activeLongPollStacks || hasPendingLocalPublications(repo, selected)) {
                requestSync(stack)
            }
        }
    }

    fun requestSettingsSync() {
        checkOnlineTransition()
        synchronized(signalLock) {
            settingsRequested = true
        }
        settingsChannel.trySend(Unit)
    }

    fun onLifecycleOrNetworkChanged() {
        val recoveredOnline = checkOnlineTransition()
        val now = clock()
        synchronized(signalLock) {
            Stack.entries.forEach { stack ->
                val openCircuit = stackCircuitOpen[stack]
                if (openCircuit == null || isHalfOpenProbeDue(openCircuit, now)) {
                    stackSignaled[stack] = true
                    if (recoveredOnline) {
                        pendingStacks.add(stack)
                    }
                }
            }
        }
        Stack.entries.forEach { stackChannels.getValue(it).trySend(Unit) }
        settingsChannel.trySend(Unit)
        longPollChannel.trySend(Unit)
    }

    fun onNetworkSwitched() {
        networkEpoch.incrementAndGet()
        checkOnlineTransition()
        clearNonTransientCircuit(stack = null, includeTerminal = false)
        resetClientBackoffs(stack = null, forceImmediate = false)
        val targets = Stack.entries.filter { stack -> stackCircuitOpen[stack] == null }
        synchronized(signalLock) {
            targets.forEach { stack ->
                pendingStacks.add(stack)
                stackSignaled[stack] = true
            }
        }
        targets.forEach { stackChannels.getValue(it).trySend(Unit) }
        settingsChannel.trySend(Unit)
        longPollChannel.trySend(Unit)
    }

    private fun checkOnlineTransition(): Boolean {
        val online = isOnline()
        val recovered = synchronized(signalLock) {
            val transitioned = !wasOnline && online
            wasOnline = online
            transitioned
        }
        if (recovered) {
            clearNonTransientCircuit(stack = null, includeTerminal = false)
            resetClientBackoffs(stack = null, forceImmediate = false)
            Stack.entries.forEach { stackChannels.getValue(it).trySend(Unit) }
            settingsChannel.trySend(Unit)
            longPollChannel.trySend(Unit)
        }
        return online
    }

    private fun clearNonTransientCircuit(stack: Stack?, includeTerminal: Boolean = true) {
        val targets = stack?.let(::listOf) ?: Stack.entries
        targets.forEach { target ->
            val current = stackCircuitOpen[target]
            if (!includeTerminal && current != null && !current.mode.clearedOnNetworkChange) {
                return@forEach
            }
            stackNonTransientFailures.remove(target)
            if (stackCircuitOpen.remove(target) != null) {
                stackNextEligibleAt[target] = 0L
            }
        }
    }

    private fun resetClientBackoffs(stack: Stack?, forceImmediate: Boolean) {
        val targets = stack?.let(::listOf) ?: Stack.entries
        val now = clock()
        targets.forEach { target ->
            val retry = stackRetries.getValue(target)
            val hadBackoff = retry.remaining(now) > 0L
            retry.resetClientBackoff()
            if (forceImmediate || hadBackoff) {
                stackNextEligibleAt[target] = 0L
            }
        }
        longPollRetry.resetClientBackoff()
        settingsRetry.resetClientBackoff()
        synchronized(signalLock) {
            if (settingsBackingOff) {
                nextSettingsSyncAt = 0L
            }
        }
    }

    private fun requestAllStacks(includeSettings: Boolean = false) {
        synchronized(signalLock) {
            Stack.entries.forEach { stack ->
                pendingStacks.add(stack)
                stackSignaled[stack] = true
            }
            if (includeSettings) settingsRequested = true
        }
        Stack.entries.forEach { stackChannels.getValue(it).trySend(Unit) }
        if (includeSettings) settingsChannel.trySend(Unit)
        longPollChannel.trySend(Unit)
    }

    fun stopTransport() {
        synchronized(transportLock) {
            transportFence.invalidate()
            worker?.cancel()
            worker = null
            transportRevision.update { it + 1L }
        }
        status.resetTransportProgress()
    }

    fun startTransport(current: LibrarySyncConnection, owner: String) {
        synchronized(transportLock) {
            transportFence.invalidate()
            worker?.cancel()
            transportRevision.update { it + 1L }
            synchronized(signalLock) {
                pendingStacks.clear()
                pendingStacks.addAll(Stack.entries)
                stackWaitHints.clear()
                Stack.entries.forEach { stack ->
                    stackSignaled[stack] = false
                    stackChannels.getValue(stack).tryReceive()
                }
                settingsRequested = true
                settingsBackingOff = false
                wasOnline = isOnline()
                settingsChannel.tryReceive()
                longPollChannel.tryReceive()
            }
            Stack.entries.forEach { stack ->
                stackRetries.getValue(stack).succeeded()
                stackNextEligibleAt[stack] = 0L
                stackBusy[stack] = false
                stackPassCompletions.getValue(stack).set(0L)
                completedBackupPassByStack[stack] = 0L
            }
            stackSessions.clear()
            activeLongPollStacks.clear()
            autoRestoreBlocked.clear()
            stackNonTransientFailures.clear()
            stackCircuitOpen.clear()
            longPollRetry.succeeded()
            settingsRetry.succeeded()
            nextSettingsSyncAt = 0L
            val selected = transportFence.capture()
            val isCurrent = { selected() && current.isCurrent() && selected() }
            worker = scope.launch(Dispatchers.IO) {
                try {
                    runTransport(current, owner, selected, isCurrent)
                } finally {
                    transportRevision.update { it + 1L }
                }
            }
        }
    }

    private sealed interface WakeupOutcome {
        data object Signal : WakeupOutcome
        data object Timer : WakeupOutcome
        data class LongPollChanged(val hints: Map<Stack, LibrarySyncWaitHint>) : WakeupOutcome
        data class LongPollTimedOut(val hints: Map<Stack, LibrarySyncWaitHint>) : WakeupOutcome
    }

    private data class WaitCursorPlan(
        val cursors: List<LibrarySyncWaitCursor>,
        val eligibleStacks: Set<Stack>,
        val eligibleCompletions: Map<Stack, Long>,
        val totalNonPrivateStacks: Int,
        val minSleepMs: Long,
    )

    private fun drainStackSignal(stack: Stack): Pair<Boolean, LibrarySyncWaitHint?> = synchronized(signalLock) {
        val requested = pendingStacks.remove(stack)
        val hint = stackWaitHints.remove(stack)
        stackSignaled[stack] = false
        stackChannels.getValue(stack).tryReceive()
        requested to hint
    }

    private fun clearStackWakeOnly(stack: Stack) {
        synchronized(signalLock) {
            stackSignaled[stack] = false
            stackChannels.getValue(stack).tryReceive()
        }
    }

    private fun hasPendingStackWake(stack: Stack): Boolean = synchronized(signalLock) {
        stackSignaled[stack] == true || stack in pendingStacks || stack in stackWaitHints
    }

    private fun dispatchLongPollHint(stack: Stack, hint: LibrarySyncWaitHint) {
        clearNonTransientCircuit(stack)
        stackRetries.getValue(stack).resetClientBackoff()
        synchronized(signalLock) {
            stackWaitHints[stack] = hint
            pendingStacks.add(stack)
            stackSignaled[stack] = true
        }
        stackChannels.getValue(stack).trySend(Unit)
    }

    private fun markStackBackupPass(stack: Stack, pass: Long) {
        completedBackupPassByStack.merge(stack, pass, ::maxOf)
        val completed = Stack.entries.minOf { completedBackupPassByStack[it] ?: 0L }
        completedBackupPass.value = completed
    }

    private suspend fun runTransport(
        current: LibrarySyncConnection,
        owner: String,
        selected: () -> Boolean,
        isCurrent: () -> Boolean,
    ) {
        val reconciled = AtomicBoolean(false)
        fun finishIfStale() {
            if (selected() && reconciled.compareAndSet(false, true)) {
                stopTransport()
                onReconcile()
            }
        }
        coroutineScope {
            Stack.entries.forEach { stack ->
                launch {
                    runStackLoop(stack, current, owner, isCurrent)
                    finishIfStale()
                }
            }
            launch {
                runSettingsLoop(isCurrent)
                finishIfStale()
            }
            if (current.supportsLongPollWait) {
                launch {
                    runLongPollLoop(current, isCurrent)
                    finishIfStale()
                }
            }
        }
        finishIfStale()
    }

    private suspend fun runStackLoop(
        stack: Stack,
        current: LibrarySyncConnection,
        owner: String,
        isCurrent: () -> Boolean,
    ) {
        val retry = stackRetries.getValue(stack)
        var repository: SyncDeliveryPersistence? = null
        var stream: LibrarySyncStream? = null
        while (isCurrent()) {
            val online = checkOnlineTransition()
            val active = online && hasActiveWorkWindow()
            if (active) {
                val now = clock()
                val openCircuit = stackCircuitOpen[stack]
                val halfOpenDue = openCircuit != null && isHalfOpenProbeDue(openCircuit, now)
                if (openCircuit != null && !halfOpenDue) {
                    drainStackSignal(stack)
                } else {
                    if (halfOpenDue) {
                        val nextProbeAt = now + HALF_OPEN_CIRCUIT_PROBE_INTERVAL_MS
                        stackCircuitOpen[stack] = openCircuit.copy(nextProbeAt = nextProbeAt)
                        stackNextEligibleAt[stack] = nextProbeAt
                        retry.resetClientBackoff()
                    }
                    val retryWait = retry.remaining(now)
                    if (retryWait > 0L) {
                        clearStackWakeOnly(stack)
                    } else {
                        val backupPass = requestedBackupPass.get()
                        val (requested, waitHint) = drainStackSignal(stack)
                        val dueAt = stackNextEligibleAt[stack] ?: 0L
                        val shouldRun = halfOpenDue || requested || waitHint != null || now >= dueAt
                        if (shouldRun) {
                            val restoringEmptyLibraries = profileManager.profile?.restoringEmptyLibraries == true
                            stackBusy[stack] = true
                            longPollChannel.trySend(Unit)
                            val nextAt = try {
                                syncStack(
                                    stack = stack,
                                    current = current,
                                    owner = owner,
                                    restoringEmptyLibraries = restoringEmptyLibraries,
                                    currentRepository = repository,
                                    currentStream = stream,
                                    retry = retry,
                                    waitHint = waitHint,
                                    isCurrent = isCurrent,
                                    onSessionReady = { readyStream, readyRepository ->
                                        stream = readyStream
                                        repository = readyRepository
                                        stackSessions[stack] = readyStream to readyRepository
                                    },
                                )
                            } finally {
                                stackPassCompletions.getValue(stack).incrementAndGet()
                                stackBusy[stack] = false
                            }
                            stackNextEligibleAt[stack] = nextAt
                            markStackBackupPass(stack, backupPass)
                            if (isCurrent() &&
                                status.state.value.stacks.values.all { it == LibrarySyncStatus.CURRENT }
                            ) {
                                finishInitialLibraryRecovery(restoringEmptyLibraries, isCurrent)
                                status.updateLastSyncAt(System.currentTimeMillis())
                            }
                            settingsChannel.trySend(Unit)
                            longPollChannel.trySend(Unit)
                        }
                    }
                }
            } else {
                clearStackWakeOnly(stack)
                val activeRepo = repository ?: captureRepositories[stack]
                if (activeRepo != null &&
                    !isPrivate(stack) &&
                    status.state.value.stacks[stack] == LibrarySyncStatus.CURRENT &&
                    hasPendingLocalPublications(activeRepo, isCurrent)
                ) {
                    status.markPendingLocalChanges(stack, online)
                } else {
                    status.updateUnavailable(online)
                }
            }
            waitForStackWakeup(stack, retry)
        }
    }

    private suspend fun waitForStackWakeup(
        stack: Stack,
        retry: LibrarySyncRetry,
    ) {
        val now = clock()
        val active = isOnline() && hasActiveWorkWindow()
        val openCircuit = stackCircuitOpen[stack]
        val halfOpenDue = openCircuit != null && isHalfOpenProbeDue(openCircuit, now)
        if (active &&
            (openCircuit == null || halfOpenDue) &&
            (halfOpenDue || retry.remaining(now) == 0L) &&
            (halfOpenDue || hasPendingStackWake(stack))
        ) {
            return
        }
        val nextEligibleAt = if (openCircuit != null) {
            if (openCircuit.allowsHalfOpenProbe && isForeground()) openCircuit.nextProbeAt else Long.MAX_VALUE
        } else {
            stackNextEligibleAt[stack] ?: 0L
        }
        val sleepMs = nextStackSleepMillis(
            now = now,
            active = active,
            nextEligibleAt = nextEligibleAt,
            retry = retry,
        )
        withTimeoutOrNull(sleepMs) { stackChannels.getValue(stack).receive() }
    }

    private suspend fun runSettingsLoop(isCurrent: () -> Boolean) {
        while (isCurrent()) {
            val online = checkOnlineTransition()
            val service = cloudBackup()
            val canRun = online && isForeground() && settingsSyncAllowed() && service != null
            if (canRun) {
                settingsChannel.tryReceive()
                maybeRunSettingsSync(isCurrent)
            }
            val now = clock()
            val retryWait = settingsRetry.remaining(now)
            val sleepMs = if (canRun) {
                val dueAt = maxOf(nextSettingsSyncAt, now + retryWait)
                (dueAt - now).coerceIn(MIN_SYNC_SLEEP_MS, IDLE_SYNC_INTERVAL_MS)
            } else {
                IDLE_SYNC_INTERVAL_MS
            }
            withTimeoutOrNull(sleepMs) { settingsChannel.receive() }
        }
    }

    private suspend fun runLongPollLoop(
        current: LibrarySyncConnection,
        isCurrent: () -> Boolean,
    ) {
        while (isCurrent()) {
            val online = checkOnlineTransition()
            val active = online && hasActiveWorkWindow()
            val now = clock()
            val pollRetryWait = longPollRetry.remaining(now)
            if (!active || !isForeground() || pollRetryWait > 0L) {
                val sleepMs = if (active && isForeground() && pollRetryWait > 0L) {
                    pollRetryWait.coerceIn(MIN_SYNC_SLEEP_MS, IDLE_SYNC_INTERVAL_MS)
                } else {
                    IDLE_SYNC_INTERVAL_MS
                }
                withTimeoutOrNull(sleepMs) { longPollChannel.receive() }
                continue
            }
            var completionsAtStart = Stack.entries.associateWith { stackPassCompletions.getValue(it).get() }
            var plan = buildIdleWaitCursors(now, isCurrent)
            if (plan.cursors.isNotEmpty() &&
                plan.eligibleStacks.size < plan.totalNonPrivateStacks &&
                hasBusyOrPendingSibling(plan.eligibleStacks, now)
            ) {
                while (longPollChannel.tryReceive().isSuccess) {
                    // Drain stale conflated signals emitted when the sibling started syncing.
                }
                withTimeoutOrNull(LONG_POLL_SUBSET_COALESCE_MS) {
                    while (isCurrent() && isOnline() && isForeground() && hasActiveWorkWindow()) {
                        if (!hasBusyOrPendingSibling(plan.eligibleStacks, clock())) break
                        longPollChannel.receive()
                    }
                }
                if (!isCurrent() || !isOnline() || !isForeground() || !hasActiveWorkWindow()) continue
                completionsAtStart = Stack.entries.associateWith { stackPassCompletions.getValue(it).get() }
                plan = buildIdleWaitCursors(clock(), isCurrent)
            }
            if (plan.cursors.isEmpty() || plan.minSleepMs < MIN_LONG_POLL_SLEEP_MS) {
                val sleepMs = if (plan.cursors.isEmpty()) {
                    IDLE_SYNC_INTERVAL_MS
                } else {
                    plan.minSleepMs.coerceIn(MIN_SYNC_SLEEP_MS, IDLE_SYNC_INTERVAL_MS)
                }
                withTimeoutOrNull(sleepMs) { longPollChannel.receive() }
                continue
            }
            val timeoutSeconds = (plan.minSleepMs / 1_000L).toInt().coerceIn(1, LONG_POLL_TIMEOUT_SECONDS)
            val activeStacks = plan.eligibleStacks
            val activeCompletions = plan.eligibleCompletions
            val waitNetworkEpoch = networkEpoch.get()
            val outcome = runCancellableLongPoll(
                current = current,
                cursors = plan.cursors,
                timeoutSeconds = timeoutSeconds,
                isCurrent = isCurrent,
                isNetworkSwitched = { networkEpoch.get() != waitNetworkEpoch },
                shouldCancel = {
                    val checkNow = clock()
                    !isCurrent() ||
                        !isOnline() ||
                        !isForeground() ||
                        !hasActiveWorkWindow() ||
                        networkEpoch.get() != waitNetworkEpoch ||
                        activeStacks.any { stack ->
                            !isStackLongPollEligibleSync(stack, checkNow) ||
                                stackPassCompletions.getValue(stack).get() != activeCompletions.getValue(stack)
                        } ||
                        Stack.entries.any { stack ->
                            stack !in activeStacks &&
                                stackPassCompletions.getValue(stack).get() != completionsAtStart.getValue(stack) &&
                                isStackLongPollEligibleSync(stack, checkNow)
                        }
                },
            )
            when (outcome) {
                is WakeupOutcome.LongPollChanged -> {
                    val after = clock()
                    outcome.hints.forEach { (stack, hint) ->
                        if (hint.changed) {
                            dispatchLongPollHint(stack, hint)
                        } else if (stackCircuitOpen[stack] == null) {
                            stackNextEligibleAt[stack] = after + IDLE_SYNC_INTERVAL_MS
                        }
                    }
                }
                is WakeupOutcome.LongPollTimedOut -> {
                    val after = clock()
                    outcome.hints.forEach { (stack, hint) ->
                        if (!hint.changed && stackCircuitOpen[stack] == null) {
                            stackNextEligibleAt[stack] = after + IDLE_SYNC_INTERVAL_MS
                        }
                    }
                    settingsChannel.trySend(Unit)
                    if (isCurrent() &&
                        status.state.value.stacks.values.all { it == LibrarySyncStatus.CURRENT }
                    ) {
                        status.updateLastSyncAt(System.currentTimeMillis())
                    }
                }
                WakeupOutcome.Signal, WakeupOutcome.Timer, null -> Unit
            }
        }
    }

    private fun hasBusyOrPendingSibling(eligibleStacks: Set<Stack>, now: Long): Boolean = Stack.entries.any { stack ->
        if (stack in eligibleStacks || isPrivate(stack) || stackCircuitOpen[stack] != null) return@any false
        stackBusy[stack] == true ||
            (stackRetries.getValue(stack).remaining(now) == 0L && hasPendingStackWake(stack))
    }

    private suspend fun hasPendingLocalPublications(
        repository: SyncDeliveryPersistence,
        isCurrent: () -> Boolean,
    ): Boolean = try {
        repository.nextPublication(isCurrent) != null ||
            repository.prepareDeliveryPrivacy(isCurrent).isNotEmpty() ||
            hasPendingMigrationPublications(repository, isCurrent)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        false
    }

    private suspend fun hasPendingMigrationPublications(
        repository: SyncDeliveryPersistence,
        isCurrent: () -> Boolean,
    ): Boolean {
        val migrations = repository as? MigrationTransferPersistence ?: return false
        return migrations.pendingMigrationRetirements(1, isCurrent).isNotEmpty() ||
            migrations.pendingMigrationTransfers(1, isCurrent).isNotEmpty()
    }

    private fun isAwaitingReview(stack: Stack): Boolean {
        val current = status.state.value
        return current.stacks[stack] in setOf(LibrarySyncStatus.INCORPORATE, LibrarySyncStatus.REVIEW_PENDING) &&
            current.progress[stack]?.health == LibrarySyncHealth.REVIEW_REQUIRED
    }

    private fun isStackLongPollEligibleSync(stack: Stack, now: Long): Boolean {
        if (isPrivate(stack)) return false
        if (stackBusy[stack] == true) return false
        if (hasPendingStackWake(stack)) return false
        if (status.reviews.getValue(stack).active) return false
        val openCircuit = stackCircuitOpen[stack]
        if (openCircuit != null) {
            if (!openCircuit.allowsLongPoll) return false
            if (isHalfOpenProbeDue(openCircuit, now)) return false
            return stackSessions.containsKey(stack)
        }
        if (status.state.value.stacks[stack] != LibrarySyncStatus.CURRENT) return false
        if (stackRetries.getValue(stack).remaining(now) > 0L) return false
        val nextAt = stackNextEligibleAt[stack] ?: 0L
        if (nextAt <= now) return false
        return stackSessions.containsKey(stack)
    }

    private suspend fun buildIdleWaitCursors(
        now: Long,
        isCurrent: () -> Boolean,
    ): WaitCursorPlan {
        val cursors = mutableListOf<LibrarySyncWaitCursor>()
        val eligibleStacks = linkedSetOf<Stack>()
        val eligibleCompletions = mutableMapOf<Stack, Long>()
        var totalNonPrivate = 0
        var minSleepMs = IDLE_SYNC_INTERVAL_MS
        for (stack in Stack.entries) {
            if (isPrivate(stack)) continue
            totalNonPrivate++
            if (!isStackLongPollEligibleSync(stack, now)) continue
            val completion = stackPassCompletions.getValue(stack).get()
            val (stream, repository) = stackSessions[stack] ?: continue
            val revision = repository.deliveryRevision(isCurrent) ?: continue
            val openCircuit = stackCircuitOpen[stack]
            val circuitLongPoll = openCircuit?.allowsLongPoll == true
            if (!circuitLongPoll) {
                if (repository.nextPublication(isCurrent) != null) continue
                if (repository.prepareDeliveryPrivacy(isCurrent).isNotEmpty()) continue
                if (hasPendingMigrationPublications(repository, isCurrent)) continue
            }
            val cursor = stream.waitCursor(revision) ?: continue
            val remainingMs = if (circuitLongPoll) {
                (openCircuit.nextProbeAt - now).coerceIn(0L, IDLE_SYNC_INTERVAL_MS)
            } else {
                ((stackNextEligibleAt[stack] ?: 0L) - now).coerceAtLeast(0L)
            }
            minSleepMs = minOf(minSleepMs, remainingMs)
            cursors += cursor
            eligibleStacks += stack
            eligibleCompletions[stack] = completion
        }
        return WaitCursorPlan(
            cursors = cursors,
            eligibleStacks = eligibleStacks,
            eligibleCompletions = eligibleCompletions,
            totalNonPrivateStacks = totalNonPrivate,
            minSleepMs = minSleepMs,
        )
    }

    private suspend fun runCancellableLongPoll(
        current: LibrarySyncConnection,
        cursors: List<LibrarySyncWaitCursor>,
        timeoutSeconds: Int,
        isCurrent: () -> Boolean,
        isNetworkSwitched: () -> Boolean,
        shouldCancel: () -> Boolean,
    ): WakeupOutcome? = supervisorScope {
        // Re-check before opening /v3/wait so a sibling finishing during buildIdleWaitCursors does not cause a 499.
        if (shouldCancel()) return@supervisorScope WakeupOutcome.Signal
        val polledStacks = cursors.mapTo(linkedSetOf()) { it.stack }
        activeLongPollStacks.addAll(polledStacks)
        val recordedFailure = AtomicReference<Exception?>(null)
        val waitDeferred = async {
            try {
                Result.success(current.waitForChanges(cursors, timeoutSeconds, isCurrent))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                recordedFailure.set(error)
                Result.failure(error)
            }
        }
        val signalJob = launch {
            while (isActive) {
                if (shouldCancel()) {
                    waitDeferred.cancel()
                    break
                }
                longPollChannel.receive()
            }
        }
        try {
            val result = waitDeferred.await().getOrThrow()
            longPollRetry.succeeded()
            if (result.timedOut || result.stacks.values.none { it.changed }) {
                WakeupOutcome.LongPollTimedOut(result.stacks)
            } else {
                WakeupOutcome.LongPollChanged(result.stacks)
            }
        } catch (cancelled: CancellationException) {
            if (!coroutineContext.isActive || !isCurrent()) throw cancelled
            val failure = recordedFailure.get()
            if (failure != null && (failure is LatteSyncFailure || !isNetworkSwitched())) {
                longPollRetry.failed(clock(), (failure as? LatteSyncFailure)?.retryAfterSeconds)
                return@supervisorScope null
            }
            WakeupOutcome.Signal
        } catch (error: Exception) {
            if (!isCurrent()) return@supervisorScope WakeupOutcome.Timer
            if (error !is LatteSyncFailure && isNetworkSwitched()) return@supervisorScope WakeupOutcome.Signal
            longPollRetry.failed(clock(), (error as? LatteSyncFailure)?.retryAfterSeconds)
            if (!isOnline()) {
                logcat.logcat("LibrarySync", LogPriority.DEBUG) {
                    "Long-poll wait interrupted while offline (${error.javaClass.simpleName}); falling back to polling"
                }
            } else {
                logcat.logcat("LibrarySync", LogPriority.WARN) {
                    "Long-poll wait failed; falling back to polling\n${error.asLog()}"
                }
            }
            null
        } finally {
            activeLongPollStacks.removeAll(polledStacks)
            signalJob.cancel()
            waitDeferred.cancel()
        }
    }

    private fun hasActiveWorkWindow(): Boolean =
        isForeground() || restorePublications.get() > 0 || backgroundBackups.get() > 0

    private suspend fun maybeRunSettingsSync(isCurrent: () -> Boolean) {
        val service = cloudBackup() ?: return
        if (!isForeground() || !settingsSyncAllowed() || holdSettingsForRestore(service)) return
        val due = synchronized(signalLock) { settingsRequested } || clock() >= nextSettingsSyncAt
        if (!due) return
        updateSettingsSync(service, isCurrent)
    }

    private suspend fun finishInitialLibraryRecovery(
        restoringEmptyLibraries: Boolean,
        isCurrent: () -> Boolean,
    ) {
        if (!restoringEmptyLibraries) return
        try {
            profileManager.profileWrites.withLock {
                val currentProfile = profileManager.profile
                if (isCurrent() && currentProfile?.restoringEmptyLibraries == true) {
                    profileManager.saveProfile(currentProfile.copy(restoringEmptyLibraries = false))
                    settingsChannel.trySend(Unit)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logcat(LogPriority.WARN, error) { "Could not finish initial library recovery" }
        }
    }

    private data class BindingAssessment(
        val shouldStop: Boolean,
        val epochChanged: Boolean = false,
        val incorporated: Boolean = false,
    )

    private data class BindingLockSnapshot(
        val saved: SyncScope?,
        val bindingChanged: Boolean,
        val sameCollection: Boolean,
        val dormant: Boolean,
    )

    private suspend fun syncStack(
        stack: Stack,
        current: LibrarySyncConnection,
        owner: String,
        restoringEmptyLibraries: Boolean,
        currentRepository: SyncDeliveryPersistence?,
        currentStream: LibrarySyncStream?,
        retry: LibrarySyncRetry,
        waitHint: LibrarySyncWaitHint?,
        isCurrent: () -> Boolean,
        onSessionReady: (LibrarySyncStream, SyncDeliveryPersistence) -> Unit,
    ): Long {
        val review = status.reviews.getValue(stack)
        if (review.active) return clock() + IDLE_SYNC_INTERVAL_MS
        val privacyGeneration = ContentPrivacyBoundary.generation
        val eligible = {
            isCurrent() &&
                privacyGeneration == ContentPrivacyBoundary.generation &&
                !isPrivate(stack) &&
                status.reviews.getValue(stack) == review
        }
        if (!eligible()) {
            status.updateReview(stack, null)
            return clock() + CONTINUATION_SYNC_INTERVAL_MS
        }
        var phase = "open"
        return try {
            val (stream, repository) = openStackSession(stack, current, currentRepository, currentStream, eligible)
            val assessment = assessStackBinding(stack, stream, repository, owner, eligible)
            if (assessment.shouldStop) return clock() + IDLE_SYNC_INTERVAL_MS
            stackSessions.putIfAbsent(stack, stream to repository)
            phase = "delivery"
            val pass = runStackDelivery(stack, stream, repository, assessment.incorporated, waitHint, eligible)
                ?: return clock() + IDLE_SYNC_INTERVAL_MS
            status.updateReview(stack, null)
            if (!pass.caughtUp) {
                retry.succeeded()
                clearNonTransientCircuit(stack)
                status.update(stack, LibrarySyncStatus.WAITING)
                return clock() + CONTINUATION_SYNC_INTERVAL_MS
            }
            // A read-only pass can supply commit evidence missing from the parked writer's outbox.
            if (repository.priorDeliveryReview(eligible).blocksPublication) {
                retry.succeeded()
                clearNonTransientCircuit(stack)
                showPendingReview(stack, repository, eligible)
                return clock() + IDLE_SYNC_INTERVAL_MS
            }
            phase = "incorporation"
            val (incorporated, materialized) = incorporateAndMaterialize(
                stack = stack,
                repository = repository,
                pass = pass,
                initialIncorporated = assessment.incorporated,
                restoringEmptyLibraries = restoringEmptyLibraries,
                epochChanged = assessment.epochChanged,
                eligible = eligible,
            )
            onSessionReady(stream, repository)
            phase = "mount"
            mountOrRefreshStackCapture(stack, current, stream, owner, eligible)
            if (materialized != null && materialized.editionsCreated > 0 && materialized.complete) {
                onRemoteMaterialized(stack)
            }
            publishStackOutcome(stack, incorporated, materialized, retry)
        } catch (error: CancellationException) {
            throw error
        } catch (pending: LibrarySyncPending) {
            handleStackPending(stack, pending, isCurrent)
        } catch (_: LibrarySyncManualServerReviewRequired) {
            if (isCurrent()) {
                status.updateReview(stack, null)
                status.update(stack, LibrarySyncStatus.REVIEW_PENDING)
            }
            clock() + IDLE_SYNC_INTERVAL_MS
        } catch (error: Exception) {
            handleStackError(stack, phase, error, review, retry, privacyGeneration, isCurrent)
        }
    }

    private suspend fun openStackSession(
        stack: Stack,
        current: LibrarySyncConnection,
        currentRepository: SyncDeliveryPersistence?,
        currentStream: LibrarySyncStream?,
        eligible: () -> Boolean,
    ): Pair<LibrarySyncStream, SyncDeliveryPersistence> {
        if (!isAwaitingReview(stack)) {
            status.reportProgress(
                stack,
                LibrarySyncProgressUpdate(
                    if (currentStream != null) LibrarySyncPhase.CHECKING else LibrarySyncPhase.CONNECTING,
                ),
                eligible,
            )
        }
        val stream = currentStream ?: current.open(stack, eligible)
        check(eligible() && stream.scope.collectionId == current.collectionId)
        val repository = currentRepository ?: createRepository(
            stack,
            current.accountId,
            stream.scope,
            current.receiptVerifier,
        )
        return stream to repository
    }

    private suspend fun assessStackBinding(
        stack: Stack,
        stream: LibrarySyncStream,
        repository: SyncDeliveryPersistence,
        owner: String,
        eligible: () -> Boolean,
    ): BindingAssessment {
        val snapshot = profileManager.profileWrites.withLock {
            val saved = profileManager.profile?.stacks?.get(stack)
            val bindingChanged = saved != null && saved != stream.scope
            val sameCollection = saved?.collectionId == stream.scope.collectionId
            if (bindingChanged && sameCollection && captureRepositories.remove(stack) != null) {
                if (captureRepositories.isEmpty()) {
                    onParkCapture()
                    status.markCapturingOffline(false)
                } else {
                    onBumpCaptureGeneration()
                    onMountCapture(owner)
                }
            }
            BindingLockSnapshot(saved, bindingChanged, sameCollection, stack !in captureRepositories)
        }
        val saved = snapshot.saved
        val bindingChanged = snapshot.bindingChanged
        val sameCollection = snapshot.sameCollection
        val dormant = snapshot.dormant
        val canReviewPreviousBinding = sameCollection && dormant
        val sameProjection = saved?.hasSameLibraryProjection(stream.scope) == true
        val writerRenewal = canReviewPreviousBinding && sameProjection
        val newEpoch = saved?.dataEpoch != stream.scope.dataEpoch
        val epochChanged = canReviewPreviousBinding && newEpoch
        if (bindingChanged && !writerRenewal && !epochChanged) {
            status.updateReview(stack, null)
            status.update(stack, LibrarySyncStatus.REVIEW_PENDING)
            return BindingAssessment(shouldStop = true)
        }
        if (!epochChanged) check(!bindings.hasForeignProjection(stack, stream.scope))
        val previous = repository.priorDeliveryReview(eligible)
        if (!epochChanged && previous.hasProtectedPending) {
            showPendingReview(stack, repository, eligible)
            return BindingAssessment(shouldStop = true)
        }
        check(eligible())
        val incorporated = !epochChanged &&
            !previous.blocksPublication &&
            bindings.hasApprovedIncorporation(stack, stream.scope)
        return BindingAssessment(shouldStop = false, epochChanged = epochChanged, incorporated = incorporated)
    }

    private suspend fun runStackDelivery(
        stack: Stack,
        stream: LibrarySyncStream,
        repository: SyncDeliveryPersistence,
        incorporated: Boolean,
        waitHint: LibrarySyncWaitHint?,
        eligible: () -> Boolean,
    ): LibrarySyncPass? {
        return try {
            stream.sync(repository, incorporated, eligible, waitHint) { update ->
                val technicalCheck = update.phase in setOf(
                    LibrarySyncPhase.CONNECTING,
                    LibrarySyncPhase.CHECKING,
                ) &&
                    update.processed == null &&
                    update.total == null
                if (!technicalCheck || !isAwaitingReview(stack)) {
                    status.reportProgress(stack, update, eligible)
                }
            }.also { check(eligible()) }
        } catch (epochReview: LibrarySyncEpochReviewRequired) {
            check(eligible())
            status.updateReview(
                stack,
                LibrarySyncStatusAggregator.DeliveryReview(
                    LibrarySyncReview.Epoch(epochReview.preview),
                    repository,
                    eligible,
                ),
            )
            status.update(stack, LibrarySyncStatus.REVIEW_PENDING)
            null
        }
    }

    private suspend fun incorporateAndMaterialize(
        stack: Stack,
        repository: SyncDeliveryPersistence,
        pass: LibrarySyncPass,
        initialIncorporated: Boolean,
        restoringEmptyLibraries: Boolean,
        epochChanged: Boolean,
        eligible: () -> Boolean,
    ): Pair<Boolean, RemoteLibraryMaterialization?> {
        var incorporated = initialIncorporated
        if (incorporated || epochChanged) {
            autoRestoreBlocked.remove(stack)
        } else if (restoringEmptyLibraries) {
            val currentToken = invalidationToken(stack, repository.scope)
            val blocked = autoRestoreBlocked[stack]
            val stillBlocked = blocked != null &&
                blocked.scope == repository.scope &&
                if (currentToken != null || blocked.token != null) {
                    blocked.token == currentToken
                } else {
                    blocked.appliedRevision == pass.appliedRevision
                }
            if (!stillBlocked) {
                incorporated = restoreEmptyLibrary(repository, eligible)
                if (incorporated) {
                    autoRestoreBlocked.remove(stack)
                } else {
                    val tokenAfter = invalidationToken(stack, repository.scope) ?: currentToken
                    autoRestoreBlocked[stack] = AutoRestoreBlock(
                        scope = repository.scope,
                        token = tokenAfter,
                        appliedRevision = pass.appliedRevision,
                    )
                }
            }
        }
        if (incorporated && !epochChanged) {
            status.reportProgress(
                stack,
                LibrarySyncProgressUpdate(LibrarySyncPhase.PREPARING),
                eligible,
            )
        }
        val materialized = materializeReceivedLibrary(
            repository,
            pass,
            incorporated,
            epochChanged,
            eligible,
        ) { applied ->
            status.reportProgress(
                stack,
                LibrarySyncProgressUpdate(
                    LibrarySyncPhase.APPLYING,
                    applied.toLong(),
                    unit = LibrarySyncProgressUnit.TITLES,
                    advanced = true,
                ),
                eligible,
            )
        }
        return incorporated to materialized
    }

    private suspend fun mountOrRefreshStackCapture(
        stack: Stack,
        current: LibrarySyncConnection,
        stream: LibrarySyncStream,
        owner: String,
        eligible: () -> Boolean,
    ) {
        val mounted = profileManager.profileWrites.withLock {
            if (stack !in captureRepositories) {
                check(eligible() && captureAllowed())
                val pinned = checkNotNull(profileManager.profile)
                check(pinned.owner == owner && pinned.enabled)
                profileManager.saveProfile(
                    pinned.copy(
                        accountId = current.accountId,
                        stacks = pinned.stacks + (stack to stream.scope),
                    ),
                )
                check(eligible() && captureAllowed())
                captureRepositories[stack] = createRepository(
                    stack,
                    current.accountId,
                    stream.scope,
                    PrivacyReceiptVerifier.Reject,
                )
                onMountCapture(owner)
                true
            } else {
                false
            }
        }
        if (!mounted) {
            onRefreshConflictSummary(stack)
        }
    }

    private fun publishStackOutcome(
        stack: Stack,
        incorporated: Boolean,
        materialized: RemoteLibraryMaterialization?,
        retry: LibrarySyncRetry,
    ): Long {
        val nextStatus = when {
            materialized?.requiresReview == true -> LibrarySyncStatus.INCORPORATE
            materialized?.complete == false -> LibrarySyncStatus.WAITING
            incorporated -> LibrarySyncStatus.CURRENT
            else -> LibrarySyncStatus.INCORPORATE
        }
        status.update(stack, nextStatus)
        val stalledMaterialization = materialized != null && !materialized.complete && materialized.applied == 0
        if (stalledMaterialization) {
            val now = clock()
            val delay = retry.failed(now)
            return now + delay
        }
        retry.succeeded()
        clearNonTransientCircuit(stack)
        return when (nextStatus) {
            LibrarySyncStatus.WAITING -> clock() + CONTINUATION_SYNC_INTERVAL_MS
            LibrarySyncStatus.INCORPORATE -> Long.MAX_VALUE
            else -> clock() + IDLE_SYNC_INTERVAL_MS
        }
    }

    private fun handleStackPending(
        stack: Stack,
        pending: LibrarySyncPending,
        isCurrent: () -> Boolean,
    ): Long {
        if (isCurrent()) {
            status.update(stack, LibrarySyncStatus.WAITING)
            status.updatePendingProgress(stack, pending)
        }
        val waitMs = pending.retryAt
            ?.let { (it - System.currentTimeMillis()).coerceAtLeast(PENDING_SYNC_INTERVAL_MS) }
            ?: PENDING_SYNC_INTERVAL_MS
        return clock() + waitMs
    }

    private fun handleStackError(
        stack: Stack,
        phase: String,
        error: Exception,
        review: LibrarySyncStatusAggregator.Review,
        retry: LibrarySyncRetry,
        privacyGeneration: Long,
        isCurrent: () -> Boolean,
    ): Long {
        if (status.reviews.getValue(stack) != review) return clock() + IDLE_SYNC_INTERVAL_MS
        status.logStackFailure(stack, phase, error)
        val now = clock()
        if (!isCurrent()) return now + IDLE_SYNC_INTERVAL_MS
        status.updateReview(stack, null)
        if (isPrivate(stack) || privacyGeneration != ContentPrivacyBoundary.generation) {
            if (status.state.value.stacks[stack] != LibrarySyncStatus.CURRENT) {
                status.update(stack, LibrarySyncStatus.WAITING)
            }
            return now + CONTINUATION_SYNC_INTERVAL_MS
        }
        val retryAfter = (error as? LatteSyncFailure)?.retryAfterSeconds
        val delay = retry.failed(now, retryAfter)
        if (error.isTransientSyncFailure()) {
            stackNonTransientFailures.remove(stack)
            stackCircuitOpen.remove(stack)
            status.update(stack, LibrarySyncStatus.WAITING)
            status.updateTransientFailureProgress(stack, System.currentTimeMillis() + delay)
            return now + delay
        }
        status.update(stack, LibrarySyncStatus.FAILED)
        if (error.isContextExpiryRace()) {
            return now + delay
        }
        val key = NonTransientFailureKey(
            exceptionClass = error.javaClass.name,
            failureCode = (error as? LatteSyncFailure)?.code,
        )
        if (error.isImmediateTerminalSyncFailure()) {
            stackNonTransientFailures[stack] = NonTransientFailureStreak(key, NON_TRANSIENT_CIRCUIT_BREAKER_THRESHOLD)
            stackSessions.remove(stack)
            stackCircuitOpen[stack] = OpenCircuit(OpenCircuitMode.TERMINAL, Long.MAX_VALUE)
            circuitRevision.update { it + 1L }
            return Long.MAX_VALUE
        }
        val previous = stackNonTransientFailures[stack]
        val count = if (previous?.key == key) previous.count + 1 else 1
        stackNonTransientFailures[stack] = NonTransientFailureStreak(key, count)
        if (count >= NON_TRANSIENT_CIRCUIT_BREAKER_THRESHOLD) {
            val mode = error.openCircuitMode()
            val nextProbeAt = if (mode.allowsHalfOpenProbe) {
                now + HALF_OPEN_CIRCUIT_PROBE_INTERVAL_MS
            } else {
                Long.MAX_VALUE
            }
            stackCircuitOpen[stack] = OpenCircuit(mode, nextProbeAt)
            circuitRevision.update { it + 1L }
            return nextProbeAt
        }
        stackCircuitOpen.remove(stack)
        return now + delay
    }

    private fun Exception.isImmediateTerminalSyncFailure(): Boolean {
        if (this !is LatteSyncFailure) return false
        return code in LatteSyncTransport.REVOKED_SESSION_CODES ||
            code in LatteSyncTransport.TERMINAL_ERROR_CODES ||
            httpStatus in setOf(401, 403, 410)
    }

    private fun Exception.openCircuitMode(): OpenCircuitMode = when {
        isImmediateTerminalSyncFailure() -> OpenCircuitMode.TERMINAL
        this is LatteSyncFailure && httpStatus == 400 -> OpenCircuitMode.CLIENT_REJECTED
        else -> OpenCircuitMode.RECOVERABLE
    }

    private fun Exception.isContextExpiryRace(): Boolean {
        if (this !is IllegalStateException) return false
        val detail = message ?: return false
        return detail.contains("context expired", ignoreCase = true) ||
            detail.contains("owner changed", ignoreCase = true)
    }

    fun confirmDeliveryReview(stack: Stack, requested: LibrarySyncReview) {
        val decision = status.deliveryReview(stack)?.takeIf { it.review == requested } ?: return
        if (!decision.isCurrent()) return
        scope.launch(Dispatchers.IO) {
            try {
                when (val review = decision.review) {
                    is LibrarySyncReview.Epoch -> {
                        check(review.preview.projectionCompatible && !review.preview.protectedPending)
                        decision.repository.approveEpochReentry(review.preview, decision.isCurrent)
                    }
                    is LibrarySyncReview.Pending ->
                        decision.repository.archivePriorDelivery(review.preview, decision.isCurrent)
                }
                status.clearReviewIfCurrent(stack, decision)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                status.clearReviewIfCurrent(stack, decision)
            } finally {
                requestSync(stack, userInitiated = true)
            }
        }
    }

    suspend fun <T> withBackgroundCloudBackup(block: suspend (CloudBackupService) -> T): T = withContext(
        Dispatchers.Main.immediate,
    ) {
        captureLoaded.await()
        val selected = checkNotNull(connection())
        check(
            selected.isCurrent() &&
                status.state.value.enabled &&
                profileManager.profile?.restoringEmptyLibraries != true,
        )
        check(!ContentPrivacyBoundary.isChanging)
        val service = checkNotNull(cloudBackup())
        backgroundBackups.incrementAndGet()
        requestAllStacks()
        try {
            block(service).also { check(connection() === selected && selected.isCurrent()) }
        } finally {
            backgroundBackups.decrementAndGet()
        }
    }

    private fun hasActiveTransportWorker(): Boolean = synchronized(transportLock) {
        worker?.isActive == true
    }

    private suspend fun awaitBackupPassOrTransportStop(
        ticket: Long,
        selected: LibrarySyncConnection,
        transportCurrent: () -> Boolean,
        watchedStacks: Collection<Stack> = Stack.entries,
    ): Boolean {
        var completed = false
        combine(completedBackupPass, transportRevision, circuitRevision) { pass, _, _ ->
            if (pass >= ticket) {
                completed = true
                true
            } else {
                !transportCurrent() ||
                    !hasActiveTransportWorker() ||
                    connection() !== selected ||
                    !selected.isCurrent() ||
                    watchedStacks.any { stackCircuitOpen[it] != null }
            }
        }.first { it }
        return completed
    }

    suspend fun awaitCloudBackupSync() = withContext(Dispatchers.IO) {
        check(profileManager.profile?.restoringEmptyLibraries != true)
        val selected = checkNotNull(connection())
        check(selected.isCurrent() && status.state.value.enabled)
        check(Stack.entries.none { stackCircuitOpen[it] != null }) { "Library sync circuit breaker is open" }
        val transportCurrent = transportFence.capture()
        val ticket = requestedBackupPass.incrementAndGet()
        requestAllStacks()
        val passed = withTimeoutOrNull(60_000) {
            awaitBackupPassOrTransportStop(ticket, selected, transportCurrent)
        }
        check(passed == true)
        check(transportCurrent() && connection() === selected && selected.isCurrent())
        check(status.state.value.stacks.values.all { it == LibrarySyncStatus.CURRENT })
    }

    suspend fun <T> publishRestoreInBackground(
        cut: LibrarySyncRestoreCut,
        publish: suspend (CloudBackupService?, () -> Boolean) -> T,
    ): T = withContext(Dispatchers.IO) {
        captureLoaded.await()
        val initial = profileManager.profile
        if (initial == null ||
            initial.owner != librarySyncOwner(cut.accountId, cut.collectionId) ||
            !initial.enabled ||
            !captureAllowed()
        ) {
            throw RestorePublicationInvalidated()
        }
        if (cut.stacks.any { (stack, writer) -> initial.stacks[stack]?.let(writer::matches) != true }) {
            throw RestorePublicationInvalidated()
        }
        val selected = checkNotNull(connection())
        if (selected.accountId != cut.accountId || selected.collectionId != cut.collectionId) {
            throw RestorePublicationInvalidated()
        }
        check(selected.isCurrent())
        check(cut.stacks.keys.none { stackCircuitOpen[it] != null }) { "Library sync circuit breaker is open" }
        val transportCurrent = transportFence.capture()
        val authorization = authorizationRevision()
        restorePublications.incrementAndGet()
        try {
            val deadline = withTimeoutOrNull(60_000) {
                while (true) {
                    check(cut.stacks.keys.none { stackCircuitOpen[it] != null }) {
                        "Library sync circuit breaker is open"
                    }
                    val ticket = requestedBackupPass.incrementAndGet()
                    requestAllStacks()
                    val passed = awaitBackupPassOrTransportStop(
                        ticket,
                        selected,
                        transportCurrent,
                        watchedStacks = cut.stacks.keys,
                    )
                    check(passed && transportCurrent() && connection() === selected && selected.isCurrent())
                    if (!captureAllowed()) throw RestorePublicationInvalidated()
                    if (hasConfirmedRestoredCut(cut)) break
                    val statuses = cut.stacks.keys.map { status.state.value.stacks[it] }
                    check(statuses.all { it == LibrarySyncStatus.WAITING || it == LibrarySyncStatus.CURRENT })
                    check(LibrarySyncStatus.WAITING in statuses)
                }
                true
            }
            check(deadline == true)
            val capture = captureGeneration()
            val privacy = ContentPrivacyBoundary.generation
            val eligible = {
                transportCurrent() &&
                    selected.isCurrent() &&
                    captureAllowed() &&
                    captureGeneration() == capture &&
                    authorizationRevision() == authorization &&
                    ContentPrivacyBoundary.generation == privacy &&
                    !ContentPrivacyBoundary.isChanging
            }
            check(eligible())
            publish(cloudBackup(), eligible).also {
                check(eligible())
            }
        } finally {
            restorePublications.decrementAndGet()
        }
    }

    suspend fun hasConfirmedRestoredCut(cut: LibrarySyncRestoreCut): Boolean {
        val selected = checkNotNull(connection())
        val generation = captureGeneration()
        val privacy = ContentPrivacyBoundary.generation
        if (selected.accountId != cut.accountId || selected.collectionId != cut.collectionId) {
            throw RestorePublicationInvalidated()
        }
        val eligible = {
            connection() === selected &&
                selected.isCurrent() &&
                generation == captureGeneration() &&
                captureAllowed() &&
                privacy == ContentPrivacyBoundary.generation &&
                !ContentPrivacyBoundary.isChanging
        }
        for ((stack, writer) in cut.stacks) {
            val (savedScope, repository) = profileManager.profileWrites.withLock {
                profileManager.profile?.stacks?.get(stack) to captureRepositories[stack]
            }
            if (savedScope?.let(writer::matches) != true) {
                throw RestorePublicationInvalidated()
            }
            if (repository == null) return false
            if (!writer.matches(repository.scope)) throw RestorePublicationInvalidated()
            if (isPrivate(stack) ||
                !eligible() ||
                !bindings.hasApprovedIncorporation(stack, repository.scope) ||
                !repository.publicationsConfirmedThrough(writer.sequence, eligible)
            ) {
                return false
            }
        }
        return eligible()
    }

    suspend fun confirmCloudBackupCut(
        heads: Map<Stack, Pair<String, Long>>,
        restoreCut: LibrarySyncRestoreCut? = null,
    ) = withContext(Dispatchers.Main.immediate) {
        val selected = checkNotNull(connection())
        val capture = captureGeneration()
        val privacy = ContentPrivacyBoundary.generation
        val eligible = {
            connection() === selected &&
                selected.isCurrent() &&
                captureGeneration() == capture &&
                captureAllowed() &&
                privacy == ContentPrivacyBoundary.generation &&
                !ContentPrivacyBoundary.isChanging
        }
        check(eligible())
        if (restoreCut != null) check(hasConfirmedRestoredCut(restoreCut))
        for ((stack, head) in heads) {
            val (epoch, revision) = head
            val repository = checkNotNull(profileManager.profileWrites.withLock { captureRepositories[stack] })
            check(repository.scope.dataEpoch == epoch && bindings.hasApprovedIncorporation(stack, repository.scope))
            check(repository.deliveryRevision(eligible) == revision)
            if (restoreCut == null) check(repository.nextPublication(eligible) == null)
        }
        check(eligible())
    }

    fun settingsSyncAllowed(): Boolean {
        val current = status.state.value
        return current.ready &&
            current.authenticated &&
            current.enabled &&
            !current.profileReadFailed &&
            !current.differentProfileOwner &&
            !current.switchingProfile &&
            profileManager.profile?.restoringEmptyLibraries != true &&
            current.stacks.values.all { it == LibrarySyncStatus.CURRENT } &&
            !ContentPrivacyBoundary.isChanging
    }

    suspend fun resolveSettings(resolution: CloudSettingsResolution) {
        val service = cloudBackup() ?: return
        updateSettingsSync(service, { ownsCloudBackup(service) }, resolution)
    }

    private suspend fun updateSettingsSync(
        service: CloudBackupService,
        isCurrent: () -> Boolean,
        resolution: CloudSettingsResolution? = null,
    ) = settingsUpdates.withLock {
        val guard = { isCurrent() && ownsCloudBackup(service) && settingsSyncAllowed() }
        if (!guard() || !isOnline()) return@withLock
        if (resolution == null && settingsRetry.remaining(clock()) > 0) return@withLock
        synchronized(signalLock) { settingsRequested = false }
        status.updateSettingsSyncChecking(true)
        try {
            val result = service.syncSettings(guard, resolution)
            val now = clock()
            if (result.retryPending) {
                nextSettingsSyncAt = now + settingsRetry.failed(now)
                synchronized(signalLock) { settingsBackingOff = true }
            } else {
                settingsRetry.succeeded()
                nextSettingsSyncAt = now + SETTINGS_SYNC_INTERVAL_MS
                synchronized(signalLock) { settingsBackingOff = false }
            }
            if (guard()) status.updateSettingsSync(result)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            status.logSettingsFailure(error)
            val cause = (error as? CloudSettingsSyncException)?.cause as? Exception ?: error
            val now = clock()
            nextSettingsSyncAt = if (cause.isTransientSyncFailure()) {
                synchronized(signalLock) { settingsBackingOff = true }
                now + settingsRetry.failed(now, (cause as? LatteSyncFailure)?.retryAfterSeconds)
            } else {
                synchronized(signalLock) { settingsBackingOff = false }
                now + SETTINGS_SYNC_INTERVAL_MS
            }
            if (guard()) status.markSettingsSyncFailed()
        } finally {
            if (ownsCloudBackup(service)) status.updateSettingsSyncChecking(false)
        }
    }

    private suspend fun restoreEmptyLibrary(repository: SyncDeliveryPersistence, isCurrent: () -> Boolean): Boolean {
        check(isCurrent())
        val stack = repository.organizationStack
        status.reportProgress(stack, LibrarySyncProgressUpdate(LibrarySyncPhase.PREPARING), isCurrent)
        while (!repository.prepareReviewedBackupProjection(128) { check(isCurrent()) }) {
            check(isCurrent())
            status.reportProgress(
                stack,
                LibrarySyncProgressUpdate(LibrarySyncPhase.PREPARING, advanced = true),
                isCurrent,
            )
            yield()
        }
        val jobs = repository.localIncorporationJobs()
        if (jobs.isNotEmpty() &&
            jobs.all { it.status == LocalIncorporationStatus.COMPLETE } &&
            jobs.any {
                it.automaticRestore && it.scope == repository.scope && it.stack == repository.organizationStack
            }
        ) {
            return true
        }
        var job = if (jobs.isEmpty()) {
            val preview = repository.previewLocalIncorporation(isCurrent)
            if (!preview.canRestoreAutomatically) return false
            repository.startLocalIncorporation(preview, isCurrent)
        } else {
            jobs.singleOrNull {
                it.status == LocalIncorporationStatus.RUNNING &&
                    it.automaticRestore &&
                    it.scope == repository.scope &&
                    it.stack == repository.organizationStack
            }?.takeIf {
                jobs.count { saved -> saved.status == LocalIncorporationStatus.RUNNING } == 1 &&
                    jobs.none { saved -> saved.status == LocalIncorporationStatus.STALE }
            } ?: return false
        }
        while (job.status == LocalIncorporationStatus.RUNNING) {
            check(isCurrent())
            status.reportProgress(
                stack,
                LibrarySyncProgressUpdate(
                    LibrarySyncPhase.APPLYING,
                    job.completed.toLong(),
                    job.total.toLong().takeIf { it > 0 },
                    LibrarySyncProgressUnit.TITLES,
                ),
                isCurrent,
            )
            val completed = job.completed
            job = repository.resumeLocalIncorporation(job.jobId, batchSize = 32, isCurrent = isCurrent)
            check(job.status != LocalIncorporationStatus.RUNNING || job.completed > completed)
            status.reportProgress(
                stack,
                LibrarySyncProgressUpdate(
                    LibrarySyncPhase.APPLYING,
                    job.completed.toLong(),
                    job.total.toLong().takeIf { it > 0 },
                    LibrarySyncProgressUnit.TITLES,
                    advanced = job.completed > completed,
                ),
                isCurrent,
            )
            yield()
        }
        return job.status == LocalIncorporationStatus.COMPLETE
    }

    private suspend fun showPendingReview(
        stack: Stack,
        repository: SyncDeliveryPersistence,
        eligible: () -> Boolean,
    ) {
        val preview = repository.previewPriorDeliveryArchive(eligible)
        check(eligible())
        status.updateReview(
            stack,
            preview?.let {
                LibrarySyncStatusAggregator.DeliveryReview(LibrarySyncReview.Pending(it), repository, eligible)
            },
        )
        status.update(stack, LibrarySyncStatus.REVIEW_PENDING)
    }
}
