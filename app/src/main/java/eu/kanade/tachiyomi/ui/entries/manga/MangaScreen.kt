package eu.kanade.tachiyomi.ui.entries.manga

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
import eu.kanade.core.util.ifMangaSourcesLoaded
import eu.kanade.domain.entries.manga.model.hasCustomCover
import eu.kanade.domain.entries.manga.model.toSManga
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.ContentContinuation
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.PrivateProgressLaunchPendingException
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.PrivateProgressSession
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.components.NavigatorAdaptiveSheet
import eu.kanade.presentation.entries.EditCoverAction
import eu.kanade.presentation.entries.components.ContentDecisionChoice
import eu.kanade.presentation.entries.components.ContentDecisionDialogs
import eu.kanade.presentation.entries.components.ContentDecisionPresentation
import eu.kanade.presentation.entries.components.DeleteItemsDialog
import eu.kanade.presentation.entries.components.LocalEntryPrivateReset
import eu.kanade.presentation.entries.components.SetIntervalDialog
import eu.kanade.presentation.entries.components.rememberContentDecisionControls
import eu.kanade.presentation.entries.manga.ChapterSettingsDialog
import eu.kanade.presentation.entries.manga.DuplicateMangaDialog
import eu.kanade.presentation.entries.manga.MangaScreen
import eu.kanade.presentation.entries.manga.components.MangaCoverDialog
import eu.kanade.presentation.entries.manga.components.ScanlatorFilterDialog
import eu.kanade.presentation.util.AssistContentScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.util.isTabletUi
import eu.kanade.tachiyomi.data.suggestions.SuggestionMediaType
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.manga.isLocalOrStub
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.browse.manga.migration.search.MigrateMangaDialog
import eu.kanade.tachiyomi.ui.browse.manga.migration.search.MigrateMangaDialogScreenModel
import eu.kanade.tachiyomi.ui.browse.manga.migration.search.MigrateMangaSearchScreen
import eu.kanade.tachiyomi.ui.browse.manga.source.browse.BrowseMangaSourceScreen
import eu.kanade.tachiyomi.ui.browse.manga.source.globalsearch.GlobalMangaSearchScreen
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.entries.manga.track.MangaTrackInfoDialogHomeScreen
import eu.kanade.tachiyomi.ui.entries.suggestions.EntrySuggestionsScreen
import eu.kanade.tachiyomi.ui.entries.suggestions.toDirectEntryScreenOrNull
import eu.kanade.tachiyomi.ui.entries.suggestions.toGlobalSearchScreen
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.library.manga.MangaLibraryTab
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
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
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.source.manga.model.StubMangaSource
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.screens.LoadingScreen
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicBoolean

class MangaScreen(
    val mangaId: Long,
    val fromSource: Boolean = false,
    private val initialResolveConflicts: Boolean = false,
) : Screen(), AssistContentScreen {

    private var assistUrl: String? = null

    override fun onProvideAssistUrl() = assistUrl

    @Composable
    override fun Content() {
        if (!ifMangaSourcesLoaded()) {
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
                MangaScreenModel(
                    context,
                    lifecycleOwner.lifecycle,
                    mangaId,
                    fromSource,
                )
            }

        val state by screenModel.state.collectAsStateWithLifecycle()

        if (state is MangaScreenModel.State.Loading) {
            LoadingScreen()
            return
        }

        val successState = state as MangaScreenModel.State.Success
        val syncDecisions = rememberContentDecisionControls(
            Stack.MANGA,
            mangaId,
            screenModel::permitsContentDecision,
            privateNow = screenModel::isPrivateContentDecision,
            openPrivateReset = screenModel::preparePrivateReset,
            readiness = screenModel.contentReadiness,
            visibleContent = {
                (screenModel.state.value as? MangaScreenModel.State.Success)
                    ?.takeIf { screenModel.permitsContentDecision() }?.let { visible ->
                        ContentDecisionPresentation(
                            visible.manga.title,
                            visible.manga.source,
                            visible.manga.url,
                            visible.chapters.map {
                                it.chapter.let { value -> ContentDecisionChoice(value.id, value.name, value.url) }
                            },
                        )
                    }
            },
        )
        ContentDecisionDialogs(syncDecisions)
        val contentReady by screenModel.contentReadiness.collectAsStateWithLifecycle()
        var autoOpenedConflicts by rememberSaveable(mangaId) { mutableStateOf(false) }
        LaunchedEffect(initialResolveConflicts, contentReady, successState.manga.id) {
            if (initialResolveConflicts &&
                !autoOpenedConflicts &&
                contentReady &&
                screenModel.permitsContentDecision()
            ) {
                autoOpenedConflicts = true
                syncDecisions.resolve(
                    successState.manga.title,
                    successState.manga.source,
                    successState.manga.url,
                    successState.chapters.map {
                        it.chapter.let { item -> ContentDecisionChoice(item.id, item.name, item.url) }
                    },
                )
            }
        }

        val catalogAdmission = rememberCatalogAdmissionController(
            stack = Stack.MANGA,
            privateNow = screenModel::isPrivateContentDecision,
            onAdmitted = { admittedIdentity ->
                withTimeoutOrNull(2_000L) {
                    screenModel.state.first { currentState ->
                        val ready = currentState as? MangaScreenModel.State.Success ?: return@first false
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
            (screenModel.state.value as? MangaScreenModel.State.Success)?.contentSessions
                ?: successState.contentSessions

        fun requestCatalogAdmission(
            item: Chapter? = null,
            opening: Boolean = false,
            isAddToLibrary: Boolean = false,
            onContinue: suspend (admitted: Boolean) -> Unit,
        ) {
            val title = (screenModel.state.value as? MangaScreenModel.State.Success)?.manga ?: successState.manga
            if (item != null && item.mangaId != title.id) {
                scope.launch { onContinue(false) }
                return
            }
            if (opening &&
                item != null &&
                screenModel.source is StubMangaSource &&
                !screenModel.hasDownloadedChapter(item)
            ) {
                scope.launch { onContinue(false) }
                return
            }
            catalogAdmission.request(
                identity = SecondaryContentIdentity(title.id, title.source, title.url, item?.id ?: -1L, item?.url),
                isAddToLibrary = isAddToLibrary,
                onContinue = onContinue,
            )
        }

        fun requestCatalogAdmissionBatch(
            chapters: List<Chapter>,
            onContinue: suspend () -> Unit,
        ) {
            val title = (screenModel.state.value as? MangaScreenModel.State.Success)?.manga ?: successState.manga
            val identities = chapters
                .filter { it.mangaId == title.id }
                .map { SecondaryContentIdentity(title.id, title.source, title.url, it.id, it.url) }
            catalogAdmission.requestBatch(
                identities = identities,
                isAddToLibrary = false,
                onContinue = { onContinue() },
            )
        }
        val isHttpSource = remember { successState.source is HttpSource }

        val syncState = LibrarySyncPlatform.runtime()?.state?.collectAsStateWithLifecycle()?.value
        val getMangaIncognitoState = remember { Injekt.get<GetMangaIncognitoState>() }
        val sourceIncognito by remember(successState.manga.source) {
            getMangaIncognitoState.subscribe(successState.manga.source)
        }.collectAsStateWithLifecycle(initialValue = screenModel.isPrivateContentDecision())
        val isPrivate = sourceIncognito || screenModel.isPrivateContentDecision() || syncState?.globalIncognito == true
        val hasActiveSync = syncState?.enabled == true &&
            syncState.ready &&
            !syncState.profileReadFailed &&
            !syncState.switchingProfile &&
            !syncState.differentProfileOwner

        LaunchedEffect(successState.manga, screenModel.source, isPrivate) {
            if (isHttpSource && !isPrivate) {
                try {
                    withIOContext {
                        assistUrl = getMangaUrl(screenModel.manga, screenModel.source)
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to get manga URL" }
                }
            } else {
                assistUrl = null
            }
        }

        CompositionLocalProvider(LocalEntryPrivateReset provides isPrivate) {
            MangaScreen(
                state = successState,
                snackbarHostState = screenModel.snackbarHostState,
                nextUpdate = successState.manga.expectedNextUpdate,
                isTabletUi = isTabletUi(),
                isIncognito = isPrivate,
                chapterSwipeStartAction = screenModel.chapterSwipeStartAction,
                chapterSwipeEndAction = screenModel.chapterSwipeEndAction,
                navigateUp = navigator::pop,
                onChapterClicked = { chapter ->
                    requestCatalogAdmission(item = chapter, opening = true) {
                        openChapter(context, chapter, screenModel)
                    }
                },
                onDownloadChapter = screenModel::runChapterDownloadActions.takeIf {
                    !successState.source.isLocalOrStub()
                },
                onAddToLibraryClicked = {
                    val wasFavorite = (screenModel.state.value as? MangaScreenModel.State.Success)?.manga?.favorite
                        ?: successState.manga.favorite
                    requestCatalogAdmission(isAddToLibrary = !wasFavorite) { admitted ->
                        val latestFavorite =
                            (screenModel.state.value as? MangaScreenModel.State.Success)?.manga?.favorite
                                ?: successState.manga.favorite
                        if (!(admitted && !wasFavorite && latestFavorite)) {
                            screenModel.toggleFavorite()
                        }
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                },
                onWebViewClicked = {
                    openMangaInWebView(
                        navigator,
                        screenModel.manga,
                        screenModel.source,
                    )
                }.takeIf { isHttpSource },
                onWebViewLongClicked = {
                    copyMangaUrl(
                        context,
                        screenModel.manga,
                        screenModel.source,
                    )
                }.takeIf { isHttpSource },
                onTrackingClicked = {
                    if (!successState.hasLoggedInTrackers) {
                        navigator.push(SettingsScreen(SettingsScreen.Destination.Tracking))
                    } else {
                        screenModel.showTrackDialog()
                    }
                },
                onTagSearch = { tag ->
                    scope.launch { performGenreSearch(navigator, tag, screenModel.source!!) }
                },
                onRequestSuggestions = screenModel::requestSuggestions,
                onSuggestionClick = { item ->
                    if (
                        navigator.lastItem == this@MangaScreen &&
                        navigatingSuggestion.compareAndSet(false, true)
                    ) {
                        scope.launch {
                            try {
                                val destination = item.toDirectEntryScreenOrNull() ?: item.toGlobalSearchScreen()
                                if (navigator.lastItem == this@MangaScreen) {
                                    navigator.push(destination)
                                }
                            } finally {
                                navigatingSuggestion.set(false)
                            }
                        }
                    }
                },
                onSuggestionsSeeAll = {
                    navigator.push(EntrySuggestionsScreen(successState.manga.id, SuggestionMediaType.MANGA))
                },
                onRetrySuggestions = screenModel::retrySuggestions,
                onFilterButtonClicked = screenModel::showSettingsDialog,
                onRefresh = screenModel::fetchAllFromSource,
                onRetrySource = screenModel::retrySource,
                onContinueReading = {
                    scope.launch {
                        val continuation = withIOContext { screenModel.getContinuationChapter() }
                        if (continuation != null) {
                            val (chapter, observation) = continuation
                            requestCatalogAdmission(item = chapter, opening = true) {
                                openChapter(context, chapter, screenModel, observation)
                            }
                        }
                    }
                },
                onSearch = { query, global ->
                    scope.launch { performSearch(navigator, query, global) }
                },
                onCoverClicked = screenModel::showCoverDialog,
                onShareClicked = {
                    shareManga(context, screenModel.manga, screenModel.source)
                }.takeIf { isHttpSource },
                onDownloadActionClicked = screenModel::runDownloadAction.takeIf {
                    !successState.source.isLocalOrStub()
                },
                onEditCategoryClicked = screenModel::showChangeCategoryDialog.takeIf { successState.manga.favorite },
                onEditFetchIntervalClicked = screenModel::showSetMangaFetchIntervalDialog.takeIf {
                    successState.manga.favorite
                },
                onResolveClicked = {
                    syncDecisions.resolve(
                        successState.manga.title,
                        successState.manga.source,
                        successState.manga.url,
                        successState.chapters.map {
                            it.chapter.let { item -> ContentDecisionChoice(item.id, item.name, item.url) }
                        },
                    )
                }.takeIf {
                    hasActiveSync &&
                        (successState.hasSyncConflict || successState.hasMembershipConflict)
                },
                onResetClicked = {
                    syncDecisions.reset(
                        successState.manga.title,
                        successState.manga.source,
                        successState.manga.url,
                        successState.chapters.map {
                            it.chapter.let { item -> ContentDecisionChoice(item.id, item.name, item.url) }
                        },
                    )
                }.takeIf {
                    isPrivate || (hasActiveSync && successState.isTitleIncorporated)
                },
                onMigrateClicked = {
                    navigator.push(MigrateMangaSearchScreen(successState.manga.id))
                }.takeIf { successState.manga.favorite },
                onMultiBookmarkClicked = { chapters, bookmark ->
                    requestCatalogAdmissionBatch(chapters) {
                        screenModel.bookmarkChapters(chapters, bookmark, currentContentSessions())
                    }
                },
                onMultiMarkAsReadClicked = { chapters, read ->
                    requestCatalogAdmissionBatch(chapters) {
                        screenModel.markChaptersRead(chapters, read, currentContentSessions())
                    }
                },
                onMarkPreviousAsReadClicked = { pointer ->
                    screenModel.markPreviousChapterRead(pointer, successState)
                },
                onMultiDeleteClicked = screenModel::showDeleteChapterDialog,
                onChapterSwipe = screenModel::chapterSwipe,
                onChapterSelected = screenModel::toggleSelection,
                onAllChapterSelected = screenModel::toggleAllSelection,
                onInvertSelection = screenModel::invertSelection,
            )
        }

        var showScanlatorsDialog by remember { mutableStateOf(false) }

        val onDismissRequest = {
            screenModel.dismissDialog()
            screenModel.isFromChangeCategory = false
        }
        when (val dialog = successState.dialog) {
            null -> {}
            is MangaScreenModel.Dialog.ChangeCategory -> {
                ChangeCategoryDialog(
                    initialSelection = dialog.initialSelection,
                    allowEmptySelection = dialog.decision.hasScope,
                    dismissOnAction = false,
                    onDismissRequest = onDismissRequest,
                    onEditCategories = {
                        val allowed = screenModel.prepareCategoryEditor(dialog.decision)
                        onDismissRequest()
                        if (allowed) {
                            navigator.push(CategoriesTab)
                            CategoriesTab.showMangaCategory()
                        }
                    },
                    onConfirm = { include, _ ->
                        screenModel.moveMangaToCategoriesAndAddToLibrary(dialog.manga, include, dialog.decision)
                        onDismissRequest()
                    },
                )
            }
            is MangaScreenModel.Dialog.DeleteChapters -> {
                DeleteItemsDialog(
                    onDismissRequest = onDismissRequest,
                    onConfirm = {
                        screenModel.toggleAllSelection(false)
                        screenModel.deleteChapters(dialog.chapters)
                    },
                    isManga = true,
                )
            }

            is MangaScreenModel.Dialog.DuplicateManga -> {
                DuplicateMangaDialog(
                    onDismissRequest = onDismissRequest,
                    onConfirm = { screenModel.toggleFavorite(onRemoved = {}, checkDuplicate = false) },
                    onOpenManga = { navigator.push(MangaScreen(dialog.duplicate.id)) },
                    onMigrate = {
                        screenModel.showMigrateDialog(dialog.duplicate)
                    },
                )
            }

            is MangaScreenModel.Dialog.Migrate -> {
                MigrateMangaDialog(
                    entry = dialog.entry,
                    oldManga = dialog.oldManga,
                    newManga = dialog.newManga,
                    screenModel = rememberScreenModel(tag = dialog.entry?.id) {
                        MigrateMangaDialogScreenModel()
                    },
                    onDismissRequest = onDismissRequest,
                    onClickTitle = { navigator.push(MangaScreen(dialog.oldManga.id)) },
                    onPopScreen = { navigator.replace(MangaScreen(dialog.newManga.id)) },
                )
            }
            MangaScreenModel.Dialog.SettingsSheet -> ChapterSettingsDialog(
                onDismissRequest = onDismissRequest,
                manga = successState.manga,
                onDownloadFilterChanged = screenModel::setDownloadedFilter,
                onUnreadFilterChanged = screenModel::setUnreadFilter,
                onBookmarkedFilterChanged = screenModel::setBookmarkedFilter,
                onSortModeChanged = screenModel::setSorting,
                onDisplayModeChanged = screenModel::setDisplayMode,
                onSetAsDefault = screenModel::setCurrentSettingsAsDefault,
                onResetToDefault = screenModel::resetToDefaultSettings,
                scanlatorFilterActive = successState.scanlatorFilterActive,
                onScanlatorFilterClicked = { showScanlatorsDialog = true },
            )
            is MangaScreenModel.Dialog.TrackSheet -> {
                NavigatorAdaptiveSheet(
                    screen = MangaTrackInfoDialogHomeScreen(
                        entryToken = dialog.entryToken,
                        mangaId = successState.manga.id,
                        mangaTitle = successState.manga.title,
                        sourceId = successState.source.id,
                    ),
                    enableSwipeDismiss = { it.lastItem is MangaTrackInfoDialogHomeScreen },
                    onDismissRequest = onDismissRequest,
                )
            }
            MangaScreenModel.Dialog.FullCover -> {
                val sm = rememberScreenModel { MangaCoverScreenModel(successState.manga.id) }
                val manga by sm.state.collectAsState()
                if (manga != null) {
                    val getContent = rememberLauncherForActivityResult(
                        ActivityResultContracts.GetContent(),
                    ) {
                        if (it == null) return@rememberLauncherForActivityResult
                        sm.editCover(context, it)
                    }
                    MangaCoverDialog(
                        manga = manga!!,
                        snackbarHostState = sm.snackbarHostState,
                        isCustomCover = remember(manga) { manga!!.hasCustomCover() },
                        onShareClick = { sm.shareCover(context) },
                        onSaveClick = { sm.saveCover(context) },
                        onEditClick = {
                            when (it) {
                                EditCoverAction.EDIT -> getContent.launch("image/*")
                                EditCoverAction.DELETE -> sm.deleteCustomCover(context)
                            }
                        },
                        onDismissRequest = onDismissRequest,
                    )
                } else {
                    LoadingScreen(Modifier.systemBarsPadding())
                }
            }
            is MangaScreenModel.Dialog.SetMangaFetchInterval -> {
                SetIntervalDialog(
                    interval = dialog.manga.fetchInterval,
                    nextUpdate = dialog.manga.expectedNextUpdate,
                    onDismissRequest = onDismissRequest,
                    isManga = true,
                    onValueChanged = { interval: Int -> screenModel.setFetchInterval(dialog.manga, interval) }
                        .takeIf { screenModel.isUpdateIntervalEnabled },
                )
            }
        }

        if (showScanlatorsDialog) {
            ScanlatorFilterDialog(
                availableScanlators = successState.availableScanlators,
                excludedScanlators = successState.excludedScanlators,
                onDismissRequest = { showScanlatorsDialog = false },
                onConfirm = screenModel::setExcludedScanlators,
            )
        }
    }

    private fun openChapter(
        context: Context,
        chapter: Chapter,
        model: MangaScreenModel,
        continuation: String? = null,
    ) {
        val source = model.source
        if (source is StubMangaSource && !model.hasDownloadedChapter(chapter)) {
            showMissingIncorporatedSource(context, source.toString())
            return
        }
        var request: PrivateProgressLaunches.Request? = null
        try {
            val session = model.privateProgressForLaunch()
            if (session == null) {
                context.startActivity(
                    ReaderActivity.newIntent(
                        context,
                        chapter.mangaId,
                        chapter.id,
                        sourceId = model.manga?.source,
                    ).apply {
                        continuation?.let { putExtra(ContentContinuation.EXTRA, it) }
                    },
                )
            } else {
                request = PrivateProgressLaunches.offer(
                    session,
                    PrivateProgressSession.Item(chapter.id, chapter.mangaId, chapter.url),
                )
                context.startActivity(
                    Intent(context, ReaderActivity::class.java).apply {
                        action = PrivateProgressLaunches.ACTION
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    },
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

    private fun getMangaUrl(manga_: Manga?, source_: MangaSource?): String? {
        val manga = manga_ ?: return null
        val source = source_ as? HttpSource ?: return null

        return try {
            source.getMangaUrl(manga.toSManga())
        } catch (e: Exception) {
            null
        }
    }

    private fun openMangaInWebView(navigator: Navigator, manga_: Manga?, source_: MangaSource?) {
        getMangaUrl(manga_, source_)?.let { url ->
            navigator.push(
                WebViewScreen(
                    url = url,
                    initialTitle = manga_?.title,
                    sourceId = source_?.id,
                ),
            )
        }
    }

    private fun shareManga(context: Context, manga_: Manga?, source_: MangaSource?) {
        try {
            getMangaUrl(manga_, source_)?.let { url ->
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
            navigator.push(GlobalMangaSearchScreen(query))
            return
        }

        if (navigator.size < 2) {
            return
        }

        when (val previousController = navigator.items[navigator.size - 2]) {
            is HomeScreen -> {
                navigator.pop()
                MangaLibraryTab.search(query)
            }
            is BrowseMangaSourceScreen -> {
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
        source: MangaSource,
    ) {
        if (navigator.size < 2) {
            return
        }

        val previousController = navigator.items[navigator.size - 2]
        if (previousController is BrowseMangaSourceScreen && source is HttpSource) {
            navigator.pop()
            previousController.searchGenre(genreName)
        } else {
            performSearch(navigator, genreName, global = false)
        }
    }

    /**
     * Copy Manga URL to Clipboard
     */
    private fun copyMangaUrl(context: Context, manga_: Manga?, source_: MangaSource?) {
        val manga = manga_ ?: return
        val source = source_ as? HttpSource ?: return
        val url = source.getMangaUrl(manga.toSManga())
        context.copyToClipboard(url, url)
    }
}
