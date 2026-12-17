package eu.kanade.domain.sync

import aniyomi.data.sync.causal.LibrarySyncBindings
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RemoteLibraryMaterialization
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncPriorDeliveryReview
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupService
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus
import eu.kanade.tachiyomi.sync.v3.LatteSyncFailure
import eu.kanade.tachiyomi.util.system.NetworkState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LibrarySyncCoordinatorResilienceTest {

    @Test
    fun `per-stack sleep honors sibling 30s cadence instead of polling at 1 Hz during backoff`() {
        val mangaRetry = LibrarySyncRetry { it }
        val animeRetry = LibrarySyncRetry { it }
        val retries = mapOf(Stack.MANGA to mangaRetry, Stack.ANIME to animeRetry)
        val now = 10_000L
        mangaRetry.failed(now, retryAfterSeconds = 60)
        val nextEligibleAt = mapOf(
            Stack.MANGA to now + 60_000L,
            Stack.ANIME to now + 30_000L,
        )
        nextCoordinatorSleepMillis(now, active = true, nextEligibleAt, retries) shouldBe 30_000L

        val shortBackoff = LibrarySyncRetry { it }
        shortBackoff.failed(now)
        nextCoordinatorSleepMillis(
            now = now,
            active = true,
            nextEligibleAt = mapOf(Stack.MANGA to now + 5_000L, Stack.ANIME to now + 30_000L),
            retries = mapOf(Stack.MANGA to shortBackoff, Stack.ANIME to animeRetry),
        ) shouldBe 5_000L
    }

    @Test
    fun `transient backoff on manga does not re-poll healthy anime`() = runBlocking<Unit> {
        val now = AtomicLong(1_000L)
        val mangaAttempts = AtomicInteger(0)
        val animeAttempts = AtomicInteger(0)
        val firstPassDone = CountDownLatch(2)
        val secondAnimeDone = CountDownLatch(1)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = now,
                onSyncStack = { stack ->
                    when (stack) {
                        Stack.MANGA -> {
                            mangaAttempts.incrementAndGet()
                            firstPassDone.countDown()
                            throw LatteSyncFailure("maintenance", retryAfterSeconds = 60, retryable = true)
                        }
                        Stack.ANIME -> {
                            val count = animeAttempts.incrementAndGet()
                            firstPassDone.countDown()
                            if (count == 2) secondAnimeDone.countDown()
                            LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                        }
                    }
                },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            check(firstPassDone.await(5, TimeUnit.SECONDS))
            mangaAttempts.get() shouldBe 1
            animeAttempts.get() shouldBe 1

            now.addAndGet(15_000L)
            delay(250)
            mangaAttempts.get() shouldBe 1
            animeAttempts.get() shouldBe 1

            coordinator.requestSync()
            check(secondAnimeDone.await(5, TimeUnit.SECONDS))
            mangaAttempts.get() shouldBe 1
            animeAttempts.get() shouldBe 2
            coordinator.stopTransport()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `non-transient FAILED stack applies exponential backoff across repeated wakeups`() = runBlocking<Unit> {
        val now = AtomicLong(1_000L)
        val mangaAttempts = AtomicInteger(0)
        val firstFailed = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val status = LibrarySyncStatusAggregator()
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = now,
                status = status,
                onSyncStack = { stack ->
                    if (stack == Stack.MANGA) {
                        mangaAttempts.incrementAndGet()
                        firstFailed.countDown()
                        throw IllegalStateException("non-transient failure")
                    }
                    LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            check(firstFailed.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) {
                status.state.first { it.stacks[Stack.MANGA] == LibrarySyncStatus.FAILED }
            }
            repeat(5) {
                coordinator.requestSync()
                delay(40)
            }
            mangaAttempts.get() shouldBe 1
            coordinator.stopTransport()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `startTransport cancels the previous worker before launching a new one`() = runBlocking<Unit> {
        val firstEntered = CountDownLatch(1)
        val firstCancelled = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val startedCount = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = AtomicLong(1_000L),
                onSyncStack = { stack ->
                    if (stack == Stack.MANGA) {
                        val run = startedCount.incrementAndGet()
                        if (run == 1) {
                            firstEntered.countDown()
                            try {
                                delay(30_000)
                            } finally {
                                firstCancelled.countDown()
                            }
                        } else {
                            secondEntered.countDown()
                        }
                    }
                    LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            check(firstEntered.await(5, TimeUnit.SECONDS))

            coordinator.startTransport(connection, TEST_OWNER)
            firstCancelled.await(5, TimeUnit.SECONDS) shouldBe true
            secondEntered.await(5, TimeUnit.SECONDS) shouldBe true
            coordinator.stopTransport()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `onRemoteMaterialized fires when remote materialization applies entries and completes`() = runBlocking<Unit> {
        val materializedStacks = CopyOnWriteArrayList<Stack>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val status = LibrarySyncStatusAggregator()
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = AtomicLong(1_000L),
                status = status,
                materializedCount = 3,
                onRemoteMaterialized = { materializedStacks.add(it) },
                onSyncStack = { LibrarySyncPass(appliedRevision = 1L, caughtUp = true) },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            withTimeout(5_000) {
                status.state.first { it.stacks.values.all { s -> s == LibrarySyncStatus.CURRENT } }
            }
            materializedStacks.toSet() shouldBe setOf(Stack.MANGA, Stack.ANIME)
            coordinator.stopTransport()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `app-scoped incorporation runner completes multi-batch jobs independently of UI lifecycle`() =
        runBlocking<Unit> {
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val syncScope = SyncScope("col-1", "epoch-1", "device-1")
                val runningJob = LocalIncorporationJob(
                    jobId = "job-1",
                    scope = syncScope,
                    stack = Stack.MANGA,
                    completed = 0,
                    total = 2,
                    status = LocalIncorporationStatus.RUNNING,
                    automaticRestore = false,
                )
                val step1 = runningJob.copy(completed = 1)
                val complete = runningJob.copy(status = LocalIncorporationStatus.COMPLETE, completed = 2)
                val preview = mockk<LocalIncorporationPreview> {
                    every { scope } returns syncScope
                }
                val repo = mockk<SyncDeliveryPersistence> {
                    every { scope } returns syncScope
                    coEvery { startLocalIncorporation(preview, any()) } returns runningJob
                    coEvery { resumeLocalIncorporation("job-1", any(), any()) } returnsMany listOf(step1, complete)
                }
                val reviewed = AtomicInteger(0)
                val runner = LibrarySyncIncorporationRunner(
                    scope = appScope,
                    repositoryFor = { if (it == Stack.MANGA) repo else null },
                    captureGeneration = { 1L },
                    authorizationRevision = { 1L },
                    captureAllowed = { true },
                    isPrivate = { false },
                    inReview = { _, block ->
                        reviewed.incrementAndGet()
                        block()
                    },
                    onCompleted = {},
                )

                runner.start(Stack.MANGA, preview) shouldBe true
                val finalState = withTimeout(5_000) {
                    runner.state.first { it.getValue(Stack.MANGA).job?.status == LocalIncorporationStatus.COMPLETE }
                }
                finalState.getValue(Stack.MANGA).running shouldBe false
                finalState.getValue(Stack.MANGA).failed shouldBe false
                reviewed.get() shouldBe 1
            } finally {
                appScope.cancel()
            }
        }

    @Test
    fun `targeted requestSync syncs only the requested stack without waiting on sibling or running settings sync`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val mangaCalls = AtomicInteger(0)
            val animeCalls = AtomicInteger(0)
            val settingsCalls = AtomicInteger(0)
            val initialDone = CountDownLatch(1)
            val secondAnimeDone = CountDownLatch(1)
            val backupService = mockk<CloudBackupService> {
                coEvery { syncSettings(any(), any()) } answers {
                    if (settingsCalls.incrementAndGet() == 1) initialDone.countDown()
                    CloudSettingsSyncStatus(checked = true)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                status.reconcileSnapshot(
                    globalIncognito = false,
                    authenticated = true,
                    enabled = true,
                    ready = true,
                    differentProfileOwner = false,
                    capturingOffline = true,
                )
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    cloudBackup = backupService,
                    onSyncStack = { stack ->
                        when (stack) {
                            Stack.MANGA -> mangaCalls.incrementAndGet()
                            Stack.ANIME -> if (animeCalls.incrementAndGet() == 2) secondAnimeDone.countDown()
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(initialDone.await(5, TimeUnit.SECONDS))
                mangaCalls.get() shouldBe 1
                animeCalls.get() shouldBe 1
                settingsCalls.get() shouldBe 1

                now.addAndGet(5_000L)
                coordinator.requestSync(Stack.ANIME)
                check(secondAnimeDone.await(5, TimeUnit.SECONDS))
                delay(100)
                animeCalls.get() shouldBe 2
                mangaCalls.get() shouldBe 1
                settingsCalls.get() shouldBe 1
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `settings sync runs on startup, local settings request, and 5-minute cadence instead of every stack pass`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val settingsCalls = AtomicInteger(0)
            val firstSettings = CountDownLatch(1)
            val secondSettings = CountDownLatch(1)
            val thirdSettings = CountDownLatch(1)
            val backupService = mockk<CloudBackupService> {
                coEvery { syncSettings(any(), any()) } answers {
                    when (settingsCalls.incrementAndGet()) {
                        1 -> firstSettings.countDown()
                        2 -> secondSettings.countDown()
                        3 -> thirdSettings.countDown()
                    }
                    CloudSettingsSyncStatus(checked = true)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                status.reconcileSnapshot(
                    globalIncognito = false,
                    authenticated = true,
                    enabled = true,
                    ready = true,
                    differentProfileOwner = false,
                    capturingOffline = true,
                )
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    cloudBackup = backupService,
                    onSyncStack = { LibrarySyncPass(appliedRevision = 1L, caughtUp = true) },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(firstSettings.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) { status.state.first { !it.settingsSyncChecking } }
                settingsCalls.get() shouldBe 1

                now.addAndGet(60_000L)
                coordinator.requestSync(Stack.MANGA)
                delay(150)
                settingsCalls.get() shouldBe 1

                coordinator.requestSettingsSync()
                check(secondSettings.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) { status.state.first { !it.settingsSyncChecking } }
                settingsCalls.get() shouldBe 2

                now.addAndGet(SETTINGS_SYNC_INTERVAL_MS)
                coordinator.requestSync(Stack.MANGA)
                check(thirdSettings.await(5, TimeUnit.SECONDS))
                settingsCalls.get() shouldBe 3
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `long-poll wait wakes only changed stack with waitHint and skips unchanged sibling`() = runBlocking<Unit> {
        val now = AtomicLong(1_000L)
        val mangaCalls = AtomicInteger(0)
        val animeCalls = AtomicInteger(0)
        val waitCalls = AtomicInteger(0)
        val receivedAnimeHint = AtomicReference<LibrarySyncWaitHint?>()
        val animeWoke = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = now,
                supportsLongPollWait = true,
                onWaitForChanges = { _, _ ->
                    if (waitCalls.incrementAndGet() == 1) {
                        LibrarySyncWaitResult(
                            timedOut = false,
                            stacks = mapOf(
                                Stack.MANGA to LibrarySyncWaitHint(
                                    stack = Stack.MANGA,
                                    changed = false,
                                    scopeId = "scope-manga",
                                    head = 1L,
                                    epoch = "epoch-1",
                                    dataEpoch = "epoch-1",
                                    privacyGeneration = 0L,
                                    migrationRevision = 0L,
                                ),
                                Stack.ANIME to LibrarySyncWaitHint(
                                    stack = Stack.ANIME,
                                    changed = true,
                                    scopeId = "scope-anime",
                                    head = 2L,
                                    epoch = "epoch-1",
                                    dataEpoch = "epoch-1",
                                    privacyGeneration = 0L,
                                    migrationRevision = 0L,
                                ),
                            ),
                        )
                    } else {
                        delay(30_000)
                        LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                    }
                },
                onSyncStack = { LibrarySyncPass(appliedRevision = 1L, caughtUp = true) },
                onSyncStackWithHint = { stack, hint ->
                    when (stack) {
                        Stack.MANGA -> mangaCalls.incrementAndGet()
                        Stack.ANIME -> {
                            val count = animeCalls.incrementAndGet()
                            if (count == 2) {
                                receivedAnimeHint.set(hint)
                                animeWoke.countDown()
                            }
                        }
                    }
                    LibrarySyncPass(appliedRevision = hint?.head ?: 1L, caughtUp = true)
                },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            check(animeWoke.await(5, TimeUnit.SECONDS))
            delay(100)
            mangaCalls.get() shouldBe 1
            animeCalls.get() shouldBe 2
            receivedAnimeHint.get()?.head shouldBe 2L
            receivedAnimeHint.get()?.changed shouldBe true
            coordinator.stopTransport()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `local requestSync cancels in-flight long-poll wait immediately and syncs requested stack`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val waitEntered = CountDownLatch(1)
            val waitCancelled = CountDownLatch(1)
            val mangaCalls = AtomicInteger(0)
            val animeCalls = AtomicInteger(0)
            val secondMangaDone = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    supportsLongPollWait = true,
                    onWaitForChanges = { _, _ ->
                        waitEntered.countDown()
                        try {
                            delay(25_000)
                        } catch (cancelled: CancellationException) {
                            waitCancelled.countDown()
                            throw cancelled
                        }
                        LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                    },
                    onSyncStack = { stack ->
                        when (stack) {
                            Stack.MANGA -> if (mangaCalls.incrementAndGet() == 2) secondMangaDone.countDown()
                            Stack.ANIME -> animeCalls.incrementAndGet()
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(waitEntered.await(5, TimeUnit.SECONDS))

                coordinator.requestSync(Stack.MANGA)
                waitCancelled.await(2, TimeUnit.SECONDS) shouldBe true
                secondMangaDone.await(2, TimeUnit.SECONDS) shouldBe true
                mangaCalls.get() shouldBe 2
                animeCalls.get() shouldBe 1
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `backgrounding cancels in-flight long-poll wait immediately`() = runBlocking<Unit> {
        val now = AtomicLong(1_000L)
        val foreground = AtomicBoolean(true)
        val waitEntered = CountDownLatch(1)
        val waitCancelled = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = now,
                isForeground = { foreground.get() },
                supportsLongPollWait = true,
                onWaitForChanges = { _, _ ->
                    waitEntered.countDown()
                    try {
                        delay(25_000)
                    } catch (cancelled: CancellationException) {
                        waitCancelled.countDown()
                        throw cancelled
                    }
                    LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                },
                onSyncStack = { LibrarySyncPass(appliedRevision = 1L, caughtUp = true) },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            check(waitEntered.await(5, TimeUnit.SECONDS))

            foreground.set(false)
            coordinator.onLifecycleOrNetworkChanged()
            waitCancelled.await(2, TimeUnit.SECONDS) shouldBe true
            coordinator.stopTransport()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `transient long-poll failure falls back cleanly without failing stacks`() = runBlocking<Unit> {
        val now = AtomicLong(1_000L)
        val waitCalls = AtomicInteger(0)
        val waitFailed = CountDownLatch(1)
        val mangaCalls = AtomicInteger(0)
        val secondMangaDone = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val status = LibrarySyncStatusAggregator()
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = now,
                status = status,
                supportsLongPollWait = true,
                onWaitForChanges = { _, _ ->
                    waitCalls.incrementAndGet()
                    waitFailed.countDown()
                    throw LatteSyncFailure("maintenance", retryable = true, httpStatus = 503)
                },
                onSyncStack = { stack ->
                    if (stack == Stack.MANGA && mangaCalls.incrementAndGet() == 2) {
                        secondMangaDone.countDown()
                    }
                    LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            check(waitFailed.await(5, TimeUnit.SECONDS))
            delay(100)
            status.state.value.stacks.values.all { it == LibrarySyncStatus.CURRENT } shouldBe true
            waitCalls.get() shouldBe 1

            coordinator.requestSync(Stack.MANGA)
            check(secondMangaDone.await(5, TimeUnit.SECONDS))
            waitCalls.get() shouldBe 1
            coordinator.stopTransport()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `anime syncs and receives long-poll wakeups while manga is blocked in a long pass`() = runBlocking<Unit> {
        val now = AtomicLong(1_000L)
        val mangaEntered = CountDownLatch(1)
        val releaseManga = CountDownLatch(1)
        val animePass2Done = CountDownLatch(1)
        val animeCalls = AtomicInteger(0)
        val waitStacksSeen = CopyOnWriteArrayList<Set<Stack>>()
        val waitDelivered = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = now,
                supportsLongPollWait = true,
                onWaitForChanges = { cursors, _ ->
                    waitStacksSeen.add(cursors.map { it.stack }.toSet())
                    if (waitDelivered.compareAndSet(false, true)) {
                        LibrarySyncWaitResult(
                            timedOut = false,
                            stacks = mapOf(
                                Stack.ANIME to LibrarySyncWaitHint(
                                    stack = Stack.ANIME,
                                    changed = true,
                                    scopeId = "scope-anime",
                                    head = 2L,
                                    epoch = "epoch-1",
                                    dataEpoch = "epoch-1",
                                    privacyGeneration = 0L,
                                    migrationRevision = 0L,
                                ),
                            ),
                        )
                    } else {
                        delay(30_000)
                        LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                    }
                },
                onSyncStack = { stack ->
                    when (stack) {
                        Stack.MANGA -> {
                            mangaEntered.countDown()
                            check(releaseManga.await(5, TimeUnit.SECONDS))
                            LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                        }
                        Stack.ANIME -> {
                            if (animeCalls.incrementAndGet() == 2) animePass2Done.countDown()
                            LibrarySyncPass(appliedRevision = 2L, caughtUp = true)
                        }
                    }
                },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            check(mangaEntered.await(5, TimeUnit.SECONDS))
            check(animePass2Done.await(5, TimeUnit.SECONDS))
            waitStacksSeen.first() shouldBe setOf(Stack.ANIME)
            animeCalls.get() shouldBe 2
            releaseManga.countDown()
            coordinator.stopTransport()
        } finally {
            releaseManga.countDown()
            scope.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `awaitCloudBackupSync waits for both manga and anime stacks to complete the backup pass`() = runBlocking<Unit> {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val now = AtomicLong(1_000L)
        val initialBothDone = CountDownLatch(2)
        val mangaPass2Done = CountDownLatch(1)
        val animePass2Entered = CountDownLatch(1)
        val releaseAnimePass2 = CountDownLatch(1)
        val mangaCalls = AtomicInteger(0)
        val animeCalls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val status = LibrarySyncStatusAggregator()
            status.reconcileSnapshot(
                globalIncognito = false,
                authenticated = true,
                enabled = true,
                ready = true,
                differentProfileOwner = false,
                capturingOffline = true,
            )
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = now,
                status = status,
                onSyncStack = { stack ->
                    when (stack) {
                        Stack.MANGA -> {
                            when (mangaCalls.incrementAndGet()) {
                                1 -> initialBothDone.countDown()
                                2 -> mangaPass2Done.countDown()
                            }
                        }
                        Stack.ANIME -> {
                            when (animeCalls.incrementAndGet()) {
                                1 -> initialBothDone.countDown()
                                2 -> {
                                    animePass2Entered.countDown()
                                    check(releaseAnimePass2.await(5, TimeUnit.SECONDS))
                                }
                            }
                        }
                    }
                    LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            check(initialBothDone.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) {
                status.state.first { it.stacks.values.all { s -> s == LibrarySyncStatus.CURRENT } }
            }

            val backupWait = async(Dispatchers.Default) { coordinator.awaitCloudBackupSync() }
            check(mangaPass2Done.await(5, TimeUnit.SECONDS))
            check(animePass2Entered.await(5, TimeUnit.SECONDS))
            delay(100)
            backupWait.isCompleted shouldBe false

            releaseAnimePass2.countDown()
            withTimeout(5_000) { backupWait.await() }
            mangaCalls.get() shouldBe 2
            animeCalls.get() shouldBe 2
            coordinator.stopTransport()
        } finally {
            releaseAnimePass2.countDown()
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `onRemoteMaterialized does not fire when items are bound without creating new editions`() = runBlocking<Unit> {
        val materializedStacks = CopyOnWriteArrayList<Stack>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val status = LibrarySyncStatusAggregator()
            val (coordinator, connection) = createCoordinator(
                scope = scope,
                now = AtomicLong(1_000L),
                status = status,
                materializedCount = 5,
                editionsCreated = 0,
                onRemoteMaterialized = { materializedStacks.add(it) },
                onSyncStack = { LibrarySyncPass(appliedRevision = 1L, caughtUp = true) },
            )
            coordinator.startTransport(connection, TEST_OWNER)
            withTimeout(5_000) {
                status.state.first { it.stacks.values.all { s -> s == LibrarySyncStatus.CURRENT } }
            }
            materializedStacks.isEmpty() shouldBe true
            coordinator.stopTransport()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `online recovery and manual sync reset client backoff while preserving server Retry-After`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val online = AtomicBoolean(true)
            val mangaAttempts = AtomicInteger(0)
            val firstFail = CountDownLatch(1)
            val secondAttempt = CountDownLatch(1)
            val thirdAttempt = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    isOnline = { online.get() },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            when (mangaAttempts.incrementAndGet()) {
                                1 -> {
                                    firstFail.countDown()
                                    throw LatteSyncFailure("timeout", retryable = true)
                                }
                                2 -> {
                                    secondAttempt.countDown()
                                    throw LatteSyncFailure("timeout", retryable = true)
                                }
                                3 -> {
                                    thirdAttempt.countDown()
                                    throw LatteSyncFailure("rate-limited", retryAfterSeconds = 60, retryable = true)
                                }
                            }
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(firstFail.await(5, TimeUnit.SECONDS))
                delay(80)

                // Automatic requestSync must not bypass client backoff.
                coordinator.requestSync(Stack.MANGA)
                delay(80)
                mangaAttempts.get() shouldBe 1

                // Offline -> online transition resets client backoff.
                online.set(false)
                coordinator.onLifecycleOrNetworkChanged()
                delay(50)
                online.set(true)
                coordinator.onLifecycleOrNetworkChanged()
                check(secondAttempt.await(5, TimeUnit.SECONDS))
                delay(80)

                // Manual userInitiated sync resets client backoff.
                coordinator.requestSync(Stack.MANGA, userInitiated = true)
                check(thirdAttempt.await(5, TimeUnit.SECONDS))
                delay(80)

                // Server Retry-After is still honored even on manual sync.
                coordinator.requestSync(Stack.MANGA, userInitiated = true)
                delay(100)
                mangaAttempts.get() shouldBe 3
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `offline local mutation moves only edited stack to waiting connection while clean sibling stays current`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val online = AtomicBoolean(true)
            val mangaPending = AtomicBoolean(false)
            val syncedAfterReconnect = CountDownLatch(1)
            val mangaPasses = AtomicInteger(0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    isOnline = { online.get() },
                    hasPendingPublication = { stack -> stack == Stack.MANGA && mangaPending.get() },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA && mangaPasses.incrementAndGet() == 2) {
                            mangaPending.set(false)
                            syncedAfterReconnect.countDown()
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                withTimeout(5_000) {
                    status.state.first { it.stacks.values.all { s -> s == LibrarySyncStatus.CURRENT } }
                }

                // Clean offline stacks stay CURRENT.
                online.set(false)
                coordinator.onLifecycleOrNetworkChanged()
                delay(100)
                status.state.value.stacks[Stack.MANGA] shouldBe LibrarySyncStatus.CURRENT
                status.state.value.stacks[Stack.ANIME] shouldBe LibrarySyncStatus.CURRENT
                status.state.value.progress[Stack.MANGA]?.health shouldBe LibrarySyncHealth.CURRENT
                status.state.value.progress[Stack.ANIME]?.health shouldBe LibrarySyncHealth.CURRENT

                // Local mutation enqueued offline marks only the edited stack WAITING_CONNECTION.
                mangaPending.set(true)
                coordinator.requestSync(Stack.MANGA)
                withTimeout(5_000) {
                    status.state.first {
                        it.stacks[Stack.MANGA] == LibrarySyncStatus.WAITING &&
                            it.progress[Stack.MANGA]?.health == LibrarySyncHealth.WAITING_CONNECTION
                    }
                }
                status.state.value.stacks[Stack.ANIME] shouldBe LibrarySyncStatus.CURRENT
                status.state.value.progress[Stack.ANIME]?.health shouldBe LibrarySyncHealth.CURRENT

                // Reconnecting syncs the queued stack back to CURRENT.
                online.set(true)
                coordinator.onLifecycleOrNetworkChanged()
                check(syncedAfterReconnect.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) {
                    status.state.first { it.stacks[Stack.MANGA] == LibrarySyncStatus.CURRENT }
                }
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `incorporate stack suppresses repeated auto-restore previews and 30s polling without flipping review health`() =
        runBlocking<Unit> {
            for (targetStack in Stack.entries) {
                val now = AtomicLong(1_000L)
                val token = AtomicReference("1:1")
                val previewCalls = AtomicInteger(0)
                val syncPasses = AtomicInteger(0)
                val secondPassDone = CountDownLatch(1)
                val thirdPassDone = CountDownLatch(1)
                val healthHistory = CopyOnWriteArrayList<LibrarySyncHealth>()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val status = LibrarySyncStatusAggregator()
                    val collector = async(Dispatchers.Default) {
                        status.state.collect { state ->
                            state.progress[targetStack]?.health?.let(healthHistory::add)
                        }
                    }
                    val (coordinator, connection) = createCoordinator(
                        scope = scope,
                        now = now,
                        status = status,
                        approvedIncorporation = { it != targetStack },
                        restoringEmptyLibraries = true,
                        invalidationToken = { stack, _ -> if (stack == targetStack) token.get() else "other" },
                        onPreviewLocalIncorporation = { stack ->
                            if (stack == targetStack) previewCalls.incrementAndGet()
                            LocalIncorporationPreview(
                                scope = SyncScope("col-1", "epoch-1", "dev-${stack.name}"),
                                stack = stack,
                                fingerprint = "fp-${token.get()}",
                                entries = emptyList(),
                                discrepancies = emptyList(),
                                categoryAssociations = emptyList(),
                                excludedCount = 0,
                                categoryIdentities = emptyMap(),
                                canRestoreAutomatically = false,
                            )
                        },
                        onSyncStack = { stack ->
                            if (stack == targetStack) {
                                when (syncPasses.incrementAndGet()) {
                                    2 -> secondPassDone.countDown()
                                    3 -> thirdPassDone.countDown()
                                }
                            }
                            LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                        },
                    )
                    coordinator.startTransport(connection, TEST_OWNER)
                    withTimeout(5_000) {
                        status.state.first {
                            it.stacks[targetStack] == LibrarySyncStatus.INCORPORATE &&
                                it.progress[targetStack]?.health == LibrarySyncHealth.REVIEW_REQUIRED
                        }
                    }
                    previewCalls.get() shouldBe 1
                    syncPasses.get() shouldBe 1

                    // Advancing past multiple 30s intervals must not re-poll or re-run previewLocalIncorporation.
                    now.addAndGet(90_000L)
                    delay(200)
                    syncPasses.get() shouldBe 1
                    previewCalls.get() shouldBe 1

                    // Non-manual wakeup with the same invalidationToken keeps REVIEW_REQUIRED and skips preview.
                    healthHistory.clear()
                    coordinator.requestSync(targetStack)
                    check(secondPassDone.await(5, TimeUnit.SECONDS))
                    delay(100)
                    previewCalls.get() shouldBe 1
                    healthHistory.none { it == LibrarySyncHealth.ACTIVE } shouldBe true
                    status.state.value.progress[targetStack]?.health shouldBe LibrarySyncHealth.REVIEW_REQUIRED

                    // Changing invalidationToken allows auto-restore preview to re-evaluate once.
                    token.set("2:1")
                    coordinator.requestSync(targetStack)
                    check(thirdPassDone.await(5, TimeUnit.SECONDS))
                    delay(100)
                    previewCalls.get() shouldBe 2

                    collector.cancel()
                    coordinator.stopTransport()
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun `long-poll coalesces busy sibling push into one combined wait without delaying on failed sibling`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val waitStacksSeen = CopyOnWriteArrayList<Set<Stack>>()
            val combinedWaitSeen = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    supportsLongPollWait = true,
                    onWaitForChanges = { cursors, _ ->
                        val stacks = cursors.map { it.stack }.toSet()
                        waitStacksSeen.add(stacks)
                        if (stacks == Stack.entries.toSet()) {
                            combinedWaitSeen.countDown()
                        }
                        delay(30_000)
                        LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                    },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            delay(150)
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(combinedWaitSeen.await(5, TimeUnit.SECONDS))
                waitStacksSeen.first() shouldBe Stack.entries.toSet()
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }

            // When a sibling is FAILED (neither busy nor pending), healthy stack enters /v3/wait immediately.
            val failedWaitSeen = CountDownLatch(1)
            val failedWaitStacks = CopyOnWriteArrayList<Set<Stack>>()
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val startedAt = System.nanoTime()
                val (coordinator, connection) = createCoordinator(
                    scope = scope2,
                    now = AtomicLong(1_000L),
                    supportsLongPollWait = true,
                    onWaitForChanges = { cursors, _ ->
                        failedWaitStacks.add(cursors.map { it.stack }.toSet())
                        failedWaitSeen.countDown()
                        delay(30_000)
                        LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                    },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            throw IllegalStateException("permanent failure")
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(failedWaitSeen.await(2, TimeUnit.SECONDS))
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
                failedWaitStacks.first() shouldBe setOf(Stack.ANIME)
                (elapsedMs < 400L) shouldBe true
                coordinator.stopTransport()
            } finally {
                scope2.cancel()
            }
        }

    @Test
    fun `pending migration retirements and transfers mark offline stack waiting and exclude idle long poll`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val online = AtomicBoolean(true)
            val mangaRetirementPending = AtomicBoolean(false)
            val animeTransferPending = AtomicBoolean(false)
            val mangaPasses = AtomicInteger(0)
            val animePasses = AtomicInteger(0)
            val mangaResynced = CountDownLatch(1)
            val animeResynced = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    isOnline = { online.get() },
                    hasPendingMigrationRetirement = { stack ->
                        stack == Stack.MANGA && mangaRetirementPending.get()
                    },
                    hasPendingMigrationTransfer = { stack ->
                        stack == Stack.ANIME && animeTransferPending.get()
                    },
                    onSyncStack = { stack ->
                        when (stack) {
                            Stack.MANGA -> if (mangaPasses.incrementAndGet() == 2) {
                                mangaRetirementPending.set(false)
                                mangaResynced.countDown()
                            }
                            Stack.ANIME -> if (animePasses.incrementAndGet() == 2) {
                                animeTransferPending.set(false)
                                animeResynced.countDown()
                            }
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                withTimeout(5_000) {
                    status.state.first { it.stacks.values.all { s -> s == LibrarySyncStatus.CURRENT } }
                }

                online.set(false)
                coordinator.onLifecycleOrNetworkChanged()
                delay(100)

                mangaRetirementPending.set(true)
                coordinator.requestSync(Stack.MANGA)
                withTimeout(5_000) {
                    status.state.first {
                        it.stacks[Stack.MANGA] == LibrarySyncStatus.WAITING &&
                            it.progress[Stack.MANGA]?.health == LibrarySyncHealth.WAITING_CONNECTION
                    }
                }
                status.state.value.stacks[Stack.ANIME] shouldBe LibrarySyncStatus.CURRENT

                animeTransferPending.set(true)
                coordinator.requestSync(Stack.ANIME)
                withTimeout(5_000) {
                    status.state.first {
                        it.stacks[Stack.ANIME] == LibrarySyncStatus.WAITING &&
                            it.progress[Stack.ANIME]?.health == LibrarySyncHealth.WAITING_CONNECTION
                    }
                }

                online.set(true)
                coordinator.onLifecycleOrNetworkChanged()
                check(mangaResynced.await(5, TimeUnit.SECONDS))
                check(animeResynced.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) {
                    status.state.first { it.stacks.values.all { s -> s == LibrarySyncStatus.CURRENT } }
                }
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }

            // Stack with pending migration retirement must not be parked in idle long-poll wait.
            val waitStacksSeen = CopyOnWriteArrayList<Set<Stack>>()
            val waitEntered = CountDownLatch(1)
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val (coordinator, connection) = createCoordinator(
                    scope = scope2,
                    now = AtomicLong(1_000L),
                    supportsLongPollWait = true,
                    hasPendingMigrationRetirement = { stack -> stack == Stack.MANGA },
                    onWaitForChanges = { cursors, _ ->
                        waitStacksSeen.add(cursors.map { it.stack }.toSet())
                        waitEntered.countDown()
                        delay(30_000)
                        LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                    },
                    onSyncStack = { LibrarySyncPass(appliedRevision = 1L, caughtUp = true) },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(waitEntered.await(5, TimeUnit.SECONDS))
                waitStacksSeen.first() shouldBe setOf(Stack.ANIME)
                coordinator.stopTransport()
            } finally {
                scope2.cancel()
            }
        }

    @Test
    fun `classifySyncNetworkTransition ignores RSSI noise and detects online and handle transitions`() {
        val wifi = NetworkState(isConnected = true, isValidated = true, isWifi = true, networkHandle = 101L)
        val wifiRssiUpdate = NetworkState(isConnected = true, isValidated = true, isWifi = true, networkHandle = 101L)
        val cellular = NetworkState(isConnected = true, isValidated = true, isWifi = false, networkHandle = 202L)
        val offline = NetworkState(isConnected = false, isValidated = false, isWifi = false, networkHandle = null)

        classifySyncNetworkTransition(wifi, wifiRssiUpdate) shouldBe
            SyncNetworkTransition(onlineChanged = false, networkSwitched = false)
        classifySyncNetworkTransition(wifi, wifiRssiUpdate).requiresReset shouldBe false

        classifySyncNetworkTransition(offline, wifi) shouldBe
            SyncNetworkTransition(onlineChanged = true, networkSwitched = false)
        classifySyncNetworkTransition(wifi, offline) shouldBe
            SyncNetworkTransition(onlineChanged = true, networkSwitched = false)

        classifySyncNetworkTransition(wifi, cellular) shouldBe
            SyncNetworkTransition(onlineChanged = false, networkSwitched = true)
        classifySyncNetworkTransition(wifi, cellular).requiresReset shouldBe true
    }

    @Test
    fun `onNetworkSwitched cancels active long-poll and resets client backoffs on seamless network handoff`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val waitStarted = CountDownLatch(1)
            val waitCancelled = CountDownLatch(1)
            val secondWaitStarted = CountDownLatch(1)
            val waitCount = AtomicInteger(0)
            val mangaAttempts = AtomicInteger(0)
            val mangaRecovered = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    supportsLongPollWait = true,
                    onWaitForChanges = { _, _ ->
                        val invocation = waitCount.incrementAndGet()
                        if (invocation == 1) {
                            waitStarted.countDown()
                            try {
                                delay(30_000)
                            } finally {
                                waitCancelled.countDown()
                            }
                        } else {
                            secondWaitStarted.countDown()
                            delay(30_000)
                        }
                        LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                    },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            when (mangaAttempts.incrementAndGet()) {
                                1 -> throw LatteSyncFailure("timeout", retryable = true)
                                2 -> mangaRecovered.countDown()
                            }
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(waitStarted.await(5, TimeUnit.SECONDS))
                mangaAttempts.get() shouldBe 1

                coordinator.onNetworkSwitched()
                check(waitCancelled.await(5, TimeUnit.SECONDS))
                check(mangaRecovered.await(5, TimeUnit.SECONDS))
                check(secondWaitStarted.await(5, TimeUnit.SECONDS))
                mangaAttempts.get() shouldBe 2
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `backoff preserves pending signal without false backup pass or CPU spin until retry expires`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val mangaAttempts = AtomicInteger(0)
            val firstFail = CountDownLatch(1)
            val secondMangaDone = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                status.reconcileSnapshot(
                    globalIncognito = false,
                    authenticated = true,
                    enabled = true,
                    ready = true,
                    differentProfileOwner = false,
                    capturingOffline = true,
                )
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            if (mangaAttempts.incrementAndGet() == 1) {
                                firstFail.countDown()
                                throw LatteSyncFailure("timeout", retryable = true)
                            }
                            secondMangaDone.countDown()
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(firstFail.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) {
                    status.state.first { it.stacks[Stack.ANIME] == LibrarySyncStatus.CURRENT }
                }

                // Request a backup pass while Manga is in 5s client backoff: must NOT falsely complete.
                val backupWait = async(Dispatchers.Default) { coordinator.awaitCloudBackupSync() }
                delay(250)
                backupWait.isCompleted shouldBe false
                mangaAttempts.get() shouldBe 1

                // Advance clock past 5s backoff and wake Manga: preserved signal runs and backup completes.
                now.addAndGet(10_000L)
                coordinator.onLifecycleOrNetworkChanged()
                check(secondMangaDone.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) { backupWait.await() }
                mangaAttempts.get() shouldBe 2
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `publishRestoreInBackground runs off caller thread and waiters fail fast when stopTransport cancels worker`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val publishThread = AtomicReference<Thread>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val callerExecutor = Executors.newSingleThreadExecutor { Thread(it, "fake-main-thread") }
            val callerDispatcher = callerExecutor.asCoroutineDispatcher()
            try {
                val status = LibrarySyncStatusAggregator()
                status.reconcileSnapshot(
                    globalIncognito = false,
                    authenticated = true,
                    enabled = true,
                    ready = true,
                    differentProfileOwner = false,
                    capturingOffline = true,
                )
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    onSyncStack = { LibrarySyncPass(appliedRevision = 1L, caughtUp = true) },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                withTimeout(5_000) {
                    status.state.first { it.stacks.values.all { s -> s == LibrarySyncStatus.CURRENT } }
                }
                val cut = LibrarySyncRestoreCut(
                    accountId = "acct-1",
                    collectionId = "col-1",
                    stacks = Stack.entries.associateWith {
                        LibrarySyncRestoreCut.WriterCut("epoch-1", "dev-${it.name}", 1L)
                    },
                )
                var callerThread: Thread? = null
                val result = withContext(callerDispatcher) {
                    callerThread = Thread.currentThread()
                    coordinator.publishRestoreInBackground(cut) { _, _ ->
                        publishThread.set(Thread.currentThread())
                        "published"
                    }
                }
                result shouldBe "published"
                (publishThread.get() != callerThread) shouldBe true
                coordinator.stopTransport()
            } finally {
                scope.cancel()
                callerDispatcher.close()
                callerExecutor.shutdownNow()
            }

            // Stopping transport mid-wait wakes both awaitCloudBackupSync and publishRestoreInBackground immediately.
            val blockPass2 = CountDownLatch(1)
            val enteredPass2 = CountDownLatch(1)
            val mangaCalls = AtomicInteger(0)
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                status.reconcileSnapshot(
                    globalIncognito = false,
                    authenticated = true,
                    enabled = true,
                    ready = true,
                    differentProfileOwner = false,
                    capturingOffline = true,
                )
                val (coordinator, connection) = createCoordinator(
                    scope = scope2,
                    now = AtomicLong(1_000L),
                    status = status,
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA && mangaCalls.incrementAndGet() == 2) {
                            enteredPass2.countDown()
                            blockPass2.await(10, TimeUnit.SECONDS)
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                withTimeout(5_000) {
                    status.state.first { it.stacks.values.all { s -> s == LibrarySyncStatus.CURRENT } }
                }
                val cut = LibrarySyncRestoreCut(
                    accountId = "acct-1",
                    collectionId = "col-1",
                    stacks = Stack.entries.associateWith {
                        LibrarySyncRestoreCut.WriterCut("epoch-1", "dev-${it.name}", 1L)
                    },
                )
                val backupWait = async(Dispatchers.Default) {
                    runCatching { coordinator.awaitCloudBackupSync() }.exceptionOrNull()
                }
                val restoreWait = async(Dispatchers.Default) {
                    runCatching { coordinator.publishRestoreInBackground(cut) { _, _ -> "ok" } }.exceptionOrNull()
                }
                check(enteredPass2.await(5, TimeUnit.SECONDS))
                coordinator.stopTransport()

                (withTimeout(2_000) { backupWait.await() } is IllegalStateException) shouldBe true
                (withTimeout(2_000) { restoreWait.await() } is IllegalStateException) shouldBe true
            } finally {
                blockPass2.countDown()
                scope2.cancel()
            }
        }

    @Test
    fun `non-transient circuit breaker requires 3 identical failures ignores context races and resets on recovery`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val online = AtomicBoolean(true)
            val mangaAttempts = AtomicInteger(0)
            val attemptLatches = Array(10) { CountDownLatch(1) }
            val recoveredLatch = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    isOnline = { online.get() },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            val attempt = mangaAttempts.incrementAndGet()
                            if (attempt <= attemptLatches.size) attemptLatches[attempt - 1].countDown()
                            when (attempt) {
                                // 1-2: captive-portal SerializationException & pending-dependency must NOT park.
                                1 -> throw SerializationException("captive portal html")
                                2 -> throw LatteSyncFailure("pending-dependency", retryable = false, httpStatus = 409)
                                // 3-5: context-expiry / owner-changed races must NEVER trip the circuit breaker.
                                3 -> throw IllegalStateException("Incorporation context expired")
                                4 -> throw IllegalStateException("Incorporation context expired")
                                5 -> throw IllegalStateException("Sync owner changed")
                                // 6-8: 3 consecutive identical non-transient failures trip the breaker.
                                6, 7, 8 -> throw LatteSyncFailure(
                                    "invalid-operation",
                                    retryable = false,
                                    httpStatus = 400,
                                )
                                // 9: manual retry probes and still fails once, then 10 succeeds after network switch.
                                9 -> throw LatteSyncFailure("invalid-operation", retryable = false, httpStatus = 400)
                                else -> {
                                    recoveredLatch.countDown()
                                    LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                                }
                            }
                        } else {
                            LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                        }
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                for (i in 0 until 8) {
                    check(attemptLatches[i].await(5, TimeUnit.SECONDS))
                    // Let handleStackError record retry.failed(now) before advancing the fake clock.
                    delay(50)
                    if (i < 7) {
                        now.addAndGet(600_000L)
                        coordinator.requestSync()
                    }
                }
                delay(150)
                mangaAttempts.get() shouldBe 8
                status.state.value.stacks[Stack.MANGA] shouldBe LibrarySyncStatus.FAILED

                // Circuit is now open: time advance + passive foreground/lifecycle wakeups MUST NOT spin or retry.
                now.addAndGet(3_600_000L)
                coordinator.onLifecycleOrNetworkChanged()
                coordinator.requestSync()
                delay(200)
                mangaAttempts.get() shouldBe 8

                // Manual userInitiated retry resets the breaker and probes immediately.
                coordinator.requestSync(Stack.MANGA, userInitiated = true)
                check(attemptLatches[8].await(5, TimeUnit.SECONDS))
                delay(80)
                mangaAttempts.get() shouldBe 9

                // Network switch resets backoff/breaker and allows recovery to CURRENT.
                coordinator.onNetworkSwitched()
                check(recoveredLatch.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) {
                    status.state.first { it.stacks[Stack.MANGA] == LibrarySyncStatus.CURRENT }
                }
                mangaAttempts.get() shouldBe 10
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `zero-progress incomplete materialization backs off instead of spinning at 250ms while progress continues`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val stalledAttempts = AtomicInteger(0)
            val firstStall = CountDownLatch(1)
            val secondStall = CountDownLatch(1)
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                val (coordinator, connection) = createCoordinator(
                    scope = scope1,
                    now = now,
                    status = status,
                    onMaterialize = { stack ->
                        if (stack == Stack.MANGA) {
                            when (stalledAttempts.incrementAndGet()) {
                                1 -> firstStall.countDown()
                                2 -> secondStall.countDown()
                            }
                            RemoteLibraryMaterialization(applied = 0, complete = false, requiresReview = false)
                        } else {
                            RemoteLibraryMaterialization(applied = 0, complete = true, requiresReview = false)
                        }
                    },
                    onSyncStack = { LibrarySyncPass(appliedRevision = 1L, caughtUp = true) },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(firstStall.await(5, TimeUnit.SECONDS))
                // Wait well past 250ms and send passive wakeups: zero-progress stall MUST back off, not spin.
                delay(400)
                coordinator.requestSync()
                delay(150)
                stalledAttempts.get() shouldBe 1
                status.state.value.stacks[Stack.MANGA] shouldBe LibrarySyncStatus.WAITING

                // Advancing past first exponential backoff allows attempt 2, which then backs off further.
                now.addAndGet(10_000L)
                coordinator.requestSync()
                check(secondStall.await(5, TimeUnit.SECONDS))
                delay(50)
                now.addAndGet(5_000L)
                coordinator.requestSync()
                delay(150)
                stalledAttempts.get() shouldBe 2
                coordinator.stopTransport()
            } finally {
                scope1.cancel()
            }

            // Contrast: incomplete materialization with applied > 0 keeps fast 250ms continuation to completion.
            val now2 = AtomicLong(1_000L)
            val progressAttempts = AtomicInteger(0)
            val firstProgress = CountDownLatch(1)
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                val (coordinator, connection) = createCoordinator(
                    scope = scope2,
                    now = now2,
                    status = status,
                    onMaterialize = { stack ->
                        if (stack == Stack.MANGA) {
                            if (progressAttempts.incrementAndGet() == 1) {
                                firstProgress.countDown()
                                RemoteLibraryMaterialization(applied = 32, complete = false, requiresReview = false)
                            } else {
                                RemoteLibraryMaterialization(applied = 10, complete = true, requiresReview = false)
                            }
                        } else {
                            RemoteLibraryMaterialization(applied = 0, complete = true, requiresReview = false)
                        }
                    },
                    onSyncStack = { LibrarySyncPass(appliedRevision = 1L, caughtUp = true) },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(firstProgress.await(5, TimeUnit.SECONDS))
                delay(50)
                now2.addAndGet(250L)
                withTimeout(5_000) {
                    status.state.first { it.stacks[Stack.MANGA] == LibrarySyncStatus.CURRENT }
                }
                progressAttempts.get() shouldBe 2
                coordinator.stopTransport()
            } finally {
                scope2.cancel()
            }
        }

    @Test
    fun `terminal circuit opens immediately stays excluded from long-poll and ignores passive or network wakes`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val mangaAttempts = AtomicInteger(0)
            val firstAttempt = CountDownLatch(1)
            val manualAttempt = CountDownLatch(1)
            val waitStacksSeen = CopyOnWriteArrayList<Set<Stack>>()
            val animeWaitEntered = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    supportsLongPollWait = true,
                    onWaitForChanges = { cursors, _ ->
                        val stacks = cursors.map { it.stack }.toSet()
                        waitStacksSeen.add(stacks)
                        if (stacks == setOf(Stack.ANIME)) animeWaitEntered.countDown()
                        delay(30_000)
                        LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                    },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            when (mangaAttempts.incrementAndGet()) {
                                1 -> {
                                    firstAttempt.countDown()
                                    throw LatteSyncFailure("installation-revoked", retryable = false, httpStatus = 403)
                                }
                                else -> {
                                    manualAttempt.countDown()
                                    LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                                }
                            }
                        } else {
                            LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                        }
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(firstAttempt.await(5, TimeUnit.SECONDS))
                check(animeWaitEntered.await(5, TimeUnit.SECONDS))
                delay(100)
                mangaAttempts.get() shouldBe 1
                status.state.value.stacks[Stack.MANGA] shouldBe LibrarySyncStatus.FAILED
                // Healthy ANIME stack must wait alone; revoked MANGA stack must NEVER enter /v3/wait.
                waitStacksSeen.all { Stack.MANGA !in it } shouldBe true

                // Advancing past probe interval, passive requestSync(stack), and network switch must NOT retry.
                now.addAndGet(HALF_OPEN_CIRCUIT_PROBE_INTERVAL_MS * 2)
                coordinator.requestSync(Stack.MANGA)
                coordinator.onNetworkSwitched()
                coordinator.onLifecycleOrNetworkChanged()
                delay(200)
                mangaAttempts.get() shouldBe 1

                // Explicit userInitiated retry clears the terminal circuit.
                coordinator.requestSync(Stack.MANGA, userInitiated = true)
                check(manualAttempt.await(5, TimeUnit.SECONDS))
                mangaAttempts.get() shouldBe 2
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `pending-dependency open circuit stays on long-poll despite pending outbox and recovers on remote change`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val mangaAttempts = AtomicInteger(0)
            val attemptLatches = Array(3) { CountDownLatch(1) }
            val recoveredLatch = CountDownLatch(1)
            val pendingOutbox = AtomicBoolean(true)
            val mangaWaitObserved = CountDownLatch(1)
            val triggerRemoteChange = CompletableDeferred<Unit>()
            val remoteChangeDelivered = AtomicBoolean(false)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    supportsLongPollWait = true,
                    hasPendingPublication = { stack -> stack == Stack.MANGA && pendingOutbox.get() },
                    onWaitForChanges = { cursors, _ ->
                        val stacks = cursors.map { it.stack }.toSet()
                        if (Stack.MANGA in stacks && !remoteChangeDelivered.get()) {
                            mangaWaitObserved.countDown()
                            triggerRemoteChange.await()
                            if (remoteChangeDelivered.compareAndSet(false, true)) {
                                LibrarySyncWaitResult(
                                    timedOut = false,
                                    stacks = mapOf(
                                        Stack.MANGA to LibrarySyncWaitHint(
                                            stack = Stack.MANGA,
                                            changed = true,
                                            scopeId = "scope-manga",
                                            head = 2L,
                                            epoch = "epoch-1",
                                            dataEpoch = "epoch-1",
                                            privacyGeneration = 0L,
                                            migrationRevision = 0L,
                                        ),
                                    ),
                                )
                            } else {
                                delay(30_000)
                                LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                            }
                        } else {
                            delay(30_000)
                            LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                        }
                    },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            val attempt = mangaAttempts.incrementAndGet()
                            if (attempt <= 3) {
                                attemptLatches[attempt - 1].countDown()
                                throw LatteSyncFailure("pending-dependency", retryable = false, httpStatus = 409)
                            }
                            pendingOutbox.set(false)
                            recoveredLatch.countDown()
                            LibrarySyncPass(appliedRevision = 2L, caughtUp = true)
                        } else {
                            LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                        }
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                for (i in 0 until 3) {
                    check(attemptLatches[i].await(5, TimeUnit.SECONDS))
                    delay(50)
                    if (i < 2) {
                        now.addAndGet(600_000L)
                        coordinator.requestSync()
                    }
                }
                delay(100)
                status.state.value.stacks[Stack.MANGA] shouldBe LibrarySyncStatus.FAILED
                // Passive requestSync(Stack.MANGA) must NOT clear the open circuit or spin.
                coordinator.requestSync(Stack.MANGA)
                delay(150)
                mangaAttempts.get() shouldBe 3

                // MANGA must still be included in /v3/wait even though pendingOutbox == true.
                check(mangaWaitObserved.await(5, TimeUnit.SECONDS))
                triggerRemoteChange.complete(Unit)
                check(recoveredLatch.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) {
                    status.state.first { it.stacks[Stack.MANGA] == LibrarySyncStatus.CURRENT }
                }
                mangaAttempts.get() shouldBe 4
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `captive portal open circuit runs bounded half-open probe only when foregrounded and online`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val foreground = AtomicBoolean(true)
            val mangaAttempts = AtomicInteger(0)
            val attemptLatches = Array(3) { CountDownLatch(1) }
            val probeLatch = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    isForeground = { foreground.get() },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            val attempt = mangaAttempts.incrementAndGet()
                            if (attempt <= 3) {
                                attemptLatches[attempt - 1].countDown()
                                throw SerializationException("captive portal html")
                            }
                            probeLatch.countDown()
                            LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                        } else {
                            LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                        }
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                for (i in 0 until 3) {
                    check(attemptLatches[i].await(5, TimeUnit.SECONDS))
                    delay(50)
                    if (i < 2) {
                        now.addAndGet(600_000L)
                        coordinator.requestSync()
                    }
                }
                delay(100)
                mangaAttempts.get() shouldBe 3

                // Before HALF_OPEN_CIRCUIT_PROBE_INTERVAL_MS elapses, passive wakes do NOT probe.
                now.addAndGet(HALF_OPEN_CIRCUIT_PROBE_INTERVAL_MS - 60_000L)
                coordinator.requestSync(Stack.MANGA)
                delay(150)
                mangaAttempts.get() shouldBe 3

                // Past interval while backgrounded: still does NOT probe.
                foreground.set(false)
                now.addAndGet(120_000L)
                coordinator.onLifecycleOrNetworkChanged()
                delay(150)
                mangaAttempts.get() shouldBe 3

                // Returning to foreground & online triggers the bounded half-open probe and recovers.
                foreground.set(true)
                coordinator.onLifecycleOrNetworkChanged()
                check(probeLatch.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) {
                    status.state.first { it.stacks[Stack.MANGA] == LibrarySyncStatus.CURRENT }
                }
                mangaAttempts.get() shouldBe 4
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `awaitCloudBackupSync and publishRestoreInBackground fail fast when circuit breaker is open`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val firstFailure = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val status = LibrarySyncStatusAggregator()
                status.reconcileSnapshot(
                    globalIncognito = false,
                    authenticated = true,
                    enabled = true,
                    ready = true,
                    differentProfileOwner = false,
                    capturingOffline = true,
                )
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    status = status,
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            firstFailure.countDown()
                            throw LatteSyncFailure("session-revoked", retryable = false, httpStatus = 401)
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(firstFailure.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) {
                    status.state.first { it.stacks[Stack.MANGA] == LibrarySyncStatus.FAILED }
                }
                val cut = LibrarySyncRestoreCut(
                    accountId = "acct-1",
                    collectionId = "col-1",
                    stacks = Stack.entries.associateWith {
                        LibrarySyncRestoreCut.WriterCut("epoch-1", "dev-${it.name}", 1L)
                    },
                )
                val backupError = withTimeout(2_000) {
                    runCatching { coordinator.awaitCloudBackupSync() }.exceptionOrNull()
                }
                val restoreError = withTimeout(2_000) {
                    runCatching { coordinator.publishRestoreInBackground(cut) { _, _ -> "ok" } }.exceptionOrNull()
                }
                (backupError is IllegalStateException) shouldBe true
                (restoreError is IllegalStateException) shouldBe true
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `long-poll drains stale busy signal to coalesce slower sibling and requestDetailSync preserves idle wait`() =
        runBlocking<Unit> {
            val now = AtomicLong(1_000L)
            val waitStacksSeen = CopyOnWriteArrayList<Set<Stack>>()
            val waitEntered = CountDownLatch(1)
            val waitCancelled = CountDownLatch(1)
            val pendingOutbox = AtomicBoolean(false)
            val mangaPasses = AtomicInteger(0)
            val secondMangaDone = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val (coordinator, connection) = createCoordinator(
                    scope = scope,
                    now = now,
                    supportsLongPollWait = true,
                    hasPendingPublication = { stack -> stack == Stack.MANGA && pendingOutbox.get() },
                    onWaitForChanges = { cursors, _ ->
                        waitStacksSeen.add(cursors.map { it.stack }.toSet())
                        waitEntered.countDown()
                        try {
                            delay(25_000)
                        } catch (cancelled: CancellationException) {
                            waitCancelled.countDown()
                            throw cancelled
                        }
                        LibrarySyncWaitResult(timedOut = true, stacks = emptyMap())
                    },
                    onSyncStack = { stack ->
                        if (stack == Stack.MANGA) {
                            val pass = mangaPasses.incrementAndGet()
                            if (pass == 1) {
                                // Exceeds old 500ms coalesce window and relies on draining stale longPollChannel token.
                                delay(700)
                            } else {
                                secondMangaDone.countDown()
                            }
                        }
                        LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
                    },
                )
                coordinator.startTransport(connection, TEST_OWNER)
                check(waitEntered.await(5, TimeUnit.SECONDS))
                // First /v3/wait must already include BOTH stacks (zero subset 499 churn).
                waitStacksSeen.first() shouldBe Stack.entries.toSet()

                // Opening a detail screen with empty outbox must NOT cancel the active /v3/wait.
                coordinator.requestDetailSync(Stack.MANGA)
                delay(200)
                waitCancelled.count shouldBe 1L
                mangaPasses.get() shouldBe 1

                // With a pending local publication, requestDetailSync DOES wake sync and cancel /v3/wait.
                pendingOutbox.set(true)
                coordinator.requestDetailSync(Stack.MANGA)
                waitCancelled.await(2, TimeUnit.SECONDS) shouldBe true
                secondMangaDone.await(2, TimeUnit.SECONDS) shouldBe true
                coordinator.stopTransport()
            } finally {
                scope.cancel()
            }
        }

    private fun createCoordinator(
        scope: CoroutineScope,
        now: AtomicLong,
        status: LibrarySyncStatusAggregator = LibrarySyncStatusAggregator(),
        isForeground: () -> Boolean = { true },
        isOnline: () -> Boolean = { true },
        cloudBackup: CloudBackupService? = null,
        supportsLongPollWait: Boolean = false,
        onWaitForChanges: suspend (List<LibrarySyncWaitCursor>, Int) -> LibrarySyncWaitResult = { _, _ ->
            throw UnsupportedOperationException()
        },
        materializedCount: Int = 0,
        editionsCreated: Int = materializedCount,
        onMaterialize: ((Stack) -> RemoteLibraryMaterialization)? = null,
        onRemoteMaterialized: (Stack) -> Unit = {},
        approvedIncorporation: (Stack) -> Boolean = { true },
        restoringEmptyLibraries: Boolean = false,
        hasPendingPublication: (Stack) -> Boolean = { false },
        hasPendingMigrationRetirement: (Stack) -> Boolean = { false },
        hasPendingMigrationTransfer: (Stack) -> Boolean = { false },
        invalidationToken: suspend (Stack, SyncScope) -> String? = { _, _ -> null },
        onPreviewLocalIncorporation: (Stack) -> LocalIncorporationPreview = { stack ->
            LocalIncorporationPreview(
                scope = SyncScope("col-1", "epoch-1", "dev-${stack.name}"),
                stack = stack,
                fingerprint = "fp",
                entries = emptyList(),
                discrepancies = emptyList(),
                categoryAssociations = emptyList(),
                excludedCount = 0,
                categoryIdentities = emptyMap(),
                canRestoreAutomatically = false,
            )
        },
        onSyncStack: suspend (Stack) -> LibrarySyncPass,
        onSyncStackWithHint: (suspend (Stack, LibrarySyncWaitHint?) -> LibrarySyncPass)? = null,
    ): Pair<LibrarySyncCoordinator, LibrarySyncConnection> {
        val incognitoPref = mockk<Preference<Boolean>> {
            every { get() } returns false
        }
        val basePrefs = mockk<BasePreferences> {
            every { incognitoMode() } returns incognitoPref
        }
        val bindings = mockk<LibrarySyncBindings> {
            coEvery { hasForeignProjection(any(), any()) } returns false
            coEvery { hasApprovedIncorporation(any(), any()) } answers { approvedIncorporation(firstArg()) }
        }
        val savedProfile = LibrarySyncProfile(
            owner = TEST_OWNER,
            enabled = true,
            accountId = "acct-1",
            stacks = Stack.entries.associateWith { SyncScope("col-1", "epoch-1", "dev-${it.name}") },
            restoringEmptyLibraries = restoringEmptyLibraries,
        )
        val profileManager = mockk<LibrarySyncProfileManager> {
            every { profile } returns savedProfile
            every { profileLoaded } returns true
            every { profileWrites } returns Mutex()
            coEvery { saveProfile(any()) } returns Unit
        }
        val captureRepos = ConcurrentHashMap<Stack, SyncDeliveryPersistence>()
        val connection = object : LibrarySyncConnection {
            override val accountId = "acct-1"
            override val collectionId = "col-1"
            override val receiptVerifier = PrivacyReceiptVerifier.Reject
            override val supportsLongPollWait = supportsLongPollWait
            override fun isCurrent() = true
            override suspend fun waitForChanges(
                cursors: List<LibrarySyncWaitCursor>,
                timeoutSeconds: Int,
                isCurrent: () -> Boolean,
            ): LibrarySyncWaitResult = onWaitForChanges(cursors, timeoutSeconds)

            override suspend fun open(stack: Stack, isCurrent: () -> Boolean): LibrarySyncStream {
                val stackScope = SyncScope("col-1", "epoch-1", "dev-${stack.name}")
                return object : LibrarySyncStream {
                    override val scope = stackScope
                    override fun waitCursor(knownRevision: Long) = LibrarySyncWaitCursor(
                        stack = stack,
                        knownRevision = knownRevision,
                        knownPrivacyGeneration = 0L,
                        knownMigrationRevision = 0L,
                        knownEpoch = "epoch-1",
                    )

                    override suspend fun sync(
                        repository: SyncDeliveryPersistence,
                        publish: Boolean,
                        isCurrent: () -> Boolean,
                    ): LibrarySyncPass = onSyncStack(stack)

                    override suspend fun sync(
                        repository: SyncDeliveryPersistence,
                        publish: Boolean,
                        isCurrent: () -> Boolean,
                        waitHint: LibrarySyncWaitHint?,
                        progress: (LibrarySyncProgressUpdate) -> Unit,
                    ): LibrarySyncPass = onSyncStackWithHint?.invoke(stack, waitHint) ?: onSyncStack(stack)
                }
            }
        }
        val coordinator = LibrarySyncCoordinator(
            scope = scope,
            preferences = basePrefs,
            bindings = bindings,
            profileManager = profileManager,
            status = status,
            transportFence = LibrarySyncTransportFence(),
            isForeground = isForeground,
            isOnline = isOnline,
            authorizationRevision = { 1L },
            isPrivate = { false },
            captureAllowed = { true },
            captureGeneration = { 1L },
            captureLoaded = CompletableDeferred(Unit),
            captureRepositories = captureRepos,
            connection = { connection },
            cloudBackup = { cloudBackup },
            ownsCloudBackup = { cloudBackup != null && it === cloudBackup },
            holdSettingsForRestore = { false },
            createRepository = { stack, _, stackScope, _ ->
                mockk<SyncDeliveryPersistence>(
                    moreInterfaces = arrayOf(MigrationTransferPersistence::class),
                ) {
                    val migrations = this as MigrationTransferPersistence
                    every { this@mockk.scope } returns stackScope
                    every { organizationStack } returns stack
                    coEvery { deliveryRevision(any()) } returns 1L
                    coEvery { publicationsConfirmedThrough(any(), any()) } returns true
                    coEvery { nextPublication(any()) } answers {
                        if (hasPendingPublication(stack)) mockk<StoredOperation>() else null
                    }
                    coEvery { prepareDeliveryPrivacy(any()) } returns emptyList()
                    coEvery { migrations.pendingMigrationRetirements(any(), any()) } answers {
                        if (hasPendingMigrationRetirement(stack)) listOf(mockk()) else emptyList()
                    }
                    coEvery { migrations.pendingMigrationTransfers(any(), any()) } answers {
                        if (hasPendingMigrationTransfer(stack)) listOf(mockk()) else emptyList()
                    }
                    coEvery { localIncorporationJobs() } returns emptyList()
                    coEvery { previewLocalIncorporation(any()) } answers { onPreviewLocalIncorporation(stack) }
                    coEvery { priorDeliveryReview(any()) } returns SyncPriorDeliveryReview(
                        awaitingReview = 0,
                        confirmedByAuthority = 0,
                        hasProtectedPending = false,
                    )
                    coEvery { prepareReviewedBackupProjection(any(), any()) } returns true
                    coEvery { materializeRemoteLibrary(any(), any()) } answers {
                        onMaterialize?.invoke(stack) ?: RemoteLibraryMaterialization(
                            applied = materializedCount,
                            complete = true,
                            requiresReview = false,
                            editionsCreated = editionsCreated,
                        )
                    }
                }.also { captureRepos[stack] = it }
            },
            onMountCapture = {},
            onParkCapture = {},
            onBumpCaptureGeneration = {},
            onRefreshConflictSummary = {},
            onReconcile = {},
            onRemoteMaterialized = onRemoteMaterialized,
            invalidationToken = invalidationToken,
            clock = { now.get() },
        )
        return coordinator to connection
    }

    private companion object {
        val TEST_OWNER = librarySyncOwner("acct-1", "col-1")
    }
}
