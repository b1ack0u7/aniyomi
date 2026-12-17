package eu.kanade.tachiyomi.ui.updates.manga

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
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.TabContent
import eu.kanade.presentation.updates.UpdatesDeleteConfirmationDialog
import eu.kanade.presentation.updates.manga.MangaUpdateScreen
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.manga.toMangaMessage
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.updates.UpdatesTab
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import mihon.feature.upcoming.manga.UpcomingMangaScreen
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun Screen.mangaUpdatesTab(
    context: Context,
    fromMore: Boolean,
): TabContent {
    val navigator = LocalNavigator.currentOrThrow
    val screenModel = rememberScreenModel { MangaUpdatesScreenModel() }
    val state by screenModel.state.collectAsState()

    val isUpdating by MangaLibraryUpdateJob.isRunningFlow(context).collectAsState(initial = false)
    val updateProgress by MangaLibraryUpdateJob.progress.collectAsState()

    LaunchedEffect(Unit) {
        MangaLibraryUpdateJob.summaries.collect {
            // Replaces the "updating" message instead of queueing behind it
            screenModel.snackbarHostState.currentSnackbarData?.dismiss()
            screenModel.snackbarHostState.showSnackbar(it.toMangaMessage(context))
        }
    }

    val scope = rememberCoroutineScope()
    val navigating = remember { AtomicBoolean(false) }
    val isAllowedHost: (Screen) -> Boolean = { it == HomeScreen || it == UpdatesTab }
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

    return TabContent(
        titleRes = AYMR.strings.label_updates,
        searchEnabled = false,
        content = { contentPadding, _ ->
            MangaUpdateScreen(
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
                onDownloadChapter = screenModel::downloadChapters,
                onMultiBookmarkClicked = screenModel::bookmarkUpdates,
                onMultiMarkAsReadClicked = screenModel::markUpdatesRead,
                onMultiDeleteClicked = screenModel::showConfirmDeleteChapters,
                onUpdateSelected = screenModel::toggleSelection,
                onOpenChapter = { item ->
                    val host = navigator.lastItem
                    if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                        scope.launchIO {
                            try {
                                val private = screenModel.isPrivateNavigation(item) ?: run {
                                    showStaleViewBlocked(context)
                                    return@launchIO
                                }
                                if (private) {
                                    val request = screenModel.progressLaunch(item) {
                                        showStaleViewBlocked(context)
                                    } ?: return@launchIO
                                    try {
                                        withUIContext {
                                            if (navigator.lastItem == host) {
                                                context.startActivity(
                                                    android.content.Intent(context, ReaderActivity::class.java)
                                                        .setAction(PrivateProgressLaunches.ACTION),
                                                )
                                            } else {
                                                PrivateProgressLaunches.cancel(request)
                                            }
                                        }
                                    } catch (error: Exception) {
                                        PrivateProgressLaunches.cancel(request)
                                        throw error
                                    }
                                } else if (screenModel.navigation(item) != null) {
                                    withUIContext {
                                        if (navigator.lastItem == host) {
                                            context.startActivity(
                                                ReaderActivity.newIntent(
                                                    context,
                                                    item.update.mangaId,
                                                    item.update.chapterId,
                                                    sourceId = item.update.sourceId,
                                                ),
                                            )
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
                    Unit
                },
            )

            val onDismissDialog = { screenModel.setDialog(null) }
            when (val dialog = state.dialog) {
                is MangaUpdatesScreenModel.Dialog.DeleteConfirmation -> {
                    UpdatesDeleteConfirmationDialog(
                        onDismissRequest = onDismissDialog,
                        onConfirm = { screenModel.deleteChapters(dialog.toDelete) },
                        isManga = true,
                    )
                }
                null -> {}
            }

            LaunchedEffect(Unit) {
                screenModel.events.collectLatest { event ->
                    when (event) {
                        MangaUpdatesScreenModel.Event.InternalError -> screenModel.snackbarHostState.showSnackbar(
                            context.stringResource(
                                MR.strings.internal_error,
                            ),
                        )
                        is MangaUpdatesScreenModel.Event.LibraryUpdateTriggered -> {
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
                                    navigator.push(UpcomingMangaScreen())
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
