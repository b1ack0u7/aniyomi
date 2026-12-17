package eu.kanade.tachiyomi.ui.entries.anime

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.core.net.toUri
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.core.util.ifAnimeSourcesLoaded
import eu.kanade.domain.entries.anime.model.hasCustomBackground
import eu.kanade.domain.entries.anime.model.hasCustomCover
import eu.kanade.domain.entries.anime.model.toSAnime
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.PrivateProgressLaunchPendingException
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.PrivateProgressSession
import eu.kanade.domain.sync.showExternalPlayerIncognitoBlocked
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.components.NavigatorAdaptiveSheet
import eu.kanade.presentation.entries.EditCoverAction
import eu.kanade.presentation.entries.anime.AnimeScreen
import eu.kanade.presentation.entries.anime.DuplicateAnimeDialog
import eu.kanade.presentation.entries.anime.EpisodeOptionsDialogScreen
import eu.kanade.presentation.entries.anime.EpisodeSettingsDialog
import eu.kanade.presentation.entries.anime.SeasonConflictDialog
import eu.kanade.presentation.entries.anime.SeasonDefaultsDialog
import eu.kanade.presentation.entries.anime.SeasonDefaultsPreviewDialog
import eu.kanade.presentation.entries.anime.SeasonOrganizationDialog
import eu.kanade.presentation.entries.anime.SeasonSettingsDialog
import eu.kanade.presentation.entries.anime.components.AnimeImagesDialog
import eu.kanade.presentation.entries.components.ContentDecisionChoice
import eu.kanade.presentation.entries.components.ContentDecisionDialogs
import eu.kanade.presentation.entries.components.ContentDecisionPresentation
import eu.kanade.presentation.entries.components.DeleteItemsDialog
import eu.kanade.presentation.entries.components.LocalEntryPrivateReset
import eu.kanade.presentation.entries.components.SetIntervalDialog
import eu.kanade.presentation.entries.components.rememberContentDecisionControls
import eu.kanade.presentation.more.settings.screen.player.PlayerSettingsGesturesScreen.SkipIntroLengthDialog
import eu.kanade.presentation.util.AssistContentScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.presentation.util.isTabletUi
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.suggestions.SuggestionMediaType
import eu.kanade.tachiyomi.data.torrent.service.TorrentServerService
import eu.kanade.tachiyomi.source.anime.isLocalOrStub
import eu.kanade.tachiyomi.source.anime.isSourceForTorrents
import eu.kanade.tachiyomi.ui.browse.anime.migration.anime.season.MigrateSeasonSelectScreen
import eu.kanade.tachiyomi.ui.browse.anime.migration.search.MigrateAnimeDialog
import eu.kanade.tachiyomi.ui.browse.anime.migration.search.MigrateAnimeDialogScreenModel
import eu.kanade.tachiyomi.ui.browse.anime.migration.search.MigrateAnimeSearchScreen
import eu.kanade.tachiyomi.ui.browse.anime.source.browse.BrowseAnimeSourceScreen
import eu.kanade.tachiyomi.ui.browse.anime.source.globalsearch.GlobalAnimeSearchScreen
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackInfoDialogHomeScreen
import eu.kanade.tachiyomi.ui.entries.suggestions.EntrySuggestionsScreen
import eu.kanade.tachiyomi.ui.entries.suggestions.toDirectEntryScreenOrNull
import eu.kanade.tachiyomi.ui.entries.suggestions.toGlobalSearchScreen
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.library.anime.AnimeLibraryTab
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.ui.setting.SettingsScreen
import eu.kanade.tachiyomi.ui.sync.CatalogAdmissionDialog
import eu.kanade.tachiyomi.ui.sync.rememberCatalogAdmissionController
import eu.kanade.tachiyomi.ui.sync.showMissingIncorporatedSource
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicBoolean

class AnimeScreen(
    val animeId: Long,
    val fromSource: Boolean = false,
    private val initialResolveConflicts: Boolean = false,
    private val initialResolveSeasonConflicts: Boolean = false,
) : Screen(), AssistContentScreen {

    private var assistUrl: String? = null

    override fun onProvideAssistUrl() = assistUrl

    @Composable
    override fun Content() {
        if (!ifAnimeSourcesLoaded()) {
            LoadingScreen()
            return
        }

        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val haptic = LocalHapticFeedback.current
        val scope = rememberCoroutineScope()
        val navigatingSuggestion = remember { AtomicBoolean(false) }
        val lifecycleOwner = LocalLifecycleOwner.current
        val screenModel =
            rememberScreenModel {
                AnimeScreenModel(
                    context,
                    lifecycleOwner.lifecycle,
                    animeId,
                    fromSource,
                )
            }

        val state by screenModel.state.collectAsStateWithLifecycle()

        if (state is AnimeScreenModel.State.Loading) {
            LoadingScreen()
            return
        }

        val successState = state as AnimeScreenModel.State.Success
        val syncDecisions = rememberContentDecisionControls(
            Stack.ANIME,
            animeId,
            screenModel::permitsContentDecision,
            privateNow = screenModel::isPrivateContentDecision,
            openPrivateReset = screenModel::preparePrivateReset,
            readiness = screenModel.contentReadiness,
            visibleContent = {
                (screenModel.state.value as? AnimeScreenModel.State.Success)
                    ?.takeIf { screenModel.permitsContentDecision() }?.let { visible ->
                        ContentDecisionPresentation(
                            visible.anime.title,
                            visible.anime.source,
                            visible.anime.url,
                            visible.episodes.map {
                                it.episode.let { value -> ContentDecisionChoice(value.id, value.name, value.url) }
                            },
                        )
                    }
            },
        )
        ContentDecisionDialogs(syncDecisions)
        val contentReady by screenModel.contentReadiness.collectAsStateWithLifecycle()
        var autoOpenedConflicts by rememberSaveable(animeId) { mutableStateOf(false) }
        var autoOpenedSeasonConflicts by rememberSaveable(animeId) { mutableStateOf(false) }
        LaunchedEffect(
            initialResolveConflicts,
            initialResolveSeasonConflicts,
            contentReady,
            successState.anime.id,
        ) {
            if (contentReady && screenModel.permitsContentDecision()) {
                if (initialResolveConflicts && !autoOpenedConflicts) {
                    autoOpenedConflicts = true
                    syncDecisions.resolve(
                        successState.anime.title,
                        successState.anime.source,
                        successState.anime.url,
                        successState.episodes.map {
                            it.episode.let { item -> ContentDecisionChoice(item.id, item.name, item.url) }
                        },
                    )
                } else if (initialResolveSeasonConflicts && !autoOpenedSeasonConflicts) {
                    autoOpenedSeasonConflicts = true
                    screenModel.showSeasonConflictsDirect()
                }
            }
        }

        val catalogAdmission = rememberCatalogAdmissionController(
            stack = Stack.ANIME,
            privateNow = screenModel::isPrivateContentDecision,
            onAdmitted = { admittedIdentity ->
                withTimeoutOrNull(2_000L) {
                    screenModel.state.first { currentState ->
                        val ready = currentState as? AnimeScreenModel.State.Success ?: return@first false
                        if (admittedIdentity.itemId == -1L) {
                            ready.isTitleIncorporated
                        } else {
                            ready.isTitleIncorporated &&
                                (admittedIdentity.itemId in ready.contentSessions || ready.hasSyncConflict)
                        }
                    }
                }
            },
        )
        CatalogAdmissionDialog(catalogAdmission)

        fun currentContentSessions() =
            (screenModel.state.value as? AnimeScreenModel.State.Success)?.contentSessions
                ?: successState.contentSessions

        fun requestCatalogAdmission(
            item: Episode? = null,
            opening: Boolean = false,
            isAddToLibrary: Boolean = false,
            onContinue: suspend (admitted: Boolean) -> Unit,
        ) {
            val title = (screenModel.state.value as? AnimeScreenModel.State.Success)?.anime ?: successState.anime
            if (item != null && item.animeId != title.id) {
                scope.launch { onContinue(false) }
                return
            }
            if (opening && item != null && screenModel.source is StubAnimeSource) {
                if (!screenModel.hasDownloadedEpisode(item)) {
                    scope.launch { onContinue(false) }
                    return
                }
            }
            catalogAdmission.request(
                identity = SecondaryContentIdentity(title.id, title.source, title.url, item?.id ?: -1L, item?.url),
                isAddToLibrary = isAddToLibrary,
                onContinue = onContinue,
            )
        }

        fun requestCatalogAdmissionBatch(
            episodes: List<Episode>,
            onContinue: suspend () -> Unit,
        ) {
            val title = (screenModel.state.value as? AnimeScreenModel.State.Success)?.anime ?: successState.anime
            val identities = episodes
                .filter { it.animeId == title.id }
                .map { SecondaryContentIdentity(title.id, title.source, title.url, it.id, it.url) }
            catalogAdmission.requestBatch(
                identities = identities,
                isAddToLibrary = false,
                onContinue = { onContinue() },
            )
        }
        val isAnimeHttpSource = remember { successState.source is AnimeHttpSource }

        val syncState = LibrarySyncPlatform.runtime()?.state?.collectAsStateWithLifecycle()?.value
        val getAnimeIncognitoState = remember { Injekt.get<GetAnimeIncognitoState>() }
        val sourceIncognito by remember(successState.anime.source) {
            getAnimeIncognitoState.subscribe(successState.anime.source)
        }.collectAsStateWithLifecycle(initialValue = screenModel.isPrivateContentDecision())
        val isPrivate = sourceIncognito || screenModel.isPrivateContentDecision() || syncState?.globalIncognito == true
        val hasActiveSync = syncState?.enabled == true &&
            syncState.ready &&
            !syncState.profileReadFailed &&
            !syncState.switchingProfile &&
            !syncState.differentProfileOwner

        LaunchedEffect(successState.anime, screenModel.source, isPrivate) {
            if (isAnimeHttpSource && !isPrivate) {
                try {
                    withIOContext {
                        assistUrl = getAnimeUrl(screenModel.anime, screenModel.source)
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to get anime URL" }
                }
            } else {
                assistUrl = null
            }
        }

        CompositionLocalProvider(LocalEntryPrivateReset provides isPrivate) {
            AnimeScreen(
                state = successState,
                snackbarHostState = screenModel.snackbarHostState,
                nextUpdate = successState.anime.expectedNextUpdate,
                isTabletUi = isTabletUi(),
                isIncognito = isPrivate,
                episodeSwipeStartAction = screenModel.episodeSwipeStartAction,
                episodeSwipeEndAction = screenModel.episodeSwipeEndAction,
                showNextEpisodeAirTime = screenModel.showNextEpisodeAirTime,
                alwaysUseExternalPlayer = screenModel.alwaysUseExternalPlayer,
                navigateUp = navigator::pop,
                onEpisodeClicked = { episode, alt ->
                    requestCatalogAdmission(item = episode, opening = true) {
                        withIOContext {
                            if (screenModel.isTorrentEnabled() && successState.source.isSourceForTorrents()) {
                                TorrentServerService.start()
                            }
                            val extPlayer = screenModel.alwaysUseExternalPlayer != alt
                            openEpisode(context, episode, extPlayer, screenModel)
                        }
                    }
                },
                onDownloadEpisode = screenModel::runEpisodeDownloadActions.takeIf {
                    !successState.source.isLocalOrStub() && successState.anime.fetchType == FetchType.Episodes
                },
                onAddToLibraryClicked = {
                    val wasFavorite = (screenModel.state.value as? AnimeScreenModel.State.Success)?.anime?.favorite
                        ?: successState.anime.favorite
                    requestCatalogAdmission(isAddToLibrary = !wasFavorite) { admitted ->
                        val latestFavorite =
                            (screenModel.state.value as? AnimeScreenModel.State.Success)?.anime?.favorite
                                ?: successState.anime.favorite
                        if (!(admitted && !wasFavorite && latestFavorite)) {
                            screenModel.toggleFavorite()
                        }
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                },
                onWebViewClicked = {
                    openAnimeInWebView(
                        navigator,
                        screenModel.anime,
                        screenModel.source,
                    )
                }.takeIf { isAnimeHttpSource },
                onWebViewLongClicked = {
                    copyAnimeUrl(
                        context,
                        screenModel.anime,
                        screenModel.source,
                    )
                }.takeIf { isAnimeHttpSource },
                onTrackingClicked = {
                    if (!successState.hasLoggedInTrackers) {
                        navigator.push(SettingsScreen(SettingsScreen.Destination.Tracking))
                    } else {
                        screenModel.showTrackDialog()
                    }
                }.takeIf { successState.anime.fetchType == FetchType.Episodes },
                onTagSearch = { tag ->
                    scope.launch { performGenreSearch(navigator, tag, screenModel.source!!) }
                },
                onRequestSuggestions = screenModel::requestSuggestions,
                onSuggestionClick = { item ->
                    if (
                        navigator.lastItem == this@AnimeScreen &&
                        navigatingSuggestion.compareAndSet(false, true)
                    ) {
                        scope.launch {
                            try {
                                val destination = item.toDirectEntryScreenOrNull() ?: item.toGlobalSearchScreen()
                                if (navigator.lastItem == this@AnimeScreen) {
                                    navigator.push(destination)
                                }
                            } finally {
                                navigatingSuggestion.set(false)
                            }
                        }
                    }
                },
                onSuggestionsSeeAll = {
                    navigator.push(EntrySuggestionsScreen(successState.anime.id, SuggestionMediaType.ANIME))
                },
                onRetrySuggestions = screenModel::retrySuggestions,
                onFilterButtonClicked = screenModel::showSettingsDialog,
                onRefresh = screenModel::fetchAllFromSource,
                onContinueWatching = {
                    scope.launch {
                        val continuation = withIOContext { screenModel.getContinuationEpisode() }
                        if (continuation != null) {
                            val (episode, observation) = continuation
                            requestCatalogAdmission(item = episode, opening = true) {
                                withIOContext {
                                    openEpisode(
                                        context,
                                        episode,
                                        screenModel.alwaysUseExternalPlayer,
                                        screenModel,
                                        observation,
                                    )
                                }
                            }
                        }
                    }
                },
                onSearch = { query, global ->
                    scope.launch { performSearch(navigator, query, global) }
                },
                onCoverClicked = screenModel::showImagesDialog,
                onShareClicked = {
                    shareAnime(
                        context,
                        screenModel.anime,
                        screenModel.source,
                    )
                }.takeIf { isAnimeHttpSource },
                onDownloadActionClicked = screenModel::runDownloadAction.takeIf {
                    !successState.source.isLocalOrStub() && successState.anime.fetchType == FetchType.Episodes
                },
                onEditCategoryClicked = screenModel::showChangeCategoryDialog.takeIf { successState.anime.favorite },
                onEditFetchIntervalClicked = screenModel::showSetAnimeFetchIntervalDialog.takeIf {
                    successState.anime.favorite
                },
                onResolveClicked = {
                    syncDecisions.resolve(
                        successState.anime.title,
                        successState.anime.source,
                        successState.anime.url,
                        successState.episodes.map {
                            it.episode.let { item -> ContentDecisionChoice(item.id, item.name, item.url) }
                        },
                    )
                }.takeIf {
                    hasActiveSync &&
                        (successState.hasSyncConflict || successState.hasMembershipConflict)
                },
                onResetClicked = {
                    syncDecisions.reset(
                        successState.anime.title,
                        successState.anime.source,
                        successState.anime.url,
                        successState.episodes.map {
                            it.episode.let { item -> ContentDecisionChoice(item.id, item.name, item.url) }
                        },
                    )
                }.takeIf {
                    isPrivate || (hasActiveSync && successState.isTitleIncorporated)
                },
                onMigrateClicked = {
                    navigator.push(MigrateAnimeSearchScreen(successState.anime.id))
                }.takeIf { successState.anime.favorite },
                changeAnimeSkipIntro = screenModel::showAnimeSkipIntroDialog
                    .takeIf { successState.anime.favorite && successState.anime.fetchType == FetchType.Episodes },
                onMultiBookmarkClicked = { episodes, bookmark ->
                    requestCatalogAdmissionBatch(episodes) {
                        screenModel.bookmarkEpisodes(episodes, bookmark, currentContentSessions())
                    }
                },
                onMultiFillermarkClicked = { episodes, filler ->
                    requestCatalogAdmissionBatch(episodes) {
                        screenModel.fillermarkEpisodes(episodes, filler, currentContentSessions())
                    }
                },
                onMultiMarkAsSeenClicked = { episodes, seen ->
                    requestCatalogAdmissionBatch(episodes) {
                        screenModel.markEpisodesSeen(episodes, seen, currentContentSessions())
                    }
                },
                onMarkPreviousAsSeenClicked = { pointer ->
                    screenModel.markPreviousEpisodeSeen(pointer, successState)
                },
                onMultiDeleteClicked = screenModel::showDeleteEpisodeDialog,
                onEpisodeSwipe = screenModel::episodeSwipe,
                onEpisodeSelected = screenModel::toggleSelection,
                onAllEpisodeSelected = screenModel::toggleAllSelection,
                onInvertSelection = screenModel::invertSelection,
                onSeasonClicked = { season ->
                    navigator.push(AnimeScreen(season.id))
                },
                onContinueWatchingClicked = {
                    scope.launchIO {
                        val episode = screenModel.getNextUnseenEpisode(it.anime)
                        episode?.let { ep ->
                            openEpisode(context, ep, screenModel.alwaysUseExternalPlayer, screenModel)
                        }
                    }
                },
                hasSeasonConflict = hasActiveSync && successState.seasonConflictCount > 0,
                seasonConflictCount = if (hasActiveSync) successState.seasonConflictCount else 0,
                onResolveSeasonConflicts = screenModel::showSeasonConflictsDirect.takeIf {
                    hasActiveSync && successState.seasonConflictCount > 0
                },
            )
        }

        val onDismissRequest = {
            screenModel.dismissDialog()
            screenModel.isFromChangeCategory = false
        }
        when (val dialog = successState.dialog) {
            null -> {}
            is AnimeScreenModel.Dialog.ChangeCategory -> {
                ChangeCategoryDialog(
                    initialSelection = dialog.initialSelection,
                    allowEmptySelection = dialog.decision.hasScope,
                    dismissOnAction = false,
                    onDismissRequest = onDismissRequest,
                    onEditCategories = {
                        val allowed = screenModel.prepareCategoryEditor(dialog.decision)
                        onDismissRequest()
                        if (allowed) navigator.push(CategoriesTab)
                    },
                    onConfirm = { include, _ ->
                        screenModel.moveAnimeToCategoriesAndAddToLibrary(dialog.anime, include, dialog.decision)
                        onDismissRequest()
                    },
                )
            }
            is AnimeScreenModel.Dialog.DeleteEpisodes -> {
                DeleteItemsDialog(
                    onDismissRequest = onDismissRequest,
                    onConfirm = {
                        screenModel.toggleAllSelection(false)
                        screenModel.deleteEpisodes(dialog.episodes)
                    },
                    isManga = false,
                )
            }

            is AnimeScreenModel.Dialog.DuplicateAnime -> {
                DuplicateAnimeDialog(
                    onDismissRequest = onDismissRequest,
                    onConfirm = { screenModel.toggleFavorite(onRemoved = {}, checkDuplicate = false) },
                    onOpenAnime = { navigator.push(AnimeScreen(dialog.duplicate.id)) },
                    onMigrate = {
                        screenModel.showMigrateDialog(dialog.duplicate)
                    },
                )
            }

            is AnimeScreenModel.Dialog.Migrate -> {
                MigrateAnimeDialog(
                    entry = dialog.entry,
                    oldAnime = dialog.oldAnime,
                    newAnime = dialog.newAnime,
                    screenModel = rememberScreenModel(tag = dialog.entry?.id) {
                        MigrateAnimeDialogScreenModel()
                    },
                    onDismissRequest = onDismissRequest,
                    onClickTitle = { navigator.push(AnimeScreen(dialog.oldAnime.id)) },
                    onClickSeasons = { navigator.push(MigrateSeasonSelectScreen(dialog.oldAnime, dialog.newAnime)) },
                    onPopScreen = { navigator.replace(AnimeScreen(dialog.newAnime.id)) },
                )
            }
            AnimeScreenModel.Dialog.EpisodeSettingsSheet -> EpisodeSettingsDialog(
                onDismissRequest = onDismissRequest,
                anime = successState.anime,
                onDownloadFilterChanged = screenModel::setDownloadedFilter,
                onUnseenFilterChanged = screenModel::setUnseenFilter,
                onBookmarkedFilterChanged = screenModel::setBookmarkedFilter,
                onFillermarkedFilterChanged = screenModel::setFillermarkedFilter,
                onSortModeChanged = screenModel::setSorting,
                onDisplayModeChanged = screenModel::setDisplayMode,
                onShowPreviewsEnabled = screenModel::showEpisodePreviews,
                onShowSummariesEnabled = screenModel::showEpisodeSummaries,
                onSetAsDefault = screenModel::setCurrentSettingsAsDefault,
            )
            is AnimeScreenModel.Dialog.SeasonSettingsSheet -> SeasonSettingsDialog(
                onDismissRequest = onDismissRequest,
                anime = successState.anime,
                defaultsError = dialog.defaultsError?.let { stringResource(it) },
                onDownloadFilterChanged = screenModel::setSeasonDownloadedFilter,
                onUnseenFilterChanged = screenModel::setSeasonUnseenFilter,
                onStartedFilterChanged = screenModel::setSeasonStartedFilter,
                onCompletedFilterChanged = screenModel::setSeasonCompletedFilter,
                onBookmarkedFilterChanged = screenModel::setSeasonBookmarkedFilter,
                onFillermarkedFilterChanged = screenModel::setSeasonFillermarkedFilter,
                onSortModeChanged = screenModel::setSeasonSorting,
                onDisplayGridModeChanged = screenModel::setSeasonDisplayGridMode,
                onDisplayGridSizeChanged = screenModel::setSeasonDisplayGridSize,
                onOverlayDownloadedChanged = screenModel::setSeasonDownloadOverlay,
                onOverlayUnseenChanged = screenModel::setSeasonUnseenOverlay,
                onOverlayLocalChanged = screenModel::setSeasonLocalOverlay,
                onOverlayLangChanged = screenModel::setSeasonLangOverlay,
                onOverlayContinueChanged = screenModel::setSeasonContinueOverlay,
                onDisplayModeChanged = screenModel::setSeasonDisplayMode,
                onSetAsDefault = { shown, downloadedOnly ->
                    screenModel.reviewSeasonDefaults(dialog, shown, downloadedOnly)
                },
                onOrganizeSeasons = screenModel::showSeasonOrganizationDialog,
                onResolveSeasonConflicts = screenModel::showSeasonConflicts,
            )
            is AnimeScreenModel.Dialog.SeasonDefaults -> SeasonDefaultsDialog(
                draft = dialog.draft,
                onDismiss = onDismissRequest,
                onSave = { screenModel.saveSeasonDefaults(dialog) },
                onPreview = { screenModel.previewSeasonDefaults(dialog) },
            )
            is AnimeScreenModel.Dialog.SeasonDefaultsPreview -> SeasonDefaultsPreviewDialog(
                preview = dialog.preview,
                onDismiss = onDismissRequest,
                onApply = { screenModel.applySeasonDefaults(dialog, it) },
            )
            is AnimeScreenModel.Dialog.SeasonOrganization -> SeasonOrganizationDialog(
                decision = dialog.decision,
                onDismissRequest = onDismissRequest,
                onConfirm = { screenModel.confirmSeasonOrganization(dialog.decision, it) },
            )
            is AnimeScreenModel.Dialog.SeasonConflicts -> SeasonConflictDialog(
                decision = dialog.decision,
                onBreakCycle = { screenModel.confirmSeasonCycle(dialog.decision, it) },
                onDismiss = onDismissRequest,
                onConfirm = { card, value -> screenModel.confirmSeasonConflict(dialog.decision, card, value) },
            )
            is AnimeScreenModel.Dialog.TrackSheet -> {
                NavigatorAdaptiveSheet(
                    screen = AnimeTrackInfoDialogHomeScreen(
                        entryToken = dialog.entryToken,
                        animeId = successState.anime.id,
                        animeTitle = successState.anime.title,
                        sourceId = successState.source.id,
                    ),
                    enableSwipeDismiss = { it.lastItem is AnimeTrackInfoDialogHomeScreen },
                    onDismissRequest = onDismissRequest,
                )
            }
            AnimeScreenModel.Dialog.FullImages -> {
                val sm = rememberScreenModel { AnimeImageScreenModel(successState.anime.id) }
                val anime by sm.state.collectAsState()
                if (anime != null) {
                    val getContent = rememberLauncherForActivityResult(
                        ActivityResultContracts.GetContent(),
                    ) {
                        if (it == null) return@rememberLauncherForActivityResult
                        sm.editImage(context, it)
                    }
                    AnimeImagesDialog(
                        anime = anime!!,
                        snackbarHostState = sm.snackbarHostState,
                        pagerState = sm.pagerState,
                        isCustomCover = remember(anime) { anime!!.hasCustomCover() },
                        isCustomBackground = remember(anime) { anime!!.hasCustomBackground() },
                        onShareClick = { sm.shareImage(context) },
                        onSaveClick = { sm.saveImage(context) },
                        onEditClick = {
                            when (it) {
                                EditCoverAction.EDIT -> getContent.launch("image/*")
                                EditCoverAction.DELETE -> sm.deleteCustomImage(context)
                            }
                        },
                        onDismissRequest = onDismissRequest,
                    )
                } else {
                    LoadingScreen(Modifier.systemBarsPadding())
                }
            }
            is AnimeScreenModel.Dialog.SetAnimeFetchInterval -> {
                SetIntervalDialog(
                    interval = dialog.anime.fetchInterval,
                    nextUpdate = dialog.anime.expectedNextUpdate,
                    onDismissRequest = onDismissRequest,
                    isManga = false,
                    onValueChanged = { interval: Int -> screenModel.setFetchInterval(dialog.anime, interval) }
                        .takeIf { screenModel.isUpdateIntervalEnabled },
                )
            }
            AnimeScreenModel.Dialog.ChangeAnimeSkipIntro -> {
                fun updateSkipIntroLength(newLength: Long) {
                    scope.launchIO {
                        screenModel.setAnimeViewerFlags.awaitSetSkipIntroLength(animeId, newLength)
                    }
                }
                SkipIntroLengthDialog(
                    initialSkipIntroLength = if (!successState.anime.skipIntroDisable &&
                        successState.anime.skipIntroLength == 0
                    ) {
                        screenModel.gesturePreferences.defaultIntroLength().get()
                    } else {
                        successState.anime.skipIntroLength
                    },
                    onDismissRequest = onDismissRequest,
                    onValueChanged = {
                        updateSkipIntroLength(it.toLong())
                        onDismissRequest()
                    },
                )
            }
            is AnimeScreenModel.Dialog.ShowQualities -> {
                EpisodeOptionsDialogScreen.onDismissDialog = onDismissRequest
                val episodeTitle = if (dialog.anime.displayMode == Anime.EPISODE_DISPLAY_NUMBER) {
                    stringResource(
                        AYMR.strings.display_mode_episode,
                        formatEpisodeNumber(dialog.episode.episodeNumber),
                    )
                } else {
                    dialog.episode.name
                }
                NavigatorAdaptiveSheet(
                    screen = EpisodeOptionsDialogScreen(
                        useExternalDownloader = screenModel.useExternalDownloader,
                        episodeTitle = episodeTitle,
                        episodeId = dialog.episode.id,
                        animeId = dialog.anime.id,
                        sourceId = dialog.source.id,
                    ),
                    onDismissRequest = onDismissRequest,
                )
            }
        }
    }

    private suspend fun openEpisode(
        context: Context,
        episode: Episode,
        useExternalPlayer: Boolean,
        model: AnimeScreenModel,
        continuation: String? = null,
    ) {
        val source = model.source
        if (source is StubAnimeSource && !model.hasDownloadedEpisode(episode)) {
            showMissingIncorporatedSource(context, source.toString())
            return
        }
        var request: PrivateProgressLaunches.Request? = null
        try {
            val session = model.privateProgressForLaunch(episode)
            if (session != null) {
                if (useExternalPlayer) {
                    if (model.isPrivateContentDecision()) {
                        showExternalPlayerIncognitoBlocked(context)
                    } else {
                        context.toast(context.stringResource(AYMR.strings.sync_private_reset_internal_player))
                    }
                    return
                }
                request = PrivateProgressLaunches.offer(
                    session,
                    PrivateProgressSession.Item(episode.id, episode.animeId, episode.url),
                )
                context.startActivity(
                    Intent(context, PlayerActivity::class.java).apply {
                        action = PrivateProgressLaunches.ACTION
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    },
                )
                return
            }
            withIOContext {
                MainActivity.startPlayerActivity(
                    context,
                    episode.animeId,
                    episode.id,
                    useExternalPlayer,
                    continuation = continuation,
                    sourceId = model.anime?.source,
                )
            }
        } catch (error: Exception) {
            request?.let(PrivateProgressLaunches::cancel)
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (error is PrivateProgressLaunchPendingException) return
            val message = when {
                error is ContentConflictException -> AYMR.strings.content_session_conflict_requires_resolution
                model.isPrivacyContextError() -> AYMR.strings.content_session_reopen_required
                else -> AYMR.strings.content_session_refresh_required
            }
            context.toast(context.stringResource(message))
        }
    }

    private fun getAnimeUrl(anime_: Anime?, source_: AnimeSource?): String? {
        val anime = anime_ ?: return null
        val source = source_ as? AnimeHttpSource ?: return null

        return try {
            source.getAnimeUrl(anime.toSAnime())
        } catch (e: Exception) {
            null
        }
    }

    private fun openAnimeInWebView(navigator: Navigator, anime_: Anime?, source_: AnimeSource?) {
        getAnimeUrl(anime_, source_)?.let { url ->
            navigator.push(
                WebViewScreen(
                    url = url,
                    initialTitle = anime_?.title,
                    sourceId = source_?.id,
                    isAnime = true,
                ),
            )
        }
    }

    private fun shareAnime(context: Context, anime_: Anime?, source_: AnimeSource?) {
        try {
            getAnimeUrl(anime_, source_)?.let { url ->
                val intent = url.toUri().toShareIntent(context, type = "text/plain")
                context.startActivity(
                    Intent.createChooser(
                        intent,
                        context.stringResource(MR.strings.action_share),
                    ),
                )
            }
        } catch (e: Exception) {
            context.toast(e.message)
        }
    }

    /**
     * Perform a search using the provided query.
     *
     * @param query the search query to the parent controller
     */
    private suspend fun performSearch(navigator: Navigator, query: String, global: Boolean) {
        if (global) {
            navigator.push(GlobalAnimeSearchScreen(query))
            return
        }

        if (navigator.size < 2) {
            return
        }

        when (val previousController = navigator.items[navigator.size - 2]) {
            is HomeScreen -> {
                navigator.pop()
                AnimeLibraryTab.search(query)
            }
            is BrowseAnimeSourceScreen -> {
                navigator.pop()
                previousController.search(query)
            }
        }
    }

    /**
     * Performs a genre search using the provided genre name.
     *
     * @param genreName the search genre to the parent controller
     */
    private suspend fun performGenreSearch(
        navigator: Navigator,
        genreName: String,
        source: AnimeSource,
    ) {
        if (navigator.size < 2) {
            return
        }

        val previousController = navigator.items[navigator.size - 2]
        if (previousController is BrowseAnimeSourceScreen && source is AnimeHttpSource) {
            navigator.pop()
            previousController.searchGenre(genreName)
        } else {
            performSearch(navigator, genreName, global = false)
        }
    }

    /**
     * Copy Anime URL to Clipboard
     */
    private fun copyAnimeUrl(context: Context, anime_: Anime?, source_: AnimeSource?) {
        val anime = anime_ ?: return
        val source = source_ as? AnimeHttpSource ?: return
        val url = source.getAnimeUrl(anime.toSAnime())
        context.copyToClipboard(url, url)
    }
}
