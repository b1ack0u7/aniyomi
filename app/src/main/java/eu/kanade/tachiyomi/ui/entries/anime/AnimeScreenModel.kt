package eu.kanade.tachiyomi.ui.entries.anime

import android.content.Context
import android.util.Log
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Immutable
import androidx.compose.ui.util.fastAny
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.flowWithLifecycle
import aniyomi.core.common.torrent.TorrentPreferences
import aniyomi.core.common.torrent.TorrentServerUtils
import aniyomi.data.sync.causal.AnimeSeasonOrganizationWriter
import aniyomi.data.sync.causal.AnimeSeasonPresentationWriter
import aniyomi.data.sync.causal.AnimeSecondaryContentWriter
import aniyomi.data.sync.causal.validateCatalogRefreshEdition
import aniyomi.domain.anime.SeasonAnime
import aniyomi.domain.anime.SeasonDisplayMode
import aniyomi.domain.sync.causal.CatalogMutationPolicy
import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentCompletionBatch
import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.Value
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.core.util.addOrRemove
import eu.kanade.core.util.insertSeparators
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.entries.anime.interactor.SetAnimeViewerFlags
import eu.kanade.domain.entries.anime.interactor.SyncSeasonsWithSource
import eu.kanade.domain.entries.anime.interactor.UpdateAnime
import eu.kanade.domain.entries.anime.model.downloadedFilter
import eu.kanade.domain.entries.anime.model.isInitialCatalogHydration
import eu.kanade.domain.entries.anime.model.seasonDownloadedFilter
import eu.kanade.domain.entries.anime.model.toSAnime
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.items.episode.interactor.SyncEpisodesWithSource
import eu.kanade.domain.items.episode.model.toSEpisode
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.AnimeCatalogRefresh
import eu.kanade.domain.sync.CatalogRefreshResult
import eu.kanade.domain.sync.CategoryReferenceUse
import eu.kanade.domain.sync.ContentContinuation
import eu.kanade.domain.sync.ContentContinuationSelection
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LocalContentWriteQueue
import eu.kanade.domain.sync.PrivateProgressSession
import eu.kanade.domain.sync.PrivateResetDecision
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.domain.sync.TrackerIncomingAccountContextException
import eu.kanade.domain.sync.detailCategoryMembershipContext
import eu.kanade.domain.sync.leaveDetailForCategoryEditor
import eu.kanade.domain.sync.librarySyncFailureTrace
import eu.kanade.domain.sync.projectEpisode
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.track.anime.interactor.AddAnimeTracks
import eu.kanade.domain.track.anime.interactor.RefreshAnimeTracks
import eu.kanade.domain.track.anime.interactor.TrackEpisode
import eu.kanade.domain.track.model.AutoTrackState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.presentation.entries.DownloadAction
import eu.kanade.presentation.entries.anime.components.EpisodeDownloadAction
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.UnmeteredSource
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.suggestions.SuggestionCache
import eu.kanade.tachiyomi.data.suggestions.SuggestionCoordinator
import eu.kanade.tachiyomi.data.suggestions.SuggestionState
import eu.kanade.tachiyomi.data.suggestions.SuggestionStream
import eu.kanade.tachiyomi.data.suggestions.anime.AnimeSearchFallbackEngine
import eu.kanade.tachiyomi.data.suggestions.toSuggestionSeed
import eu.kanade.tachiyomi.data.torrent.service.TorrentServerService
import eu.kanade.tachiyomi.data.track.EnhancedAnimeTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.anime.isSourceForTorrents
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackItem
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.util.AniChartApi
import eu.kanade.tachiyomi.util.episode.getNextUnseen
import eu.kanade.tachiyomi.util.removeCovers
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import mihon.domain.items.episode.interactor.FilterEpisodesForDownload
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.anime.interactor.SetAnimeCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnimeWithEpisodesAndSeasons
import tachiyomi.domain.entries.anime.interactor.GetDuplicateLibraryAnime
import tachiyomi.domain.entries.anime.interactor.SetAnimeEpisodeFlags
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.NoSeasonsException
import tachiyomi.domain.entries.anime.model.ObservedAnime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.applyFilter
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.SetAnimeDefaultEpisodeFlags
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.model.NoEpisodesException
import tachiyomi.domain.items.episode.service.calculateEpisodeGap
import tachiyomi.domain.items.episode.service.getEpisodeSort
import tachiyomi.domain.items.season.service.getSeasonSortComparator
import tachiyomi.domain.items.season.service.seasonSortAlphabetically
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.source.local.entries.anime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.floor

class AnimeScreenModel(
    private val context: Context,
    private val lifecycle: Lifecycle,
    private val animeId: Long,
    private val isFromSource: Boolean,
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val trackPreferences: TrackPreferences = Injekt.get(),
    internal val playerPreferences: PlayerPreferences = Injekt.get(),
    internal val gesturePreferences: GesturePreferences = Injekt.get(),
    private val torrentPreferences: TorrentPreferences = Injekt.get(),
    private val trackerManager: TrackerManager = Injekt.get(),
    private val trackEpisode: TrackEpisode = Injekt.get(),
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val downloadManager: AnimeDownloadManager = Injekt.get(),
    private val downloadCache: AnimeDownloadCache = Injekt.get(),
    private val getAnimeAndEpisodesAndSeasons: GetAnimeWithEpisodesAndSeasons = Injekt.get(),
    private val getDuplicateLibraryAnime: GetDuplicateLibraryAnime = Injekt.get(),
    private val setAnimeEpisodeFlags: SetAnimeEpisodeFlags = Injekt.get(),
    private val setAnimeDefaultEpisodeFlags: SetAnimeDefaultEpisodeFlags = Injekt.get(),
    private val setSeenStatus: SetSeenStatus = Injekt.get(),
    private val updateEpisode: UpdateEpisode = Injekt.get(),
    private val updateAnime: UpdateAnime = Injekt.get(),
    private val syncEpisodesWithSource: SyncEpisodesWithSource = Injekt.get(),
    private val syncSeasonsWithSource: SyncSeasonsWithSource = Injekt.get(),
    private val getCategories: GetAnimeCategories = Injekt.get(),
    private val getTracks: GetAnimeTracks = Injekt.get(),
    private val addTracks: AddAnimeTracks = Injekt.get(),
    private val setAnimeCategories: SetAnimeCategories = Injekt.get(),
    private val animeRepository: AnimeRepository = Injekt.get(),
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId = Injekt.get(),
    private val filterEpisodesForDownload: FilterEpisodesForDownload = Injekt.get(),
    private val torrentServerUtils: TorrentServerUtils = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
    private val suggestionCoordinator: SuggestionCoordinator = Injekt.get(),
    private val searchFallbackEngine: AnimeSearchFallbackEngine = Injekt.get(),
    internal val setAnimeViewerFlags: SetAnimeViewerFlags = Injekt.get(),
    private val membershipWriter: () -> SecondaryContentWriter = { AnimeSecondaryContentWriter(Injekt.get()) },
    val snackbarHostState: SnackbarHostState = SnackbarHostState(),
) : StateScreenModel<AnimeScreenModel.State>(State.Loading) {

    private val seasonGateLock = Any()

    @Volatile
    private var seasonMutationGate = newSeasonMutationGate()

    private fun newSeasonMutationGate(): SecondaryRouteGate = SecondaryRouteGate(
        privateNow = { false },
        allowScoped = true,
    )

    private val airingMutationGate = SecondaryRouteGate(
        privateNow = { getIncognitoState.await(anime?.source) },
        allowScoped = true,
        onBlocked = {},
    ).watch(screenModelScope, getIncognitoState.subscribe(null))
    private val airingMetadata = AnimeAiringMetadata(
        gate = airingMutationGate,
        isPrivate = { isPrivateContent() || contentMutationsClosed },
        read = { animeRepository.getAnimeById(it) },
        load = { anime, tracks, manual -> AniChartApi().loadAiringTime(anime, tracks, manual) },
        write = { expected, airing, isCurrent ->
            setAnimeViewerFlags.awaitSetNextEpisodeAiring(expected.id, airing, expected, isCurrent)
        },
    )

    @Volatile
    private var privateProgress: PrivateProgressSession? = null
    private val privateResetMutex = kotlinx.coroutines.sync.Mutex()
    private val contentOverlay = AnimeContentOverlay { privateProgress }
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
    private val seasonOrganizationOverlay = AnimeSeasonOrganizationOverlay()

    @Volatile
    private var seasonViewProviderGeneration = ContentSessions.providerGeneration

    @Volatile
    private var seasonViewPrivacyGeneration = ContentPrivacyBoundary.generation

    @Volatile
    private var seasonViewClosed = false
    private var seasonViewScopeInitialized = false
    private var seasonViewScope: aniyomi.domain.sync.causal.SyncScope? = null
    private fun seasonViewCurrent(): Boolean {
        if (seasonViewProviderGeneration != ContentSessions.providerGeneration ||
            seasonViewPrivacyGeneration != ContentPrivacyBoundary.generation ||
            ContentPrivacyBoundary.isChanging
        ) {
            seasonViewClosed = true
        }
        return !seasonViewClosed && !contentMutationsClosed
    }

    @Volatile
    private var latestSeasonDecision: SeasonOrganizationDecision? = null

    private val seasonConflictGuard = SeasonConflictGuard()

    @Volatile
    private var seasonConflictInFlight = false

    @Volatile
    private var observedSeasonParent: aniyomi.domain.sync.causal.SecondaryContentIdentity? = null
    private val observedSeasonIdentities = mutableMapOf<Long, aniyomi.domain.sync.causal.SecondaryContentIdentity>()

    @Synchronized
    private fun observeSeasonIdentities(parent: Anime, children: List<Anime>) {
        (listOf(parent) + children).forEach {
            val identity = it.seasonIdentity()
            val previous = observedSeasonIdentities.putIfAbsent(it.id, identity)
            if (previous != null && previous != identity) {
                seasonViewClosed = true
            }
        }
        observedSeasonParent = parent.seasonIdentity()
    }

    @Synchronized
    private fun observeSeasonScope(scope: aniyomi.domain.sync.causal.SyncScope?): Boolean {
        if (seasonViewScopeInitialized && seasonViewScope != scope) seasonViewClosed = true
        seasonViewScope = scope
        seasonViewScopeInitialized = true
        return !seasonViewClosed
    }
    private var organizationContextWatcher: Job? = null
    private val seasonOrganizationWriter by lazy { AnimeSeasonOrganizationWriter(Injekt.get()) }
    private val seasonPresentationWriter by lazy { AnimeSeasonPresentationWriter(Injekt.get()) }
    private val seasonPreferenceStore by lazy { Injekt.get<PreferenceStore>() as AndroidPreferenceStore }
    private val seasonDefaults by lazy {
        SeasonDefaultsWorkflow(
            seasonPresentationWriter,
            seasonPreferenceStore,
            libraryPreferences,
            Injekt.get<BasePreferences>().downloadedOnly(),
            { !getIncognitoState.permitsSeasonDefaults(it) },
            { StubAnimeSource.from(sourceManager.getOrStub(it)).toString() },
            { getIncognitoState.sourceOwnershipGeneration },
        )
    }
    private val seasonSettingsOpening = AtomicLong()
    private val seasonDefaultsActionOwner = SeasonDefaultsActionOwner<Dialog>()
    private var privateSessionOrigin: Boolean? = null
    private fun isPrivateContent() =
        privateSessionOrigin ?: getIncognitoState.await(anime?.source)

    fun permitsPublicContentDecision(): Boolean = !contentMutationsClosed &&
        !isPrivateContent() &&
        !getIncognitoState.await(anime?.source)

    fun permitsContentDecision(): Boolean = contentContextReady &&
        !contentMutationsClosed &&
        isPrivateContent() == getIncognitoState.await(anime?.source)

    fun isPrivateContentDecision(): Boolean =
        isPrivateContent() || getIncognitoState.await(anime?.source)

    fun privateProgressForLaunch(): PrivateProgressSession? = privateProgress?.also {
        check(permitsContentDecision() && isPrivateContentDecision() && it.isCurrent) {
            "Private progress context expired"
        }
    }

    suspend fun privateProgressForLaunch(episode: Episode): PrivateProgressSession? = privateProgressForLaunch()

    private fun refreshPrivateOverlay() {
        if (contentMutationsClosed || !isPrivateContent()) return
        updateSuccessState {
            it.copy(
                anime = contentOverlay.apply(it.anime),
                episodes = it.episodes.map { item -> item.copy(episode = contentOverlay.apply(item.episode)) },
            )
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
        val title = getAnimeAndEpisodesAndSeasons.awaitAnime(animeId)
        check(current() && title.source == expectedSource && title.url == expectedUrl)
        val rows = getEpisodesByAnimeId.await(animeId)
        check(current())
        if (itemId != null) check(rows.singleOrNull { it.id == itemId }?.url == expectedItemUrl)
        val session = privateResetMutex.withLock {
            check(current())
            privateProgress ?: PrivateProgressSession(
                Stack.ANIME,
                animeId,
                title.source,
                title.url,
            ) {
                !disposedState.value &&
                    !contentMutationsClosed &&
                    isPrivateContent() &&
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
                            val latestTitle = getAnimeAndEpisodesAndSeasons.awaitAnime(animeId)
                            val latestChildren = getEpisodesByAnimeId.await(animeId)
                            updateSuccessState { state ->
                                state.copy(
                                    anime = latestTitle,
                                    episodes = latestChildren.toEpisodeListItems(latestTitle),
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
        rows.forEach { check(session.observe(PrivateProgressSession.Item(it.id, animeId, it.url))) }
        val preview = session.preview(itemId)
        return PrivateResetDecision({ current() && session.isCurrent }) {
            check(current() && session.isCurrent)
            val latest = getAnimeAndEpisodesAndSeasons.awaitAnime(animeId)
            check(current() && session.observeTitle(latest.id, latest.source, latest.url))
            val children = getEpisodesByAnimeId.await(animeId)
            check(current() && session.isCurrent)
            if (itemId != null) check(children.singleOrNull { it.id == itemId }?.url == expectedItemUrl)
            children.forEach { check(session.observe(PrivateProgressSession.Item(it.id, animeId, it.url))) }
            check(current() && session.isCurrent)
            session.reset(preview)
            contentOverlay.clearCompletion(itemId)
            refreshPrivateOverlay()
        }
    }

    private val contentSessions = mutableMapOf<Pair<Boolean, Long>, ContentSession>()
    private val retiredParentSessions = mutableListOf<ContentSession>()
    private val inFlightMembershipCommit = AtomicInteger(0)
    private val contentSessionMutex = Mutex()
    private var observedEpisodeIdentity: Pair<Long, String>? = null
    private var observedEpisodePrivate: Boolean? = null
    private var observedEpisodeRows: List<Episode>? = null

    @Volatile
    private var observedEpisodeRevision = Long.MIN_VALUE

    @Volatile
    private var lastContinuationRevision = Long.MIN_VALUE
    private var observedEpisodeSessions = emptyMap<Long, ContentSession>()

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
        LibrarySyncPlatform.runtime()?.requestDetailSync(Stack.ANIME)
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
            val current = successState?.anime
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

    private suspend fun observeEpisodeSessions(
        rows: List<Episode>,
        title: Anime,
        revision: Long,
    ): Map<Long, ContentSession> =
        contentSessionMutex.withLock {
            if (contentMutationsClosed || contentOverlay.isClosed) {
                return@withLock emptyMap()
            }
            val private = isPrivateContent()
            if (private != getIncognitoState.await(title.source)) {
                contentMutationsClosed = true
                return@withLock emptyMap()
            }
            val parentKey = false to -1L
            val previousParent = contentSessions[parentKey]
            val refreshParent = revision != observedEpisodeRevision ||
                previousParent == null ||
                (!previousParent.isPrivate && !previousParent.isCurrentContext)
            val identity = title.source to title.url
            if (!refreshParent &&
                identity == observedEpisodeIdentity &&
                private == observedEpisodePrivate &&
                rows == observedEpisodeRows &&
                observedEpisodeSessions.values.all { it.isCurrentContext }
            ) {
                return@withLock observedEpisodeSessions
            }
            val itemUrls = rows.associate { it.id to it.url }
            val captured = if (private) {
                val parentMap = if (refreshParent) {
                    ContentSessions.openBatch(
                        Stack.ANIME,
                        animeId,
                        listOf(-1L),
                        false,
                        includeSeasonCollection = title.fetchType != FetchType.Episodes,
                    )
                } else {
                    emptyMap()
                }
                val itemMap = ContentSessions.openBatch(
                    Stack.ANIME,
                    animeId,
                    rows.map { it.id },
                    true,
                )
                parentMap + itemMap
            } else {
                val ids = if (refreshParent) rows.map { it.id } + -1L else rows.map { it.id }
                ContentSessions.openBatch(
                    Stack.ANIME,
                    animeId,
                    ids,
                    false,
                    includeSeasonCollection = title.fetchType != FetchType.Episodes,
                )
            }
            if (refreshParent) {
                val removedParent = contentSessions.remove(parentKey)
                val replacement = captured[-1L]
                if (replacement != null) contentSessions[parentKey] = replacement
                if (removedParent != null && removedParent !== replacement) {
                    retireOrCloseParentSession(removedParent)
                } else {
                    flushRetiredParentSessionsIfIdle()
                }
            }
            val staleKeys = contentSessions.entries
                .filter { (key, session) -> key != parentKey && !session.isPrivate && !session.isCurrentContext }
                .map { it.key }
            staleKeys.forEach { key -> contentSessions.remove(key)?.close() }
            val opened = captured.filterKeys { it != -1L }
                .mapNotNull { (id, session) ->
                    session?.takeIf {
                        it.matchesObservedItem(Stack.ANIME, title.source, title.url, itemUrls.getValue(id))
                    }?.let { id to it }
                }.toMap()
            observedEpisodeIdentity = identity
            observedEpisodePrivate = private
            observedEpisodeRows = rows
            observedEpisodeRevision = revision
            observedEpisodeSessions = opened
            opened
        }

    @Volatile
    private var contentMutationsClosed = false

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
        val sourceId = anime?.source
        return (origin != null && origin != getIncognitoState.await(sourceId)) ||
            ContentPrivacyBoundary.isChanging
    }

    private data class TitleSyncState(
        val hasMembershipConflict: Boolean = false,
        val isTitleIncorporated: Boolean = false,
        val seasonConflictCount: Int = 0,
    )

    private suspend fun observeTitleSyncState(
        seasons: List<SeasonAnime>,
    ): TitleSyncState {
        val provider = ContentSessions.provider ?: return TitleSyncState()
        val target = try {
            provider.target(Stack.ANIME, animeId, -1L)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return TitleSyncState()
        } ?: return TitleSyncState()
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
        val seasonConflictCount = try {
            val seasonSession = latestSeasonDecision?.session?.takeIf { it.isCurrent }
            val snapshot = seasonSession?.snapshotState ?: target.repository.state()
            val root = snapshot.editionAliases[target.edition.id] ?: target.edition.id
            val relatedIds = mutableSetOf(root)
            seasonSession?.let { session ->
                seasons.forEach { season ->
                    session.observedSeasonKey(season.anime.seasonIdentity())?.let { key ->
                        relatedIds += snapshot.editionAliases[key.id] ?: key.id
                    }
                }
            }
            snapshot.organization.registers.forEach { (field, register) ->
                when (field.kind) {
                    Field.SEASON_PARENT -> {
                        val subjectId = field.editionId ?: return@forEach
                        val pointsToRoot = (register.value as? Value.SeasonParentValue)?.parentId
                            ?.let { (snapshot.editionAliases[it] ?: it) == root } == true ||
                            register.candidates.any { candidate ->
                                (candidate.value as? Value.SeasonParentValue)?.parentId
                                    ?.let { (snapshot.editionAliases[it] ?: it) == root } == true
                            }
                        if (pointsToRoot) relatedIds += subjectId
                    }
                    Field.SEASON_ORDER -> {
                        if (field.editionId == root) {
                            (register.value as? Value.IdsValue)?.ids?.forEach {
                                relatedIds += snapshot.editionAliases[it] ?: it
                            }
                            register.candidates.forEach { candidate ->
                                (candidate.value as? Value.IdsValue)?.ids?.forEach {
                                    relatedIds += snapshot.editionAliases[it] ?: it
                                }
                            }
                        }
                    }
                    else -> Unit
                }
            }
            val registerConflicts = snapshot.organization.registers.count { (field, register) ->
                if (field.kind !in setOf(Field.SEASON_PARENT, Field.SEASON_ORDER) || register.conflictId == null) {
                    return@count false
                }
                val subjectId = field.editionId ?: return@count false
                subjectId in relatedIds ||
                    register.candidates.any { candidate ->
                        (candidate.value as? Value.SeasonParentValue)?.parentId
                            ?.let { (snapshot.editionAliases[it] ?: it) == root } == true
                    }
            }
            val relatedCycles = snapshot.organization.seasonCycles.count { cycle ->
                cycle.any { it in relatedIds }
            }
            registerConflicts + relatedCycles
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            0
        }
        return TitleSyncState(
            hasMembershipConflict = hasMembershipConflict,
            isTitleIncorporated = true,
            seasonConflictCount = seasonConflictCount,
        )
    }

    private suspend fun isEditionSyncConflicted(): Boolean {
        if (successState?.hasSyncConflict == true) return true
        val provider = ContentSessions.provider ?: return false
        return try {
            val target = provider.target(Stack.ANIME, animeId, -1L) ?: return false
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
        episodeId: Long = -1,
        private: Boolean = isPrivateContent(),
        observedSourceId: Long? = null,
        observed: Map<Long, ContentSession>? = null,
        requireContextReady: Boolean = true,
    ): ContentSession? {
        if (requireContextReady && !awaitContentContextReady()) {
            toastContentContextUnavailable()
            return null
        }
        return contentSessionMutex.withLock {
            val sourceId = anime?.source ?: observedSourceId
            if (getIncognitoState.await(sourceId) != private) {
                contentMutationsClosed = true
            }
            if (contentOverlay.isClosed) contentMutationsClosed = true
            if (contentMutationsClosed) {
                withUIContext { context.toast(AYMR.strings.content_session_reopen_required) }
                return@withLock null
            }
            val openPrivate = episodeId != -1L && private
            val key = openPrivate to episodeId
            val cached = if (observed == null) contentSessions[key] else observed[episodeId]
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
                    val removed = contentSessions.remove(key)
                    if (removed != null) retireOrCloseParentSession(removed)
                } else {
                    withUIContext { context.toast(AYMR.strings.content_session_refresh_required) }
                    return@withLock null
                }
            } else if (cached != null) {
                return@withLock cached
            }
            try {
                contentSessions.getOrPut(key) {
                    ContentSessions.open(Stack.ANIME, animeId, episodeId, openPrivate)
                }
            } catch (e: ContentConflictException) {
                withUIContext { context.toast(AYMR.strings.content_session_conflict_requires_resolution) }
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
            Log.w("ContentMutation", "ContentMutation stack=ANIME phase=$phase$status$completion")
        }
    }

    private suspend fun updateContentFavorite(id: Long, value: Boolean, session: ContentSession): Boolean {
        val handled = session.favorite(value)
        return if (handled) {
            session.permitsEffects(Field.FAVORITE, value)
        } else {
            session.permitsLegacyWrites && updateAnime.awaitUpdateFavorite(id, value)
        }
    }

    override fun onDispose() {
        val activeSeasonGate = synchronized(seasonGateLock) {
            disposedState.value = true
            seasonMutationGate
        }
        seasonSettingsOpening.incrementAndGet()
        organizationContextWatcher?.cancel()
        organizationContextWatcher = null
        activeSeasonGate.close()
        seasonOrganizationOverlay.close()
        seasonViewClosed = true
        seasonConflictGuard.invalidate()
        latestSeasonDecision?.session?.close()
        (successState?.dialog as? Dialog.SeasonOrganization)?.decision?.session?.close()
        (successState?.dialog as? Dialog.SeasonConflicts)?.decision?.session?.close()
        airingMutationGate.close()
        val tracker = trackerEntry
        trackerEntry = null
        contentWrites.close {
            contentSessionMutex.withLock {
                contentMutationsClosed = true
                readyContextKey = null
                contentSessions.values.forEach { it.close() }
                retiredParentSessions.forEach { it.close() }
                retiredParentSessions.clear()
                observedEpisodeSessions.values.forEach { it.close() }
                contentOverlay.close()
                membershipViewDecision?.close()
            }
            tracker?.close()
        }
        super.onDispose()
    }

    private val successState: State.Success?
        get() = state.value as? State.Success

    val anime: Anime?
        get() = successState?.anime

    val source: AnimeSource?
        get() = successState?.source

    fun hasDownloadedEpisode(episode: Episode): Boolean {
        val title = anime ?: return false
        if (episode.animeId != title.id) return false
        return downloadManager.isEpisodeDownloaded(episode.name, episode.scanlator, title.title, title.source)
    }

    private val isFavorited: Boolean
        get() = anime?.favorite ?: false

    private val processedEpisodes: List<EpisodeList.Item>?
        get() = successState?.processedEpisodes

    val episodeSwipeStartAction = libraryPreferences.swipeEpisodeEndAction().get()
    val episodeSwipeEndAction = libraryPreferences.swipeEpisodeStartAction().get()
    var autoTrackState = trackPreferences.autoUpdateTrackOnMarkRead().get()

    val showNextEpisodeAirTime = trackPreferences.showNextEpisodeAiringTime().get()
    val alwaysUseExternalPlayer = playerPreferences.alwaysUseExternalPlayer().get()
    val useExternalDownloader = downloadPreferences.useExternalDownloader().get()

    val isUpdateIntervalEnabled =
        LibraryPreferences.ENTRY_OUTSIDE_RELEASE_PERIOD in libraryPreferences.autoUpdateItemRestrictions().get()

    private val selectedPositions: Array<Int> = arrayOf(-1, -1) // first and last selected index in list
    private val selectedEpisodeIds: HashSet<Long> = HashSet()

    internal var isFromChangeCategory: Boolean = false

    internal val autoOpenTrack: Boolean
        get() = successState?.hasLoggedInTrackers == true &&
            !getIncognitoState.await(anime?.source) &&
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
        organizationContextWatcher = screenModelScope.launchIO {
            combine(ContentPrivacyBoundary.changes, ContentSessions.providerChanges) { privacy, provider ->
                privacy to provider
            }.collectLatest { (privacy, provider) ->
                if (ContentPrivacyBoundary.isChanging) return@collectLatest
                if (privacy != seasonViewPrivacyGeneration) {
                    seasonViewPrivacyGeneration = privacy
                    closeExpiredSeasonDefaults()
                    contentSessionMutex.withLock {
                        seasonOrganizationOverlay.close()
                        latestSeasonDecision?.session?.close()
                        latestSeasonDecision = null
                    }
                    val seasons = getAnimeAndEpisodesAndSeasons.awaitSeasons(animeId)
                    updateSuccessState {
                        it.copy(
                            seasons = seasons.toAnimeSeasonItems(),
                            dialog = it.dialog.takeUnless { dialog ->
                                dialog is Dialog.SeasonOrganization ||
                                    dialog is Dialog.SeasonConflicts ||
                                    dialog is Dialog.SeasonSettingsSheet ||
                                    dialog is Dialog.SeasonDefaults ||
                                    dialog is Dialog.SeasonDefaultsPreview
                            },
                        )
                    }
                } else if (provider != seasonViewProviderGeneration) {
                    closeExpiredSeasonDefaults()
                    contentSessionMutex.withLock {
                        if (readyContextKey?.second != provider) {
                            readyContextKey = null
                            contentContextReady = false
                            observedEpisodeRevision = Long.MIN_VALUE
                        }
                        val staleKeys = contentSessions.entries
                            .filter { (_, session) -> !session.isPrivate && !session.isCurrentContext }
                            .map { it.key }
                        staleKeys.forEach { key ->
                            val removed = contentSessions.remove(key)
                            if (removed != null) retireOrCloseParentSession(removed)
                        }
                        if (observedEpisodeSessions.values.any { !it.isPrivate && !it.isCurrentContext }) {
                            observedEpisodeSessions = emptyMap()
                        }
                        if (latestSeasonDecision?.session?.isCurrent == false) {
                            latestSeasonDecision?.session?.close()
                            latestSeasonDecision = null
                        }
                    }
                    membershipViewMutex.withLock {
                        val existing = membershipViewDecision
                        if (existing != null && !existing.isCurrent && successState?.dialog !is Dialog.ChangeCategory) {
                            existing.close()
                            membershipViewDecision = null
                            observedMembershipRevision = Long.MIN_VALUE
                        }
                    }
                    seasonViewProviderGeneration = provider
                    updateSuccessState {
                        if (it.dialog is Dialog.SeasonOrganization || it.dialog is Dialog.SeasonConflicts) {
                            it.copy(dialog = null)
                        } else {
                            it
                        }
                    }
                }
            }
        }
        screenModelScope.launchIO {
            getIncognitoState.sourceOwnershipChanges.collectLatest { closeExpiredSeasonDefaults() }
        }
        screenModelScope.launchIO {
            initialContentReady.await()
            combine(
                getAnimeAndEpisodesAndSeasons.subscribe(animeId).distinctUntilChanged(),
                ContentContinuation.changes(Stack.ANIME),
            ) { rows, revision -> rows to revision }
                .flowWithLifecycle(lifecycle)
                .collectLatest { (rows, continuationRevision) ->
                    val (observed, episodes, seasons) = rows
                    val anime = observed.anime
                    seasonMutationGate.observeIdentity(anime.id, anime.source, anime.url)
                    airingMutationGate.observeIdentity(anime.id, anime.source, anime.url)
                    val privateSession = isPrivateContent()
                    if (privateSession) {
                        contentOverlay.apply(anime)
                        episodes.forEach { contentOverlay.apply(it) }
                    }
                    val private = getIncognitoState.await(anime.source)
                    val currentContextKey = Triple(
                        anime.source to anime.url,
                        ContentSessions.providerGeneration,
                        privateSession to private,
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
                    if (!seasonViewClosed &&
                        seasonViewPrivacyGeneration == ContentPrivacyBoundary.generation &&
                        !ContentPrivacyBoundary.isChanging
                    ) {
                        seasonViewProviderGeneration = ContentSessions.providerGeneration
                    }
                    val sameRevision = continuationRevision == observedEpisodeRevision
                    updateSuccessState {
                        it.copy(
                            anime = seasonOrganizationOverlay.apply(
                                if (privateSession) contentOverlay.apply(anime) else anime,
                            ),
                            observedSeasonDefaultsGeneration = observed.editionGeneration,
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
                            seasonConflictCount = if (keepReady) it.seasonConflictCount else 0,
                            episodes = episodes.map { episode ->
                                if (privateSession) contentOverlay.apply(episode) else episode
                            }
                                .toEpisodeListItems(
                                    anime,
                                    if (keepReady && sameRevision) it.contentSessions else emptyMap(),
                                ),
                            seasons = seasonOrganizationOverlay.apply(anime, seasons).toAnimeSeasonItems(),
                        )
                    }
                    var captureAttempt = 0
                    while (true) {
                        captureAttempt++
                        try {
                            val sessions = observeEpisodeSessions(episodes, anime, continuationRevision)
                            val continuation = ContentContinuation.select(Stack.ANIME, anime.id, private) {
                                !contentMutationsClosed &&
                                    successState?.anime?.let {
                                        it.id == anime.id && it.source == anime.source && it.url == anime.url
                                    } == true
                            }
                            observeMembershipView(anime, continuationRevision)
                            if (!private) {
                                trackerEntry = try {
                                    eu.kanade.domain.sync.TrackerIncomingEntry.observe(
                                        trackerEntry,
                                        Stack.ANIME,
                                        anime.id,
                                        anime.source,
                                        anime.url,
                                    ) { getIncognitoState.await(anime.source) || contentMutationsClosed }
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    null
                                }
                            }
                            observeSeasonIdentities(anime, seasons.map { it.anime })
                            if (anime.fetchType != FetchType.Episodes || seasons.isNotEmpty()) {
                                val previous = latestSeasonDecision
                                val children = seasons.map { it.anime }
                                if (previous?.session?.isCurrent != true ||
                                    !previous.matchesSeasonPresentation(anime, children)
                                ) {
                                    val openingParent = contentSessionMutex.withLock {
                                        contentSessions[false to -1L]
                                    }
                                    try {
                                        latestSeasonDecision = captureSeasonDecision(anime, children, openingParent)
                                    } finally {
                                        openingParent?.discardSeasonOpening()
                                    }
                                    if ((successState?.dialog as? Dialog.SeasonOrganization)?.decision !== previous) {
                                        previous?.session?.close()
                                    }
                                }
                            }
                            val titleSyncState = observeTitleSyncState(seasons)
                            updateSuccessState {
                                it.copy(
                                    episodes = episodes.map { episode ->
                                        if (privateSession) contentOverlay.apply(episode) else episode
                                    }.toEpisodeListItems(anime, sessions),
                                    continueTargetAvailable = continuation.available,
                                    hasSyncConflict = continuation.hasConflict,
                                    hasMembershipConflict = titleSyncState.hasMembershipConflict,
                                    isTitleIncorporated = titleSyncState.isTitleIncorporated,
                                    seasonConflictCount = titleSyncState.seasonConflictCount,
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
                                privateSessionOrigin != getIncognitoState.await(anime.source)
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
                                    "Transient anime content capture failed after $captureAttempt attempts"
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
                            episodes = current.episodes.map { it.episode }
                                .toEpisodeListItems(current.anime, current.contentSessions),
                        )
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
            val observed = animeRepository.getObservedAnimeById(animeId)
            val anime = observed.anime
            privateSessionOrigin = getIncognitoState.await(anime.source)
            // Rebind once anime.source is known so per-extension incognito initializes as private, not closed.
            val reboundSeasonGate = newSeasonMutationGate()
            reboundSeasonGate.observeIdentity(anime.id, anime.source, anime.url)
            val previousSeasonGate = synchronized(seasonGateLock) {
                if (disposedState.value) {
                    reboundSeasonGate.close()
                    null
                } else {
                    seasonMutationGate.also { seasonMutationGate = reboundSeasonGate }
                }
            }
            previousSeasonGate?.close()
            airingMutationGate.observeIdentity(anime.id, anime.source, anime.url)
            val source = sourceManager.getOrStub(anime.source)

            val episodes = if (anime.fetchType == FetchType.Seasons) {
                emptyList()
            } else {
                getAnimeAndEpisodesAndSeasons.awaitEpisodes(animeId)
            }

            val seasons = if (anime.fetchType == FetchType.Episodes) {
                emptyList()
            } else {
                getAnimeAndEpisodesAndSeasons.awaitSeasons(animeId)
                    .toAnimeSeasonItems()
            }

            val initialSeasonFlags = if (!anime.favorite) {
                if (!isPrivateContent() && !getIncognitoState.await(anime.source)) {
                    setAnimeDefaultEpisodeFlags.await(anime)
                }
                initializeSeasonDefaults(observed)
            } else {
                null
            }

            val needRefreshInfo = !anime.initialized
            val needRefreshEpisode = (episodes.isEmpty() || needRefreshInfo) && anime.fetchType == FetchType.Episodes
            val needRefreshSeason = (seasons.isEmpty() || needRefreshInfo) && anime.fetchType == FetchType.Seasons

            val initialPrivate = isPrivateContent()
            if (initialPrivate) {
                contentOverlay.apply(anime)
                episodes.forEach { contentOverlay.apply(it) }
            }
            val initialAnime = anime.copy(seasonFlags = initialSeasonFlags ?: anime.seasonFlags)
            // Show what we have earlier
            mutableState.update {
                State.Success(
                    anime = if (initialPrivate) contentOverlay.apply(initialAnime) else initialAnime,
                    observedSeasonDefaultsGeneration = observed.editionGeneration,
                    source = source,
                    isFromSource = isFromSource,
                    episodes = episodes.map { episode ->
                        if (initialPrivate) contentOverlay.apply(episode) else episode
                    }.toEpisodeListItems(anime),
                    seasons = seasons,
                    isRefreshingData = needRefreshInfo || needRefreshEpisode || needRefreshSeason,
                    dialog = null,
                )
            }
            initialContentReady.complete(Unit)

            screenModelScope.launchIO {
                sourceManager.catalogueSources
                    .map { sourceManager.getOrStub(anime.source) }
                    .distinctUntilChanged()
                    .collectLatest { updatedSource ->
                        updateSuccessState {
                            if (it.anime.source == updatedSource.id) it.copy(source = updatedSource) else it
                        }
                    }
            }

            screenModelScope.launchIO {
                getIncognitoState.subscribe(anime.source).collectLatest { private ->
                    airingMutationGate.observePrivacy(private)
                    if (privateSessionOrigin != null && privateSessionOrigin != private) {
                        contentSessionMutex.withLock {
                            contentMutationsClosed = true
                            readyContextKey = null
                            contentContextReady = false
                            contentSessions.values.filter { it.isPrivate }.forEach { it.close() }
                            contentOverlay.close()
                            seasonOrganizationOverlay.close()
                            privateSessionOrigin = private
                        }
                        val current = animeRepository.getAnimeById(animeId)
                        val episodes = getEpisodesByAnimeId.await(animeId)
                        val seasons = getAnimeAndEpisodesAndSeasons.awaitSeasons(animeId)
                        latestSeasonDecision?.session?.close()
                        latestSeasonDecision = null
                        updateSuccessState {
                            it.copy(
                                anime = current,
                                episodes = episodes.toEpisodeListItems(current),
                                seasons = seasons.toAnimeSeasonItems(),
                                dialog = null,
                            )
                        }
                    }
                }
            }
            // Start observe tracking since it only needs animeId
            observeTrackers()

            // Fetch info-episodes when needed
            if ((needRefreshInfo || needRefreshEpisode || needRefreshSeason) && screenModelScope.isActive) {
                fetchAllFromSource(
                    manualFetch = false,
                    fetchDetails = needRefreshInfo,
                    fetchItems = needRefreshEpisode || needRefreshSeason,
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
        SuggestionCache.invalidateForSeed(state.anime.toSuggestionSeed(), state.anime.url)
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
        val anime = successState?.anime ?: return
        if (!force && suggestionsJob?.isActive == true) return

        val seed = anime.toSuggestionSeed()
        val source = sourceManager.getOrStub(anime.source) as? AnimeCatalogueSource

        suggestionsJob?.cancel()
        suggestionsJob = screenModelScope.launchIO {
            updateSuccessState { it.copy(suggestions = SuggestionState.Loading) }
            val stream = SuggestionStream(
                scope = this,
                seed = seed,
                entryUrl = anime.url,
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
                                        anime = anime,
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
        screenModelScope.launch {
            updateSuccessState { it.copy(isRefreshingData = true) }
            fetchAllFromSource(
                manualFetch = manualFetch,
                fetchDetails = true,
                fetchItems = true,
            )
            updateSuccessState { it.copy(isRefreshingData = false) }
            successState?.let { updateAiringTime(it.anime, it.trackItems, manualFetch) }
        }
    }

    // Anime info - start

    /**
     * Fetch anime information and/or its episodes or seasons from the source.
     *
     * For episode-based anime, details and episodes are requested in a single
     * [AnimeSource.getAnimeUpdate] call, as sources are allowed to reject concurrent updates for
     * the same anime. Season lists have no combined call, so they follow the details request.
     */
    private suspend fun fetchAllFromSource(
        manualFetch: Boolean,
        fetchDetails: Boolean,
        fetchItems: Boolean,
    ) {
        val state = successState ?: return
        startTorrentServer(state.source)

        when (state.anime.fetchType) {
            FetchType.Episodes -> fetchAnimeAndEpisodesFromSource(manualFetch, fetchDetails, fetchItems)
            FetchType.Seasons -> {
                if (fetchDetails) fetchAnimeFromSource(manualFetch)
                if (fetchItems) fetchSeasonsFromSource(manualFetch)
            }
        }
    }

    private suspend fun fetchAnimeAndEpisodesFromSource(
        manualFetch: Boolean,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) {
        val state = successState ?: return
        try {
            withIOContext {
                val initialHydration = state.anime.isInitialCatalogHydration()
                val automatic = if (manualFetch && fetchEpisodes && !initialHydration) {
                    automaticDownloadContext(state.anime)
                } else {
                    null
                }
                val update = state.source.getAnimeUpdate(
                    anime = state.anime.toSAnime(),
                    episodes = state.episodes.map { it.episode.toSEpisode() },
                    fetchDetails = fetchDetails,
                    fetchEpisodes = fetchEpisodes,
                )

                if (fetchDetails) {
                    if (automatic == null) {
                        updateAnime.awaitUpdateFromSource(state.anime, update.anime, manualFetch)
                    } else {
                        automatic.first.write {
                            check(updateAnime.awaitUpdateFromSource(state.anime, update.anime, manualFetch))
                        }
                    }
                }

                if (fetchEpisodes) {
                    if (automatic == null) {
                        syncEpisodesWithSource.await(
                            update.episodes,
                            state.anime,
                            state.source,
                            manualFetch,
                            initialHydration = initialHydration,
                        )
                    } else {
                        val (refresh, isCurrent) = automatic
                        val updated = syncEpisodesWithSource.awaitRefresh(
                            update.episodes,
                            state.anime,
                            state.source,
                            manualFetch,
                            0L to 0L,
                            refresh,
                            initialHydration = initialHydration,
                        )
                        downloadNewEpisodes(state.anime, updated, refresh, isCurrent)
                    }
                }
            }
        } catch (e: Throwable) {
            // Ignore early hints "errors" that aren't handled by OkHttp
            if (e is HttpException && e.code == 103) return

            val message = if (e is NoEpisodesException) {
                context.stringResource(AYMR.strings.no_episodes_error)
            } else {
                logcat(LogPriority.ERROR, e)
                with(context) { e.formattedMessage }
            }

            screenModelScope.launch {
                snackbarHostState.showSnackbar(message = message)
            }
            val newAnime = animeRepository.getAnimeById(animeId)
            updateSuccessState { it.copy(anime = newAnime, isRefreshingData = false) }
        }
    }

    private suspend fun fetchAnimeFromSource(manualFetch: Boolean = false) {
        val state = successState ?: return
        try {
            withIOContext {
                val update = state.source.getAnimeUpdate(
                    anime = state.anime.toSAnime(),
                    episodes = emptyList(),
                    fetchDetails = true,
                    fetchEpisodes = false,
                )
                updateAnime.awaitUpdateFromSource(state.anime, update.anime, manualFetch)
            }
        } catch (e: Throwable) {
            // Ignore early hints "errors" that aren't handled by OkHttp
            if (e is HttpException && e.code == 103) return

            logcat(LogPriority.ERROR, e)
            screenModelScope.launch {
                snackbarHostState.showSnackbar(message = with(context) { e.formattedMessage })
            }
        }
    }

    fun toggleFavorite() {
        val parent = successState?.anime ?: return
        toggleFavorite(
            onRemoved = {
                screenModelScope.launch {
                    val session = contentSession() ?: return@launch
                    if (!session.permitsEffects(Field.FAVORITE, false) || !hasDownloads()) return@launch
                    val result = snackbarHostState.showSnackbar(
                        message = context.stringResource(AYMR.strings.delete_downloads_for_anime),
                        actionLabel = context.stringResource(MR.strings.action_delete),
                        withDismissAction = true,
                    )
                    if (result == SnackbarResult.ActionPerformed && session.permitsEffects(Field.FAVORITE, false)) {
                        val current = successState?.anime ?: return@launch
                        if (current.id == parent.id && current.source == parent.source && current.url == parent.url) {
                            deleteDownloads()
                        }
                    }
                }
            },
        )
    }

    /**
     * Update favorite status of anime, (removes / adds) anime (to / from) library.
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
            val private = isPrivateContent()
            observeMembershipView(state.anime, lastContinuationRevision)
            inFlightMembershipCommit.incrementAndGet()
            try {
                val membership = newMembershipDecision(state.anime)
                val references = CategoryReferenceUse.capture(Stack.ANIME)
                val defaultCategoryId = (
                    libraryPreferences.defaultAnimeCategory().get().takeIf { references != null } ?: -1
                    ).toLong()
                val anime = state.anime
                val categoryOptions = if (!anime.favorite) {
                    try {
                        categoryDecisionCategories(membership)
                    } catch (error: Exception) {
                        membershipDecisionBlocked(error)
                        return@launch
                    }
                } else {
                    emptyList()
                }

                val session = contentSession(private = private) ?: return@launch

                if (anime.favorite) {
                    // Remove from library
                    if (updateContentFavorite(anime.id, false, session)) {
                        // Remove covers and update last modified in db
                        if (anime.removeCovers() != anime) {
                            updateAnime.awaitUpdateCoverLastModified(anime.id)
                        }
                        if (session.permitsEffects(Field.FAVORITE, false)) {
                            screenModelScope.launch { withUIContext { onRemoved() } }
                        }
                    }
                } else {
                    // Add to library
                    // First, check if duplicate exists if callback is provided
                    if (checkDuplicate && !membership.isPrivate) {
                        val duplicate = getDuplicateLibraryAnime.await(anime).getOrNull(0)
                        if (duplicate != null) {
                            val entry = duplicateMigrationEntry(duplicate, membership)
                            updateSuccessState {
                                it.copy(
                                    dialog = Dialog.DuplicateAnime(anime, duplicate, entry),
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
                                    anime,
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
                                    anime,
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
                                val selection = getAnimeCategoryIds(anime)
                                membership.validate()
                                updateSuccessState {
                                    it.copy(
                                        dialog = Dialog.ChangeCategory(
                                            anime = anime,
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

    private fun newMembershipDecision(parent: Anime): CategoryMembershipDecision {
        val observed = membershipViewDecision
        if (observed != null && observed.identity == SecondaryContentIdentity(parent.id, parent.source, parent.url)) {
            return try {
                observed.synchronizeFavoriteBasis(contentSessions[false to -1L])
                observed.decision()
            } catch (_: IllegalStateException) {
                CategoryMembershipDecision(Stack.ANIME, observed.identity, observed.isPrivate) { false }
            }
        }
        return CategoryMembershipDecision(
            Stack.ANIME,
            SecondaryContentIdentity(parent.id, parent.source, parent.url),
            isPrivateContent(),
        ) { false }
    }

    private fun captureMembershipContext(
        parent: Anime,
        observedSession: ContentSession?,
    ): CategoryMembershipDecision {
        val private = isPrivateContent()
        return detailCategoryMembershipContext(
            Stack.ANIME,
            SecondaryContentIdentity(parent.id, parent.source, parent.url),
            private,
            observedSession,
            privateNow = { getIncognitoState.await(parent.source) },
        ) {
            val current = successState?.anime
            !contentMutationsClosed &&
                !contentOverlay.isClosed &&
                isPrivateContent() == private &&
                (
                    current == null ||
                        current.id == parent.id &&
                        current.source == parent.source &&
                        current.url == parent.url
                    )
        }
    }

    private suspend fun observeMembershipView(parent: Anime, revision: Long) = membershipViewMutex.withLock {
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
        val parentSession = contentSessionMutex.withLock { contentSessions[false to -1L] }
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
        parent: Anime,
        categories: List<Long>,
        decision: CategoryMembershipDecision,
        addFavorite: Boolean,
    ): Boolean {
        inFlightMembershipCommit.incrementAndGet()
        try {
            val firstDelivery = decision.commit(categories.toSet(), membershipWriter(), true.takeIf { addFavorite })
            if (!firstDelivery) return false
            val parentSession = contentSessions[false to -1L]
            val adopted = parentSession?.adoptFavoriteDecision(decision) == true
            if (addFavorite && adopted && decision.permitsFavoriteEffects && !getIncognitoState.await(parent.source)) {
                val publicParent = animeRepository.getAnimeById(parent.id)
                decision.validateFavoriteContext()
                val current = successState
                if (decision.permitsFavoriteEffects &&
                    !getIncognitoState.await(publicParent.source) &&
                    publicParent.id == parent.id &&
                    publicParent.source == parent.source &&
                    publicParent.url == parent.url &&
                    publicParent.favorite &&
                    current?.anime?.id == parent.id &&
                    current.anime.source == parent.source &&
                    current.anime.url == parent.url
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
        val parent = successState?.anime ?: return
        screenModelScope.launch {
            observeMembershipView(parent, lastContinuationRevision)
            inFlightMembershipCommit.incrementAndGet()
            try {
                val decision = newMembershipDecision(parent)
                try {
                    val categories = categoryDecisionCategories(decision)
                    val selection = getAnimeCategoryIds(parent)
                    decision.validate()
                    updateSuccessState {
                        it.copy(
                            dialog = Dialog.ChangeCategory(
                                anime = parent,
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

    fun showSetAnimeFetchIntervalDialog() {
        val anime = successState?.anime ?: return
        updateSuccessState {
            it.copy(dialog = Dialog.SetAnimeFetchInterval(anime))
        }
    }

    fun setFetchInterval(anime: Anime, interval: Int) {
        screenModelScope.launchIO {
            if (
                updateAnime.awaitUpdateFetchInterval(
                    // Custom intervals are negative
                    anime.copy(fetchInterval = -interval),
                )
            ) {
                val updatedAnime = animeRepository.getAnimeById(anime.id)
                updateSuccessState { it.copy(anime = updatedAnime) }
            }
        }
    }

    /**
     * Returns true if the anime has any downloads.
     */
    private fun hasDownloads(): Boolean {
        val anime = successState?.anime ?: return false
        return downloadManager.getDownloadCount(anime) > 0
    }

    /**
     * Deletes all the downloads for the anime.
     */
    private fun deleteDownloads() {
        val state = successState ?: return
        downloadManager.deleteAnime(state.anime, state.source)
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
     * Gets the category id's the anime is in, if the anime is not in a category, returns the default id.
     *
     * @param anime the anime to get categories from.
     * @return Array of category ids the anime is in, if none returns default id
     */
    private suspend fun getAnimeCategoryIds(parent: Anime): List<Long> =
        getCategories.await(parent.id).map { it.id }

    fun moveAnimeToCategoriesAndAddToLibrary(
        parent: Anime,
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

    // Anime info - end

    // Episodes list - start

    private fun observeDownloads() {
        screenModelScope.launchIO {
            downloadManager.statusFlow()
                .filter { it.anime.id == successState?.anime?.id }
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
                .filter { it.anime.id == successState?.anime?.id }
                .catch { error -> logcat(LogPriority.ERROR, error) }
                .flowWithLifecycle(lifecycle)
                .collect {
                    withUIContext {
                        updateDownloadState(it)
                    }
                }
        }
    }

    private fun updateDownloadState(download: AnimeDownload) {
        updateSuccessState { successState ->
            val modifiedIndex = successState.episodes.indexOfFirst { it.id == download.episode.id }
            if (modifiedIndex < 0) return@updateSuccessState successState

            val newEpisodes = successState.episodes.toMutableList().apply {
                val item = removeAt(modifiedIndex)
                    .copy(downloadState = download.status, downloadProgress = download.progress)
                add(modifiedIndex, item)
            }
            successState.copy(episodes = newEpisodes)
        }
    }

    private fun List<Episode>.toEpisodeListItems(
        anime: Anime,
        sessions: Map<Long, ContentSession> = emptyMap(),
    ): List<EpisodeList.Item> {
        val isLocal = anime.isLocal()
        val queuedDownloads = if (isLocal) emptyMap() else downloadManager.getQueuedDownloadsByEpisodeId()
        val downloadedEpisodeIds = if (isLocal) emptySet() else downloadManager.getDownloadedEpisodeIds(this, anime)
        return map { original ->
            val session = sessions[original.id]
            val episode = session?.observedValues.projectEpisode(original)
            val activeDownload = queuedDownloads[episode.id]
            val downloaded = isLocal || episode.id in downloadedEpisodeIds
            val downloadState = when {
                activeDownload != null -> activeDownload.status
                downloaded -> AnimeDownload.State.DOWNLOADED
                else -> AnimeDownload.State.NOT_DOWNLOADED
            }

            EpisodeList.Item(
                episode = episode,
                downloadState = downloadState,
                downloadProgress = activeDownload?.progress ?: 0,
                selected = episode.id in selectedEpisodeIds,
                contentSession = session,
            )
        }
    }

    private fun List<SeasonAnime>.toAnimeSeasonItems(): List<AnimeSeasonItem> {
        return map { seasonAnime ->
            AnimeSeasonItem(
                seasonAnime = seasonAnime,
                downloadCount = downloadManager.getDownloadCount(seasonAnime.anime).toLong(),
                unseenCount = seasonAnime.unseenCount,
                isLocal = seasonAnime.anime.isLocal(),
                sourceLanguage = sourceManager.getOrStub(seasonAnime.anime.source).lang,
                showContinueOverlay = false,
            )
        }
    }

    private suspend fun updateEpisodesFromSource(
        anime: Anime,
        source: AnimeSource,
        manualFetch: Boolean = false,
    ) {
        val initialHydration = anime.isInitialCatalogHydration()
        val automatic = if (manualFetch && !initialHydration) automaticDownloadContext(anime) else null
        val episodes = source.getEpisodeList(anime.toSAnime())
        if (automatic == null) {
            syncEpisodesWithSource.await(
                episodes,
                anime,
                source,
                manualFetch,
                initialHydration = initialHydration,
            )
        } else {
            val (refresh, isCurrent) = automatic
            val updated = syncEpisodesWithSource.awaitRefresh(
                episodes,
                anime,
                source,
                manualFetch,
                0L to 0L,
                refresh,
                initialHydration = initialHydration,
            )
            downloadNewEpisodes(anime, updated, refresh, isCurrent)
        }
    }

    private suspend fun fetchSeasonsFromSource(manualFetch: Boolean = false) {
        val state = successState ?: return
        if (!seasonMutationGate.allow()) return
        try {
            withIOContext {
                val seasons = state.source.getSeasonList(state.anime.toSAnime())

                if (!seasonMutationGate.allow()) return@withIOContext
                val newSeasons = syncSeasonsWithSource.await(
                    seasons,
                    state.anime,
                    state.source,
                )

                if (libraryPreferences.updateSeasonOnRefresh().get()) {
                    fetchEpisodesFromSeasons(newSeasons, manualFetch)
                }
            }
        } catch (e: Throwable) {
            val message = if (e is NoSeasonsException) {
                context.stringResource(AYMR.strings.no_seasons_error)
            } else {
                logcat(LogPriority.ERROR, e)
                with(context) { e.formattedMessage }
            }

            screenModelScope.launch {
                snackbarHostState.showSnackbar(message = message)
            }
            val newAnime = animeRepository.getAnimeById(animeId)
            updateSuccessState { it.copy(anime = newAnime, isRefreshingData = false) }
        }
    }

    fun isTorrentEnabled(): Boolean {
        return torrentPreferences.torrServerEnable().get()
    }

    private suspend fun startTorrentServer(source: AnimeSource?) {
        if (isTorrentEnabled() && source.isSourceForTorrents()) {
            TorrentServerService.start()
            TorrentServerService.wait(10)
            torrentServerUtils.setTrackersList()
        }
    }

    /**
     * Fetch episodes from all seasons of an anime.
     */
    private suspend fun CoroutineScope.fetchEpisodesFromSeasons(seasons: List<Anime>, manualFetch: Boolean) {
        val state = successState ?: return

        val fetch: suspend (Anime) -> Unit = { s ->
            // Only fetch seasons with `Episodes` fetch type and only for non completed, unless they
            // haven't been fetched at all.
            if (s.fetchType === FetchType.Episodes && (s.lastUpdate == 0L || s.status.toInt() != SAnime.COMPLETED)) {
                try {
                    updateEpisodesFromSource(s, state.source, manualFetch)
                } catch (e: Throwable) {
                    logcat(LogPriority.ERROR, e)
                }
            }
        }

        if (state.source is UnmeteredSource) {
            seasons.map { s ->
                async(Dispatchers.IO) {
                    fetch(s)
                }
            }.awaitAll()
        } else {
            seasons.forEach { s ->
                ensureActive()
                fetch(s)
            }
        }
    }

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.EpisodeSwipeAction.Disabled]
     */
    fun episodeSwipe(episodeItem: EpisodeList.Item, swipeAction: LibraryPreferences.EpisodeSwipeAction) {
        screenModelScope.launch {
            executeEpisodeSwipeAction(episodeItem, swipeAction)
        }
    }

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.EpisodeSwipeAction.Disabled]
     */
    private fun executeEpisodeSwipeAction(
        episodeItem: EpisodeList.Item,
        swipeAction: LibraryPreferences.EpisodeSwipeAction,
    ) {
        val episode = episodeItem.episode
        when (swipeAction) {
            LibraryPreferences.EpisodeSwipeAction.ToggleSeen -> {
                markEpisodesSeen(listOf(episode), !episode.seen, episodeItem.contentSessionMap())
            }
            LibraryPreferences.EpisodeSwipeAction.ToggleBookmark -> {
                bookmarkEpisodes(listOf(episode), !episode.bookmark, episodeItem.contentSessionMap())
            }
            LibraryPreferences.EpisodeSwipeAction.ToggleFillermark -> {
                fillermarkEpisodes(listOf(episode), !episode.fillermark, episodeItem.contentSessionMap())
            }
            LibraryPreferences.EpisodeSwipeAction.Download -> {
                val downloadAction: EpisodeDownloadAction = when (episodeItem.downloadState) {
                    AnimeDownload.State.ERROR,
                    AnimeDownload.State.NOT_DOWNLOADED,
                    -> EpisodeDownloadAction.START_NOW
                    AnimeDownload.State.QUEUE,
                    AnimeDownload.State.DOWNLOADING,
                    -> EpisodeDownloadAction.CANCEL
                    AnimeDownload.State.DOWNLOADED -> EpisodeDownloadAction.DELETE
                }
                runEpisodeDownloadActions(
                    items = listOf(episodeItem),
                    action = downloadAction,
                )
            }
            LibraryPreferences.EpisodeSwipeAction.Disabled -> throw IllegalStateException()
        }
    }

    suspend fun getNextUnseenEpisode(anime: Anime): Episode? =
        getEpisodesByAnimeId.await(anime.id).getNextUnseen(anime, downloadManager)

    suspend fun getContinuationEpisode(): Pair<Episode, String?>? {
        val observed = successState ?: return null
        val selection = ContentContinuation.select(Stack.ANIME, observed.anime.id, isPrivateContent()) {
            permitsContentDecision() &&
                successState?.anime?.let {
                    it.id == observed.anime.id && it.source == observed.anime.source && it.url == observed.anime.url
                } == true
        }
        return when (selection) {
            ContentContinuationSelection.Legacy -> getNextUnseenEpisode()?.let { it to null }
            is ContentContinuationSelection.Target -> {
                val item = successState?.episodes?.singleOrNull {
                    it.episode.id == selection.localId && it.episode.url == selection.url
                }?.episode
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
     * Returns the next unseen episode or null if everything is seen.
     */
    fun getNextUnseenEpisode(): Episode? {
        val successState = successState ?: return null
        return successState.episodes.getNextUnseen(successState.anime)
    }

    private fun getUnseenEpisodes(): List<Episode> {
        return successState?.processedEpisodes
            ?.filter { (episode, dlStatus) -> !episode.seen && dlStatus == AnimeDownload.State.NOT_DOWNLOADED }
            ?.map { it.episode }
            ?.toList()
            ?: emptyList()
    }

    private fun getUnseenEpisodesSorted(): List<Episode> {
        val anime = successState?.anime ?: return emptyList()
        val episodes = getUnseenEpisodes().sortedWith(getEpisodeSort(anime))
        return if (anime.sortDescending()) episodes.reversed() else episodes
    }

    private fun startDownload(
        episodes: List<Episode>,
        startNow: Boolean,
        video: Video? = null,
    ) {
        val successState = successState ?: return

        screenModelScope.launchNonCancellable {
            if (startNow) {
                val episodeId = episodes.singleOrNull()?.id ?: return@launchNonCancellable
                downloadManager.startDownloadNow(episodeId)
            } else {
                downloadEpisodes(episodes, false, video)
            }
            if (!isFavorited && !successState.hasPromptedToAddBefore) {
                updateSuccessState { state ->
                    state.copy(hasPromptedToAddBefore = true)
                }
                val result = snackbarHostState.showSnackbar(
                    message = context.stringResource(AYMR.strings.snack_add_to_anime_library),
                    actionLabel = context.stringResource(MR.strings.action_add),
                    withDismissAction = true,
                )
                if (result == SnackbarResult.ActionPerformed && !isFavorited) {
                    toggleFavorite()
                }
            }
        }
    }

    fun runEpisodeDownloadActions(
        items: List<EpisodeList.Item>,
        action: EpisodeDownloadAction,
    ) {
        when (action) {
            EpisodeDownloadAction.START -> {
                startDownload(items.map { it.episode }, false)
                if (items.any { it.downloadState == AnimeDownload.State.ERROR }) {
                    downloadManager.startDownloads()
                }
            }
            EpisodeDownloadAction.START_NOW -> {
                val episode = items.singleOrNull()?.episode ?: return
                startDownload(listOf(episode), true)
            }
            EpisodeDownloadAction.CANCEL -> {
                val episodeId = items.singleOrNull()?.id ?: return
                cancelDownload(episodeId)
            }
            EpisodeDownloadAction.DELETE -> {
                deleteEpisodes(items.map { it.episode })
            }
            EpisodeDownloadAction.SHOW_QUALITIES -> {
                val episode = items.singleOrNull()?.episode ?: return
                showQualitiesDialog(episode)
            }
        }
    }

    fun runDownloadAction(action: DownloadAction) {
        val episodesToDownload = when (action) {
            DownloadAction.NEXT_1_ITEM -> getUnseenEpisodesSorted().take(1)
            DownloadAction.NEXT_5_ITEMS -> getUnseenEpisodesSorted().take(5)
            DownloadAction.NEXT_10_ITEMS -> getUnseenEpisodesSorted().take(10)
            DownloadAction.NEXT_25_ITEMS -> getUnseenEpisodesSorted().take(25)

            DownloadAction.UNVIEWED_ITEMS -> getUnseenEpisodes()
        }
        if (episodesToDownload.isNotEmpty()) {
            startDownload(episodesToDownload, false)
        }
    }

    private fun cancelDownload(episodeId: Long) {
        val activeDownload = downloadManager.getQueuedDownloadOrNull(episodeId) ?: return
        downloadManager.cancelQueuedDownloads(listOf(activeDownload))
        updateDownloadState(activeDownload.apply { status = AnimeDownload.State.NOT_DOWNLOADED })
    }

    fun markPreviousEpisodeSeen(pointer: Episode, observedState: State.Success? = successState) {
        val observed = observedState ?: return
        val anime = observed.anime
        val episodes = observed.processedEpisodes.map { it.episode }
        val prevEpisodes = if (anime.sortDescending()) episodes.asReversed() else episodes
        val pointerPos = prevEpisodes.indexOf(pointer)
        if (pointerPos != -1) markEpisodesSeen(prevEpisodes.take(pointerPos), true, observed.contentSessions)
    }

    /**
     * Mark the selected episode list as seen/unseen.
     * @param episodes the list of selected episodes.
     * @param seen whether to mark episodes as seen or unseen.
     */
    fun markEpisodesSeen(
        episodes: List<Episode>,
        seen: Boolean,
        observedSessions: Map<Long, ContentSession> = successState?.contentSessions.orEmpty(),
    ) {
        toggleAllSelection(false)
        if (episodes.isEmpty()) return
        val private = isPrivateContent()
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
                val targetEpisodes = episodes.distinctBy { it.id }
                // Capture the selection before its first write starts refreshing the detail view.
                val selectionSessions = targetEpisodes.associate { episode ->
                    episode.id to (contentSession(episode.id, private, observed = activeObserved) ?: return@launch)
                }
                val effectSessions = mutableMapOf<Long, ContentSession>()
                fun acceptedSelection() = targetEpisodes.filter {
                    effectSessions[it.id]?.permitsEffects(Field.COMPLETION, true) ==
                        true
                }
                val legacy = if (!private && selectionSessions.values.all { it.hasScope && !it.isPrivate }) {
                    val sessions = targetEpisodes.map { episode ->
                        contentSession(
                            episode.id,
                            private,
                            observed = selectionSessions,
                            requireContextReady = false,
                        ) ?: run {
                            traceCompletion("session-unavailable")
                            return@launch
                        }
                    }
                    phase = "completion"
                    traceCompletion("before-completion", sessions.firstOrNull())
                    val handled = ContentSessions.commitCompletionBatch(
                        sessions = sessions,
                        value = seen,
                        resetPosition = !seen,
                    )
                    traceCompletion(
                        "after-completion",
                        sessions.lastOrNull(),
                        sessions.lastOrNull()?.permitsEffects(Field.COMPLETION, seen),
                    )
                    phase = "effects"
                    targetEpisodes.mapIndexedNotNull { index, episode ->
                        val session = sessions[index]
                        val wasHandled = handled[index]
                        effectSessions[episode.id] = session
                        if (wasHandled && session.permitsEffects(Field.COMPLETION, seen) && seen && !episode.seen) {
                            setSeenStatus.onCommitted(seen, session, episode)
                        }
                        episode.takeIf { !wasHandled }
                    }
                } else {
                    val completionBatch = ContentCompletionBatch()
                    targetEpisodes.filter { episode ->
                        val session = contentSession(
                            episode.id,
                            private,
                            observed = selectionSessions,
                            requireContextReady = false,
                        ) ?: run {
                            if (!private) traceCompletion("session-unavailable")
                            return@launch
                        }
                        phase = "completion"
                        if (!private) traceCompletion("before-completion", session)
                        val handled = completionBatch.completion(session, seen, resetPosition = !seen)
                        if (!private) {
                            traceCompletion(
                                "after-completion",
                                session,
                                session.permitsEffects(Field.COMPLETION, seen),
                            )
                        }
                        phase = "effects"
                        effectSessions[episode.id] = session
                        if (handled && session.permitsEffects(Field.COMPLETION, seen) && seen && !episode.seen) {
                            setSeenStatus.onCommitted(seen, session, episode)
                        }
                        !handled
                    }
                }
                if (private) {
                    targetEpisodes.forEach { episode ->
                        contentOverlay.completion(episode.id, seen)
                    }
                    updateSuccessState { state ->
                        state.copy(
                            episodes = state.episodes.map { item ->
                                item.copy(episode = contentOverlay.apply(item.episode))
                            },
                        )
                    }
                    return@launch
                }
                if (legacy.isNotEmpty()) {
                    val legacySession = contentSession(
                        legacy.first().id,
                        private,
                        observed = selectionSessions,
                        requireContextReady = false,
                    ) ?: return@launch
                    val result = setSeenStatus.await(
                        seen = seen,
                        episodes = legacy.toTypedArray(),
                        privateSession = private,
                        publicSession = legacySession,
                    )
                    if (!legacySession.permitsLegacyWrites) {
                        showStaleViewBlocked(context)
                        return@launch
                    }
                    if (result == SetSeenStatus.Result.NoEpisodes) return@launch
                    if (result != SetSeenStatus.Result.Success) {
                        withUIContext { context.toast(AYMR.strings.sync_secondary_action_unavailable) }
                        return@launch
                    }
                }

                if (acceptedSelection().isEmpty() ||
                    !seen ||
                    successState?.hasLoggedInTrackers == false ||
                    autoTrackState == AutoTrackState.NEVER
                ) {
                    return@launch
                }

                screenModelScope.launchIO {
                    refreshTrackers()

                    val tracks = getTracks.await(animeId)
                    val accepted = acceptedSelection()
                    if (accepted.isEmpty()) return@launchIO
                    val maxEpisodeNumber = accepted.maxOf { it.episodeNumber }
                    val shouldPromptTrackingUpdate = tracks.any { track -> maxEpisodeNumber > track.lastEpisodeSeen }

                    if (!shouldPromptTrackingUpdate) return@launchIO

                    if (autoTrackState == AutoTrackState.ALWAYS) {
                        trackEpisode.await(context, animeId, maxEpisodeNumber)
                        withUIContext {
                            context.toast(
                                context.stringResource(
                                    AYMR.strings.trackers_updated_summary_anime,
                                    maxEpisodeNumber.toInt(),
                                ),
                            )
                        }
                        return@launchIO
                    }

                    val result = snackbarHostState.showSnackbar(
                        message = context.stringResource(
                            AYMR.strings.confirm_tracker_update_anime,
                            maxEpisodeNumber.toInt(),
                        ),
                        actionLabel = context.stringResource(MR.strings.action_ok),
                        duration = SnackbarDuration.Short,
                        withDismissAction = true,
                    )

                    if (result == SnackbarResult.ActionPerformed) {
                        val current = acceptedSelection().maxOfOrNull { it.episodeNumber } ?: return@launchIO
                        trackEpisode.await(context, animeId, current)
                    }
                }
            } catch (error: Exception) {
                if (!private && error is CancellationException) traceCompletion("cancelled")
                if (!private && error !is CancellationException) {
                    runCatching {
                        Log.w(
                            "ContentMutation",
                            "ContentMutation phase=$phase " + librarySyncFailureTrace(Stack.ANIME, "unknown", error),
                        )
                    }
                }
                throw error
            }
        }
    }

    private suspend fun refreshTrackers(
        refreshTracks: RefreshAnimeTracks = Injekt.get(),
    ) {
        if (getIncognitoState.await(anime?.source)) return
        refreshTracks.await(animeId)
            .filter { it.first != null }
            .forEach { (track, e) ->
                logcat(LogPriority.ERROR, e) {
                    "Failed to refresh track data animeId=$animeId for service ${track!!.id}"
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
     * Downloads the given list of episodes with the manager.
     * @param episodes the list of episodes to download.
     */
    private fun downloadEpisodes(
        episodes: List<Episode>,
        alt: Boolean = false,
        video: Video? = null,
    ) {
        val anime = successState?.anime ?: return
        downloadManager.downloadEpisodes(anime, episodes, true, alt, video)
        toggleAllSelection(false)
    }

    /**
     * Bookmarks the given list of episodes.
     * @param episodes the list of episodes to bookmark.
     */
    fun bookmarkEpisodes(
        episodes: List<Episode>,
        bookmarked: Boolean,
        observedSessions: Map<Long, ContentSession> = successState?.contentSessions.orEmpty(),
    ) {
        mutateEpisodeMarks(episodes, bookmark = bookmarked, observedSessions = observedSessions)
    }

    /**
     * Fillermarks the given list of episodes.
     * @param episodes the list of episodes to fillermark.
     */
    fun fillermarkEpisodes(
        episodes: List<Episode>,
        fillermarked: Boolean,
        observedSessions: Map<Long, ContentSession> = successState?.contentSessions.orEmpty(),
    ) {
        mutateEpisodeMarks(episodes, filler = fillermarked, observedSessions = observedSessions)
    }

    private fun mutateEpisodeMarks(
        episodes: List<Episode>,
        bookmark: Boolean? = null,
        filler: Boolean? = null,
        observedSessions: Map<Long, ContentSession>,
    ) {
        toggleAllSelection(false)
        val private = isPrivateContent()
        contentWrites.launch {
            val wasReady = contentContextReady
            if (!awaitContentContextReady()) {
                toastContentContextUnavailable()
                return@launch
            }
            val activeObserved = if (wasReady) observedSessions else successState?.contentSessions.orEmpty()
            val selected = episodes.distinctBy { it.id }.filter {
                (bookmark != null && it.bookmark != bookmark) ||
                    (filler != null && it.fillermark != filler)
            }
            if (selected.isEmpty()) return@launch
            val selectionSessions = selected.associate { episode ->
                episode.id to (contentSession(episode.id, private, observed = activeObserved) ?: return@launch)
            }
            val legacyUpdates = if (!private && selectionSessions.values.all { it.hasScope && !it.isPrivate }) {
                val sessions = selected.map { episode ->
                    contentSession(
                        episode.id,
                        private,
                        observed = selectionSessions,
                        requireContextReady = false,
                    ) ?: return@launch
                }
                val handled = ContentSessions.commitMarkBatch(
                    sessions = sessions,
                    bookmark = bookmark,
                    filler = filler,
                )
                selected.mapIndexedNotNull { index, episode ->
                    if (!handled[index]) {
                        EpisodeUpdate(episode.id, bookmark = bookmark, fillermark = filler)
                    } else {
                        null
                    }
                }
            } else {
                selected.mapNotNull { episode ->
                    val session = contentSession(
                        episode.id,
                        private,
                        observed = selectionSessions,
                        requireContextReady = false,
                    ) ?: return@launch
                    if (private) {
                        bookmark?.let { contentOverlay.bookmark(episode.id, it) }
                        filler?.let { contentOverlay.filler(episode.id, it) }
                        null
                    } else {
                        val handled = if (bookmark != null) session.bookmark(bookmark) else session.filler(filler!!)
                        if (!handled) {
                            EpisodeUpdate(episode.id, bookmark = bookmark, fillermark = filler)
                        } else {
                            null
                        }
                    }
                }
            }
            if (legacyUpdates.size == 1) {
                updateEpisode.await(legacyUpdates.single())
            } else if (legacyUpdates.isNotEmpty()) {
                updateEpisode.awaitAll(legacyUpdates)
            }
            if (private) {
                updateSuccessState { state ->
                    state.copy(
                        episodes = state.episodes.map { item ->
                            item.copy(episode = contentOverlay.apply(item.episode))
                        },
                    )
                }
            }
        }
    }

    /**
     * Deletes the given list of episode.
     *
     * @param episodes the list of episodes to delete.
     */
    fun deleteEpisodes(episodes: List<Episode>) {
        screenModelScope.launchNonCancellable {
            try {
                successState?.let { state ->
                    downloadManager.deleteEpisodes(
                        episodes,
                        state.anime,
                        state.source,
                    )
                }
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    private suspend fun automaticDownloadContext(
        anime: Anime,
    ): Pair<AnimeCatalogRefresh, () -> Boolean>? {
        if (!anime.favorite || isPrivateContent() || contentMutationsClosed) return null
        val references = CategoryReferenceUse.capture(Stack.ANIME) ?: return null
        val policy = CatalogMutationPolicy.capture()
        fun isCurrent() = references.isCurrent() &&
            policy.permitsAutomaticDownloads &&
            !isPrivateContent() &&
            !getIncognitoState.await(anime.source) &&
            !contentMutationsClosed
        if (!isCurrent()) return null
        val refresh = AnimeCatalogRefresh.observe(anime, ::isCurrent) ?: return null
        return refresh to ::isCurrent
    }

    private suspend fun downloadNewEpisodes(
        anime: Anime,
        refreshed: CatalogRefreshResult<Episode>,
        refresh: AnimeCatalogRefresh,
        isCurrent: () -> Boolean,
    ) {
        if (!isCurrent()) return
        val selected = filterEpisodesForDownload.await(anime, refreshed.items)
        val queued = downloadManager.downloadNewEpisodes(anime, selected, refreshed.identities, isCurrent) {
            validateCatalogRefreshEdition(refresh.observed)
        }
        if (queued && isCurrent()) downloadManager.startDownloadsAutomatically()
    }

    /**
     * Sets the seen filter and requests an UI update.
     * @param state whether to display only unseen episodes or all episodes.
     */
    fun setUnseenFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.EPISODE_SHOW_UNSEEN
            TriState.ENABLED_NOT -> Anime.EPISODE_SHOW_SEEN
        }
        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetUnseenFilter(anime, flag)
        }
    }

    /**
     * Sets the download filter and requests an UI update.
     * @param state whether to display only downloaded episodes or all episodes.
     */
    fun setDownloadedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.EPISODE_SHOW_DOWNLOADED
            TriState.ENABLED_NOT -> Anime.EPISODE_SHOW_NOT_DOWNLOADED
        }

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetDownloadedFilter(anime, flag)
        }
    }

    /**
     * Sets the bookmark filter and requests an UI update.
     * @param state whether to display only bookmarked episodes or all episodes.
     */
    fun setBookmarkedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.EPISODE_SHOW_BOOKMARKED
            TriState.ENABLED_NOT -> Anime.EPISODE_SHOW_NOT_BOOKMARKED
        }

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetBookmarkFilter(anime, flag)
        }
    }

    /**
     * Sets the fillermark filter and requests an UI update.
     * @param state whether to display only fillermarked episodes or all episodes.
     */
    fun setFillermarkedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.EPISODE_SHOW_FILLERMARKED
            TriState.ENABLED_NOT -> Anime.EPISODE_SHOW_NOT_FILLERMARKED
        }

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetFillermarkFilter(anime, flag)
        }
    }

    /**
     * Sets the active display mode.
     * @param mode the mode to set.
     */
    fun setDisplayMode(mode: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetDisplayMode(anime, mode)
        }
    }

    /**
     * Sets the sorting method and requests an UI update.
     * @param sort the sorting mode.
     */
    fun setSorting(sort: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetSortingModeOrFlipOrder(anime, sort)
        }
    }

    /**
     * Sets whether previews are to be shown or not.
     * @param flag to show previews.
     */
    fun showEpisodePreviews(flag: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitShowEpisodePreviews(anime, flag)
        }
    }

    /**
     * Sets whether summaries are to be shown or not.
     * @param flag to show summaries.
     */
    fun showEpisodeSummaries(flag: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitShowEpisodeSummaries(anime, flag)
        }
    }

    fun setCurrentSettingsAsDefault(applyToExisting: Boolean) {
        val anime = successState?.anime ?: return
        screenModelScope.launchNonCancellable {
            libraryPreferences.setEpisodeSettingsDefault(anime)
            if (applyToExisting) {
                setAnimeDefaultEpisodeFlags.awaitAll()
            }
            snackbarHostState.showSnackbar(
                message = context.stringResource(AYMR.strings.episode_settings_updated),
            )
        }
    }

    /**
     * Sets the season download filter and requests an UI update.
     * @param state whether to display only downloaded seasons or all seasons.
     */
    fun setSeasonDownloadedFilter(state: TriState) {
        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_DOWNLOADED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_DOWNLOADED
        }

        setSeasonPresentation(flag, Anime.SEASON_DOWNLOADED_MASK)
    }

    /**
     * Sets the season seen filter and requests an UI update.
     * @param state whether to display only unseen seasons or all seasons.
     */
    fun setSeasonUnseenFilter(state: TriState) {
        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_UNSEEN
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_SEEN
        }

        setSeasonPresentation(flag, Anime.SEASON_UNSEEN_MASK)
    }

    /**
     * Sets the season started filter and requests an UI update.
     * @param state whether to display only started seasons or all seasons.
     */
    fun setSeasonStartedFilter(state: TriState) {
        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_STARTED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_STARTED
        }

        setSeasonPresentation(flag, Anime.SEASON_STARTED_MASK)
    }

    /**
     * Sets the season bookmarked filter and requests an UI update.
     * @param state whether to display only bookmarked seasons or all seasons.
     */
    fun setSeasonBookmarkedFilter(state: TriState) {
        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_BOOKMARKED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_BOOKMARKED
        }

        setSeasonPresentation(flag, Anime.SEASON_BOOKMARKED_MASK)
    }

    /**
     * Sets the season fillermarked filter and requests an UI update.
     * @param state whether to display only fillermarked seasons or all seasons.
     */
    fun setSeasonFillermarkedFilter(state: TriState) {
        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_FILLERMARKED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_FILLERMARKED
        }

        setSeasonPresentation(flag, Anime.SEASON_FILLERMARKED_MASK)
    }

    /**
     * Sets the season completed filter and requests an UI update.
     * @param state whether to display only completed seasons or all seasons.
     */
    fun setSeasonCompletedFilter(state: TriState) {
        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_COMPLETED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_COMPLETED
        }

        setSeasonPresentation(flag, Anime.SEASON_COMPLETED_MASK)
    }

    /**
     * Sets the season sorting method and requests an UI update.
     * @param sort the sorting mode.
     */
    fun setSeasonSorting(sort: Long) {
        val anime = successState?.anime ?: return

        if (anime.seasonSorting == sort) {
            val direction = if (anime.seasonSortDescending()) Anime.SEASON_SORT_ASC else Anime.SEASON_SORT_DESC
            setSeasonPresentation(direction, Anime.SEASON_SORT_DIR_MASK)
        } else {
            setSeasonPresentation(sort or Anime.SEASON_SORT_ASC, Anime.SEASON_SORT_MASK or Anime.SEASON_SORT_DIR_MASK)
        }
    }

    /**
     * Sets the season grid display method and requests an UI update.
     * @param mode the display mode.
     */
    fun setSeasonDisplayGridMode(mode: SeasonDisplayMode) {
        setSeasonPresentation(
            SeasonDisplayMode.toLong(mode) shl Anime.SEASON_GRID_DISPLAY_MODE_BIT_OFFSET,
            Anime.SEASON_GRID_DISPLAY_MODE_MASK,
        )
    }

    /**
     * Sets the season grid size and requests an UI update.
     * @param size the size.
     */
    fun setSeasonDisplayGridSize(size: Int) {
        setSeasonPresentation(
            size.toLong() shl Anime.SEASON_GRID_DISPLAY_SIZE_BIT_OFFSET,
            Anime.SEASON_GRID_DISPLAY_SIZE_MASK,
        )
    }

    /**
     * Sets the season download overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonDownloadOverlay(visible: Boolean) {
        setSeasonPresentation(
            if (visible) Anime.SEASON_OVERLAY_DOWNLOADED_MASK else 0L,
            Anime.SEASON_OVERLAY_DOWNLOADED_MASK,
        )
    }

    /**
     * Sets the season unseen overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonUnseenOverlay(visible: Boolean) {
        setSeasonPresentation(if (visible) Anime.SEASON_OVERLAY_UNSEEN_MASK else 0L, Anime.SEASON_OVERLAY_UNSEEN_MASK)
    }

    /**
     * Sets the season local overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonLocalOverlay(visible: Boolean) {
        setSeasonPresentation(if (visible) Anime.SEASON_OVERLAY_LOCAL_MASK else 0L, Anime.SEASON_OVERLAY_LOCAL_MASK)
    }

    /**
     * Sets the season lang overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonLangOverlay(visible: Boolean) {
        setSeasonPresentation(if (visible) Anime.SEASON_OVERLAY_LANG_MASK else 0L, Anime.SEASON_OVERLAY_LANG_MASK)
    }

    /**
     * Sets the season continue overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonContinueOverlay(visible: Boolean) {
        setSeasonPresentation(if (visible) Anime.SEASON_OVERLAY_CONT_MASK else 0L, Anime.SEASON_OVERLAY_CONT_MASK)
    }

    /**
     * Sets the active season display mode.
     * @param mode the mode to set.
     */
    fun setSeasonDisplayMode(mode: Long) {
        setSeasonPresentation(mode, Anime.SEASON_DISPLAY_MODE_MASK)
    }

    internal fun reviewSeasonDefaults(sheet: Dialog.SeasonSettingsSheet, shown: Anime, downloadedOnly: Boolean) {
        if (successState?.dialog !== sheet) return
        if (!permitsPublicSeasonDefaults(shown.source) || sheet.origin == null) {
            val message = AYMR.strings.season_defaults_review_again
            if (sheet.defaultsError != message) {
                replaceSeasonDefaultsDialog(sheet, Dialog.SeasonSettingsSheet(sheet.origin, message)) { true }
            }
            return
        }
        launchSeasonDefaults(sheet) { current ->
            val draft = seasonDefaults.begin(sheet.origin, shown, downloadedOnly, current)
            replaceSeasonDefaultsDialog(sheet, Dialog.SeasonDefaults(draft), current)
        }
    }

    internal fun saveSeasonDefaults(dialog: Dialog.SeasonDefaults) {
        launchSeasonDefaults(dialog) { current ->
            val result = seasonDefaults.save(dialog.draft, current)
            replaceSeasonDefaultsDialog(dialog, null, current)
            val message = when (result) {
                AndroidPreferenceStore.CommitResult.Saved -> AYMR.strings.season_settings_updated
                AndroidPreferenceStore.CommitResult.Changed -> AYMR.strings.season_defaults_review_again
                AndroidPreferenceStore.CommitResult.Unconfirmed -> AYMR.strings.season_defaults_save_unconfirmed
            }
            showSeasonDefaultsResult(message)
        }
    }

    internal fun previewSeasonDefaults(dialog: Dialog.SeasonDefaults) {
        launchSeasonDefaults(dialog) { current ->
            val preview = seasonDefaults.preview(dialog.draft, current)
            replaceSeasonDefaultsDialog(dialog, Dialog.SeasonDefaultsPreview(preview), current)
        }
    }

    internal fun applySeasonDefaults(dialog: Dialog.SeasonDefaultsPreview, selected: Set<Long>) {
        val confirmed = selected.toSet()
        launchSeasonDefaults(dialog) { current ->
            seasonDefaults.apply(dialog.preview, confirmed, current)
            replaceSeasonDefaultsDialog(dialog, null, current)
            showSeasonDefaultsResult(AYMR.strings.season_defaults_applied, confirmed.size)
        }
    }

    private fun launchSeasonDefaults(dialog: Dialog, action: suspend (() -> Boolean) -> Unit) {
        if (!seasonDefaultsActionOwner.claim(dialog) { successState?.dialog === dialog }) return
        screenModelScope.launchIO {
            fun current() =
                seasonViewCurrent() && successState?.dialog === dialog && seasonDefaultsActionOwner.owns(dialog)
            try {
                check(current())
                action(::current)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (successState?.dialog === dialog) {
                    updateSuccessState { if (it.dialog === dialog) it.copy(dialog = null) else it }
                    showSeasonDefaultsResult(AYMR.strings.season_defaults_review_again)
                }
            } finally {
                seasonDefaultsActionOwner.release(dialog)
            }
        }
    }

    private fun replaceSeasonDefaultsDialog(previous: Dialog, next: Dialog?, isCurrent: () -> Boolean) {
        updateSuccessState { if (it.dialog === previous && isCurrent()) it.copy(dialog = next) else it }
    }

    private fun permitsPublicSeasonDefaults(sourceId: Long) =
        seasonViewCurrent() &&
            getIncognitoState.permitsSeasonDefaults(sourceId)

    private suspend fun initializeSeasonDefaults(observed: ObservedAnime): Long? {
        val source = observed.anime.source
        if (!permitsPublicSeasonDefaults(source)) return null
        val ownership = getIncognitoState.sourceOwnershipGeneration
        val keys = libraryPreferences.seasonDefaultValues(0L, includeDownloadFilter = true).keys
        val basis = seasonPreferenceStore.compareKeys(keys)
        val values = basis.confirmedValues() ?: return null
        val presentation = libraryPreferences.seasonDefaultPresentation(values)
        return try {
            seasonPresentationWriter.initializeDefaults(observed, presentation) {
                permitsPublicSeasonDefaults(source) &&
                    getIncognitoState.sourceOwnershipGeneration == ownership &&
                    seasonPreferenceStore.isCompared(basis)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.WARN) { "Could not initialize local season presentation" }
            null
        }
    }

    private fun closeExpiredSeasonDefaults() {
        updateSuccessState {
            val origin = when (val dialog = it.dialog) {
                is Dialog.SeasonDefaults -> dialog.draft.origin
                is Dialog.SeasonDefaultsPreview -> dialog.preview.draft.origin
                else -> null
            }
            if (origin?.context?.isCurrent?.invoke() == false) it.copy(dialog = null) else it
        }
    }

    private fun showSeasonDefaultsResult(message: StringResource, vararg args: Any) {
        screenModelScope.launchIO {
            snackbarHostState.showSnackbar(context.stringResource(message, *args))
        }
    }

    private fun setSeasonPresentation(flag: Long, mask: Long) {
        val anime = successState?.anime ?: return
        val identity = anime.seasonIdentity()
        val privacy = ContentPrivacyBoundary.generation
        val provider = ContentSessions.providerGeneration
        val observed = latestSeasonDecision?.session
        fun current() = seasonViewCurrent() &&
            privacy == ContentPrivacyBoundary.generation &&
            provider == ContentSessions.providerGeneration &&
            !ContentPrivacyBoundary.isChanging &&
            observed?.isCurrent != false &&
            successState?.anime?.seasonIdentity() == identity &&
            seasonViewCurrent() &&
            privacy == ContentPrivacyBoundary.generation
        if (!current()) return
        screenModelScope.launchIO {
            try {
                check(ContentSessions.provider == null || observed != null) { "Season context is unavailable" }
                observed?.validateCurrent()
                check(current())
                seasonOrganizationWriter.presentation(identity, flag, mask, ::current)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                showSeasonOrganizationBlocked()
            }
        }
    }

    fun toggleSelection(
        item: EpisodeList.Item,
        selected: Boolean,
        userSelected: Boolean = false,
        fromLongPress: Boolean = false,
    ) {
        updateSuccessState { successState ->
            // Range/position math needs the visible (processed) list, but the flags are written
            // back onto the raw list so an active filter doesn't drop hidden episodes from state.
            successState.processedEpisodes.toMutableList().apply {
                val selectedIndex = successState.processedEpisodes.indexOfFirst { it.id == item.episode.id }
                if (selectedIndex < 0) return@apply

                val selectedItem = get(selectedIndex)
                if ((selectedItem.selected && selected) || (!selectedItem.selected && !selected)) return@apply

                val firstSelection = none { it.selected }
                set(selectedIndex, selectedItem.copy(selected = selected))
                selectedEpisodeIds.addOrRemove(item.id, selected)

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
                                selectedEpisodeIds.add(inbetweenItem.id)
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
                episodes = successState.episodes.map { it.copy(selected = it.id in selectedEpisodeIds) },
            )
        }
    }

    fun toggleAllSelection(selected: Boolean) {
        updateSuccessState { successState ->
            val newEpisodes = successState.episodes.map {
                selectedEpisodeIds.addOrRemove(it.id, selected)
                it.copy(selected = selected)
            }
            selectedPositions[0] = -1
            selectedPositions[1] = -1
            successState.copy(episodes = newEpisodes)
        }
    }

    fun invertSelection() {
        updateSuccessState { successState ->
            val newEpisodes = successState.episodes.map {
                selectedEpisodeIds.addOrRemove(it.id, !it.selected)
                it.copy(selected = !it.selected)
            }
            selectedPositions[0] = -1
            selectedPositions[1] = -1
            successState.copy(episodes = newEpisodes)
        }
    }

    // Episodes list - end

    // Track sheet - start

    private fun observeTrackers() {
        val anime = successState?.anime ?: return

        screenModelScope.launchIO {
            combine(
                getTracks.subscribe(anime.id).catch { logcat(LogPriority.ERROR, it) },
                trackerManager.loggedInTrackersFlow(),
            ) { animeTracks, loggedInTrackers ->
                // Show only if the service supports this manga's source
                val supportedTrackers = loggedInTrackers.filter {
                    (it as? EnhancedAnimeTracker)?.accept(source!!) ?: true
                }
                val supportedTrackerIds = supportedTrackers.map { it.id }.toHashSet()
                val supportedTrackerTracks = animeTracks.filter { it.trackerId in supportedTrackerIds }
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

        screenModelScope.launchIO {
            combine(
                getTracks.subscribe(anime.id).catch { logcat(LogPriority.ERROR, it) },
                trackerManager.loggedInTrackersFlow(),
            ) { animeTracks, loggedInTrackers ->
                loggedInTrackers
                    .map { service -> AnimeTrackItem(animeTracks.find { it.trackerId == service.id }, service) }
            }
                .distinctUntilChanged()
                .collectLatest { trackItems ->
                    updateAiringTime(anime, trackItems, manualFetch = false)
                }
        }
    }

    private suspend fun updateAiringTime(
        anime: Anime,
        trackItems: List<AnimeTrackItem>,
        manualFetch: Boolean,
    ) {
        val airingEpisodeData = airingMetadata.update(anime, trackItems, manualFetch) ?: return
        updateSuccessState { it.copy(nextAiringEpisode = airingEpisodeData) }
    }

    // Track sheet - end

    sealed interface Dialog {
        data class ChangeCategory(
            val anime: Anime,
            val initialSelection: ImmutableList<CheckboxState<Category>>,
            val decision: CategoryMembershipDecision,
        ) : Dialog
        data class DeleteEpisodes(val episodes: List<Episode>) : Dialog
        data class DuplicateAnime(
            val anime: Anime,
            val duplicate: Anime,
            val entry: eu.kanade.domain.sync.MigrationEntry? = null,
        ) : Dialog
        data class Migrate(
            val newAnime: Anime,
            val oldAnime: Anime,
            val entry: eu.kanade.domain.sync.MigrationEntry? = null,
        ) : Dialog
        data class SetAnimeFetchInterval(val anime: Anime) : Dialog
        data class ShowQualities(val episode: Episode, val anime: Anime, val source: AnimeSource) : Dialog
        data object ChangeAnimeSkipIntro : Dialog
        data object EpisodeSettingsSheet : Dialog
        class SeasonSettingsSheet internal constructor(
            internal val origin: SeasonDefaultsWorkflow.Origin?,
            internal val defaultsError: StringResource? = null,
        ) : Dialog
        class SeasonDefaults internal constructor(internal val draft: SeasonDefaultsWorkflow.Draft) : Dialog
        class SeasonDefaultsPreview internal constructor(internal val preview: SeasonDefaultsWorkflow.Preview) : Dialog
        data class SeasonOrganization(val decision: SeasonOrganizationDecision) : Dialog
        data class SeasonConflicts(val decision: SeasonConflictDecision) : Dialog
        data class TrackSheet(val entryToken: String) : Dialog
        data object FullImages : Dialog
    }

    fun dismissDialog() {
        seasonSettingsOpening.incrementAndGet()
        seasonConflictGuard.invalidate()
        val organization = successState?.dialog as? Dialog.SeasonOrganization
        organization?.decision?.session?.close()
        (successState?.dialog as? Dialog.SeasonConflicts)?.decision?.session?.close()
        updateSuccessState { it.copy(dialog = null) }
        if (organization != null) refreshSeasonObservation()
    }

    fun showSeasonConflicts() {
        val settings = successState?.dialog as? Dialog.SeasonSettingsSheet ?: return
        val generation = seasonConflictGuard.begin()
        screenModelScope.launchIO {
            openSeasonConflictsSession(expectedSettings = settings, resolvedCount = 0, generation = generation)
        }
    }

    fun showSeasonConflictsDirect() {
        val generation = seasonConflictGuard.begin()
        screenModelScope.launchIO {
            openSeasonConflictsSession(expectedSettings = null, resolvedCount = 0, generation = generation)
        }
    }

    private suspend fun openSeasonConflictsSession(
        expectedSettings: Dialog.SeasonSettingsSheet?,
        resolvedCount: Int,
        generation: SeasonConflictGuard.Token,
    ) {
        var session: aniyomi.domain.sync.causal.OrganizationSession? = null
        try {
            val parent = getAnimeAndEpisodesAndSeasons.awaitAnime(animeId)
            var rows = listOf(parent)
            val identity = parent.seasonIdentity()
            fun current() = seasonConflictGuard.current(generation) &&
                seasonViewCurrent() &&
                observedSeasonParent == identity
            check(current() && (expectedSettings == null || successState?.dialog === expectedSettings))
            val captured = OrganizationSessions.observeCollection(Stack.ANIME, false, ::current)
            session = captured
            check(observeSeasonScope(captured.scopeIdentity) && captured.hasScope)
            captured.observeSeasons(listOf(identity))
            val destinations = captured.relatedSeasonDestinations(identity)
            check(current())
            val related = destinations.map { destination ->
                val row = getAnimeAndEpisodesAndSeasons.awaitAnime(destination.localId)
                check(current())
                require(row.source == destination.key.sourceId && row.url == destination.key.url)
                row
            }
            rows = (listOf(parent) + related).distinctBy { it.id }
            check(current())
            captured.observeSeasons(rows.map { it.seasonIdentity() })
            val snapshot = requireNotNull(captured.snapshotState)
            val names = rows.associate { row ->
                val key = requireNotNull(captured.observedSeasonKey(row.seasonIdentity()))
                (snapshot.editionAliases[key.id] ?: key.id) to row.title
            }
            val rootKey = requireNotNull(captured.observedSeasonKey(identity))
            val root = snapshot.editionAliases[rootKey.id] ?: rootKey.id
            val cards = snapshot.organization.registers.mapNotNull { (field, register) ->
                if (field.kind !in setOf(Field.SEASON_PARENT, Field.SEASON_ORDER) ||
                    register.conflictId == null
                ) {
                    return@mapNotNull null
                }
                val subjectId = field.editionId ?: return@mapNotNull null
                val alternatives = register.candidates.map { it.value }
                val relatedField = subjectId in names ||
                    alternatives.any {
                        (it as? Value.SeasonParentValue)?.parentId == root
                    }
                if (!relatedField) return@mapNotNull null
                val targets = alternatives.flatMap {
                    when (it) {
                        is Value.SeasonParentValue -> listOfNotNull(it.parentId)
                        is Value.IdsValue -> it.ids
                        else -> listOf("")
                    }
                }
                val preview = if (subjectId in names && targets.all { it in names }) {
                    captured.previewSeasonConflict(field)
                } else {
                    null
                }
                SeasonConflictCard(
                    field,
                    names[subjectId] ?: context.stringResource(AYMR.strings.sync_content_item_unavailable),
                    alternatives,
                    preview,
                )
            }
            val relatedCycles = snapshot.organization.seasonCycles.filter { cycle -> cycle.any { it in names } }
            val cycleCards = relatedCycles.flatMap { members ->
                members.sorted().map { child ->
                    val value = requireNotNull(
                        snapshot.organization.registers[FieldRef(Field.SEASON_PARENT, child)]?.value
                            as? Value.SeasonParentValue,
                    )
                    val preview = if (members.all { it in names }) captured.previewSeasonCycle(child) else null
                    SeasonCycleCard(child, requireNotNull(value.parentId), preview)
                }
            }
            check(
                current() &&
                    captured.isCurrent &&
                    (expectedSettings == null || successState?.dialog === expectedSettings),
            )
            if (resolvedCount > 0 && cards.isEmpty() && cycleCards.isEmpty()) {
                dismissDialog()
                return
            }
            val decision = SeasonConflictDecision(
                captured,
                cards,
                names,
                relatedCycles.isNotEmpty(),
                cycleCards,
                resolvedCount,
            )
            updateSuccessState {
                if (current() && (expectedSettings == null || it.dialog === expectedSettings)) {
                    it.copy(dialog = Dialog.SeasonConflicts(decision))
                } else {
                    it
                }
            }
            if (successState?.dialog == Dialog.SeasonConflicts(decision)) session = null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (seasonConflictGuard.current(generation)) {
                if (resolvedCount > 0) dismissDialog()
                showSeasonOrganizationBlocked()
            }
        } finally {
            session?.close()
        }
    }

    @Synchronized
    fun confirmSeasonCycle(decision: SeasonConflictDecision, card: SeasonCycleCard) {
        if (successState?.dialog != Dialog.SeasonConflicts(decision) || seasonConflictInFlight) return
        val preview = card.preview ?: return
        if (card !in decision.cycles || !card.hasVisibleEdge(decision.names)) return
        seasonConflictInFlight = true
        screenModelScope.launchIO {
            try {
                check(decision.session.breakSeasonCycle(preview))
                val pending = decision.session.requiresConflictDecision
                if (successState?.dialog == Dialog.SeasonConflicts(decision)) {
                    refreshSeasonObservation()
                    if (pending) {
                        dismissDialog()
                        showSeasonOrganizationBlocked()
                    } else {
                        val generation = seasonConflictGuard.begin()
                        openSeasonConflictsSession(
                            expectedSettings = null,
                            resolvedCount = decision.resolvedCount + 1,
                            generation = generation,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (successState?.dialog == Dialog.SeasonConflicts(decision)) {
                    dismissDialog()
                    showSeasonOrganizationBlocked()
                }
            } finally {
                seasonConflictInFlight = false
            }
        }
    }

    @Synchronized
    fun confirmSeasonConflict(decision: SeasonConflictDecision, card: SeasonConflictCard, choice: Value) {
        if (successState?.dialog != Dialog.SeasonConflicts(decision)) return
        if (seasonConflictInFlight) return
        val preview = card.preview ?: return
        if (card !in decision.cards || choice !in card.candidates || !card.hasVisibleChoices(decision.names)) return
        seasonConflictInFlight = true
        screenModelScope.launchIO {
            try {
                val consumed = decision.session.resolveSeasonConflict(preview, choice)
                val pending = decision.session.requiresConflictDecision
                check(consumed)
                if (successState?.dialog == Dialog.SeasonConflicts(decision)) {
                    refreshSeasonObservation()
                    if (pending) {
                        dismissDialog()
                        showSeasonOrganizationBlocked()
                    } else {
                        val generation = seasonConflictGuard.begin()
                        openSeasonConflictsSession(
                            expectedSettings = null,
                            resolvedCount = decision.resolvedCount + 1,
                            generation = generation,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (successState?.dialog == Dialog.SeasonConflicts(decision)) {
                    dismissDialog()
                    showSeasonOrganizationBlocked()
                }
            } finally {
                seasonConflictInFlight = false
            }
        }
    }

    private fun refreshSeasonObservation() {
        latestSeasonDecision = null
        screenModelScope.launchIO {
            try {
                val parent = getAnimeAndEpisodesAndSeasons.awaitAnime(animeId)
                val children = getAnimeAndEpisodesAndSeasons.awaitSeasons(animeId)
                if (contentMutationsClosed || parent.seasonIdentity() != observedSeasonParent) return@launchIO
                observeSeasonIdentities(parent, children.map { it.anime })
                val decision = captureSeasonDecision(parent, children.map { it.anime })
                latestSeasonDecision = decision
                updateSuccessState {
                    it.copy(
                        anime = seasonOrganizationOverlay.apply(
                            if (isPrivateContent()) contentOverlay.apply(parent) else parent,
                        ),
                        seasons = seasonOrganizationOverlay.apply(parent, children).toAnimeSeasonItems(),
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
        }
    }

    fun showDeleteEpisodeDialog(episodes: List<Episode>) {
        updateSuccessState { it.copy(dialog = Dialog.DeleteEpisodes(episodes)) }
    }

    fun showSettingsDialog() {
        val state = successState ?: return
        if (state.anime.fetchType == FetchType.Episodes) {
            updateSuccessState { it.copy(dialog = Dialog.EpisodeSettingsSheet) }
            return
        }
        val opening = seasonSettingsOpening.incrementAndGet()
        val previous = state.dialog
        val shown = state.anime
        val lifetime = state.observedSeasonDefaultsGeneration
        fun current() = seasonSettingsOpening.get() == opening &&
            successState?.dialog === previous &&
            successState?.anime?.seasonIdentity() == shown.seasonIdentity() &&
            successState?.observedSeasonDefaultsGeneration == lifetime
        screenModelScope.launchIO {
            val origin = if (permitsPublicSeasonDefaults(shown.source)) {
                try {
                    seasonDefaults.observeOrigin(ObservedAnime(shown, lifetime)) {
                        permitsPublicSeasonDefaults(shown.source) &&
                            successState?.observedSeasonDefaultsGeneration == lifetime
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
            } else {
                null
            }
            updateSuccessState {
                if (current()) it.copy(dialog = Dialog.SeasonSettingsSheet(origin)) else it
            }
        }
    }

    private suspend fun captureSeasonDecision(
        parentAnime: Anime,
        publicChildren: List<Anime>,
        openingParent: ContentSession? = null,
    ): SeasonOrganizationDecision? {
        if (!seasonViewCurrent()) return null
        val privacyGeneration = ContentPrivacyBoundary.generation
        val providerGeneration = ContentSessions.providerGeneration
        val parent = parentAnime.seasonIdentity()
        if (!seasonViewCurrent() ||
            privacyGeneration != ContentPrivacyBoundary.generation ||
            providerGeneration != ContentSessions.providerGeneration
        ) {
            return null
        }
        return try {
            val session = OrganizationSessions.observeSeasonCollection(openingParent, false) {
                seasonViewCurrent() &&
                    privacyGeneration == ContentPrivacyBoundary.generation &&
                    providerGeneration == ContentSessions.providerGeneration &&
                    observedSeasonParent == parent &&
                    seasonViewCurrent() &&
                    privacyGeneration == ContentPrivacyBoundary.generation &&
                    providerGeneration == ContentSessions.providerGeneration
            }
            if (!observeSeasonScope(session.scopeIdentity)) {
                session.close()
                return null
            }
            session.observeSeasons(listOf(parent) + publicChildren.map { it.seasonIdentity() })
            check(session.matchesSeasonObservation(parentAnime, publicChildren))
            val children = publicChildren.filter { it.parentId == parent.editionId }
                .sortedBy { it.seasonSourceOrder }
            val rows = children.map { child ->
                SeasonOrganizationRow(
                    child.seasonIdentity(),
                    child.title,
                    parent,
                    if (session.hasScope && session.hasSeasonParent(child.seasonIdentity())) {
                        session.descriptiveNumber(child.seasonIdentity())
                    } else {
                        child.seasonNumber.takeIf { it != -1.0 }?.toString()
                    },
                )
            }
            check(session.isCurrent)
            SeasonOrganizationDecision(session, parent, parentAnime.title, rows, children)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
    }

    fun showSeasonOrganizationDialog() {
        val state = successState ?: return
        val decision = latestSeasonDecision
        if (decision == null ||
            !decision.session.isCurrent ||
            decision.parent != state.anime.seasonIdentity() ||
            decision.observation.map { it.seasonObservation() } !=
            state.seasons.map { it.seasonAnime.anime }.sortedBy { it.seasonSourceOrder }.map { it.seasonObservation() }
        ) {
            screenModelScope.launchIO { showSeasonOrganizationBlocked() }
            return
        }
        updateSuccessState { it.copy(dialog = Dialog.SeasonOrganization(decision)) }
    }

    fun confirmSeasonOrganization(decision: SeasonOrganizationDecision, rows: List<SeasonOrganizationRow>) {
        if (successState?.dialog != Dialog.SeasonOrganization(decision)) return
        screenModelScope.launchIO {
            try {
                val changes = decision.changes(rows)
                val changedOrder = decision.changedOrder(rows)
                decision.validateChangedOrder(changes, changedOrder)
                if (changes.isEmpty() && changedOrder == null) {
                    dismissDialog()
                    return@launchIO
                }
                val consumed = decision.session.seasons(changes, decision.parent, changedOrder)
                if (!consumed) {
                    check(decision.session.permitsLegacyWrites)
                    seasonOrganizationWriter.write(
                        changes.map {
                            AnimeSeasonOrganizationWriter.Relation(it.child, it.parent, it.descriptiveNumber)
                        },
                        decision.parent,
                        changedOrder.orEmpty(),
                        decision.observation.map {
                            AnimeSeasonOrganizationWriter.Observation(
                                it.seasonIdentity(),
                                it.parentId,
                                it.seasonNumber,
                                it.seasonSourceOrder,
                            )
                        },
                    ) { decision.session.permitsLegacyWrites }
                }
                val conflict = consumed && decision.session.requiresConflictDecision
                decision.session.close()
                latestSeasonDecision = null
                dismissDialog()
                if (conflict) {
                    snackbarHostState.showSnackbar(
                        context.stringResource(AYMR.strings.content_session_conflict_requires_resolution),
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                decision.session.close()
                latestSeasonDecision = null
                dismissDialog()
                if (e is ContentConflictException) {
                    snackbarHostState.showSnackbar(
                        context.stringResource(AYMR.strings.content_session_conflict_requires_resolution),
                    )
                } else {
                    showSeasonOrganizationBlocked()
                }
            }
        }
    }

    private suspend fun showSeasonOrganizationBlocked() {
        snackbarHostState.showSnackbar(context.stringResource(AYMR.strings.sync_season_organization_blocked))
    }

    fun showTrackDialog() {
        if (isPrivateContent() && !contentMutationsClosed) {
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

    fun showImagesDialog() {
        updateSuccessState { it.copy(dialog = Dialog.FullImages) }
    }

    fun showMigrateDialog(duplicate: Anime) {
        val dialog = successState?.dialog as? Dialog.DuplicateAnime ?: return
        if (dialog.duplicate !== duplicate) return
        val entry = dialog.entry?.takeIf { it.current() } ?: run {
            showStaleViewBlocked(context)
            return
        }
        screenModelScope.launchIO {
            try {
                if (!entry.validate() || !entry.current() || successState?.dialog !== dialog) return@launchIO
                updateSuccessState { it.copy(dialog = Dialog.Migrate(dialog.anime, duplicate, entry)) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                showStaleViewBlocked(context)
            }
        }
    }

    private suspend fun duplicateMigrationEntry(
        duplicate: Anime,
        membership: CategoryMembershipDecision,
    ): eu.kanade.domain.sync.MigrationEntry? {
        val destination = trackerEntry?.takeIf { it.isCurrent } ?: return null
        val source = SecondaryContentRows.observeAnimeDuplicate(duplicate)?.second ?: return null
        if (!membership.validate()) return null
        destination.validate()
        if (!SecondaryContentRows.current(Stack.ANIME, listOf(source)) || !destination.isCurrent) return null
        lateinit var entry: eu.kanade.domain.sync.MigrationEntry
        fun current(): Boolean {
            val dialog = successState?.dialog
            return destination.isCurrent &&
                membership.isCurrent &&
                (
                    dialog is Dialog.DuplicateAnime &&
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
                SecondaryContentRows.current(Stack.ANIME, listOf(source)) && current()
            }
        }.ownedBy {
            val shown = successState?.dialog
            destination.isCurrent &&
                (
                    shown is Dialog.DuplicateAnime &&
                        shown.entry === entry ||
                        shown is Dialog.Migrate &&
                        shown.entry === entry
                    )
        }
        return entry
    }

    fun showAnimeSkipIntroDialog() {
        updateSuccessState { it.copy(dialog = Dialog.ChangeAnimeSkipIntro) }
    }

    private fun showQualitiesDialog(episode: Episode) {
        updateSuccessState { it.copy(dialog = Dialog.ShowQualities(episode, it.anime, it.source)) }
    }

    sealed interface State {
        @Immutable
        data object Loading : State

        @Immutable
        data class Success(
            val anime: Anime,
            val source: AnimeSource,
            val isFromSource: Boolean,
            val episodes: List<EpisodeList.Item>,
            val seasons: List<AnimeSeasonItem>,
            val observedSeasonDefaultsGeneration: Long? = null,
            val trackingCount: Int = 0,
            val hasLoggedInTrackers: Boolean = false,
            val isRefreshingData: Boolean = false,
            val dialog: Dialog? = null,
            val hasPromptedToAddBefore: Boolean = false,
            val trackItems: List<AnimeTrackItem> = emptyList(),
            val nextAiringEpisode: Pair<Int, Long> = Pair(
                anime.nextEpisodeToAir,
                anime.nextEpisodeAiringAt,
            ),
            val suggestions: SuggestionState = SuggestionState.Idle,
            val continueTargetAvailable: Boolean? = null,
            val hasSyncConflict: Boolean = false,
            val hasMembershipConflict: Boolean = false,
            val isTitleIncorporated: Boolean = false,
            val seasonConflictCount: Int = 0,
        ) : State {
            val contentSessions: Map<Long, ContentSession> by lazy {
                episodes.mapNotNull { row -> row.contentSession?.let { row.id to it } }.toMap()
            }

            val processedSeasons by lazy {
                seasons.applySeasonFilters(anime).toList()
            }

            val processedEpisodes by lazy {
                episodes.applyFilters(anime).toList()
            }

            val isAnySelected by lazy {
                episodes.fastAny { it.selected }
            }

            val episodeListItems by lazy {
                processedEpisodes.insertSeparators { before, after ->
                    val (lowerEpisode, higherEpisode) = if (anime.sortDescending()) {
                        after to before
                    } else {
                        before to after
                    }
                    if (higherEpisode == null) return@insertSeparators null

                    if (lowerEpisode == null) {
                        floor(higherEpisode.episode.episodeNumber)
                            .toInt()
                            .minus(1)
                            .coerceAtLeast(0)
                    } else {
                        calculateEpisodeGap(higherEpisode.episode, lowerEpisode.episode)
                    }
                        .takeIf { it > 0 }
                        ?.let { missingCount ->
                            EpisodeList.MissingCount(
                                id = "${lowerEpisode?.id}-${higherEpisode.id}",
                                count = missingCount,
                            )
                        }
                }
            }

            val trackingAvailable: Boolean
                get() = trackItems.isNotEmpty()

            val airingEpisodeNumber: Double
                get() = nextAiringEpisode.first.toDouble()

            val airingTime: Long
                get() = nextAiringEpisode.second.times(1000L).minus(
                    Calendar.getInstance().timeInMillis,
                )
            val showPreviews: Boolean
                get() = anime.showPreviews()

            val showSummaries: Boolean
                get() = anime.showSummaries()

            /**
             * Applies the view filters to the list of episodes obtained from the database.
             * @return an observable of the list of episodes filtered and sorted.
             */
            private fun List<EpisodeList.Item>.applyFilters(anime: Anime): Sequence<EpisodeList.Item> {
                val isLocalAnime = anime.isLocal()
                val unseenFilter = anime.unseenFilter
                val downloadedFilter = anime.downloadedFilter
                val bookmarkedFilter = anime.bookmarkedFilter
                val fillermarkedFilter = anime.fillermarkedFilter
                return asSequence()
                    .filter { (episode) -> applyFilter(unseenFilter) { !episode.seen } }
                    .filter { (episode) -> applyFilter(bookmarkedFilter) { episode.bookmark } }
                    .filter { (episode) -> applyFilter(fillermarkedFilter) { episode.fillermark } }
                    .filter { applyFilter(downloadedFilter) { it.isDownloaded || isLocalAnime } }
                    .sortedWith { (episode1), (episode2) ->
                        getEpisodeSort(anime).invoke(
                            episode1,
                            episode2,
                        )
                    }
            }

            private fun List<AnimeSeasonItem>.applySeasonFilters(anime: Anime): Sequence<AnimeSeasonItem> {
                val unseenFilter = anime.seasonUnseenFilter
                val downloadedFilter = anime.seasonDownloadedFilter
                val startedFilter = anime.seasonStartedFilter
                val completedFilter = anime.seasonCompletedFilter
                val bookmarkedFilter = anime.seasonBookmarkedFilter
                val fillermarkedFilter = anime.seasonFillermarkedFilter

                val comparator = getSeasonSortComparator(anime)
                    .let { if (anime.seasonSortDescending()) it.reversed() else it }
                    .thenComparator(seasonSortAlphabetically)

                return asSequence()
                    .filter { (season) -> applyFilter(unseenFilter) { !season.seen } }
                    .filter { (season) -> applyFilter(startedFilter) { season.hasStarted } }
                    .filter { (season) ->
                        applyFilter(completedFilter) { season.anime.status.toInt() == SAnime.COMPLETED }
                    }
                    .filter { (season) -> applyFilter(bookmarkedFilter) { season.hasBookmarks } }
                    .filter { (season) -> applyFilter(fillermarkedFilter) { season.hasFillermarks } }
                    .filter { applyFilter(downloadedFilter) { it.downloadCount > 0 || it.seasonAnime.anime.isLocal() } }
                    .sortedWith(compareBy(comparator) { it.seasonAnime })
                    .map {
                        val itemAnime = it.seasonAnime.anime
                        AnimeSeasonItem(
                            seasonAnime = it.seasonAnime,
                            downloadCount = if (anime.seasonDownloadedOverlay) it.downloadCount else -1L,
                            unseenCount = if (anime.seasonUnseenOverlay) it.unseenCount else -1L,
                            isLocal = anime.seasonLocalOverlay && it.isLocal,
                            sourceLanguage = if (anime.seasonLangOverlay) it.sourceLanguage else "",
                            showContinueOverlay =
                            anime.seasonContinueOverlay &&
                                it.unseenCount > 0 &&
                                itemAnime.fetchType == FetchType.Episodes,
                        )
                    }
            }
        }
    }
}

@Immutable
sealed class EpisodeList {
    @Immutable
    data class MissingCount(
        val id: String,
        val count: Int,
    ) : EpisodeList()

    @Immutable
    data class Item(
        val episode: Episode,
        val downloadState: AnimeDownload.State,
        val downloadProgress: Int,
        val selected: Boolean = false,
        val contentSession: ContentSession? = null,
    ) : EpisodeList() {
        val id = episode.id
        fun contentSessionMap(): Map<Long, ContentSession> = contentSession?.let { mapOf(id to it) }.orEmpty()
        val isDownloaded = downloadState == AnimeDownload.State.DOWNLOADED
    }
}

private const val SUGGESTIONS_ROW_LIMIT = 20
private const val CONTENT_READY_TIMEOUT_MS = 2_500L
private const val CONTENT_CAPTURE_MAX_ATTEMPTS = 3
private const val CONTENT_CAPTURE_RETRY_DELAY_MS = 50L
private const val DETAIL_SYNC_THROTTLE_MS = 3_000L
