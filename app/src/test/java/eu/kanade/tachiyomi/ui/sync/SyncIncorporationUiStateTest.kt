package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.SyncConflictSummary
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncPhase
import eu.kanade.domain.sync.LibrarySyncProgress
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.domain.sync.LibrarySyncStatus
import eu.kanade.domain.sync.LocalIncorporationRunState
import eu.kanade.domain.sync.withPendingLocalChanges
import eu.kanade.domain.sync.withUnavailableSync
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus
import eu.kanade.tachiyomi.ui.more.MoreSyncSummaryState
import eu.kanade.tachiyomi.ui.more.resolveMoreSyncSummaryState
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.i18n.aniyomi.AYMR

class SyncIncorporationUiStateTest {
    private val scope = SyncScope("col-1", "epoch-1", "dev-1")

    private fun connectedState(
        mangaStatus: LibrarySyncStatus = LibrarySyncStatus.CURRENT,
        animeStatus: LibrarySyncStatus = LibrarySyncStatus.CURRENT,
        mangaProgress: LibrarySyncProgress = LibrarySyncProgress(health = LibrarySyncHealth.CURRENT),
        animeProgress: LibrarySyncProgress = LibrarySyncProgress(health = LibrarySyncHealth.CURRENT),
        conflictSummary: SyncConflictSummary = SyncConflictSummary(),
        settingsSync: CloudSettingsSyncStatus = CloudSettingsSyncStatus(),
    ): LibrarySyncState = LibrarySyncState(
        settingsSync = settingsSync,
        authenticated = true,
        enabled = true,
        ready = true,
        stacks = mapOf(
            Stack.MANGA to mangaStatus,
            Stack.ANIME to animeStatus,
        ),
        progress = mapOf(
            Stack.MANGA to mangaProgress,
            Stack.ANIME to animeProgress,
        ),
        conflictSummary = conflictSummary,
    )

    private fun runningJob(stack: Stack, completed: Int, total: Int) = LocalIncorporationJob(
        jobId = "job-${stack.name}",
        scope = scope,
        stack = stack,
        completed = completed,
        total = total,
        status = LocalIncorporationStatus.RUNNING,
    )

    @Test
    fun `running local incorporation shows incorporating progress instead of review pending for manga and anime`() {
        Stack.entries.forEach { stack ->
            val other = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA
            val state = connectedState(
                mangaStatus = if (stack == Stack.MANGA) LibrarySyncStatus.INCORPORATE else LibrarySyncStatus.CURRENT,
                animeStatus = if (stack == Stack.ANIME) LibrarySyncStatus.INCORPORATE else LibrarySyncStatus.CURRENT,
                mangaProgress = if (stack == Stack.MANGA) {
                    LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED)
                } else {
                    LibrarySyncProgress(health = LibrarySyncHealth.CURRENT)
                },
                animeProgress = if (stack == Stack.ANIME) {
                    LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED)
                } else {
                    LibrarySyncProgress(health = LibrarySyncHealth.CURRENT)
                },
            )
            val runState = LocalIncorporationRunState(
                running = true,
                job = runningJob(stack, completed = 112, total = 122),
            )

            val visual = resolveStackOverviewVisualState(state, stack, runState)
            visual shouldBe StackOverviewVisualState.Incorporating(
                StackIncorporationProgress(completed = 112, total = 122),
            )
            (visual as StackOverviewVisualState.Incorporating).progress.hasCounts shouldBe true
            visual.progress.fraction shouldBe (112f / 122f)

            resolveSyncLibraryReviewTabMode(
                state = state,
                stack = stack,
                canShowLibrary = true,
                runState = runState,
            ) shouldBe SyncLibraryReviewTabMode.INCORPORATING

            resolveMoreSyncSummaryState(
                state = state,
                incorporationStates = mapOf(stack to runState, other to LocalIncorporationRunState()),
            ) shouldBe MoreSyncSummaryState.Syncing
        }
    }

    @Test
    fun `running incorporation without job counts falls back to indeterminate incorporating state`() {
        val state = connectedState(
            mangaStatus = LibrarySyncStatus.INCORPORATE,
            mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
        )
        val startingState = LocalIncorporationRunState(running = true, job = null)
        val staleCompleteJob = LocalIncorporationRunState(
            running = true,
            job = runningJob(Stack.MANGA, completed = 10, total = 10).copy(status = LocalIncorporationStatus.COMPLETE),
        )

        listOf(startingState, staleCompleteJob).forEach { runState ->
            val visual = resolveStackOverviewVisualState(state, Stack.MANGA, runState)
            visual shouldBe StackOverviewVisualState.Incorporating(
                StackIncorporationProgress(completed = null, total = null),
            )
            (visual as StackOverviewVisualState.Incorporating).progress.hasCounts shouldBe false
            visual.progress.fraction shouldBe null
        }
    }

    @Test
    fun `idle or failed incorporation keeps review pending and attention states`() {
        val state = connectedState(
            mangaStatus = LibrarySyncStatus.INCORPORATE,
            mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
        )
        val pausedRun = LocalIncorporationRunState(
            running = false,
            job = runningJob(Stack.MANGA, completed = 40, total = 122),
            failed = true,
        )

        listOf(null, LocalIncorporationRunState(), pausedRun).forEach { runState ->
            resolveStackOverviewVisualState(state, Stack.MANGA, runState) shouldBe
                StackOverviewVisualState.SyncProgress(LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED))
            resolveSyncLibraryReviewTabMode(
                state = state,
                stack = Stack.MANGA,
                canShowLibrary = true,
                runState = runState,
            ) shouldBe SyncLibraryReviewTabMode.INCORPORATE_REVIEW
            resolveMoreSyncSummaryState(
                state = state,
                incorporationStates = runState?.let { mapOf(Stack.MANGA to it) }.orEmpty(),
            ) shouldBe MoreSyncSummaryState.Attention
        }
    }

    @Test
    fun `more tab still shows attention when sibling stack needs review or errors or conflicts exist`() {
        val runningManga = LocalIncorporationRunState(
            running = true,
            job = runningJob(Stack.MANGA, completed = 50, total = 122),
        )

        val siblingPendingState = connectedState(
            mangaStatus = LibrarySyncStatus.INCORPORATE,
            animeStatus = LibrarySyncStatus.INCORPORATE,
            mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
            animeProgress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
        )
        resolveMoreSyncSummaryState(
            state = siblingPendingState,
            incorporationStates = mapOf(Stack.MANGA to runningManga),
        ) shouldBe MoreSyncSummaryState.Attention

        val settingsFailedState = connectedState(
            mangaStatus = LibrarySyncStatus.INCORPORATE,
            mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
            settingsSync = CloudSettingsSyncStatus(failed = true),
        )
        resolveMoreSyncSummaryState(
            state = settingsFailedState,
            incorporationStates = mapOf(Stack.MANGA to runningManga),
        ) shouldBe MoreSyncSummaryState.Attention

        val conflictState = connectedState(
            mangaStatus = LibrarySyncStatus.INCORPORATE,
            mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
            conflictSummary = SyncConflictSummary(
                anime = StackConflictSummary(stack = Stack.ANIME, categoryConflictCount = 2),
            ),
        )
        resolveMoreSyncSummaryState(
            state = conflictState,
            incorporationStates = mapOf(Stack.MANGA to runningManga),
        ) shouldBe MoreSyncSummaryState.Conflicts(2)
    }

    @Test
    fun `draining outbox after incorporation finishes shows syncing rather than attention`() {
        val state = connectedState(
            mangaStatus = LibrarySyncStatus.INCORPORATE,
            mangaProgress = LibrarySyncProgress(
                phase = LibrarySyncPhase.PUBLISHING,
                health = LibrarySyncHealth.ACTIVE,
                processed = 100,
                total = 6012,
            ),
        )
        val completedRun = LocalIncorporationRunState(
            running = false,
            job = runningJob(Stack.MANGA, completed = 122, total = 122).copy(
                status = LocalIncorporationStatus.COMPLETE,
            ),
            completedAt = 1_000L,
        )

        resolveStackOverviewVisualState(state, Stack.MANGA, completedRun) shouldBe
            StackOverviewVisualState.SyncProgress(state.progress.getValue(Stack.MANGA))
        resolveMoreSyncSummaryState(
            state = state,
            incorporationStates = mapOf(Stack.MANGA to completedRun),
        ) shouldBe MoreSyncSummaryState.Syncing
    }

    @Test
    fun `disconnected and delivery review suppress incorporating state while global incognito does not`() {
        val runningManga = LocalIncorporationRunState(
            running = true,
            job = runningJob(Stack.MANGA, completed = 12, total = 20),
        )

        val incognitoState = connectedState(
            mangaStatus = LibrarySyncStatus.INCORPORATE,
            mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
        ).copy(globalIncognito = true)
        activeLocalIncorporationProgress(incognitoState, Stack.MANGA, runningManga) shouldBe
            StackIncorporationProgress(completed = 12, total = 20)

        val deliveryReviewState = connectedState(
            mangaStatus = LibrarySyncStatus.REVIEW_PENDING,
            mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
        )
        activeLocalIncorporationProgress(deliveryReviewState, Stack.MANGA, runningManga) shouldBe null
        resolveSyncLibraryReviewTabMode(
            state = deliveryReviewState,
            stack = Stack.MANGA,
            canShowLibrary = true,
            runState = runningManga,
        ) shouldBe SyncLibraryReviewTabMode.DELIVERY_REVIEW
        resolveMoreSyncSummaryState(
            state = deliveryReviewState,
            incorporationStates = mapOf(Stack.MANGA to runningManga),
        ) shouldBe MoreSyncSummaryState.Attention

        val disconnectedState = connectedState(
            mangaStatus = LibrarySyncStatus.INCORPORATE,
            mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
        ).copy(enabled = false)
        activeLocalIncorporationProgress(disconnectedState, Stack.MANGA, runningManga) shouldBe null
        resolveSyncLibraryReviewTabMode(
            state = disconnectedState,
            stack = Stack.MANGA,
            canShowLibrary = true,
            runState = runningManga,
        ) shouldBe SyncLibraryReviewTabMode.DISCONNECTED
    }

    @Test
    fun `waiting status displays retrying label when progress health is retrying`() {
        LibrarySyncStatus.WAITING.labelFor(LibrarySyncProgress(health = LibrarySyncHealth.RETRYING)) shouldBe
            AYMR.strings.sync_status_retrying
        LibrarySyncStatus.WAITING.labelFor(LibrarySyncProgress(health = LibrarySyncHealth.ACTIVE)) shouldBe
            AYMR.strings.sync_library_waiting
        LibrarySyncStatus.CURRENT.labelFor(LibrarySyncProgress(health = LibrarySyncHealth.RETRYING)) shouldBe
            AYMR.strings.sync_manage_current
    }

    @Test
    fun `syncConnectionLabel surfaces session expired when account status is unauthenticated`() {
        val expiredState = LibrarySyncState(
            authenticated = false,
            enabled = true,
            ready = true,
            capturingOffline = true,
        )
        syncConnectionLabel(expiredState, "unauthenticated") shouldBe AYMR.strings.sync_v3_session_expired
        syncConnectionLabel(expiredState, "disconnected") shouldBe AYMR.strings.sync_library_offline
    }

    @Test
    fun `visibleIncorporationJobs keeps active jobs and collapses duplicate completed banners`() {
        val complete1 = LocalIncorporationJob(
            jobId = "job-1",
            scope = scope,
            stack = Stack.MANGA,
            completed = 10,
            total = 10,
            status = LocalIncorporationStatus.COMPLETE,
        )
        val complete2 = LocalIncorporationJob(
            jobId = "job-2",
            scope = scope,
            stack = Stack.MANGA,
            completed = 20,
            total = 20,
            status = LocalIncorporationStatus.COMPLETE,
        )
        val running = runningJob(Stack.MANGA, completed = 5, total = 15)

        visibleIncorporationJobs(listOf(complete1, complete2)) shouldBe listOf(complete2)
        visibleIncorporationJobs(listOf(complete1, running, complete2)) shouldBe listOf(running, complete2)
    }

    @Test
    fun `review action stays mounted for review required and transient checks while hiding during active transfer`() {
        shouldShowReviewAction(
            LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
            LibrarySyncStatus.INCORPORATE,
        ) shouldBe true
        shouldShowReviewAction(
            LibrarySyncProgress(phase = LibrarySyncPhase.CHECKING, health = LibrarySyncHealth.ACTIVE),
            LibrarySyncStatus.INCORPORATE,
        ) shouldBe true
        shouldShowReviewAction(
            LibrarySyncProgress(phase = LibrarySyncPhase.PREPARING, health = LibrarySyncHealth.ACTIVE),
            LibrarySyncStatus.REVIEW_PENDING,
        ) shouldBe true
        shouldShowReviewAction(
            LibrarySyncProgress(
                phase = LibrarySyncPhase.PUBLISHING,
                health = LibrarySyncHealth.ACTIVE,
                processed = 10,
                total = 50,
            ),
            LibrarySyncStatus.INCORPORATE,
        ) shouldBe false
        shouldShowReviewAction(
            LibrarySyncProgress(health = LibrarySyncHealth.CURRENT),
            LibrarySyncStatus.CURRENT,
        ) shouldBe false
    }

    @Test
    fun `more tab distinguishes clean offline from dirty offline waiting for connection`() {
        val cleanOffline = connectedState().withUnavailableSync(online = false)
        resolveMoreSyncSummaryState(cleanOffline) shouldBe MoreSyncSummaryState.Synced

        val incognitoOnline = connectedState().copy(globalIncognito = true)
        resolveMoreSyncSummaryState(incognitoOnline) shouldBe MoreSyncSummaryState.Synced

        val incognitoCleanOffline = connectedState().copy(globalIncognito = true).withUnavailableSync(online = false)
        resolveMoreSyncSummaryState(incognitoCleanOffline) shouldBe MoreSyncSummaryState.Synced

        Stack.entries.forEach { stack ->
            val dirtyOffline = connectedState()
                .withPendingLocalChanges(stack)
                .withUnavailableSync(online = false)
            resolveMoreSyncSummaryState(dirtyOffline) shouldBe MoreSyncSummaryState.WaitingForConnection
        }

        val dirtyIncognitoOffline = connectedState()
            .copy(globalIncognito = true)
            .withPendingLocalChanges(Stack.ANIME)
            .withUnavailableSync(online = false)
        resolveMoreSyncSummaryState(dirtyIncognitoOffline) shouldBe MoreSyncSummaryState.WaitingForConnection
    }

    @Test
    fun `more tab preserves conflicts attention and syncing precedence over waiting for connection`() {
        val dirtyManga = connectedState(
            mangaStatus = LibrarySyncStatus.WAITING,
            mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.WAITING_CONNECTION),
        )

        resolveMoreSyncSummaryState(
            dirtyManga.copy(
                conflictSummary = SyncConflictSummary(
                    anime = StackConflictSummary(stack = Stack.ANIME, categoryConflictCount = 1),
                ),
            ),
        ) shouldBe MoreSyncSummaryState.Conflicts(1)

        listOf(
            LibrarySyncStatus.FAILED to LibrarySyncProgress(health = LibrarySyncHealth.FAILED),
            LibrarySyncStatus.REVIEW_PENDING to LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
            LibrarySyncStatus.INCORPORATE to LibrarySyncProgress(health = LibrarySyncHealth.REVIEW_REQUIRED),
        ).forEach { (animeStatus, animeProgress) ->
            resolveMoreSyncSummaryState(
                connectedState(
                    mangaStatus = LibrarySyncStatus.WAITING,
                    mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.WAITING_CONNECTION),
                    animeStatus = animeStatus,
                    animeProgress = animeProgress,
                ),
            ) shouldBe MoreSyncSummaryState.Attention
        }

        resolveMoreSyncSummaryState(
            dirtyManga.copy(settingsSync = CloudSettingsSyncStatus(failed = true)),
        ) shouldBe MoreSyncSummaryState.Attention

        resolveMoreSyncSummaryState(
            connectedState(
                mangaStatus = LibrarySyncStatus.WAITING,
                mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.WAITING_CONNECTION),
                animeStatus = LibrarySyncStatus.WAITING,
                animeProgress = LibrarySyncProgress(
                    phase = LibrarySyncPhase.PUBLISHING,
                    health = LibrarySyncHealth.ACTIVE,
                ),
            ),
        ) shouldBe MoreSyncSummaryState.Syncing

        resolveMoreSyncSummaryState(
            connectedState(
                mangaStatus = LibrarySyncStatus.CURRENT,
                mangaProgress = LibrarySyncProgress(health = LibrarySyncHealth.WAITING_CONNECTION),
            ),
        ) shouldBe MoreSyncSummaryState.Synced
    }
}
