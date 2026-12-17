package eu.kanade.tachiyomi.ui.library.anime

import androidx.activity.compose.BackHandler
import androidx.compose.animation.graphics.ExperimentalAnimationGraphicsApi
import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.res.rememberAnimatedVectorPainter
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.util.fastAll
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.LocalTabNavigator
import cafe.adriel.voyager.navigator.tab.TabOptions
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.showExternalPlayerIncognitoBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.entries.components.LibraryBottomActionMenu
import eu.kanade.presentation.library.DeleteLibraryEntryDialog
import eu.kanade.presentation.library.anime.AnimeLibraryContent
import eu.kanade.presentation.library.anime.AnimeLibrarySettingsDialog
import eu.kanade.presentation.library.components.LibraryToolbar
import eu.kanade.presentation.more.onboarding.GETTING_STARTED_URL
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.library.CategoryUpdateOrigin
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.anime.toAnimeMessage
import eu.kanade.tachiyomi.ui.browse.anime.source.globalsearch.GlobalAnimeSearchScreen
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.source.local.entries.anime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.atomic.AtomicBoolean

data object AnimeLibraryTab : Tab {

    @OptIn(ExperimentalAnimationGraphicsApi::class)
    override val options: TabOptions
        @Composable
        get() {
            val title = AYMR.strings.label_anime_library
            val isSelected = LocalTabNavigator.current.current.key == key
            val image = AnimatedImageVector.animatedVectorResource(
                R.drawable.anim_animelibrary_leave,
            )
            return TabOptions(
                index = 0u,
                title = stringResource(title),
                icon = rememberAnimatedVectorPainter(image, isSelected),
            )
        }

    override suspend fun onReselect(navigator: Navigator) {
        requestOpenSettingsSheet()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val haptic = LocalHapticFeedback.current

        val screenModel = rememberScreenModel { AnimeLibraryScreenModel() }
        val settingsScreenModel = rememberScreenModel { AnimeLibrarySettingsScreenModel() }
        val state by screenModel.state.collectAsState()
        val displayedCategories = state.categories
        val displayedCategory = displayedCategories.getOrNull(screenModel.activeCategoryIndex)
        val providerRevision by ContentSessions.providerChanges.collectAsState()
        val privacyRevision by ContentPrivacyBoundary.changes.collectAsState()
        val preferences = remember { Injekt.get<BasePreferences>() }
        val updateOrigin = remember(displayedCategories, providerRevision, privacyRevision) {
            CategoryUpdateOrigin.observe(Stack.ANIME, displayedCategories) { preferences.incognitoMode().get() }
        }

        val snackbarHostState = remember { SnackbarHostState() }

        val isUpdating by AnimeLibraryUpdateJob.isRunningFlow(context).collectAsState(initial = false)
        val updateProgress by AnimeLibraryUpdateJob.progress.collectAsState()

        LaunchedEffect(Unit) {
            AnimeLibraryUpdateJob.summaries.collect {
                // Replaces the "updating" message instead of queueing behind it
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(it.toAnimeMessage(context))
            }
        }

        val onClickRefresh: (Category?) -> Boolean = { category ->
            val result = AnimeLibraryUpdateJob.startNowResult(context, category, updateOrigin)
            scope.launch {
                val msgRes = when (result) {
                    AnimeLibraryUpdateJob.StartResult.CategoryExpired -> AYMR.strings.sync_reference_category_changed
                    AnimeLibraryUpdateJob.StartResult.Started -> MR.strings.updating_category
                    AnimeLibraryUpdateJob.StartResult.AlreadyRunning -> MR.strings.update_already_running
                }
                snackbarHostState.showSnackbar(context.stringResource(msgRes))
            }
            result == AnimeLibraryUpdateJob.StartResult.Started
        }

        suspend fun openEpisode(episode: Episode, sourceId: Long? = null) {
            val playerPreferences: PlayerPreferences by injectLazy()
            val extPlayer = playerPreferences.alwaysUseExternalPlayer().get()
            MainActivity.startPlayerActivity(context, episode.animeId, episode.id, extPlayer, sourceId = sourceId)
        }

        val defaultTitle = stringResource(AYMR.strings.label_anime_library)
        val navigating = remember { AtomicBoolean(false) }
        val isAllowedHost: (cafe.adriel.voyager.core.screen.Screen) -> Boolean = {
            it == HomeScreen || it == AnimeLibraryTab
        }

        Scaffold(
            topBar = { scrollBehavior ->
                val title = state.getToolbarTitle(
                    defaultTitle = defaultTitle,
                    defaultCategoryTitle = stringResource(MR.strings.label_default),
                    page = screenModel.activeCategoryIndex,
                )
                val tabVisible = state.showCategoryTabs && state.categories.size > 1
                LibraryToolbar(
                    hasActiveFilters = state.hasActiveFilters,
                    selectedCount = state.selection.size,
                    title = title,
                    onClickUnselectAll = screenModel::clearSelection,
                    onClickSelectAll = { screenModel.selectAll(screenModel.activeCategoryIndex) },
                    onClickInvertSelection = {
                        screenModel.invertSelection(
                            screenModel.activeCategoryIndex,
                        )
                    },
                    onClickFilter = screenModel::showSettingsDialog,
                    onClickRefresh = { displayedCategory?.let(onClickRefresh) ?: false },
                    onClickGlobalUpdate = { onClickRefresh(null) },
                    onClickOpenRandomEntry = {
                        val host = navigator.lastItem
                        if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                            scope.launch {
                                try {
                                    val randomItem = screenModel.getRandomAnimelibItemForCurrentCategory()
                                    if (randomItem != null) {
                                        val destination = screenModel.navigation(randomItem.libraryAnime.anime)
                                        if (destination != null) {
                                            if (navigator.lastItem == host) {
                                                navigator.push(destination)
                                            }
                                        } else {
                                            showStaleViewBlocked(context)
                                        }
                                    } else {
                                        snackbarHostState.showSnackbar(
                                            context.stringResource(MR.strings.information_no_entries_found),
                                        )
                                    }
                                } finally {
                                    navigating.set(false)
                                }
                            }
                        }
                    },
                    searchQuery = state.searchQuery,
                    onSearchQueryChange = screenModel::search,
                    scrollBehavior = scrollBehavior.takeIf { !tabVisible }, // For scroll overlay when no tab
                )
            },
            bottomBar = {
                LibraryBottomActionMenu(
                    visible = state.selectionMode,
                    onChangeCategoryClicked = screenModel::openChangeCategoryDialog,
                    onMarkAsViewedClicked = { screenModel.markSeenSelection(true) },
                    onMarkAsUnviewedClicked = { screenModel.markSeenSelection(false) },
                    onDownloadClicked = screenModel::runDownloadActionSelection
                        .takeIf { state.selection.fastAll { !it.anime.isLocal() } },
                    onDeleteClicked = screenModel::openDeleteAnimeDialog,
                    isManga = false,
                )
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        ) { contentPadding ->
            when {
                state.isLoading -> LoadingScreen(Modifier.padding(contentPadding))
                state.searchQuery.isNullOrEmpty() && !state.hasActiveFilters && state.isLibraryEmpty -> {
                    val handler = LocalUriHandler.current
                    EmptyScreen(
                        stringRes = MR.strings.information_empty_library,
                        modifier = Modifier.padding(contentPadding),
                        actions = persistentListOf(
                            EmptyScreenAction(
                                stringRes = MR.strings.getting_started_guide,
                                icon = Icons.AutoMirrored.Outlined.HelpOutline,
                                onClick = { handler.openUri(GETTING_STARTED_URL) },
                            ),
                        ),
                    )
                }
                else -> {
                    AnimeLibraryContent(
                        categories = state.categories,
                        searchQuery = state.searchQuery,
                        selection = state.selection,
                        contentPadding = contentPadding,
                        currentPage = { screenModel.activeCategoryIndex },
                        hasActiveFilters = state.hasActiveFilters,
                        showPageTabs = state.showCategoryTabs || !state.searchQuery.isNullOrEmpty(),
                        onChangeCurrentPage = { screenModel.activeCategoryIndex = it },
                        onAnimeClicked = { item ->
                            val host = navigator.lastItem
                            if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                                scope.launchIO {
                                    try {
                                        val destination = screenModel.navigation(item.libraryAnime.anime)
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
                        onContinueWatchingClicked = { it: LibraryAnime ->
                            val host = navigator.lastItem
                            if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                                scope.launchIO {
                                    try {
                                        val episode = screenModel.getNextUnseenEpisode(it.anime)
                                        if (episode != null) {
                                            val private = screenModel.isPrivateNavigation(it.anime) ?: run {
                                                showStaleViewBlocked(context)
                                                return@launchIO
                                            }
                                            if (private) {
                                                val playerPreferences: PlayerPreferences by injectLazy()
                                                if (playerPreferences.alwaysUseExternalPlayer().get()) {
                                                    showExternalPlayerIncognitoBlocked(context)
                                                    return@launchIO
                                                }
                                                val request = screenModel.progressLaunch(it.anime, episode) {
                                                    showStaleViewBlocked(context)
                                                } ?: return@launchIO
                                                try {
                                                    withUIContext {
                                                        if (navigator.lastItem == host) {
                                                            context.startActivity(
                                                                android.content.Intent(
                                                                    context,
                                                                    PlayerActivity::class.java,
                                                                ).setAction(PrivateProgressLaunches.ACTION),
                                                            )
                                                        } else {
                                                            PrivateProgressLaunches.cancel(request)
                                                        }
                                                    }
                                                } catch (e: Exception) {
                                                    PrivateProgressLaunches.cancel(request)
                                                    throw e
                                                }
                                            } else if (screenModel.navigation(it.anime) != null) {
                                                if (withUIContext { navigator.lastItem == host }) {
                                                    openEpisode(episode, sourceId = it.anime.source)
                                                }
                                            } else {
                                                showStaleViewBlocked(context)
                                            }
                                        } else {
                                            snackbarHostState.showSnackbar(
                                                context.stringResource(AYMR.strings.no_next_episode),
                                            )
                                        }
                                    } finally {
                                        navigating.set(false)
                                    }
                                }
                            }
                            Unit
                        }.takeIf { state.showAnimeContinueButton },
                        onToggleSelection = screenModel::toggleSelection,
                        onToggleRangeSelection = {
                            screenModel.toggleRangeSelection(it)
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        },
                        isRefreshing = isUpdating,
                        updateProgress = updateProgress,
                        onRefresh = onClickRefresh,
                        onGlobalSearchClicked = {
                            val host = navigator.lastItem
                            if (isAllowedHost(host) && navigating.compareAndSet(false, true)) {
                                try {
                                    if (navigator.lastItem == host) {
                                        navigator.push(
                                            GlobalAnimeSearchScreen(screenModel.state.value.searchQuery ?: ""),
                                        )
                                    }
                                } finally {
                                    navigating.set(false)
                                }
                            }
                        },
                        getNumberOfAnimeForCategory = { state.getAnimeCountForCategory(it) },
                        getDisplayMode = { screenModel.getDisplayMode() },
                        getColumnsForOrientation = {
                            screenModel.getColumnsPreferenceForCurrentOrientation(
                                it,
                            )
                        },
                    ) { state.getAnimelibItemsByPage(it) }
                }
            }
        }

        val onDismissRequest = screenModel::closeDialog
        when (val dialog = state.dialog) {
            is AnimeLibraryScreenModel.Dialog.SettingsSheet -> run {
                val category = state.categories.getOrNull(screenModel.activeCategoryIndex)
                if (category == null) {
                    onDismissRequest()
                    return@run
                }
                AnimeLibrarySettingsDialog(
                    onDismissRequest = onDismissRequest,
                    screenModel = settingsScreenModel,
                    category = category,
                )
            }
            is AnimeLibraryScreenModel.Dialog.ChangeCategory -> {
                ChangeCategoryDialog(
                    initialSelection = dialog.initialSelection,
                    onDismissRequest = onDismissRequest,
                    onEditCategories = editCategories@{
                        if (!screenModel.canEditCategories(dialog.anime)) return@editCategories
                        screenModel.clearSelection()
                        navigator.push(CategoriesTab)
                    },
                    onConfirm = { include, exclude ->
                        screenModel.clearSelection()
                        screenModel.setAnimeCategories(dialog.anime, include, exclude, dialog.categoryLifetimes)
                    },
                )
            }
            is AnimeLibraryScreenModel.Dialog.DeleteAnime -> {
                DeleteLibraryEntryDialog(
                    containsLocalEntry = dialog.anime.any(Anime::isLocal),
                    onDismissRequest = onDismissRequest,
                    onConfirm = { deleteAnime, deleteEpisode ->
                        screenModel.removeAnimes(dialog.anime, deleteAnime, deleteEpisode)
                        screenModel.clearSelection()
                    },
                    isManga = false,
                )
            }
            null -> {}
        }

        BackHandler(enabled = state.selectionMode || state.searchQuery != null) {
            when {
                state.selectionMode -> screenModel.clearSelection()
                state.searchQuery != null -> screenModel.search(null)
            }
        }

        LaunchedEffect(state.selectionMode, state.dialog) {
            HomeScreen.showBottomNav(!state.selectionMode)
        }

        LaunchedEffect(state.isLoading) {
            if (!state.isLoading) {
                (context as? MainActivity)?.ready = true
            }
        }

        LaunchedEffect(Unit) {
            launch { queryEvent.receiveAsFlow().collect(screenModel::search) }
            launch { requestSettingsSheetEvent.receiveAsFlow().collectLatest { screenModel.showSettingsDialog() } }
        }
    }

    // For invoking search from other screen
    private val queryEvent = Channel<String>()
    suspend fun search(query: String) = queryEvent.send(query)

    // For opening settings sheet in LibraryController
    private val requestSettingsSheetEvent = Channel<Unit>()
    private suspend fun requestOpenSettingsSheet() = requestSettingsSheetEvent.send(Unit)
}
