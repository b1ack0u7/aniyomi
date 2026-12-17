package eu.kanade.tachiyomi.ui.more

import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.res.rememberAnimatedVectorPainter
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.LocalTabNavigator
import cafe.adriel.voyager.navigator.tab.TabOptions
import eu.kanade.core.preference.asState
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.domain.sync.LibrarySyncStatus
import eu.kanade.domain.sync.LocalIncorporationRunState
import eu.kanade.presentation.more.MoreScreen
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.download.DownloadsTab
import eu.kanade.tachiyomi.ui.setting.PlayerSettingsScreen
import eu.kanade.tachiyomi.ui.setting.SettingsScreen
import eu.kanade.tachiyomi.ui.stats.StatsTab
import eu.kanade.tachiyomi.ui.storage.StorageTab
import eu.kanade.tachiyomi.ui.sync.ManageLibrarySyncScreen
import eu.kanade.tachiyomi.ui.sync.activeLocalIncorporationProgress
import eu.kanade.tachiyomi.ui.sync.connected
import eu.kanade.tachiyomi.ui.sync.navigateSync
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

data object MoreTab : Tab {

    override val options: TabOptions
        @Composable
        get() {
            val isSelected = LocalTabNavigator.current.current.key == key
            val image = AnimatedImageVector.animatedVectorResource(R.drawable.anim_more_enter)
            return TabOptions(
                index = 4u,
                title = stringResource(MR.strings.label_more),
                icon = rememberAnimatedVectorPainter(image, isSelected),
            )
        }

    override suspend fun onReselect(navigator: Navigator) {
        navigator.push(SettingsScreen())
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel { MoreScreenModel() }
        val downloadQueueState by screenModel.downloadQueueState.collectAsState()
        val syncRuntime = LibrarySyncPlatform.runtime()
        val syncState = syncRuntime?.state?.collectAsStateWithLifecycle()?.value
        val incorporationStates = syncRuntime?.localIncorporationState?.collectAsStateWithLifecycle()?.value.orEmpty()
        val showSync = LibrarySyncPlatform.available
        val syncSubtitle = if (showSync) moreSyncSummary(syncState, incorporationStates) else null
        val navStyle = currentNavigationStyle()
        MoreScreen(
            downloadQueueStateProvider = { downloadQueueState },
            downloadedOnly = screenModel.downloadedOnly,
            onDownloadedOnlyChange = { screenModel.downloadedOnly = it },
            incognitoMode = screenModel.incognitoMode,
            onIncognitoModeChange = { screenModel.incognitoMode = it },
            navStyle = navStyle,
            onClickAlt = { navigator.push(navStyle.moreTab) },
            onClickDownloadQueue = { navigator.push(DownloadsTab) },
            onClickCategories = { navigator.push(CategoriesTab) },
            showSync = showSync,
            syncSubtitle = syncSubtitle,
            onClickSync = { navigator.navigateSync(ManageLibrarySyncScreen()) },
            onClickStats = { navigator.push(StatsTab) },
            onClickStorage = { navigator.push(StorageTab) },
            onClickDataAndStorage = { navigator.push(SettingsScreen(SettingsScreen.Destination.DataAndStorage)) },
            onClickPlayerSettings = { navigator.push(PlayerSettingsScreen(mainSettings = false)) },
            onClickSettings = { navigator.push(SettingsScreen()) },
            onClickAbout = { navigator.push(SettingsScreen(SettingsScreen.Destination.About)) },
        )
    }
}

private class MoreScreenModel(
    private val downloadManager: MangaDownloadManager = Injekt.get(),
    private val animeDownloadManager: AnimeDownloadManager = Injekt.get(),
    preferences: BasePreferences = Injekt.get(),
) : ScreenModel {

    var downloadedOnly by preferences.downloadedOnly().asState(screenModelScope)
    var incognitoMode by preferences.incognitoMode().asState(screenModelScope)

    private var _downloadQueueState: MutableStateFlow<DownloadQueueState> = MutableStateFlow(
        DownloadQueueState.Stopped,
    )
    val downloadQueueState: StateFlow<DownloadQueueState> = _downloadQueueState.asStateFlow()

    init {
        // Handle running/paused status change and queue progress updating
        screenModelScope.launchIO {
            combine(
                downloadManager.isDownloaderRunning,
                downloadManager.queueState,
            ) { isRunningManga, mangaDownloadQueue -> Pair(isRunningManga, mangaDownloadQueue.size) }
                .collectLatest { (isDownloadingManga, mangaDownloadQueueSize) ->
                    combine(
                        animeDownloadManager.isDownloaderRunning,
                        animeDownloadManager.queueState,
                    ) { isRunningAnime, animeDownloadQueue ->
                        Pair(
                            isRunningAnime,
                            animeDownloadQueue.size,
                        )
                    }
                        .collectLatest { (isDownloadingAnime, animeDownloadQueueSize) ->
                            val isDownloading = isDownloadingAnime || isDownloadingManga
                            val downloadQueueSize = mangaDownloadQueueSize + animeDownloadQueueSize
                            val pendingDownloadExists = downloadQueueSize != 0
                            _downloadQueueState.value = when {
                                !pendingDownloadExists -> DownloadQueueState.Stopped
                                !isDownloading -> DownloadQueueState.Paused(downloadQueueSize)
                                else -> DownloadQueueState.Downloading(downloadQueueSize)
                            }
                        }
                }
        }
    }
}

sealed interface DownloadQueueState {
    data object Stopped : DownloadQueueState
    data class Paused(val pending: Int) : DownloadQueueState
    data class Downloading(val pending: Int) : DownloadQueueState
}

internal sealed interface MoreSyncSummaryState {
    data object Disconnected : MoreSyncSummaryState
    data object Attention : MoreSyncSummaryState
    data object Syncing : MoreSyncSummaryState
    data object WaitingForConnection : MoreSyncSummaryState
    data object Paused : MoreSyncSummaryState
    data object Synced : MoreSyncSummaryState
    data class Conflicts(val count: Int) : MoreSyncSummaryState
}

internal fun resolveMoreSyncSummaryState(
    state: LibrarySyncState?,
    incorporationStates: Map<Stack, LocalIncorporationRunState> = emptyMap(),
): MoreSyncSummaryState {
    if (state == null) {
        return MoreSyncSummaryState.Disconnected
    }
    if (state.profileReadFailed || state.differentProfileOwner) {
        return MoreSyncSummaryState.Attention
    }
    if (state.switchingProfile) {
        return MoreSyncSummaryState.Syncing
    }
    if (!state.authenticated || !state.enabled) {
        return MoreSyncSummaryState.Disconnected
    }
    val totalConflicts = state.conflictSummary.totalConflicts
    if (totalConflicts > 0) {
        return MoreSyncSummaryState.Conflicts(totalConflicts)
    }
    val activeIncorporatingStacks = Stack.entries.filterTo(mutableSetOf()) { stack ->
        activeLocalIncorporationProgress(state, stack, incorporationStates[stack]) != null
    }
    val needsAttention = Stack.entries.any { stack ->
        val stackStatus = state.stacks[stack]
        val stackProgress = state.progress[stack]
        val incorporating = stack in activeIncorporatingStacks
        val stackWorking = stackProgress != null && stackProgress.working && !stackProgress.displayCurrent
        val statusNeedsAttention = when (stackStatus) {
            LibrarySyncStatus.INCORPORATE -> !incorporating && !stackWorking
            LibrarySyncStatus.REVIEW_PENDING,
            LibrarySyncStatus.FAILED,
            -> true
            else -> false
        }
        val healthNeedsAttention = when (stackProgress?.health) {
            LibrarySyncHealth.REVIEW_REQUIRED -> !incorporating
            LibrarySyncHealth.FAILED,
            LibrarySyncHealth.SIGN_IN_REQUIRED,
            -> true
            else -> false
        }
        statusNeedsAttention || healthNeedsAttention
    } ||
        state.settingsSync.failed
    if (needsAttention) {
        return MoreSyncSummaryState.Attention
    }
    val syncing = !state.ready ||
        state.settingsSyncChecking ||
        activeIncorporatingStacks.isNotEmpty() ||
        state.progress.values.any {
            (it.working && !it.displayCurrent) || it.health == LibrarySyncHealth.RETRYING
        }
    if (syncing) {
        return MoreSyncSummaryState.Syncing
    }
    val waitingForConnection = Stack.entries.any { stack ->
        state.stacks[stack] == LibrarySyncStatus.WAITING &&
            state.progress[stack]?.health == LibrarySyncHealth.WAITING_CONNECTION
    }
    if (waitingForConnection) {
        return MoreSyncSummaryState.WaitingForConnection
    }
    return if (state.connected) {
        MoreSyncSummaryState.Synced
    } else {
        MoreSyncSummaryState.Disconnected
    }
}

@Composable
private fun moreSyncSummary(
    state: LibrarySyncState?,
    incorporationStates: Map<Stack, LocalIncorporationRunState> = emptyMap(),
): String = when (val summary = resolveMoreSyncSummaryState(state, incorporationStates)) {
    MoreSyncSummaryState.Disconnected -> stringResource(AYMR.strings.sync_more_summary_disconnected)
    MoreSyncSummaryState.Attention -> stringResource(AYMR.strings.sync_more_summary_attention)
    MoreSyncSummaryState.Syncing -> stringResource(AYMR.strings.sync_more_summary_syncing)
    MoreSyncSummaryState.WaitingForConnection -> stringResource(AYMR.strings.sync_status_waiting_connection)
    MoreSyncSummaryState.Paused -> stringResource(AYMR.strings.sync_more_summary_paused)
    MoreSyncSummaryState.Synced -> stringResource(AYMR.strings.sync_more_summary_synced)
    is MoreSyncSummaryState.Conflicts -> if (summary.count == 1) {
        stringResource(AYMR.strings.sync_conflicts_need_review_one)
    } else {
        stringResource(AYMR.strings.sync_conflicts_need_review_other, summary.count)
    }
}
