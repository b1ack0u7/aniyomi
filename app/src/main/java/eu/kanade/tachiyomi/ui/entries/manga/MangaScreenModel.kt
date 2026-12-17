package eu.kanade.tachiyomi.ui.entries.manga

import android.content.Context
import android.util.Log
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.util.fastAny
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.flowWithLifecycle
import aniyomi.data.sync.causal.MangaSecondaryContentWriter
import aniyomi.data.sync.causal.validateCatalogRefreshEdition
import aniyomi.domain.sync.causal.CatalogMutationPolicy
import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentCompletionBatch
import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.core.preference.asState
import eu.kanade.core.util.addOrRemove
import eu.kanade.core.util.insertSeparators
import eu.kanade.domain.entries.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.entries.manga.interactor.SetExcludedScanlators
import eu.kanade.domain.entries.manga.interactor.UpdateManga
import eu.kanade.domain.entries.manga.model.chaptersFiltered
import eu.kanade.domain.entries.manga.model.downloadedFilter
import eu.kanade.domain.entries.manga.model.isInitialCatalogHydration
import eu.kanade.domain.entries.manga.model.toSManga
import eu.kanade.domain.items.chapter.interactor.GetAvailableScanlators
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.items.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.items.chapter.model.toSChapter
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.CatalogRefreshResult
import eu.kanade.domain.sync.CategoryReferenceUse
import eu.kanade.domain.sync.ContentContinuation
import eu.kanade.domain.sync.ContentContinuationSelection
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LocalContentWriteQueue
import eu.kanade.domain.sync.MangaCatalogRefresh
import eu.kanade.domain.sync.PrivateProgressSession
import eu.kanade.domain.sync.PrivateResetDecision
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.TrackerIncomingAccountContextException
import eu.kanade.domain.sync.detailCategoryMembershipContext
import eu.kanade.domain.sync.leaveDetailForCategoryEditor
import eu.kanade.domain.sync.librarySyncFailureTrace
import eu.kanade.domain.sync.projectChapter
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.track.manga.interactor.AddMangaTracks
import eu.kanade.domain.track.manga.interactor.RefreshMangaTracks
import eu.kanade.domain.track.manga.interactor.TrackChapter
import eu.kanade.domain.track.model.AutoTrackState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.presentation.entries.DownloadAction
import eu.kanade.presentation.entries.manga.components.ChapterDownloadAction
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.data.suggestions.SuggestionCache
import eu.kanade.tachiyomi.data.suggestions.SuggestionCoordinator
import eu.kanade.tachiyomi.data.suggestions.SuggestionState
import eu.kanade.tachiyomi.data.suggestions.SuggestionStream
import eu.kanade.tachiyomi.data.suggestions.manga.MangaSearchFallbackEngine
import eu.kanade.tachiyomi.data.suggestions.toSuggestionSeed
import eu.kanade.tachiyomi.data.track.EnhancedMangaTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.SourceAccessRestriction
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.manga.isLocalOrStub
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.chapter.getNextUnread
import eu.kanade.tachiyomi.util.removeCovers
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import mihon.domain.items.chapter.interactor.FilterChaptersForDownload
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.manga.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.applyFilter
import tachiyomi.domain.entries.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.entries.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.entries.manga.interactor.SetMangaChapterFlags
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.items.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.items.chapter.interactor.UpdateChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.model.ChapterUpdate
import tachiyomi.domain.items.chapter.model.NoChaptersException
import tachiyomi.domain.items.chapter.service.calculateChapterGap
import tachiyomi.domain.items.chapter.service.getChapterSort
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.source.local.entries.manga.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.floor

class MangaScreenModel(
    private val context: Context,
    private val lifecycle: Lifecycle,
    private val mangaId: Long,
    private val isFromSource: Boolean,
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val trackPreferences: TrackPreferences = Injekt.get(),
    readerPreferences: ReaderPreferences = Injekt.get(),
    private val trackerManager: TrackerManager = Injekt.get(),
    private val trackChapter: TrackChapter = Injekt.get(),
    private val downloadManager: MangaDownloadManager = Injekt.get(),
    private val downloadCache: MangaDownloadCache = Injekt.get(),
    private val getMangaAndChapters: GetMangaWithChapters = Injekt.get(),
    private val getDuplicateLibraryManga: GetDuplicateLibraryManga = Injekt.get(),
    private val getAvailableScanlators: GetAvailableScanlators = Injekt.get(),
    private val getExcludedScanlators: GetExcludedScanlators = Injekt.get(),
    private val setExcludedScanlators: SetExcludedScanlators = Injekt.get(),
    private val setMangaChapterFlags: SetMangaChapterFlags = Injekt.get(),
    private val setMangaDefaultChapterFlags: SetMangaDefaultChapterFlags = Injekt.get(),
    private val setReadStatus: SetReadStatus = Injekt.get(),
    private val updateChapter: UpdateChapter = Injekt.get(),
    private val updateManga: UpdateManga = Injekt.get(),
    private val syncChaptersWithSource: SyncChaptersWithSource = Injekt.get(),
    private val getCategories: GetMangaCategories = Injekt.get(),
    private val getTracks: GetMangaTracks = Injekt.get(),
    private val addTracks: AddMangaTracks = Injekt.get(),
    private val setMangaCategories: SetMangaCategories = Injekt.get(),
    private val mangaRepository: MangaRepository = Injekt.get(),
    private val filterChaptersForDownload: FilterChaptersForDownload = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val suggestionCoordinator: SuggestionCoordinator = Injekt.get(),
    private val searchFallbackEngine: MangaSearchFallbackEngine = Injekt.get(),
    private val sourceRequests: SourceRequestCoordinator = Injekt.get(),
    private val getIncognitoState: GetMangaIncognitoState = Injekt.get(),
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val membershipWriter: () -> SecondaryContentWriter = { MangaSecondaryContentWriter(Injekt.get()) },
    val snackbarHostState: SnackbarHostState = SnackbarHostState(),
) : StateScreenModel<MangaScreenModel.State>(State.Loading) {

    private var privateSessionOrigin: Boolean? = null

    @Volatile
    private var contentMutationsClosed = false

    @Volatile
    private var privateProgress: PrivateProgressSession? = null
    private val privateResetMutex = kotlinx.coroutines.sync.Mutex()
    private val contentOverlay = MangaContentOverlay { privateProgress }
    private var membershipViewDecision: CategoryMembershipDecision? = null
    private var observedMembershipRevision = Long.MIN_VALUE
    private var observedMembershipIdentity: Pair<Long, String>? = null
    private val membershipViewMutex = Mutex()
    private val initialContentReady = kotlinx.coroutines.CompletableDeferred<Unit>()

    private val mutableContentReadiness = MutableStateFlow(false)
    val contentReadiness = mutableContentReadiness.asStateFlow()
    private val disposedState = MutableStateFlow(false)

    @Volatile
    private var contentContextReady = false
        set(value) {
            field = value
            mutableContentReadiness.value = value
        }

    @Volatile
    private var readyContextKey: Triple<Pair<Long, String>, Long, Pair<Boolean, Boolean>>? = null
    private val contentWrites = LocalContentWriteQueue()
    private var trackerEntry: eu.kanade.domain.sync.TrackerIncomingEntry? = null
    private val contentSessions = mutableMapOf<Long, ContentSession>()
    private val retiredParentSessions = mutableListOf<ContentSession>()
    private val inFlightMembershipCommit = AtomicInteger(0)
    private val contentSessionMutex = Mutex()
    private var observedChapterIdentity: Pair<Long, String>? = null
    private var observedChapterPrivate: Boolean? = null
    private var observedChapterRows: List<Chapter>? = null

    @Volatile
    private var observedChapterRevision = Long.MIN_VALUE

    @Volatile
    private var lastContinuationRevision = Long.MIN_VALUE
    private var observedChapterSessions = emptyMap<Long, ContentSession>()

    @Volatile
    private var lastDetailSyncRequestAtMs = Long.MIN_VALUE

    private fun requestDetailSync() {
        if (contentMutationsClosed) return
        val now = System.currentTimeMillis()
        if (lastDetailSyncRequestAtMs != Long.MIN_VALUE &&
            now - lastDetailSyncRequestAtMs < DETAIL_SYNC_THROTTLE_MS
        ) {
            return
        }
        lastDetailSyncRequestAtMs = now
        LibrarySyncPlatform.runtime()?.requestDetailSync(Stack.MANGA)
    }

    private fun isMembershipDecisionActive(): Boolean =
        successState?.dialog is Dialog.ChangeCategory || inFlightMembershipCommit.get() > 0

    private fun flushRetiredParentSessionsIfIdle() {
        if (!isMembershipDecisionActive() && retiredParentSessions.isNotEmpty()) {
            retiredParentSessions.forEach { it.close() }
            retiredParentSessions.clear()
        }
    }

    private suspend fun finishMembershipCommit() {
        val remaining = inFlightMembershipCommit.decrementAndGet()
        if (remaining == 0) {
            withContext(NonCancellable) {
                contentSessionMutex.withLock {
                    flushRetiredParentSessionsIfIdle()
                }
            }
            val current = successState?.manga
            if (current != null && !disposedState.value && !contentMutationsClosed && !contentOverlay.isClosed) {
                observeMembershipView(current, lastContinuationRevision)
            }
        }
    }

    private fun retireOrCloseParentSession(session: ContentSession) {
        if (isMembershipDecisionActive()) {
            retiredParentSessions.add(session)
        } else {
            session.close()
            retiredParentSessions.forEach { it.close() }
            retiredParentSessions.clear()
        }
    }

    private suspend fun observeChapterSessions(
        rows: List<Chapter>,
        title: Manga,
        revision: Long,
    ): Map<Long, ContentSession> =
        contentSessionMutex.withLock {
            if (contentMutationsClosed || contentOverlay.isClosed) {
                return@withLock emptyMap()
            }
            val private = isPrivateSession
            if (private != getIncognitoState.await(title.source)) {
                contentMutationsClosed = true
                return@withLock emptyMap()
            }
            val previousParent = contentSessions[-1L]
            val refreshParent = revision != observedChapterRevision ||
                previousParent == null ||
                (!previousParent.isPrivate && !previousParent.isCurrentContext)
            val identity = title.source to title.url
            if (!refreshParent &&
                identity == observedChapterIdentity &&
                private == observedChapterPrivate &&
                rows == observedChapterRows &&
                observedChapterSessions.values.all { it.isCurrentContext }
            ) {
                return@withLock observedChapterSessions
            }
            val itemUrls = rows.associate { it.id to it.url }
            val captured = if (private) {
                val parentMap = if (refreshParent) {
                    ContentSessions.openBatch(Stack.MANGA, mangaId, listOf(-1L), false)
                } else {
                    emptyMap()
                }
                val itemMap = ContentSessions.openBatch(Stack.MANGA, mangaId, rows.map { it.id }, true)
                parentMap + itemMap
            } else {
                val ids = if (refreshParent) rows.map { it.id } + -1L else rows.map { it.id }
                ContentSessions.openBatch(Stack.MANGA, mangaId, ids, false)
            }
            if (refreshParent) {
                val removedParent = contentSessions.remove(-1L)
                val replacement = captured[-1L]
                if (replacement != null) contentSessions[-1L] = replacement
                if (removedParent != null && removedParent !== replacement) {
                    retireOrCloseParentSession(removedParent)
                } else {
                    flushRetiredParentSessionsIfIdle()
                }
            }
            val staleKeys = contentSessions.entries
                .filter { (key, session) -> key != -1L && !session.isPrivate && !session.isCurrentContext }
                .map { it.key }
            staleKeys.forEach { key -> contentSessions.remove(key)?.close() }
            val opened = captured.filterKeys { it != -1L }
                .mapNotNull { (id, session) ->
                    session?.takeIf {
                        it.matchesObservedItem(Stack.MANGA, title.source, title.url, itemUrls.getValue(id))
                    }?.let { id to it }
                }.toMap()
            observedChapterIdentity = identity
            observedChapterPrivate = private
            observedChapterRows = rows
            observedChapterRevision = revision
            observedChapterSessions = opened
            opened
        }

    private val isPrivateSession: Boolean
        get() = privateSessionOrigin ?: getIncognitoState.await(manga?.source)

    fun permitsPublicContentDecision(): Boolean = !contentMutationsClosed &&
        !isPrivateSession &&
        !getIncognitoState.await(manga?.source)

    fun permitsContentDecision(): Boolean = contentContextReady &&
        !contentMutationsClosed &&
        isPrivateSession == getIncognitoState.await(manga?.source)

    fun isPrivateContentDecision(): Boolean =
        isPrivateSession || getIncognitoState.await(manga?.source)

    fun privateProgressForLaunch(): PrivateProgressSession? = privateProgress?.also {
        check(permitsContentDecision() && isPrivateContentDecision() && it.isCurrent) {
            "Private progress context expired"
        }
    }

    suspend fun preparePrivateReset(
        itemId: Long?,
        expectedSource: Long,
        expectedUrl: String,
        expectedItemUrl: String?,
        dialogCurrent: () -> Boolean,
    ): PrivateResetDecision {
        fun current() = dialogCurrent() && permitsContentDecision() && isPrivateContentDecision()
        check(current())
        val title = getMangaAndChapters.awaitManga(mangaId)
        check(current() && title.source == expectedSource && title.url == expectedUrl)
        val rows = getMangaAndChapters.awaitChapters(mangaId, applyScanlatorFilter = true)
        check(current())
        if (itemId != null) check(rows.singleOrNull { it.id == itemId }?.url == expectedItemUrl)
        val session = privateResetMutex.withLock {
            check(current())
            privateProgress ?: PrivateProgressSession(
                Stack.MANGA,
                mangaId,
                title.source,
                title.url,
            ) {
                !disposedState.value &&
                    !contentMutationsClosed &&
                    isPrivateSession &&
                    getIncognitoState.await(title.source)
            }.also { created ->
                privateProgress = created
                screenModelScope.launchIO {
                    var invalidated = false
                    kotlinx.coroutines.flow.merge(
                        created.updates,
                        ContentSessions.providerChanges,
                        ContentPrivacyBoundary.changes,
                    ).collect {
                        if (ContentPrivacyBoundary.isChanging) return@collect
                        if (!created.isCurrent && !invalidated) {
                            invalidated = true
                            contentMutationsClosed = true
                            contentOverlay.close()
                            val latestTitle = getMangaAndChapters.awaitManga(mangaId)
                            val latestChildren = getMangaAndChapters.awaitChapters(mangaId, applyScanlatorFilter = true)
                            updateSuccessState { state ->
                                state.copy(
                                    manga = latestTitle,
                                    chapters = latestChildren.toChapterListItems(latestTitle),
                                    dialog = null,
                                )
                            }
                        } else if (!invalidated) {
                            refreshPrivateOverlay()
                        }
                    }
                }
            }
        }
        check(session.observeTitle(title.id, title.source, title.url))
        rows.forEach { check(session.observe(PrivateProgressSession.Item(it.id, mangaId, it.url))) }
        val preview = session.preview(itemId)
        return PrivateResetDecision({ current() && session.isCurrent }) {
            check(current() && session.isCurrent)
            val latest = getMangaAndChapters.awaitManga(mangaId)
            check(current() && session.observeTitle(latest.id, latest.source, latest.url))
            val children = getMangaAndChapters.awaitChapters(mangaId, applyScanlatorFilter = true)
            check(current() && session.isCurrent)
            if (itemId != null) check(children.singleOrNull { it.id == itemId }?.url == expectedItemUrl)
            children.forEach { check(session.observe(PrivateProgressSession.Item(it.id, mangaId, it.url))) }
            check(current() && session.isCurrent)
            session.reset(preview)
            contentOverlay.clearCompletion(itemId)
            refreshPrivateOverlay()
        }
    }

    private suspend fun awaitContentContextReady(): Boolean {
        if (contentMutationsClosed) return false
        if (contentContextReady) return true
        if (disposedState.value) return false
        withTimeoutOrNull(CONTENT_READY_TIMEOUT_MS) {
            combine(contentReadiness, disposedState) { ready, disposed ->
                ready || disposed || contentMutationsClosed
            }.first { it }
        }
        return contentContextReady && !contentMutationsClosed
    }

    private suspend fun toastContentContextUnavailable() {
        if (disposedState.value) return
        val message = if (contentMutationsClosed) {
            AYMR.strings.content_session_reopen_required
        } else {
            AYMR.strings.sync_action_preparing
        }
        withUIContext { context.toast(message) }
    }

    internal fun isPrivacyContextError(): Boolean {
        if (contentMutationsClosed) return true
        val origin = privateSessionOrigin
        val sourceId = manga?.source
        return (origin != null && origin != getIncognitoState.await(sourceId)) ||
            ContentPrivacyBoundary.isChanging
    }

    private suspend fun observeTitleSyncState(): Pair<Boolean, Boolean> {
        val provider = ContentSessions.provider ?: return false to false
        val target = try {
            provider.target(Stack.MANGA, mangaId, -1L)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return false to false
        } ?: return false to false
        val hasMembershipConflict = try {
            val state = target.repository.reviewedBackupStates(setOf(target.edition))[target.edition.id]
            if (state == null) {
                false
            } else {
                val canonical = state.editionAliases[target.edition.id] ?: target.edition.id
                state.registers.any { (field, register) ->
                    field.kind == Field.MEMBERSHIP && field.editionId == canonical && register.conflictId != null
                } ||
                    state.organization.registers.any { (field, register) ->
                        field.kind == Field.MEMBERSHIP && field.editionId == canonical && register.conflictId != null
                    }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
        return hasMembershipConflict to true
    }

    private suspend fun isEditionSyncConflicted(): Boolean {
        if (successState?.hasSyncConflict == true) return true
        val provider = ContentSessions.provider ?: return false
        return try {
            val target = provider.target(Stack.MANGA, mangaId, -1L) ?: return false
            val state = target.repository.reviewedBackupStates(setOf(target.edition))[target.edition.id] ?: return false
            val canonical = state.editionAliases[target.edition.id] ?: target.edition.id
            canonical in state.blockedEditions
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun contentSession(
        chapterId: Long = -1,
        observed: Map<Long, ContentSession>? = null,
        requireContextReady: Boolean = true,
    ): ContentSession? {
        if (requireContextReady && !awaitContentContextReady()) {
            toastContentContextUnavailable()
            return null
        }
        return contentSessionMutex.withLock {
            if (privateSessionOrigin != null &&
                privateSessionOrigin != getIncognitoState.await(manga?.source)
            ) {
                contentMutationsClosed = true
            }
            if (contentOverlay.isClosed) contentMutationsClosed = true
            if (contentMutationsClosed) {
                withUIContext { context.toast(context.stringResource(AYMR.strings.content_session_reopen_required)) }
                return@withLock null
            }
            val cached = if (observed == null) contentSessions[chapterId] else observed[chapterId]
            if (observed != null && cached == null) {
                val message = if (isEditionSyncConflicted()) {
                    AYMR.strings.content_session_conflict_requires_resolution
                } else {
                    AYMR.strings.content_session_refresh_required
                }
                withUIContext { context.toast(message) }
                return@withLock null
            }
            if (cached != null && !cached.isPrivate && !cached.isCurrentContext) {
                traceCompletion("cached-stale", cached)
                if (observed == null) {
                    val removed = contentSessions.remove(chapterId)
                    if (removed != null) retireOrCloseParentSession(removed)
                } else {
                    withUIContext {
                        context.toast(context.stringResource(AYMR.strings.content_session_refresh_required))
                    }
                    return@withLock null
                }
            } else if (cached != null) {
                return@withLock cached
            }
            try {
                val openPrivate = chapterId != -1L && isPrivateSession
                contentSessions.getOrPut(chapterId) {
                    ContentSessions.open(Stack.MANGA, mangaId, chapterId, openPrivate)
                }
            } catch (e: ContentConflictException) {
                withUIContext {
                    context.toast(context.stringResource(AYMR.strings.content_session_conflict_requires_resolution))
                }
                null
            }
        }
    }

    private fun traceCompletion(
        phase: String,
        session: ContentSession? = null,
        completionPermitted: Boolean? = null,
    ) {
        runCatching {
            val status = session?.let {
                " hasScope=${it.hasScope} isPrivate=${it.isPrivate}" +
                    " isCurrent=${it.isCurrentContext} permitsEffects=${it.permitsEffects}"
            }.orEmpty()
            val completion = completionPermitted?.let { " completionPermitted=$it" }.orEmpty()
            Log.w("ContentMutation", "ContentMutation stack=MANGA phase=$phase$status$completion")
        }
    }

    private fun refreshPrivateOverlay() {
        if (contentMutationsClosed || !isPrivateSession) return
        updateSuccessState {
            it.copy(
                manga = contentOverlay.apply(it.manga),
                chapters = it.chapters.map { item -> item.copy(chapter = contentOverlay.apply(item.chapter)) },
            )
        }
    }

    override fun onDispose() {
        disposedState.value = true
        val tracker = trackerEntry
        trackerEntry = null
        contentWrites.close {
            contentSessionMutex.withLock {
                contentMutationsClosed = true
                readyContextKey = null
                observedChapterSessions.values.forEach { it.close() }
                retiredParentSessions.forEach { it.close() }
                retiredParentSessions.clear()
                contentOverlay.close()
                contentSessions.values.forEach { it.close() }
                membershipViewDecision?.close()
            }
            tracker?.close()
        }
        super.onDispose()
    }

    private val successState: State.Success?
        get() = state.value as? State.Success

    val manga: Manga?
        get() = successState?.manga

    val source: MangaSource?
        get() = successState?.source

    fun hasDownloadedChapter(chapter: Chapter): Boolean {
        val title = manga ?: return false
        if (chapter.mangaId != title.id) return false
        return downloadManager.isChapterDownloaded(chapter.name, chapter.scanlator, title.title, title.source)
    }

    private val isFavorited: Boolean
        get() = manga?.favorite ?: false

    private val allChapters: List<ChapterList.Item>?
        get() = successState?.chapters

    private val filteredChapters: List<ChapterList.Item>?
        get() = successState?.processedChapters

    val chapterSwipeStartAction = libraryPreferences.swipeChapterEndAction().get()
    val chapterSwipeEndAction = libraryPreferences.swipeChapterStartAction().get()
    var autoTrackState = trackPreferences.autoUpdateTrackOnMarkRead().get()

    private val skipFiltered by readerPreferences.skipFiltered().asState(screenModelScope)

    val isUpdateIntervalEnabled =
        LibraryPreferences.ENTRY_OUTSIDE_RELEASE_PERIOD in libraryPreferences.autoUpdateItemRestrictions().get()

    private val selectedPositions: Array<Int> = arrayOf(-1, -1) // first and last selected index in list
    private val selectedChapterIds: HashSet<Long> = HashSet()

    internal var isFromChangeCategory: Boolean = false

    internal val autoOpenTrack: Boolean
        get() = successState?.trackingAvailable == true &&
            !getIncognitoState.await(manga?.source) &&
            trackPreferences.trackOnAddingToLibrary().get()

    /**
     * Helper function to update the UI state only if it's currently in success state
     */
    private inline fun updateSuccessState(func: (State.Success) -> State.Success) {
        mutableState.update {
            when (it) {
                State.Loading -> it
                is State.Success -> func(it)
            }
        }
    }

    init {
        screenModelScope.launchIO {
            initialContentReady.await()
            combine(
                getMangaAndChapters.subscribe(mangaId, applyScanlatorFilter = true).distinctUntilChanged(),
                ContentContinuation.changes(Stack.MANGA),
            ) { rows, revision -> rows to revision }
                .flowWithLifecycle(lifecycle)
                .collectLatest { (rows, continuationRevision) ->
                    val (manga, chapters) = rows
                    if (isPrivateSession) {
                        contentOverlay.apply(manga)
                        chapters.forEach { contentOverlay.apply(it) }
                    }
                    val currentContextKey = Triple(
                        manga.source to manga.url,
                        ContentSessions.providerGeneration,
                        isPrivateSession to getIncognitoState.await(manga.source),
                    )
                    val keepReady = contentContextReady &&
                        readyContextKey == currentContextKey &&
                        !contentMutationsClosed &&
                        !contentOverlay.isClosed
                    if (!keepReady) {
                        contentContextReady = false
                        readyContextKey = null
                    }
                    lastContinuationRevision = continuationRevision
                    val sameRevision = continuationRevision == observedChapterRevision
                    updateSuccessState {
                        it.copy(
                            manga = if (isPrivateSession) contentOverlay.apply(manga) else manga,
                            continueTargetAvailable = if (keepReady) {
                                it.continueTargetAvailable
                            } else if (ContentSessions.provider == null) {
                                null
                            } else {
                                false
                            },
                            hasSyncConflict = if (keepReady) it.hasSyncConflict else false,
                            hasMembershipConflict = if (keepReady) it.hasMembershipConflict else false,
                            isTitleIncorporated = if (keepReady) it.isTitleIncorporated else false,
                            chapters = chapters.map { chapter ->
                                if (isPrivateSession) contentOverlay.apply(chapter) else chapter
                            }.toChapterListItems(
                                manga,
                                if (keepReady && sameRevision) it.contentSessions else emptyMap(),
                            ),
                        )
                    }
                    var captureAttempt = 0
                    while (true) {
                        captureAttempt++
                        try {
                            val sessions = observeChapterSessions(chapters, manga, continuationRevision)
                            val continuation = ContentContinuation.select(Stack.MANGA, manga.id, isPrivateSession) {
                                !contentMutationsClosed &&
                                    successState?.manga?.let {
                                        it.id == manga.id && it.source == manga.source && it.url == manga.url
                                    } == true
                            }
                            observeMembershipView(manga, continuationRevision)
                            val (hasMembershipConflict, isTitleIncorporated) = observeTitleSyncState()
                            if (!getIncognitoState.await(manga.source)) {
                                trackerEntry = try {
                                    eu.kanade.domain.sync.TrackerIncomingEntry.observe(
                                        trackerEntry,
                                        Stack.MANGA,
                                        manga.id,
                                        manga.source,
                                        manga.url,
                                    ) { getIncognitoState.await(manga.source) || contentMutationsClosed }
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    null
                                }
                            }
                            updateSuccessState {
                                it.copy(
                                    chapters = chapters.map { chapter ->
                                        if (isPrivateSession) contentOverlay.apply(chapter) else chapter
                                    }.toChapterListItems(manga, sessions),
                                    continueTargetAvailable = continuation.available,
                                    hasSyncConflict = continuation.hasConflict,
                                    hasMembershipConflict = hasMembershipConflict,
                                    isTitleIncorporated = isTitleIncorporated,
                                )
                            }
                            readyContextKey = currentContextKey
                            contentContextReady = !contentMutationsClosed && !contentOverlay.isClosed
                            break
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            readyContextKey = null
                            contentContextReady = false
                            val privacyChanged = privateSessionOrigin != null &&
                                privateSessionOrigin != getIncognitoState.await(manga.source)
                            if (privacyChanged) {
                                contentMutationsClosed = true
                                logcat(LogPriority.ERROR, error)
                                break
                            }
                            if (captureAttempt >= CONTENT_CAPTURE_MAX_ATTEMPTS ||
                                contentMutationsClosed ||
                                disposedState.value
                            ) {
                                logcat(LogPriority.WARN, error) {
                                    "Transient manga content capture failed after $captureAttempt attempts"
                                }
                                break
                            }
                            delay(CONTENT_CAPTURE_RETRY_DELAY_MS * captureAttempt)
                        }
                    }
                }
        }

        screenModelScope.launchIO {
            initialContentReady.await()
            merge(downloadCache.changes, downloadManager.queueState.map { })
                .flowWithLifecycle(lifecycle)
                .collect {
                    updateSuccessState { current ->
                        current.copy(
                            chapters = current.chapters.map { it.chapter }
                                .toChapterListItems(current.manga, current.contentSessions),
                        )
                    }
                }
        }

        screenModelScope.launchIO {
            getExcludedScanlators.subscribe(mangaId)
                .flowWithLifecycle(lifecycle)
                .distinctUntilChanged()
                .collectLatest { excludedScanlators ->
                    updateSuccessState {
                        it.copy(excludedScanlators = excludedScanlators)
                    }
                }
        }

        screenModelScope.launchIO {
            getAvailableScanlators.subscribe(mangaId)
                .flowWithLifecycle(lifecycle)
                .distinctUntilChanged()
                .collectLatest { availableScanlators ->
                    updateSuccessState {
                        it.copy(availableScanlators = availableScanlators)
                    }
                }
        }

        screenModelScope.launchIO {
            initialContentReady.await()
            flowOf(Unit)
                .flowWithLifecycle(lifecycle)
                .collect { requestDetailSync() }
        }

        observeDownloads()

        screenModelScope.launchIO {
            sourceManager.isInitialized.first { it }
            val manga = getMangaAndChapters.awaitManga(mangaId)
            privateSessionOrigin = getIncognitoState.await(manga.source)
            val chapters = getMangaAndChapters.awaitChapters(mangaId, applyScanlatorFilter = true)

            if (!manga.favorite && !isPrivateSession && !getIncognitoState.await(manga.source)) {
                setMangaDefaultChapterFlags.await(manga)
            }

            val needRefreshInfo = !manga.initialized
            val needRefreshChapter = chapters.isEmpty() || needRefreshInfo

            if (isPrivateSession) {
                contentOverlay.apply(manga)
                chapters.forEach { contentOverlay.apply(it) }
            }
            // Show what we have earlier
            mutableState.update {
                State.Success(
                    manga = if (isPrivateSession) contentOverlay.apply(manga) else manga,
                    source = sourceManager.getOrStub(manga.source),
                    isFromSource = isFromSource,
                    chapters = chapters.map { chapter ->
                        if (isPrivateSession) contentOverlay.apply(chapter) else chapter
                    }.toChapterListItems(manga),
                    availableScanlators = getAvailableScanlators.await(mangaId),
                    excludedScanlators = getExcludedScanlators.await(mangaId),
                    isRefreshingData = needRefreshInfo || needRefreshChapter,
                    dialog = null,
                    sourceRestriction = sourceRequests.mangaRestriction(manga.source),
                )
            }

            initialContentReady.complete(Unit)

            screenModelScope.launchIO {
                sourceRequests.observeMangaRestriction(manga.source)
                    .flowWithLifecycle(lifecycle)
                    .collectLatest { restriction ->
                        updateSuccessState { it.copy(sourceRestriction = restriction) }
                    }
            }

            screenModelScope.launchIO {
                val manager = sourceManager
                manager.catalogueSources
                    .map { manager.getOrStub(manga.source) }
                    .distinctUntilChanged()
                    .collectLatest { updatedSource ->
                        updateSuccessState {
                            if (it.manga.source == updatedSource.id) it.copy(source = updatedSource) else it
                        }
                    }
            }

            screenModelScope.launchIO {
                getIncognitoState.subscribe(manga.source).collectLatest { private ->
                    if (privateSessionOrigin != null && privateSessionOrigin != private) {
                        contentSessionMutex.withLock {
                            contentMutationsClosed = true
                            readyContextKey = null
                            contentContextReady = false
                            contentSessions.values.filter { it.isPrivate }.forEach { it.close() }
                            contentOverlay.close()
                            privateSessionOrigin = private
                        }
                        val current = getMangaAndChapters.awaitManga(mangaId)
                        val chapters = getMangaAndChapters.awaitChapters(mangaId, applyScanlatorFilter = true)
                        updateSuccessState {
                            it.copy(manga = current, chapters = chapters.toChapterListItems(current), dialog = null)
                        }
                    }
                }
            }

            // Start observe tracking since it only needs mangaId
            observeTrackers()

            // Fetch info-chapters when needed
            if ((needRefreshInfo || needRefreshChapter) && screenModelScope.isActive) {
                fetchAllFromSource(
                    manualFetch = false,
                    fetchDetails = needRefreshInfo,
                    fetchChapters = needRefreshChapter,
                )
            }

            // Initial loading finished
            updateSuccessState { it.copy(isRefreshingData = false) }
        }
    }

    // Similar titles - start

    private var suggestionsJob: Job? = null
    private var suggestionsRequested = false

    // Called once the row is on screen: opening an entry stays free of provider traffic for
    // users who never scroll down to it.
    fun requestSuggestions() {
        if (suggestionsRequested || successState == null) return
        suggestionsRequested = true
        loadSuggestions()
    }

    fun retrySuggestions() {
        val state = successState ?: return
        SuggestionCache.invalidateForSeed(state.manga.toSuggestionSeed(), state.manga.url)
        suggestionsRequested = true
        loadSuggestions(force = true)
    }

    // External databases and the entry's own source publish as they arrive, so the row fills
    // in progressively instead of waiting on the slowest provider.
    private fun loadSuggestions(force: Boolean = false) {
        if (!sourcePreferences.similarTitlesEnabled().get()) {
            updateSuccessState { it.copy(suggestions = SuggestionState.Disabled) }
            return
        }
        val manga = successState?.manga ?: return
        if (!force && suggestionsJob?.isActive == true) return

        val seed = manga.toSuggestionSeed()
        val source = Injekt.get<MangaSourceManager>().getOrStub(manga.source) as? CatalogueSource

        suggestionsJob?.cancel()
        suggestionsJob = screenModelScope.launchIO {
            updateSuccessState { it.copy(suggestions = SuggestionState.Loading) }
            val stream = SuggestionStream(
                scope = this,
                seed = seed,
                entryUrl = manga.url,
                limit = SUGGESTIONS_ROW_LIMIT,
            ) { ranked -> updateSuccessState { it.copy(suggestions = SuggestionState.Success(ranked)) } }

            try {
                coroutineScope {
                    launch {
                        try {
                            stream.publishExternal(
                                suggestionCoordinator.fetchSuggestions(
                                    seed,
                                    onProgress = stream::publishExternal,
                                ).items,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logcat(LogPriority.WARN, e) { "External suggestions failed" }
                        } finally {
                            stream.releaseSource()
                        }
                    }
                    if (source != null) {
                        launch {
                            try {
                                stream.publishSource(
                                    searchFallbackEngine.fetchSearchFallback(
                                        manga = manga,
                                        source = source,
                                        seed = seed,
                                        onProgress = stream::publishSource,
                                    ),
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logcat(LogPriority.WARN, e) { "Source search fallback failed" }
                            }
                        }
                    }
                }

                val finalItems = stream.snapshot()
                updateSuccessState {
                    it.copy(
                        suggestions = if (finalItems.isEmpty()) {
                            SuggestionState.Empty
                        } else {
                            SuggestionState.Success(finalItems)
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Suggestions fetch failed" }
                updateSuccessState { it.copy(suggestions = SuggestionState.Error(e.message.orEmpty())) }
            }
        }
    }

    // Similar titles - end

    fun fetchAllFromSource(manualFetch: Boolean = true) {
        if (manualFetch) requestDetailSync()
        if (successState?.isRefreshingData != false) return
        updateSuccessState { it.copy(isRefreshingData = true) }
        screenModelScope.launch {
            try {
                fetchAllFromSource(
                    manualFetch = manualFetch,
                    fetchDetails = true,
                    fetchChapters = true,
                )
            } finally {
                updateSuccessState { it.copy(isRefreshingData = false) }
            }
        }
    }

    fun retrySource() {
        val state = successState ?: return
        if (state.isRefreshingData) return
        val restriction = sourceRequests.mangaRestriction(state.manga.source) ?: return
        if (!restriction.canRetry(System.currentTimeMillis())) return
        updateSuccessState { it.copy(isRefreshingData = true) }
        screenModelScope.launch {
            try {
                if (restriction.forbidden &&
                    !sourceRequests.resumeForbidden(LibraryUpdateType.MANGA, state.manga.source)
                ) {
                    return@launch
                }
                if (restriction.challenge) {
                    sourceRequests.resumeChallenge(LibraryUpdateType.MANGA, state.manga.source)
                }
                fetchAllFromSource(
                    manualFetch = true,
                    fetchDetails = false,
                    fetchChapters = true,
                    downloadNew = false,
                )
            } finally {
                updateSuccessState { it.copy(isRefreshingData = false) }
            }
        }
    }

    // Manga info - start

    /**
     * Fetch manga information and/or chapters from the source.
     *
     * Details and chapters are requested in a single [MangaSource.getMangaUpdate] call, as sources
     * are allowed to reject concurrent updates for the same manga.
     */
    private suspend fun fetchAllFromSource(
        manualFetch: Boolean,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
        downloadNew: Boolean = true,
    ) {
        val state = successState ?: return
        try {
            withIOContext {
                val initialHydration = state.manga.isInitialCatalogHydration()
                val automatic = if (manualFetch && fetchChapters && downloadNew && !initialHydration) {
                    automaticDownloadContext(state.manga)
                } else {
                    null
                }
                val fetch = suspend {
                    state.source.getMangaUpdate(
                        manga = state.manga.toSManga(),
                        chapters = state.chapters.map { it.chapter.toSChapter() },
                        fetchDetails = fetchDetails,
                        fetchChapters = fetchChapters,
                    )
                }
                val update = if (state.source.isLocalOrStub()) {
                    fetch()
                } else {
                    sourceRequests.withRequest(LibraryUpdateType.MANGA, state.manga.source, fetch)
                }

                if (fetchDetails) {
                    if (automatic == null) {
                        updateManga.awaitUpdateFromSource(state.manga, update.manga, manualFetch)
                    } else {
                        automatic.first.write {
                            check(updateManga.awaitUpdateFromSource(state.manga, update.manga, manualFetch))
                        }
                    }
                }

                if (fetchChapters) {
                    if (automatic == null) {
                        syncChaptersWithSource.await(
                            update.chapters,
                            state.manga,
                            state.source,
                            manualFetch,
                            initialHydration = initialHydration,
                        )
                    } else {
                        val (refresh, isCurrent) = automatic
                        val updated = syncChaptersWithSource.awaitRefresh(
                            update.chapters,
                            state.manga,
                            state.source,
                            manualFetch,
                            0L to 0L,
                            refresh,
                            initialHydration = initialHydration,
                        )
                        downloadNewChapters(state.manga, updated, refresh, isCurrent)
                    }
                }
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            // Ignore early hints "errors" that aren't handled by OkHttp
            if (e is HttpException && e.code == 103) return

            val message = if (e is NoChaptersException) {
                context.stringResource(MR.strings.no_chapters_error)
            } else {
                logcat(LogPriority.ERROR, e)
                with(context) { e.formattedMessage }
            }

            screenModelScope.launch {
                snackbarHostState.showSnackbar(message = message)
            }
            val newManga = mangaRepository.getMangaById(mangaId)
            updateSuccessState { it.copy(manga = newManga, isRefreshingData = false) }
        }
    }

    private suspend fun updateContentFavorite(id: Long, value: Boolean, session: ContentSession): Boolean {
        val handled = session.favorite(value)
        return if (handled) {
            session.permitsEffects(Field.FAVORITE, value)
        } else {
            session.permitsLegacyWrites && updateManga.awaitUpdateFavorite(id, value)
        }
    }

    fun toggleFavorite() {
        val parent = successState?.manga ?: return
        toggleFavorite(
            onRemoved = {
                screenModelScope.launch {
                    val session = contentSession() ?: return@launch
                    if (!session.permitsEffects(Field.FAVORITE, false) || !hasDownloads()) return@launch
                    val result = snackbarHostState.showSnackbar(
                        message = context.stringResource(MR.strings.delete_downloads_for_manga),
                        actionLabel = context.stringResource(MR.strings.action_delete),
                        withDismissAction = true,
                    )
                    if (result == SnackbarResult.ActionPerformed && session.permitsEffects(Field.FAVORITE, false)) {
                        val current = successState?.manga ?: return@launch
                        if (current.id == parent.id && current.source == parent.source && current.url == parent.url) {
                            deleteDownloads()
                        }
                    }
                }
            },
        )
    }

    /**
     * Update favorite status of manga, (removes / adds) manga (to / from) library.
     */
    fun toggleFavorite(
        onRemoved: () -> Unit,
        checkDuplicate: Boolean = true,
    ) {
        contentWrites.launch {
            if (!awaitContentContextReady()) {
                toastContentContextUnavailable()
                return@launch
            }
            val state = successState ?: return@launch
            observeMembershipView(state.manga, lastContinuationRevision)
            inFlightMembershipCommit.incrementAndGet()
            try {
                val membership = newMembershipDecision(state.manga)
                val references = CategoryReferenceUse.capture(Stack.MANGA)
                val defaultCategoryId = (
                    libraryPreferences.defaultMangaCategory().get().takeIf { references != null } ?: -1
                    ).toLong()
                val manga = state.manga
                val categoryOptions = if (!manga.favorite) {
                    try {
                        categoryDecisionCategories(membership)
                    } catch (error: Exception) {
                        membershipDecisionBlocked(error)
                        return@launch
                    }
                } else {
                    emptyList()
                }

                val session = contentSession() ?: return@launch

                if (manga.favorite) {
                    // Remove from library
                    if (updateContentFavorite(manga.id, false, session)) {
                        // Remove covers and update last modified in db
                        if (manga.removeCovers() != manga) {
                            updateManga.awaitUpdateCoverLastModified(manga.id)
                        }
                        if (session.permitsEffects(Field.FAVORITE, false)) {
                            screenModelScope.launch { withUIContext { onRemoved() } }
                        }
                    }
                } else {
                    // Add to library
                    // First, check if duplicate exists if callback is provided
                    if (checkDuplicate && !membership.isPrivate) {
                        val duplicate = getDuplicateLibraryManga.await(manga).getOrNull(0)

                        if (duplicate != null) {
                            val entry = duplicateMigrationEntry(duplicate, membership)
                            updateSuccessState {
                                it.copy(
                                    dialog = Dialog.DuplicateManga(manga, duplicate, entry),
                                )
                            }
                            return@launch
                        }
                    }

                    // Now check if user previously set categories, when available
                    val categories = categoryOptions
                    val defaultCategory = categories.find { it.id == defaultCategoryId }
                        .takeIf { references?.isCurrent() == true }
                    when {
                        // Default category set
                        defaultCategory != null && !membership.hasScope -> {
                            try {
                                applyMembershipDecision(
                                    manga,
                                    listOf(defaultCategory.id),
                                    membership.decision { references?.isCurrent() == true },
                                    addFavorite = true,
                                )
                            } catch (error: Exception) {
                                membershipDecisionBlocked(error)
                            }
                        }

                        // Automatic 'Default' or no categories
                        (defaultCategoryId == 0L && references?.isCurrent() == true || categories.isEmpty()) &&
                            !membership.hasScope -> {
                            try {
                                applyMembershipDecision(
                                    manga,
                                    emptyList(),
                                    if (categories.isEmpty()) {
                                        membership
                                    } else {
                                        membership.decision {
                                            references?.isCurrent() == true
                                        }
                                    },
                                    addFavorite = true,
                                )
                            } catch (error: Exception) {
                                membershipDecisionBlocked(error)
                            }
                        }

                        // Choose a category
                        else -> {
                            isFromChangeCategory = true
                            try {
                                val selection = getMangaCategoryIds(manga)
                                membership.validate()
                                updateSuccessState {
                                    it.copy(
                                        dialog = Dialog.ChangeCategory(
                                            manga = manga,
                                            initialSelection = categories.mapAsCheckboxState {
                                                it.id in selection
                                            }.toImmutableList(),
                                            decision = membership,
                                        ),
                                    )
                                }
                            } catch (error: Exception) {
                                membershipDecisionBlocked(error)
                            }
                            return@launch
                        }
                    }
                }
            } finally {
                finishMembershipCommit()
            }
        }
    }

    private fun newMembershipDecision(parent: Manga): CategoryMembershipDecision {
        val observed = membershipViewDecision
        if (observed != null && observed.identity == SecondaryContentIdentity(parent.id, parent.source, parent.url)) {
            return try {
                observed.synchronizeFavoriteBasis(contentSessions[-1L])
                observed.decision()
            } catch (_: IllegalStateException) {
                CategoryMembershipDecision(Stack.MANGA, observed.identity, observed.isPrivate) { false }
            }
        }
        return CategoryMembershipDecision(
            Stack.MANGA,
            SecondaryContentIdentity(parent.id, parent.source, parent.url),
            isPrivateSession,
        ) { false }
    }

    private fun captureMembershipContext(
        parent: Manga,
        observedSession: ContentSession?,
    ): CategoryMembershipDecision {
        val private = isPrivateSession
        return detailCategoryMembershipContext(
            Stack.MANGA,
            SecondaryContentIdentity(parent.id, parent.source, parent.url),
            private,
            observedSession,
            privateNow = { getIncognitoState.await(parent.source) },
        ) {
            val current = successState?.manga
            !contentMutationsClosed &&
                !contentOverlay.isClosed &&
                isPrivateSession == private &&
                (
                    current == null ||
                        current.id == parent.id &&
                        current.source == parent.source &&
                        current.url == parent.url
                    )
        }
    }

    private suspend fun observeMembershipView(parent: Manga, revision: Long) = membershipViewMutex.withLock {
        if (contentMutationsClosed || contentOverlay.isClosed) return@withLock
        if (isMembershipDecisionActive()) return@withLock
        val existing = membershipViewDecision
        val identity = parent.source to parent.url
        val existingValid = existing != null &&
            existing.isCurrent &&
            observedMembershipRevision == revision &&
            observedMembershipIdentity == identity &&
            try {
                existing.validate()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                false
            }
        if (existingValid) return@withLock
        val parentSession = contentSessionMutex.withLock { contentSessions[-1L] }
        val decision = captureMembershipContext(parent, parentSession)
        try {
            decision.observe(membershipWriter(), openingParent = parentSession)
            membershipViewDecision = decision
            observedMembershipRevision = revision
            observedMembershipIdentity = identity
            existing?.close()
        } catch (error: Exception) {
            decision.close()
            if (error is CancellationException) throw error
            if (existing != null && !existing.isCurrent) {
                existing.close()
                membershipViewDecision = null
                observedMembershipRevision = Long.MIN_VALUE
            }
        }
    }

    private suspend fun categoryDecisionCategories(decision: CategoryMembershipDecision): List<Category> {
        decision.validate()
        val categories = getCategories()
        decision.validate()
        return categories
    }

    private suspend fun applyMembershipDecision(
        parent: Manga,
        categories: List<Long>,
        decision: CategoryMembershipDecision,
        addFavorite: Boolean,
    ): Boolean {
        inFlightMembershipCommit.incrementAndGet()
        try {
            val firstDelivery = decision.commit(categories.toSet(), membershipWriter(), true.takeIf { addFavorite })
            if (!firstDelivery) return false
            val parentSession = contentSessions[-1L]
            val adopted = parentSession?.adoptFavoriteDecision(decision) == true
            if (addFavorite && adopted && decision.permitsFavoriteEffects && !getIncognitoState.await(parent.source)) {
                val publicParent = mangaRepository.getMangaById(parent.id)
                decision.validateFavoriteContext()
                val current = successState
                if (decision.permitsFavoriteEffects &&
                    !getIncognitoState.await(publicParent.source) &&
                    publicParent.id == parent.id &&
                    publicParent.source == parent.source &&
                    publicParent.url == parent.url &&
                    publicParent.favorite &&
                    current?.manga?.id == parent.id &&
                    current.manga.source == parent.source &&
                    current.manga.url == parent.url
                ) {
                    addTracks.bindEnhancedTrackers(publicParent, current.source, entry = trackerEntry)
                    if (decision.permitsFavoriteEffects &&
                        !getIncognitoState.await(publicParent.source) &&
                        autoOpenTrack
                    ) {
                        showTrackDialog()
                    }
                }
            }
            if (decision.requiresConflictDecision) {
                withUIContext { context.toast(AYMR.strings.content_session_conflict_requires_resolution) }
            }
            return true
        } finally {
            finishMembershipCommit()
        }
    }

    private suspend fun membershipDecisionBlocked(error: Exception) {
        if (error is CancellationException) throw error
        val message = when {
            error is ContentConflictException ||
                error.message?.contains("conflict", ignoreCase = true) == true -> {
                AYMR.strings.content_session_conflict_requires_resolution
            }
            isPrivacyContextError() -> AYMR.strings.content_session_reopen_required
            else -> AYMR.strings.content_session_refresh_required
        }
        withUIContext { context.toast(message) }
    }

    fun prepareCategoryEditor(decision: CategoryMembershipDecision): Boolean = leaveDetailForCategoryEditor(
        decision = decision,
        globalPrivateNow = { getIncognitoState.await(null) },
        clearMemberships = {},
        onBlocked = { context.toast(AYMR.strings.sync_category_editor_private_context_required) },
    )

    fun showChangeCategoryDialog() {
        val parent = successState?.manga ?: return
        screenModelScope.launch {
            observeMembershipView(parent, lastContinuationRevision)
            inFlightMembershipCommit.incrementAndGet()
            try {
                val decision = newMembershipDecision(parent)
                try {
                    val categories = categoryDecisionCategories(decision)
                    val selection = getMangaCategoryIds(parent)
                    decision.validate()
                    updateSuccessState {
                        it.copy(
                            dialog = Dialog.ChangeCategory(
                                manga = parent,
                                initialSelection = categories.mapAsCheckboxState { it.id in selection }
                                    .toImmutableList(),
                                decision = decision,
                            ),
                        )
                    }
                } catch (error: Exception) {
                    decision.close()
                    membershipDecisionBlocked(error)
                }
            } finally {
                finishMembershipCommit()
            }
        }
    }

    fun showSetMangaFetchIntervalDialog() {
        val manga = successState?.manga ?: return
        updateSuccessState {
            it.copy(dialog = Dialog.SetMangaFetchInterval(manga))
        }
    }

    fun setFetchInterval(manga: Manga, interval: Int) {
        screenModelScope.launchIO {
            if (
                updateManga.awaitUpdateFetchInterval(
                    // Custom intervals are negative
                    manga.copy(fetchInterval = -interval),
                )
            ) {
                val updatedManga = mangaRepository.getMangaById(manga.id)
                updateSuccessState { it.copy(manga = updatedManga) }
            }
        }
    }

    /**
     * Returns true if the manga has any downloads.
     */
    private fun hasDownloads(): Boolean {
        val manga = successState?.manga ?: return false
        return downloadManager.getDownloadCount(manga) > 0
    }

    /**
     * Deletes all the downloads for the manga.
     */
    private fun deleteDownloads() {
        val state = successState ?: return
        downloadManager.deleteManga(state.manga, state.source)
    }

    /**
     * Get user categories.
     *
     * @return List of categories, not including the default category
     */
    suspend fun getCategories(): List<Category> {
        return getCategories.await().filterNot { it.isSystemCategory }
    }

    /**
     * Gets the category id's the manga is in, if the manga is not in a category, returns the default id.
     *
     * @param manga the manga to get categories from.
     * @return Array of category ids the manga is in, if none returns default id
     */
    private suspend fun getMangaCategoryIds(parent: Manga): List<Long> =
        getCategories.await(parent.id).map { it.id }

    fun moveMangaToCategoriesAndAddToLibrary(
        parent: Manga,
        categories: List<Long>,
        decision: CategoryMembershipDecision,
    ) {
        val released = AtomicBoolean(false)
        inFlightMembershipCommit.incrementAndGet()
        val job = contentWrites.launch {
            try {
                applyMembershipDecision(parent, categories, decision, !parent.favorite)
            } catch (error: Exception) {
                decision.close()
                membershipDecisionBlocked(error)
            } finally {
                if (released.compareAndSet(false, true)) {
                    finishMembershipCommit()
                }
            }
        }
        if (job.isCancelled && released.compareAndSet(false, true)) {
            inFlightMembershipCommit.decrementAndGet()
        }
    }

    // Manga info - end

    // Chapters list - start

    private fun observeDownloads() {
        screenModelScope.launchIO {
            downloadManager.statusFlow()
                .filter { it.manga.id == successState?.manga?.id }
                .catch { error -> logcat(LogPriority.ERROR, error) }
                .flowWithLifecycle(lifecycle)
                .collect {
                    withUIContext {
                        updateDownloadState(it)
                    }
                }
        }

        screenModelScope.launchIO {
            downloadManager.progressFlow()
                .filter { it.manga.id == successState?.manga?.id }
                .catch { error -> logcat(LogPriority.ERROR, error) }
                .flowWithLifecycle(lifecycle)
                .collect {
                    withUIContext {
                        updateDownloadState(it)
                    }
                }
        }
    }

    private fun updateDownloadState(download: MangaDownload) {
        updateSuccessState { successState ->
            val modifiedIndex = successState.chapters.indexOfFirst { it.id == download.chapter.id }
            if (modifiedIndex < 0) return@updateSuccessState successState

            val newChapters = successState.chapters.toMutableList().apply {
                val item = removeAt(modifiedIndex)
                    .copy(downloadState = download.status, downloadProgress = download.progress)
                add(modifiedIndex, item)
            }
            successState.copy(chapters = newChapters)
        }
    }

    private fun List<Chapter>.toChapterListItems(
        manga: Manga,
        sessions: Map<Long, ContentSession> = emptyMap(),
    ): List<ChapterList.Item> {
        val isLocal = manga.isLocal()
        val queuedDownloads = if (isLocal) emptyMap() else downloadManager.getQueuedDownloadsByChapterId()
        val downloadedChapterIds = if (isLocal) emptySet() else downloadManager.getDownloadedChapterIds(this, manga)
        return map { original ->
            val session = sessions[original.id]
            val chapter = session?.observedValues.projectChapter(original)
            val activeDownload = queuedDownloads[chapter.id]
            val downloaded = isLocal || chapter.id in downloadedChapterIds
            val downloadState = when {
                activeDownload != null -> activeDownload.status
                downloaded -> MangaDownload.State.DOWNLOADED
                else -> MangaDownload.State.NOT_DOWNLOADED
            }

            ChapterList.Item(
                chapter = chapter,
                downloadState = downloadState,
                downloadProgress = activeDownload?.progress ?: 0,
                selected = chapter.id in selectedChapterIds,
                contentSession = session,
            )
        }
    }

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.ChapterSwipeAction.Disabled]
     */
    fun chapterSwipe(chapterItem: ChapterList.Item, swipeAction: LibraryPreferences.ChapterSwipeAction) {
        screenModelScope.launch {
            executeChapterSwipeAction(chapterItem, swipeAction)
        }
    }

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.ChapterSwipeAction.Disabled]
     */
    private fun executeChapterSwipeAction(
        chapterItem: ChapterList.Item,
        swipeAction: LibraryPreferences.ChapterSwipeAction,
    ) {
        val chapter = chapterItem.chapter
        when (swipeAction) {
            LibraryPreferences.ChapterSwipeAction.ToggleRead -> {
                markChaptersRead(listOf(chapter), !chapter.read, chapterItem.contentSessionMap())
            }
            LibraryPreferences.ChapterSwipeAction.ToggleBookmark -> {
                bookmarkChapters(listOf(chapter), !chapter.bookmark, chapterItem.contentSessionMap())
            }
            LibraryPreferences.ChapterSwipeAction.Download -> {
                val downloadAction: ChapterDownloadAction = when (chapterItem.downloadState) {
                    MangaDownload.State.ERROR,
                    MangaDownload.State.NOT_DOWNLOADED,
                    -> ChapterDownloadAction.START_NOW
                    MangaDownload.State.QUEUE,
                    MangaDownload.State.DOWNLOADING,
                    -> ChapterDownloadAction.CANCEL
                    MangaDownload.State.DOWNLOADED -> ChapterDownloadAction.DELETE
                }
                runChapterDownloadActions(
                    items = listOf(chapterItem),
                    action = downloadAction,
                )
            }
            LibraryPreferences.ChapterSwipeAction.Disabled -> throw IllegalStateException()
        }
    }

    suspend fun getContinuationChapter(): Pair<Chapter, String?>? {
        val observed = successState ?: return null
        val selection = ContentContinuation.select(Stack.MANGA, observed.manga.id, isPrivateSession) {
            permitsContentDecision() &&
                successState?.manga?.let {
                    it.id == observed.manga.id && it.source == observed.manga.source && it.url == observed.manga.url
                } == true
        }
        return when (selection) {
            ContentContinuationSelection.Legacy -> getNextUnreadChapter()?.let { it to null }
            is ContentContinuationSelection.Target -> {
                val item = successState?.chapters?.singleOrNull {
                    it.chapter.id == selection.localId && it.chapter.url == selection.url
                }?.chapter
                if (item == null) {
                    withUIContext { context.toast(AYMR.strings.content_session_refresh_required) }
                    null
                } else {
                    item to selection.observation
                }
            }
            ContentContinuationSelection.Blocked -> {
                withUIContext { context.toast(AYMR.strings.content_session_conflict_requires_resolution) }
                null
            }
            ContentContinuationSelection.Unavailable -> {
                val message = if (isPrivacyContextError()) {
                    AYMR.strings.content_session_reopen_required
                } else {
                    AYMR.strings.content_session_refresh_required
                }
                withUIContext { context.toast(message) }
                null
            }
        }
    }

    /**
     * Returns the next unread chapter or null if everything is read.
     */
    fun getNextUnreadChapter(): Chapter? {
        val successState = successState ?: return null
        return successState.chapters.getNextUnread(successState.manga)
    }

    private fun getUnreadChapters(): List<Chapter> {
        val chapterItems = if (skipFiltered) filteredChapters.orEmpty() else allChapters.orEmpty()
        return chapterItems
            .filter { (chapter, dlStatus) -> !chapter.read && dlStatus == MangaDownload.State.NOT_DOWNLOADED }
            .map { it.chapter }
    }

    private fun getUnreadChaptersSorted(): List<Chapter> {
        val manga = successState?.manga ?: return emptyList()
        val chaptersSorted = getUnreadChapters().sortedWith(getChapterSort(manga))
        return if (manga.sortDescending()) chaptersSorted.reversed() else chaptersSorted
    }

    private fun startDownload(
        chapters: List<Chapter>,
        startNow: Boolean,
    ) {
        val successState = successState ?: return

        screenModelScope.launchNonCancellable {
            if (startNow) {
                val chapterId = chapters.singleOrNull()?.id ?: return@launchNonCancellable
                downloadManager.startDownloadNow(chapterId)
            } else {
                downloadChapters(chapters)
            }

            if (!isFavorited && !successState.hasPromptedToAddBefore) {
                updateSuccessState { state ->
                    state.copy(hasPromptedToAddBefore = true)
                }
                val result = snackbarHostState.showSnackbar(
                    message = context.stringResource(AYMR.strings.snack_add_to_manga_library),
                    actionLabel = context.stringResource(MR.strings.action_add),
                    withDismissAction = true,
                )
                if (result == SnackbarResult.ActionPerformed && !isFavorited) {
                    toggleFavorite()
                }
            }
        }
    }

    fun runChapterDownloadActions(
        items: List<ChapterList.Item>,
        action: ChapterDownloadAction,
    ) {
        when (action) {
            ChapterDownloadAction.START -> {
                startDownload(items.map { it.chapter }, false)
                if (items.any { it.downloadState == MangaDownload.State.ERROR }) {
                    downloadManager.startDownloads()
                }
            }
            ChapterDownloadAction.START_NOW -> {
                val chapter = items.singleOrNull()?.chapter ?: return
                startDownload(listOf(chapter), true)
            }
            ChapterDownloadAction.CANCEL -> {
                val chapterId = items.singleOrNull()?.id ?: return
                cancelDownload(chapterId)
            }
            ChapterDownloadAction.DELETE -> {
                deleteChapters(items.map { it.chapter })
            }
        }
    }

    fun runDownloadAction(action: DownloadAction) {
        val chaptersToDownload = when (action) {
            DownloadAction.NEXT_1_ITEM -> getUnreadChaptersSorted().take(1)
            DownloadAction.NEXT_5_ITEMS -> getUnreadChaptersSorted().take(5)
            DownloadAction.NEXT_10_ITEMS -> getUnreadChaptersSorted().take(10)
            DownloadAction.NEXT_25_ITEMS -> getUnreadChaptersSorted().take(25)

            DownloadAction.UNVIEWED_ITEMS -> getUnreadChapters()
        }
        if (chaptersToDownload.isNotEmpty()) {
            startDownload(chaptersToDownload, false)
        }
    }

    private fun cancelDownload(chapterId: Long) {
        val activeDownload = downloadManager.getQueuedDownloadOrNull(chapterId) ?: return
        downloadManager.cancelQueuedDownloads(listOf(activeDownload))
        updateDownloadState(activeDownload.apply { status = MangaDownload.State.NOT_DOWNLOADED })
    }

    fun markPreviousChapterRead(pointer: Chapter, observedState: State.Success? = successState) {
        val observed = observedState ?: return
        val manga = observed.manga
        val chapters = observed.processedChapters.map { it.chapter }
        val prevChapters = if (manga.sortDescending()) chapters.asReversed() else chapters
        val pointerPos = prevChapters.indexOf(pointer)
        if (pointerPos != -1) markChaptersRead(prevChapters.take(pointerPos), true, observed.contentSessions)
    }

    /**
     * Mark the selected chapter list as read/unread.
     * @param chapters the list of selected chapters.
     * @param read whether to mark chapters as read or unread.
     */
    fun markChaptersRead(
        chapters: List<Chapter>,
        read: Boolean,
        observedSessions: Map<Long, ContentSession> = successState?.contentSessions.orEmpty(),
    ) {
        val private = isPrivateSession
        toggleAllSelection(false)
        if (chapters.isEmpty()) return
        if (!private) traceCompletion("scheduled")
        contentWrites.launch {
            var phase = "session"
            try {
                val wasReady = contentContextReady
                if (!awaitContentContextReady()) {
                    toastContentContextUnavailable()
                    return@launch
                }
                val activeObserved = if (wasReady) observedSessions else successState?.contentSessions.orEmpty()
                val targetChapters = chapters.distinctBy { it.id }
                // Capture the selection before its first write starts refreshing the detail view.
                val selectionSessions = targetChapters.associate { chapter ->
                    chapter.id to (contentSession(chapter.id, activeObserved) ?: return@launch)
                }
                val effectSessions = mutableMapOf<Long, ContentSession>()
                fun acceptedSelection() = targetChapters.filter {
                    effectSessions[it.id]?.permitsEffects(Field.COMPLETION, true) ==
                        true
                }
                val legacyChapters = if (selectionSessions.values.all { it.hasScope && !it.isPrivate }) {
                    val sessions = targetChapters.map { chapter ->
                        contentSession(chapter.id, selectionSessions, requireContextReady = false) ?: run {
                            if (!private) traceCompletion("session-unavailable")
                            return@launch
                        }
                    }
                    phase = "completion"
                    if (!private) traceCompletion("before-completion", sessions.firstOrNull())
                    val handled = ContentSessions.commitCompletionBatch(
                        sessions = sessions,
                        value = read,
                        resetPosition = !read,
                    )
                    if (!private) {
                        traceCompletion(
                            "after-completion",
                            sessions.lastOrNull(),
                            sessions.lastOrNull()?.permitsEffects(Field.COMPLETION, read),
                        )
                    }
                    phase = "effects"
                    targetChapters.mapIndexedNotNull { index, chapter ->
                        val session = sessions[index]
                        val wasHandled = handled[index]
                        effectSessions[chapter.id] = session
                        if (wasHandled && session.permitsEffects(Field.COMPLETION, read) && read && !chapter.read) {
                            setReadStatus.onCommitted(read, session, chapter)
                        }
                        if (session.isPrivate) contentOverlay.completion(chapter.id, read)
                        chapter.takeIf { !wasHandled }
                    }
                } else {
                    val completionBatch = ContentCompletionBatch()
                    targetChapters.filter { chapter ->
                        val session = contentSession(chapter.id, selectionSessions, requireContextReady = false)
                            ?: run {
                                if (!private) traceCompletion("session-unavailable")
                                return@launch
                            }
                        phase = "completion"
                        if (!private) traceCompletion("before-completion", session)
                        val handled = completionBatch.completion(session, read, resetPosition = !read)
                        if (!private) {
                            traceCompletion(
                                "after-completion",
                                session,
                                session.permitsEffects(Field.COMPLETION, read),
                            )
                        }
                        phase = "effects"
                        effectSessions[chapter.id] = session
                        if (handled && session.permitsEffects(Field.COMPLETION, read) && read && !chapter.read) {
                            setReadStatus.onCommitted(read, session, chapter)
                        }
                        if (session.isPrivate) contentOverlay.completion(chapter.id, read)
                        !handled
                    }
                }
                if (private) {
                    refreshPrivateOverlay()
                    return@launch
                }
                if (legacyChapters.isNotEmpty()) {
                    val legacySession = contentSession(
                        legacyChapters.first().id,
                        selectionSessions,
                        requireContextReady = false,
                    ) ?: return@launch
                    val result = setReadStatus.await(
                        read = read,
                        chapters = legacyChapters.toTypedArray(),
                        publicSession = legacySession,
                    )
                    if (!legacySession.permitsLegacyWrites) {
                        showStaleViewBlocked(context)
                        return@launch
                    }
                    if (result == SetReadStatus.Result.NoChapters) return@launch
                    if (result != SetReadStatus.Result.Success) {
                        withUIContext { context.toast(AYMR.strings.sync_secondary_action_unavailable) }
                        return@launch
                    }
                }

                if (acceptedSelection().isEmpty() ||
                    !read ||
                    successState?.hasLoggedInTrackers == false ||
                    autoTrackState == AutoTrackState.NEVER
                ) {
                    return@launch
                }

                screenModelScope.launchIO {
                    refreshTrackers()

                    val tracks = getTracks.await(mangaId)
                    val accepted = acceptedSelection()
                    if (accepted.isEmpty()) return@launchIO
                    val maxChapterNumber = accepted.maxOf { it.chapterNumber }
                    val shouldPromptTrackingUpdate = tracks.any { track -> maxChapterNumber > track.lastChapterRead }

                    if (!shouldPromptTrackingUpdate) return@launchIO

                    if (autoTrackState == AutoTrackState.ALWAYS) {
                        trackChapter.await(context, mangaId, maxChapterNumber)
                        withUIContext {
                            context.toast(
                                context.stringResource(
                                    AYMR.strings.trackers_updated_summary_manga,
                                    maxChapterNumber.toInt(),
                                ),
                            )
                        }
                        return@launchIO
                    }

                    val result = snackbarHostState.showSnackbar(
                        message = context.stringResource(MR.strings.confirm_tracker_update, maxChapterNumber.toInt()),
                        actionLabel = context.stringResource(MR.strings.action_ok),
                        duration = SnackbarDuration.Short,
                        withDismissAction = true,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        val current = acceptedSelection().maxOfOrNull { it.chapterNumber } ?: return@launchIO
                        trackChapter.await(context, mangaId, current)
                    }
                }
            } catch (error: Exception) {
                if (!private && error is CancellationException) traceCompletion("cancelled")
                if (!private && error !is CancellationException) {
                    runCatching {
                        Log.w(
                            "ContentMutation",
                            "ContentMutation phase=$phase " + librarySyncFailureTrace(Stack.MANGA, "unknown", error),
                        )
                    }
                }
                throw error
            }
        }
    }

    private suspend fun refreshTrackers(
        refreshTracks: RefreshMangaTracks = Injekt.get(),
    ) {
        if (getIncognitoState.await(manga?.source)) return
        refreshTracks.await(mangaId)
            .filter { it.first != null }
            .forEach { (track, e) ->
                logcat(LogPriority.ERROR, e) {
                    "Failed to refresh track data mangaId=$mangaId for service ${track!!.id}"
                }
                if (e is TrackerIncomingAccountContextException) return@forEach
                withUIContext {
                    context.toast(
                        context.stringResource(
                            MR.strings.track_error,
                            track!!.name,
                            e.message ?: "",
                        ),
                    )
                }
            }
    }

    /**
     * Downloads the given list of chapters with the manager.
     * @param chapters the list of chapters to download.
     */
    private fun downloadChapters(chapters: List<Chapter>) {
        val manga = successState?.manga ?: return
        downloadManager.downloadChapters(manga, chapters)
        toggleAllSelection(false)
    }

    /**
     * Bookmarks the given list of chapters.
     * @param chapters the list of chapters to bookmark.
     */
    fun bookmarkChapters(
        chapters: List<Chapter>,
        bookmarked: Boolean,
        observedSessions: Map<Long, ContentSession> = successState?.contentSessions.orEmpty(),
    ) {
        toggleAllSelection(false)
        contentWrites.launch {
            val wasReady = contentContextReady
            if (!awaitContentContextReady()) {
                toastContentContextUnavailable()
                return@launch
            }
            val activeObserved = if (wasReady) observedSessions else successState?.contentSessions.orEmpty()
            val selected = chapters.distinctBy { it.id }.filterNot { it.bookmark == bookmarked }
            if (selected.isEmpty()) return@launch
            val selectionSessions = selected.associate { chapter ->
                chapter.id to (contentSession(chapter.id, activeObserved) ?: return@launch)
            }
            val legacyUpdates = if (selectionSessions.values.all { it.hasScope && !it.isPrivate }) {
                val sessions = selected.map { chapter ->
                    contentSession(chapter.id, selectionSessions, requireContextReady = false) ?: return@launch
                }
                val handled = ContentSessions.commitMarkBatch(
                    sessions = sessions,
                    bookmark = bookmarked,
                )
                selected.mapIndexedNotNull { index, chapter ->
                    if (!handled[index]) ChapterUpdate(id = chapter.id, bookmark = bookmarked) else null
                }
            } else {
                selected.mapNotNull { chapter ->
                    val session = contentSession(chapter.id, selectionSessions, requireContextReady = false)
                        ?: return@launch
                    val handled = session.bookmark(bookmarked)
                    if (session.isPrivate) contentOverlay.bookmark(chapter.id, bookmarked)
                    if (!handled) ChapterUpdate(id = chapter.id, bookmark = bookmarked) else null
                }
            }
            if (legacyUpdates.size == 1) {
                updateChapter.await(legacyUpdates.single())
            } else if (legacyUpdates.isNotEmpty()) {
                updateChapter.awaitAll(legacyUpdates)
            }
            if (isPrivateSession) refreshPrivateOverlay()
        }
    }

    /**
     * Deletes the given list of chapter.
     *
     * @param chapters the list of chapters to delete.
     */
    fun deleteChapters(chapters: List<Chapter>) {
        screenModelScope.launchNonCancellable {
            try {
                successState?.let { state ->
                    downloadManager.deleteChapters(
                        chapters,
                        state.manga,
                        state.source,
                    )
                }
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    private suspend fun automaticDownloadContext(
        manga: Manga,
    ): Pair<MangaCatalogRefresh, () -> Boolean>? {
        if (!manga.favorite || isPrivateSession || contentMutationsClosed) return null
        val references = CategoryReferenceUse.capture(Stack.MANGA) ?: return null
        val policy = CatalogMutationPolicy.capture()
        fun isCurrent() = references.isCurrent() &&
            policy.permitsAutomaticDownloads &&
            !isPrivateSession &&
            !getIncognitoState.await(manga.source) &&
            !contentMutationsClosed
        if (!isCurrent()) return null
        val refresh = MangaCatalogRefresh.observe(manga, ::isCurrent) ?: return null
        return refresh to ::isCurrent
    }

    private suspend fun downloadNewChapters(
        manga: Manga,
        refreshed: CatalogRefreshResult<Chapter>,
        refresh: MangaCatalogRefresh,
        isCurrent: () -> Boolean,
    ) {
        if (!isCurrent()) return
        val selected = filterChaptersForDownload.await(manga, refreshed.items)
        val queued = downloadManager.downloadNewChapters(manga, selected, refreshed.identities, isCurrent) {
            validateCatalogRefreshEdition(refresh.observed)
        }
        if (queued && isCurrent()) downloadManager.startDownloadsAutomatically()
    }

    /**
     * Sets the read filter and requests an UI update.
     * @param state whether to display only unread chapters or all chapters.
     */
    fun setUnreadFilter(state: TriState) {
        val manga = successState?.manga ?: return

        val flag = when (state) {
            TriState.DISABLED -> Manga.SHOW_ALL
            TriState.ENABLED_IS -> Manga.CHAPTER_SHOW_UNREAD
            TriState.ENABLED_NOT -> Manga.CHAPTER_SHOW_READ
        }
        screenModelScope.launchNonCancellable {
            setMangaChapterFlags.awaitSetUnreadFilter(manga, flag)
        }
    }

    /**
     * Sets the download filter and requests an UI update.
     * @param state whether to display only downloaded chapters or all chapters.
     */
    fun setDownloadedFilter(state: TriState) {
        val manga = successState?.manga ?: return

        val flag = when (state) {
            TriState.DISABLED -> Manga.SHOW_ALL
            TriState.ENABLED_IS -> Manga.CHAPTER_SHOW_DOWNLOADED
            TriState.ENABLED_NOT -> Manga.CHAPTER_SHOW_NOT_DOWNLOADED
        }

        screenModelScope.launchNonCancellable {
            setMangaChapterFlags.awaitSetDownloadedFilter(manga, flag)
        }
    }

    /**
     * Sets the bookmark filter and requests an UI update.
     * @param state whether to display only bookmarked chapters or all chapters.
     */
    fun setBookmarkedFilter(state: TriState) {
        val manga = successState?.manga ?: return

        val flag = when (state) {
            TriState.DISABLED -> Manga.SHOW_ALL
            TriState.ENABLED_IS -> Manga.CHAPTER_SHOW_BOOKMARKED
            TriState.ENABLED_NOT -> Manga.CHAPTER_SHOW_NOT_BOOKMARKED
        }

        screenModelScope.launchNonCancellable {
            setMangaChapterFlags.awaitSetBookmarkFilter(manga, flag)
        }
    }

    /**
     * Sets the active display mode.
     * @param mode the mode to set.
     */
    fun setDisplayMode(mode: Long) {
        val manga = successState?.manga ?: return

        screenModelScope.launchNonCancellable {
            setMangaChapterFlags.awaitSetDisplayMode(manga, mode)
        }
    }

    /**
     * Sets the sorting method and requests an UI update.
     * @param sort the sorting mode.
     */
    fun setSorting(sort: Long) {
        val manga = successState?.manga ?: return

        screenModelScope.launchNonCancellable {
            setMangaChapterFlags.awaitSetSortingModeOrFlipOrder(manga, sort)
        }
    }

    fun setCurrentSettingsAsDefault(applyToExisting: Boolean) {
        val manga = successState?.manga ?: return
        screenModelScope.launchNonCancellable {
            libraryPreferences.setChapterSettingsDefault(manga)
            if (applyToExisting) {
                setMangaDefaultChapterFlags.awaitAll()
            }
            snackbarHostState.showSnackbar(
                message = context.stringResource(MR.strings.chapter_settings_updated),
            )
        }
    }

    fun resetToDefaultSettings() {
        val manga = successState?.manga ?: return
        screenModelScope.launchNonCancellable {
            setMangaDefaultChapterFlags.await(manga)
        }
    }

    fun toggleSelection(
        item: ChapterList.Item,
        selected: Boolean,
        userSelected: Boolean = false,
        fromLongPress: Boolean = false,
    ) {
        updateSuccessState { successState ->
            // Range/position math needs the visible (processed) list, but the flags are written
            // back onto the raw list so an active filter doesn't drop hidden chapters from state.
            successState.processedChapters.toMutableList().apply {
                val selectedIndex = successState.processedChapters.indexOfFirst { it.id == item.chapter.id }
                if (selectedIndex < 0) return@apply

                val selectedItem = get(selectedIndex)
                if ((selectedItem.selected && selected) || (!selectedItem.selected && !selected)) return@apply

                val firstSelection = none { it.selected }
                set(selectedIndex, selectedItem.copy(selected = selected))
                selectedChapterIds.addOrRemove(item.id, selected)

                if (selected && userSelected && fromLongPress) {
                    if (firstSelection) {
                        selectedPositions[0] = selectedIndex
                        selectedPositions[1] = selectedIndex
                    } else {
                        // Try to select the items in-between when possible
                        val range: IntRange
                        if (selectedIndex < selectedPositions[0]) {
                            range = selectedIndex + 1..<selectedPositions[0]
                            selectedPositions[0] = selectedIndex
                        } else if (selectedIndex > selectedPositions[1]) {
                            range = (selectedPositions[1] + 1)..<selectedIndex
                            selectedPositions[1] = selectedIndex
                        } else {
                            // Just select itself
                            range = IntRange.EMPTY
                        }

                        range.forEach {
                            val inbetweenItem = get(it)
                            if (!inbetweenItem.selected) {
                                selectedChapterIds.add(inbetweenItem.id)
                                set(it, inbetweenItem.copy(selected = true))
                            }
                        }
                    }
                } else if (userSelected && !fromLongPress) {
                    if (!selected) {
                        if (selectedIndex == selectedPositions[0]) {
                            selectedPositions[0] = indexOfFirst { it.selected }
                        } else if (selectedIndex == selectedPositions[1]) {
                            selectedPositions[1] = indexOfLast { it.selected }
                        }
                    } else {
                        if (selectedIndex < selectedPositions[0]) {
                            selectedPositions[0] = selectedIndex
                        } else if (selectedIndex > selectedPositions[1]) {
                            selectedPositions[1] = selectedIndex
                        }
                    }
                }
            }
            successState.copy(
                chapters = successState.chapters.map { it.copy(selected = it.id in selectedChapterIds) },
            )
        }
    }

    fun toggleAllSelection(selected: Boolean) {
        updateSuccessState { successState ->
            val newChapters = successState.chapters.map {
                selectedChapterIds.addOrRemove(it.id, selected)
                it.copy(selected = selected)
            }
            selectedPositions[0] = -1
            selectedPositions[1] = -1
            successState.copy(chapters = newChapters)
        }
    }

    fun invertSelection() {
        updateSuccessState { successState ->
            val newChapters = successState.chapters.map {
                selectedChapterIds.addOrRemove(it.id, !it.selected)
                it.copy(selected = !it.selected)
            }
            selectedPositions[0] = -1
            selectedPositions[1] = -1
            successState.copy(chapters = newChapters)
        }
    }

    // Chapters list - end

    // Track sheet - start

    private fun observeTrackers() {
        val manga = successState?.manga ?: return

        screenModelScope.launchIO {
            combine(
                getTracks.subscribe(manga.id).catch { logcat(LogPriority.ERROR, it) },
                trackerManager.loggedInTrackersFlow(),
            ) { mangaTracks, loggedInTrackers ->
                // Show only if the service supports this manga's source
                val supportedTrackers = loggedInTrackers.filter {
                    (it as? EnhancedMangaTracker)?.accept(source!!) ?: true
                }
                val supportedTrackerIds = supportedTrackers.map { it.id }.toHashSet()
                val supportedTrackerTracks = mangaTracks.filter { it.trackerId in supportedTrackerIds }
                supportedTrackerTracks.size to supportedTrackers.isNotEmpty()
            }
                .flowWithLifecycle(lifecycle)
                .distinctUntilChanged()
                .collectLatest { (trackingCount, hasLoggedInTrackers) ->
                    updateSuccessState {
                        it.copy(
                            trackingCount = trackingCount,
                            hasLoggedInTrackers = hasLoggedInTrackers,
                        )
                    }
                }
        }
    }

    // Track sheet - end

    sealed interface Dialog {
        data class ChangeCategory(
            val manga: Manga,
            val initialSelection: ImmutableList<CheckboxState<Category>>,
            val decision: CategoryMembershipDecision,
        ) : Dialog
        data class DeleteChapters(val chapters: List<Chapter>) : Dialog
        data class DuplicateManga(
            val manga: Manga,
            val duplicate: Manga,
            val entry: eu.kanade.domain.sync.MigrationEntry? = null,
        ) : Dialog
        data class Migrate(
            val newManga: Manga,
            val oldManga: Manga,
            val entry: eu.kanade.domain.sync.MigrationEntry? = null,
        ) : Dialog
        data class SetMangaFetchInterval(val manga: Manga) : Dialog
        data object SettingsSheet : Dialog
        data class TrackSheet(val entryToken: String) : Dialog
        data object FullCover : Dialog
    }

    fun dismissDialog() {
        updateSuccessState { it.copy(dialog = null) }
    }

    fun showDeleteChapterDialog(chapters: List<Chapter>) {
        updateSuccessState { it.copy(dialog = Dialog.DeleteChapters(chapters)) }
    }

    fun showSettingsDialog() {
        updateSuccessState { it.copy(dialog = Dialog.SettingsSheet) }
    }

    fun showTrackDialog() {
        if (isPrivateSession && !contentMutationsClosed) {
            showIncognitoBlocked(context)
            return
        }
        val entry = trackerEntry?.takeIf { it.isCurrent } ?: run {
            showStaleViewBlocked(context)
            return
        }
        val oldDialog = successState?.dialog
        screenModelScope.launchIO {
            try {
                entry.validate()
                if (successState?.dialog !== oldDialog || !entry.isCurrent) return@launchIO
                updateSuccessState { it.copy(dialog = Dialog.TrackSheet(entry.token())) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                showStaleViewBlocked(context)
            }
        }
    }

    fun showCoverDialog() {
        updateSuccessState { it.copy(dialog = Dialog.FullCover) }
    }

    fun showMigrateDialog(duplicate: Manga) {
        val dialog = successState?.dialog as? Dialog.DuplicateManga ?: return
        if (dialog.duplicate !== duplicate) return
        val entry = dialog.entry?.takeIf { it.current() } ?: run {
            showStaleViewBlocked(context)
            return
        }
        screenModelScope.launchIO {
            try {
                if (!entry.validate() || !entry.current() || successState?.dialog !== dialog) return@launchIO
                updateSuccessState { it.copy(dialog = Dialog.Migrate(dialog.manga, duplicate, entry)) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                showStaleViewBlocked(context)
            }
        }
    }

    private suspend fun duplicateMigrationEntry(
        duplicate: Manga,
        membership: CategoryMembershipDecision,
    ): eu.kanade.domain.sync.MigrationEntry? {
        val destination = trackerEntry?.takeIf { it.isCurrent } ?: return null
        val source = SecondaryContentRows.observeMangaDuplicate(duplicate)?.second ?: return null
        if (!membership.validate()) return null
        destination.validate()
        if (!SecondaryContentRows.current(Stack.MANGA, listOf(source)) || !destination.isCurrent) return null
        lateinit var entry: eu.kanade.domain.sync.MigrationEntry
        fun current(): Boolean {
            val dialog = successState?.dialog
            return destination.isCurrent &&
                membership.isCurrent &&
                (
                    dialog is Dialog.DuplicateManga &&
                        dialog.entry === entry ||
                        dialog is Dialog.Migrate &&
                        dialog.entry === entry
                    )
        }
        entry = eu.kanade.domain.sync.MigrationEntry(source, destination.identity, ::current) {
            if (!current() || !membership.validate()) {
                false
            } else {
                destination.validate()
                SecondaryContentRows.current(Stack.MANGA, listOf(source)) && current()
            }
        }.ownedBy {
            val shown = successState?.dialog
            destination.isCurrent &&
                (
                    shown is Dialog.DuplicateManga &&
                        shown.entry === entry ||
                        shown is Dialog.Migrate &&
                        shown.entry === entry
                    )
        }
        return entry
    }

    fun setExcludedScanlators(excludedScanlators: Set<String>) {
        screenModelScope.launchIO {
            setExcludedScanlators.await(mangaId, excludedScanlators)
        }
    }

    sealed interface State {
        @Immutable
        data object Loading : State

        @Immutable
        data class Success(
            val manga: Manga,
            val source: MangaSource,
            val isFromSource: Boolean,
            val chapters: List<ChapterList.Item>,
            val availableScanlators: Set<String>,
            val excludedScanlators: Set<String>,
            val trackingCount: Int = 0,
            val hasLoggedInTrackers: Boolean = false,
            val isRefreshingData: Boolean = false,
            val dialog: Dialog? = null,
            val hasPromptedToAddBefore: Boolean = false,
            val suggestions: SuggestionState = SuggestionState.Idle,
            val sourceRestriction: SourceAccessRestriction? = null,
            val continueTargetAvailable: Boolean? = null,
            val hasSyncConflict: Boolean = false,
            val hasMembershipConflict: Boolean = false,
            val isTitleIncorporated: Boolean = false,
        ) : State {
            val contentSessions: Map<Long, ContentSession> by lazy {
                chapters.mapNotNull { row -> row.contentSession?.let { row.id to it } }.toMap()
            }

            val processedChapters by lazy {
                chapters.applyFilters(manga).toList()
            }

            val isAnySelected by lazy {
                chapters.fastAny { it.selected }
            }

            val chapterListItems by lazy {
                processedChapters.insertSeparators { before, after ->
                    val (lowerChapter, higherChapter) = if (manga.sortDescending()) {
                        after to before
                    } else {
                        before to after
                    }
                    if (higherChapter == null) return@insertSeparators null

                    if (lowerChapter == null) {
                        floor(higherChapter.chapter.chapterNumber)
                            .toInt()
                            .minus(1)
                            .coerceAtLeast(0)
                    } else {
                        calculateChapterGap(higherChapter.chapter, lowerChapter.chapter)
                    }
                        .takeIf { it > 0 }
                        ?.let { missingCount ->
                            ChapterList.MissingCount(
                                id = "${lowerChapter?.id}-${higherChapter.id}",
                                count = missingCount,
                            )
                        }
                }
            }

            val scanlatorFilterActive: Boolean
                get() = excludedScanlators.intersect(availableScanlators).isNotEmpty()

            val filterActive: Boolean
                get() = scanlatorFilterActive || manga.chaptersFiltered()

            val trackingAvailable: Boolean
                get() = trackingCount > 0

            /**
             * Applies the view filters to the list of chapters obtained from the database.
             * @return an observable of the list of chapters filtered and sorted.
             */
            private fun List<ChapterList.Item>.applyFilters(manga: Manga): Sequence<ChapterList.Item> {
                val isLocalManga = manga.isLocal()
                val unreadFilter = manga.unreadFilter
                val downloadedFilter = manga.downloadedFilter
                val bookmarkedFilter = manga.bookmarkedFilter
                return asSequence()
                    .filter { (chapter) -> applyFilter(unreadFilter) { !chapter.read } }
                    .filter { (chapter) -> applyFilter(bookmarkedFilter) { chapter.bookmark } }
                    .filter { applyFilter(downloadedFilter) { it.isDownloaded || isLocalManga } }
                    .sortedWith { (chapter1), (chapter2) ->
                        getChapterSort(manga).invoke(
                            chapter1,
                            chapter2,
                        )
                    }
            }
        }
    }
}

@Immutable
sealed class ChapterList {
    @Immutable
    data class MissingCount(
        val id: String,
        val count: Int,
    ) : ChapterList()

    @Immutable
    data class Item(
        val chapter: Chapter,
        val downloadState: MangaDownload.State,
        val downloadProgress: Int,
        val selected: Boolean = false,
        val contentSession: ContentSession? = null,
    ) : ChapterList() {
        val id = chapter.id
        fun contentSessionMap(): Map<Long, ContentSession> = contentSession?.let { mapOf(id to it) }.orEmpty()
        val isDownloaded = downloadState == MangaDownload.State.DOWNLOADED
    }
}

private const val SUGGESTIONS_ROW_LIMIT = 20
private const val CONTENT_READY_TIMEOUT_MS = 2_500L
private const val CONTENT_CAPTURE_MAX_ATTEMPTS = 3
private const val CONTENT_CAPTURE_RETRY_DELAY_MS = 50L
private const val DETAIL_SYNC_THROTTLE_MS = 3_000L
