package eu.kanade.tachiyomi.ui.updates.anime

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.FlipToBack
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.showExternalPlayerIncognitoBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.NavigatorAdaptiveSheet
import eu.kanade.presentation.components.TabContent
import eu.kanade.presentation.entries.anime.EpisodeOptionsDialogScreen
import eu.kanade.presentation.updates.UpdatesDeleteConfirmationDialog
import eu.kanade.presentation.updates.anime.AnimeUpdateScreen
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.anime.toAnimeMessage
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.updates.UpdatesTab
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import mihon.feature.upcoming.anime.UpcomingAnimeScreen
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun Screen.animeUpdatesTab(
    context: Context,
    fromMore: Boolean,
): TabContent {
    val navigator = LocalNavigator.currentOrThrow
    val screenModel = rememberScreenModel { AnimeUpdatesScreenModel() }
    val scope = rememberCoroutineScope()
    val navigating = remember { AtomicBoolean(false) }
    val isAllowedHost: (Screen) -> Boolean = { it == HomeScreen || it == UpdatesTab }
    val state by screenModel.state.collectAsState()

    val isUpdating by AnimeLibraryUpdateJob.isRunningFlow(context).collectAsState(initial = false)
    val updateProgress by AnimeLibraryUpdateJob.progress.collectAsState()

    LaunchedEffect(Unit) {
        AnimeLibraryUpdateJob.summaries.collect {
            // Replaces the "updating" message instead of queueing behind it
            screenModel.snackbarHostState.currentSnackbarData?.dismiss()
            screenModel.snackbarHostState.showSnackbar(it.toAnimeMessage(context))
        }
    }

    val navigateUp: (() -> Unit)? = if (fromMore) {
        {
            if (navigator.lastItem == HomeScreen) {
                scope.launch { HomeScreen.openTab(HomeScreen.Tab.AnimeLib()) }
            } else {
                navigator.pop()
            }
        }
    } else {
        null
    }

    suspend fun openEpisode(updateItem: AnimeUpdatesItem, altPlayer: Boolean = false, host: Screen) {
        val playerPreferences: PlayerPreferences by injectLazy()
        val private = screenModel.isPrivateNavigation(updateItem) ?: run {
            showStaleViewBlocked(context)
            return
        }
        val update = updateItem.update
        val extPlayer = playerPreferences.alwaysUseExternalPlayer().get() != altPlayer
        if (private) {
            if (extPlayer) {
                showExternalPlayerIncognitoBlocked(context)
                return
            }
            val request = screenModel.progressLaunch(updateItem) {
                showStaleViewBlocked(context)
            } ?: return
            try {
                withUIContext {
                    if (navigator.lastItem == host) {
                        context.startActivity(
                            android.content.Intent(
                                context,
                                eu.kanade.tachiyomi.ui.player.PlayerActivity::class.java,
                            ).setAction(eu.kanade.domain.sync.PrivateProgressLaunches.ACTION),
                        )
                    } else {
                        eu.kanade.domain.sync.PrivateProgressLaunches.cancel(request)
                    }
                }
            } catch (error: Exception) {
                eu.kanade.domain.sync.PrivateProgressLaunches.cancel(request)
                throw error
            }
        } else if (screenModel.navigation(updateItem) != null) {
            if (withUIContext { navigator.lastItem == host }) {
                MainActivity.startPlayerActivity(
                    context,
                    update.animeId,
                    update.episodeId,
                    extPlayer,
                    sourceId = update.sourceId,
                )
            }
        } else {
            showStaleViewBlocked(context)
        }
    }

    return TabContent(
        titleRes = AYMR.strings.label_anime_updates,
        searchEnabled = false,
        content = { contentPadding, _ ->
            AnimeUpdateScreen(
                state = state,
                snackbarHostState = screenModel.snackbarHostState,
                lastUpdated = screenModel.lastUpdated,
                isRefreshing = isUpdating,
                updateProgress = updateProgress,
                onClickCover = { item ->
                    val host = navigator.lastItem
                    if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                        scope.launchIO {
                            try {
                                val destination = screenModel.navigation(item)
                                if (destination != null) {
                                    withUIContext {
                                        if (navigator.lastItem == host) {
                                            navigator.push(destination)
                                        }
                                    }
                                } else {
                                    showStaleViewBlocked(context)
                                }
                            } finally {
                                navigating.set(false)
                            }
                        }
                    }
                },
                onSelectAll = screenModel::toggleAllSelection,
                onInvertSelection = screenModel::invertSelection,
                onUpdateLibrary = screenModel::updateLibrary,
                onDownloadEpisode = screenModel::downloadEpisodes,
                onMultiBookmarkClicked = screenModel::bookmarkUpdates,
                onMultiFillermarkClicked = screenModel::fillermarkUpdates,
                onMultiMarkAsSeenClicked = screenModel::markUpdatesSeen,
                onMultiDeleteClicked = screenModel::showConfirmDeleteEpisodes,
                onUpdateSelected = screenModel::toggleSelection,
                onOpenEpisode = { updateItem: AnimeUpdatesItem, altPlayer: Boolean ->
                    val host = navigator.lastItem
                    if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                        scope.launchIO {
                            try {
                                openEpisode(updateItem, altPlayer, host)
                            } finally {
                                navigating.set(false)
                            }
                        }
                    }
                    Unit
                },
            )

            val onDismissDialog = { screenModel.setDialog(null) }
            when (val dialog = state.dialog) {
                is AnimeUpdatesScreenModel.Dialog.DeleteConfirmation -> {
                    UpdatesDeleteConfirmationDialog(
                        onDismissRequest = onDismissDialog,
                        onConfirm = { screenModel.deleteEpisodes(dialog.toDelete) },
                        isManga = false,
                    )
                }
                is AnimeUpdatesScreenModel.Dialog.ShowQualities -> {
                    EpisodeOptionsDialogScreen.onDismissDialog = onDismissDialog
                    NavigatorAdaptiveSheet(
                        screen = EpisodeOptionsDialogScreen(
                            useExternalDownloader = screenModel.useExternalDownloader,
                            requiresPublicAction = true,
                            publicAction = screenModel.qualityAction(dialog.item),
                            episodeTitle = dialog.episodeTitle,
                            episodeId = dialog.episodeId,
                            animeId = dialog.animeId,
                            sourceId = dialog.sourceId,
                        ),
                        onDismissRequest = onDismissDialog,
                    )
                }
                null -> {}
            }

            LaunchedEffect(Unit) {
                screenModel.events.collectLatest { event ->
                    when (event) {
                        AnimeUpdatesScreenModel.Event.InternalError -> screenModel.snackbarHostState.showSnackbar(
                            context.stringResource(
                                MR.strings.internal_error,
                            ),
                        )
                        is AnimeUpdatesScreenModel.Event.LibraryUpdateTriggered -> {
                            val msg = if (event.started) {
                                MR.strings.updating_library
                            } else {
                                MR.strings.update_already_running
                            }
                            screenModel.snackbarHostState.showSnackbar(context.stringResource(msg))
                        }
                    }
                }
            }

            LaunchedEffect(state.selectionMode) {
                HomeScreen.showBottomNav(!state.selectionMode)
            }

            LaunchedEffect(state.isLoading) {
                if (!state.isLoading) {
                    (context as? MainActivity)?.ready = true
                }
            }
            DisposableEffect(Unit) {
                screenModel.resetNewUpdatesCount()

                onDispose {
                    screenModel.resetNewUpdatesCount()
                }
            }
        },
        actions =
        if (screenModel.state.collectAsState().value.selected.isNotEmpty()) {
            persistentListOf(
                AppBar.Action(
                    title = stringResource(MR.strings.action_select_all),
                    icon = Icons.Outlined.SelectAll,
                    onClick = { screenModel.toggleAllSelection(true) },
                ),
                AppBar.Action(
                    title = stringResource(MR.strings.action_select_inverse),
                    icon = Icons.Outlined.FlipToBack,
                    onClick = { screenModel.invertSelection() },
                ),
            )
        } else {
            persistentListOf(
                AppBar.Action(
                    title = stringResource(MR.strings.action_view_upcoming),
                    icon = Icons.Outlined.CalendarMonth,
                    onClick = {
                        val host = navigator.lastItem
                        if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                            try {
                                if (navigator.lastItem == host) {
                                    navigator.push(UpcomingAnimeScreen())
                                }
                            } finally {
                                navigating.set(false)
                            }
                        }
                    },
                ),
                AppBar.Action(
                    title = stringResource(MR.strings.action_update_library),
                    icon = Icons.Outlined.Refresh,
                    onClick = { screenModel.updateLibrary() },
                ),
            )
        },
        navigateUp = navigateUp,
    )
}
