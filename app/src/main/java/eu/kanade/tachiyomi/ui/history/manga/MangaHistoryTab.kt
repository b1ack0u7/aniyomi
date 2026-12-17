package eu.kanade.tachiyomi.ui.history.manga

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
import eu.kanade.presentation.entries.manga.DuplicateMangaDialog
import eu.kanade.presentation.history.HistoryDeleteAllDialog
import eu.kanade.presentation.history.HistoryDeleteDialog
import eu.kanade.presentation.history.manga.MangaHistoryScreen
import eu.kanade.tachiyomi.ui.browse.manga.migration.search.MigrateMangaDialog
import eu.kanade.tachiyomi.ui.browse.manga.migration.search.MigrateMangaDialogScreenModel
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreen
import eu.kanade.tachiyomi.ui.history.HistoriesTab
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.sync.HistoryClearScreen
import eu.kanade.tachiyomi.ui.sync.navigateSync
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.concurrent.atomic.AtomicBoolean

val resumeLastChapterReadEvent = Channel<Unit>()

@Composable
fun Screen.mangaHistoryTab(
    context: Context,
    fromMore: Boolean,
): TabContent {
    val snackbarHostState = SnackbarHostState()

    val navigator = LocalNavigator.currentOrThrow
    val screenModel = rememberScreenModel { MangaHistoryScreenModel() }
    val state by screenModel.state.collectAsState()
    val searchQuery by screenModel.query.collectAsState()

    suspend fun openChapter(context: Context, chapter: Chapter?) {
        if (chapter != null) {
            val intent = ReaderActivity.newIntent(context, chapter.mangaId, chapter.id)
            context.startActivity(intent)
        } else {
            snackbarHostState.showSnackbar(context.stringResource(MR.strings.no_next_chapter))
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
        titleRes = AYMR.strings.label_history,
        searchEnabled = true,
        content = { contentPadding, _ ->
            MangaHistoryScreen(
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
                onClickResume = { mangaId, chapterId ->
                    val host = navigator.lastItem
                    if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                        scope.launch {
                            try {
                                val chapter = screenModel.findNextChapterForManga(mangaId, chapterId)
                                if (navigator.lastItem == host) {
                                    openChapter(context, chapter)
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
                is MangaHistoryScreenModel.Dialog.Delete -> {
                    HistoryDeleteDialog(
                        onDismissRequest = { screenModel.dismissDeletion(dialog) },
                        onDelete = { all ->
                            if (all) {
                                screenModel.removeAllFromHistory(dialog)
                            } else {
                                screenModel.removeFromHistory(dialog)
                            }
                        },
                        isManga = true,
                    )
                }
                is MangaHistoryScreenModel.Dialog.DeleteAll -> {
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
                is MangaHistoryScreenModel.Dialog.DuplicateManga -> {
                    DuplicateMangaDialog(
                        dismissOnAction = false,
                        onDismissRequest = { screenModel.dismissLibraryDialog(dialog) },
                        onConfirm = {
                            screenModel.confirmDuplicate(dialog)
                        },
                        onOpenManga = {
                            screenModel.openDuplicate(dialog) { navigator.push(MangaScreen(dialog.duplicate.id)) }
                        },
                        onMigrate = {
                            screenModel.showMigrateDialog(dialog)
                        },
                    )
                }
                is MangaHistoryScreenModel.Dialog.ChangeCategory -> {
                    key(dialog.action) {
                        ChangeCategoryDialog(
                            allowEmptySelection = true,
                            dismissOnAction = false,
                            initialSelection = dialog.initialSelection,
                            onDismissRequest = { screenModel.dismissLibraryDialog(dialog) },
                            onEditCategories = {
                                screenModel.leaveForCategories(dialog) {
                                    navigator.push(CategoriesTab)
                                    CategoriesTab.showMangaCategory()
                                }
                            },
                            onConfirm = { include, _ ->
                                screenModel.confirmCategories(dialog, include)
                            },
                        )
                    }
                }
                is MangaHistoryScreenModel.Dialog.Migrate -> {
                    MigrateMangaDialog(
                        oldManga = dialog.oldManga,
                        newManga = dialog.newManga,
                        screenModel = rememberScreenModel(tag = dialog.entry.id) {
                            MigrateMangaDialogScreenModel()
                        },
                        entry = dialog.entry,
                        onDismissRequest = { screenModel.dismissLibraryDialog(dialog) },
                        onClickTitle = { navigator.push(MangaScreen(dialog.oldManga.id)) },
                        onPopScreen = {
                            screenModel.dismissLibraryDialog(dialog)
                            navigator.push(MangaScreen(dialog.newManga.id))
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
                        MangaHistoryScreenModel.Event.InternalError ->
                            snackbarHostState.showSnackbar(context.stringResource(MR.strings.internal_error))
                        MangaHistoryScreenModel.Event.HistoryPending ->
                            snackbarHostState.showSnackbar(
                                context.stringResource(AYMR.strings.sync_history_local_pending),
                            )
                        MangaHistoryScreenModel.Event.HistoryCleared ->
                            snackbarHostState.showSnackbar(context.stringResource(MR.strings.clear_history_completed))
                        is MangaHistoryScreenModel.Event.OpenChapter -> openChapter(context, e.chapter)
                    }
                }
            }

            LaunchedEffect(Unit) {
                resumeLastChapterReadEvent.receiveAsFlow().collectLatest {
                    openChapter(context, screenModel.getNextChapter())
                }
            }
        },
        actions =
        persistentListOf(
            AppBar.Action(
                title = stringResource(MR.strings.pref_clear_history),
                icon = Icons.Outlined.DeleteSweep,
                onClick = { screenModel.setDialog(MangaHistoryScreenModel.Dialog.DeleteAll()) },
            ),
        ),
        navigateUp = navigateUp,
    )
}
