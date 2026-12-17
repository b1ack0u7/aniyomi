package eu.kanade.tachiyomi.ui.history.anime

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncStatus
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.TabContent
import eu.kanade.presentation.entries.anime.DuplicateAnimeDialog
import eu.kanade.presentation.history.HistoryDeleteAllDialog
import eu.kanade.presentation.history.HistoryDeleteDialog
import eu.kanade.presentation.history.anime.AnimeHistoryScreen
import eu.kanade.tachiyomi.ui.browse.anime.migration.anime.season.MigrateSeasonSelectScreen
import eu.kanade.tachiyomi.ui.browse.anime.migration.search.MigrateAnimeDialog
import eu.kanade.tachiyomi.ui.browse.anime.migration.search.MigrateAnimeDialogScreenModel
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen
import eu.kanade.tachiyomi.ui.history.HistoriesTab
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.sync.HistoryClearScreen
import eu.kanade.tachiyomi.ui.sync.navigateSync
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.atomic.AtomicBoolean

val resumeLastEpisodeSeenEvent = Channel<Unit>()

@Composable
fun Screen.animeHistoryTab(
    context: Context,
    fromMore: Boolean,
): TabContent {
    val snackbarHostState = SnackbarHostState()

    val navigator = LocalNavigator.currentOrThrow
    val screenModel = rememberScreenModel { AnimeHistoryScreenModel() }
    val state by screenModel.state.collectAsState()
    val searchQuery by screenModel.query.collectAsState()

    suspend fun openEpisode(context: Context, episode: Episode?) {
        val playerPreferences: PlayerPreferences by injectLazy()
        val extPlayer = playerPreferences.alwaysUseExternalPlayer().get()
        if (episode != null) {
            MainActivity.startPlayerActivity(context, episode.animeId, episode.id, extPlayer)
        } else {
            snackbarHostState.showSnackbar(context.stringResource(AYMR.strings.no_next_episode))
        }
    }

    val scope = rememberCoroutineScope()
    val navigating = remember { AtomicBoolean(false) }
    val isAllowedHost: (Screen) -> Boolean = { it == HomeScreen || it == HistoriesTab }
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
        titleRes = AYMR.strings.label_anime_history,
        searchEnabled = true,
        content = { contentPadding, _ ->
            AnimeHistoryScreen(
                state = state,
                searchQuery = searchQuery,
                snackbarHostState = snackbarHostState,
                onClickCover = { row ->
                    val host = navigator.lastItem
                    if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                        scope.launch {
                            try {
                                val destination = screenModel.navigation(row)
                                if (destination != null && navigator.lastItem == host) {
                                    navigator.push(destination)
                                }
                            } finally {
                                navigating.set(false)
                            }
                        }
                    }
                },
                onClickResume = { animeId, episodeId ->
                    val host = navigator.lastItem
                    if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                        scope.launch {
                            try {
                                val episode = screenModel.findNextEpisodeForAnime(animeId, episodeId)
                                if (navigator.lastItem == host) {
                                    openEpisode(context, episode)
                                }
                            } finally {
                                navigating.set(false)
                            }
                        }
                    }
                },
                onDialogChange = screenModel::setDialog,
                onClickFavorite = screenModel::addFavorite,
            )

            when (val dialog = state.dialog) {
                is AnimeHistoryScreenModel.Dialog.Delete -> {
                    HistoryDeleteDialog(
                        onDismissRequest = { screenModel.dismissDeletion(dialog) },
                        onDelete = { all ->
                            if (all) {
                                screenModel.removeAllFromHistory(dialog)
                            } else {
                                screenModel.removeFromHistory(dialog)
                            }
                        },
                        isManga = false,
                    )
                }
                is AnimeHistoryScreenModel.Dialog.DeleteAll -> {
                    val syncState = LibrarySyncPlatform.runtime()?.state?.collectAsStateWithLifecycle()?.value
                    val durable = dialog.deletion?.durable == true
                    val bothStacksSynced = durable &&
                        syncState != null &&
                        syncState.enabled &&
                        syncState.ready &&
                        !syncState.profileReadFailed &&
                        !syncState.switchingProfile &&
                        !syncState.differentProfileOwner &&
                        Stack.entries.all { stack ->
                            syncState.stacks[stack] == LibrarySyncStatus.CURRENT
                        }
                    HistoryDeleteAllDialog(
                        onDismissRequest = { screenModel.dismissDeletion(dialog) },
                        onDelete = { screenModel.removeAllHistory(dialog) },
                        syncedHistory = durable,
                        onClearBothLibraries = if (bothStacksSynced) {
                            { navigator.navigateSync(HistoryClearScreen()) }
                        } else {
                            null
                        },
                    )
                }
                is AnimeHistoryScreenModel.Dialog.DuplicateAnime -> {
                    DuplicateAnimeDialog(
                        dismissOnAction = false,
                        onDismissRequest = { screenModel.dismissLibraryDialog(dialog) },
                        onConfirm = {
                            screenModel.confirmDuplicate(dialog)
                        },
                        onOpenAnime = {
                            screenModel.openDuplicate(dialog) { navigator.push(AnimeScreen(dialog.duplicate.id)) }
                        },
                        onMigrate = {
                            screenModel.showMigrateDialog(dialog)
                        },
                    )
                }
                is AnimeHistoryScreenModel.Dialog.ChangeCategory -> {
                    key(dialog.action) {
                        ChangeCategoryDialog(
                            allowEmptySelection = true,
                            dismissOnAction = false,
                            initialSelection = dialog.initialSelection,
                            onDismissRequest = { screenModel.dismissLibraryDialog(dialog) },
                            onEditCategories = {
                                screenModel.leaveForCategories(dialog) { navigator.push(CategoriesTab) }
                            },
                            onConfirm = { include, _ ->
                                screenModel.confirmCategories(dialog, include)
                            },
                        )
                    }
                }
                is AnimeHistoryScreenModel.Dialog.Migrate -> {
                    MigrateAnimeDialog(
                        oldAnime = dialog.oldAnime,
                        newAnime = dialog.newAnime,
                        screenModel = rememberScreenModel(tag = dialog.entry.id) {
                            MigrateAnimeDialogScreenModel()
                        },
                        entry = dialog.entry,
                        onDismissRequest = { screenModel.dismissLibraryDialog(dialog) },
                        onClickTitle = { navigator.push(AnimeScreen(dialog.oldAnime.id)) },
                        onClickSeasons = {
                            navigator.push(MigrateSeasonSelectScreen(dialog.oldAnime, dialog.newAnime))
                        },
                        onPopScreen = {
                            screenModel.dismissLibraryDialog(dialog)
                            navigator.push(AnimeScreen(dialog.newAnime.id))
                        },
                    )
                }
                null -> {}
            }

            LaunchedEffect(state.list) {
                if (state.list != null) {
                    (context as? MainActivity)?.ready = true
                }
            }

            LaunchedEffect(Unit) {
                screenModel.events.collectLatest { e ->
                    when (e) {
                        AnimeHistoryScreenModel.Event.InternalError ->
                            snackbarHostState.showSnackbar(context.stringResource(MR.strings.internal_error))
                        AnimeHistoryScreenModel.Event.HistoryPending ->
                            snackbarHostState.showSnackbar(
                                context.stringResource(AYMR.strings.sync_history_local_pending),
                            )
                        AnimeHistoryScreenModel.Event.HistoryCleared ->
                            snackbarHostState.showSnackbar(context.stringResource(MR.strings.clear_history_completed))
                        is AnimeHistoryScreenModel.Event.OpenEpisode -> openEpisode(context, e.episode)
                    }
                }
            }

            LaunchedEffect(Unit) {
                resumeLastEpisodeSeenEvent.receiveAsFlow().collectLatest {
                    openEpisode(context, screenModel.getNextEpisode())
                }
            }
        },
        actions =
        persistentListOf(
            AppBar.Action(
                title = stringResource(MR.strings.pref_clear_history),
                icon = Icons.Outlined.DeleteSweep,
                onClick = { screenModel.setDialog(AnimeHistoryScreenModel.Dialog.DeleteAll()) },
            ),
        ),
        navigateUp = navigateUp,
    )
}
