package eu.kanade.tachiyomi.ui.library.anime

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.util.fastAny
import androidx.compose.ui.util.fastDistinctBy
import androidx.compose.ui.util.fastFilter
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.core.preference.PreferenceMutableState
import eu.kanade.core.preference.asState
import eu.kanade.core.util.fastFilterNot
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.SecondaryContentSnapshotExpiredException
import eu.kanade.presentation.components.SEARCH_DEBOUNCE_MILLIS
import eu.kanade.presentation.entries.DownloadAction
import eu.kanade.presentation.library.components.LibraryToolbarTitle
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.cache.AnimeBackgroundCache
import eu.kanade.tachiyomi.data.cache.AnimeCoverCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.anime.getNameForAnimeInfo
import eu.kanade.tachiyomi.ui.library.LibrarySelectionAnchor
import eu.kanade.tachiyomi.ui.library.WeakIdentityMap
import eu.kanade.tachiyomi.ui.library.libraryTracksFlow
import eu.kanade.tachiyomi.ui.library.retryLibrarySnapshots
import eu.kanade.tachiyomi.ui.library.selectLibraryRange
import eu.kanade.tachiyomi.ui.library.updateLibrarySelectionAnchors
import eu.kanade.tachiyomi.util.episode.getNextUnseen
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import mihon.domain.library.model.search.QueryNode
import mihon.feature.library.matches
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.util.lang.compareToWithCollator
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.category.anime.interactor.GetVisibleAnimeCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.interactor.GetLibraryAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.applyFilter
import tachiyomi.domain.history.anime.interactor.GetNextEpisodes
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.library.anime.model.AnimeLibrarySort
import tachiyomi.domain.library.anime.model.sort
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.track.anime.interactor.GetTracksPerAnime
import tachiyomi.domain.track.anime.model.AnimeTrack
import tachiyomi.source.local.entries.anime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Typealias for the library anime, using the category as keys, and list of anime as values.
 */
typealias AnimeLibraryMap = Map<Category, List<AnimeLibraryItem>>

class AnimeLibraryScreenModel(
    private val getLibraryAnime: GetLibraryAnime = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
    private val getCategories: GetVisibleAnimeCategories = Injekt.get(),
    private val getTracksPerAnime: GetTracksPerAnime = Injekt.get(),
    private val getNextEpisodes: GetNextEpisodes = Injekt.get(),
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId = Injekt.get(),
    private val setSeenStatus: SetSeenStatus = Injekt.get(),
    private val preferences: BasePreferences = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val coverCache: AnimeCoverCache = Injekt.get(),
    private val backgroundCache: AnimeBackgroundCache = Injekt.get(),
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val downloadManager: AnimeDownloadManager = Injekt.get(),
    private val downloadCache: AnimeDownloadCache = Injekt.get(),
    private val trackerManager: TrackerManager = Injekt.get(),
) : StateScreenModel<AnimeLibraryScreenModel.State>(State()) {

    private val contentContext = SecondaryContentContext(
        Stack.ANIME,
        screenModelScope,
        getIncognitoState::await,
        getIncognitoState::subscribe,
        deferContent = true,
    )
    private val renderedChildProofs = WeakIdentityMap<Anime, String>()
    private val renderedIdentities = WeakIdentityMap<Any, SecondaryContentIdentity>()
    private val renderedSelections = WeakIdentityMap<Anime, SecondaryContentContext.Selection>()
    private val renderedChildren = WeakIdentityMap<Anime, List<Episode>>()

    private fun selection(parents: List<Anime>, reportBlocked: Boolean = true) = contentContext.combineSelections(
        synchronized(renderedSelections) { parents.map { renderedSelections[it] } },
        reportBlocked = reportBlocked,
    )

    @Volatile
    private var latestCategoryLifetimes = emptyMap<Long, String>()
    private val observedMemberships = ConcurrentHashMap<Long, Set<Long>>()

    private fun identity(parent: Anime, child: Episode? = null): SecondaryContentIdentity =
        synchronized(renderedSelections) {
            renderedIdentities[child ?: parent] ?: SecondaryContentIdentity(
                parent.id,
                parent.source,
                parent.url,
                child?.id ?: -1,
                child?.url,
            )
        }

    suspend fun navigation(parent: Anime): eu.kanade.presentation.util.Screen? {
        val captured = selection(listOf(parent), reportBlocked = false) ?: return null
        try {
            if (!contentContext.validate(captured)) return null
            return eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen(parent.id)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            contentContext.reject(captured, reportBlocked = false)
            return null
        }
    }

    suspend fun progressLaunch(
        parent: Anime,
        child: Episode,
        onStale: () -> Unit = {},
    ): eu.kanade.domain.sync.PrivateProgressLaunches.Request? {
        val captured = selection(listOf(parent), reportBlocked = false) ?: run {
            onStale()
            return null
        }
        val expectedProof = synchronized(renderedSelections) { renderedChildProofs[parent] } ?: run {
            onStale()
            return null
        }
        try {
            if (!captured.isPrivate || !contentContext.validate(captured)) {
                onStale()
                return null
            }
            if (SecondaryContentRows.childSetProofs(Stack.ANIME, listOf(parent.id))[parent.id] != expectedProof) {
                contentContext.reject(captured, reportBlocked = false)
                onStale()
                return null
            }
            val playlist = SecondaryContentRows.titleChildren(Stack.ANIME, captured.identities.single())
            if (playlist.none { it.itemId == child.id && it.itemUrl == child.url }) {
                contentContext.reject(captured, reportBlocked = false)
                onStale()
                return null
            }
            if (SecondaryContentRows.childSetProofs(Stack.ANIME, listOf(parent.id))[parent.id] != expectedProof) {
                contentContext.reject(captured, reportBlocked = false)
                onStale()
                return null
            }
            if (!contentContext.observeFor(captured, playlist) || !contentContext.validate(captured)) {
                onStale()
                return null
            }
            val progress = contentContext.progress(captured, captured.identities.single()) ?: run {
                onStale()
                return null
            }
            val selected = eu.kanade.domain.sync.PrivateProgressSession.Item(child.id, parent.id, child.url)
            if (!progress.validateSelected(selected)) {
                onStale()
                return null
            }
            return eu.kanade.domain.sync.PrivateProgressLaunches.offer(progress, selected)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is eu.kanade.domain.sync.PrivateProgressLaunchPendingException) return null
            contentContext.reject(captured, reportBlocked = false)
            onStale()
            return null
        }
    }

    fun isPrivateNavigation(parent: Anime): Boolean? = selection(listOf(parent), reportBlocked = false)?.isPrivate

    private suspend fun verifyParents(
        parents: List<Anime>,
        expected: List<SecondaryContentIdentity>,
    ) {
        parents.forEach { parent ->
            val current = requireNotNull(getAnime.await(parent.id))
            require(current.fetchType == parent.fetchType) { "Secondary content kind changed" }
            require(
                SecondaryContentRows.identity(Stack.ANIME, current.id, current.source, current.url) ==
                    expected.first { it.editionId == parent.id && it.itemId == -1L },
            ) {
                "Secondary identity changed"
            }
        }
    }

    override fun onDispose() {
        contentContext.close()
        synchronized(renderedSelections) {
            renderedSelections.clear()
            renderedChildren.clear()
            renderedIdentities.clear()
            renderedChildProofs.clear()
        }
        super.onDispose()
    }

    var activeCategoryIndex: Int by libraryPreferences.lastUsedAnimeCategory().asState(
        screenModelScope,
    )

    init {
        screenModelScope.launchIO {
            combine(
                state.map { it.searchQuery }
                    .distinctUntilChanged()
                    .debounce(SEARCH_DEBOUNCE_MILLIS)
                    .map { it?.let(QueryNode::from) },
                getLibraryFlow(),
                libraryTracksFlow(
                    categories = getCategories.subscribe(),
                    trackingFilters = getTrackingFilterFlow(),
                    usesTrackerSort = { it.sort.type == AnimeLibrarySort.Type.TrackerMean },
                    subscribeTracks = getTracksPerAnime::subscribe,
                ),
                getTrackingFilterFlow(),
                downloadCache.changes,
            ) { searchQuery, library, tracks, trackingFilter, _ ->
                library
                    .applyFilters(tracks, trackingFilter)
                    .applySort(tracks, trackingFilter.keys)
                    .mapValues { (_, value) ->
                        if (searchQuery != null) {
                            value.filter { searchQuery.matches(it) }
                        } else {
                            value
                        }
                    }
            }
                .collectLatest { library ->
                    val visible = library.values.flatten().associateBy { it.libraryAnime.id }
                    synchronized(renderedSelections) {
                        fun visibleParent(parent: Anime): Boolean {
                            val origin = renderedSelections[parent] ?: return false
                            if (!contentContext.current(origin)) return false
                            val item = visible[parent.id] ?: return false
                            val current = item.contentSelection ?: return false
                            return item.libraryAnime.anime.fetchType == parent.fetchType &&
                                contentContext.current(current) &&
                                current.identities == origin.identities &&
                                renderedChildProofs[item.libraryAnime.anime] == renderedChildProofs[parent]
                        }
                        mutableState.update { state ->
                            val selection = state.selection.filter { visibleParent(it.anime) }.toPersistentList()
                            val selectedIds = selection.mapTo(mutableSetOf()) { it.id }
                            val dialog = when (val current = state.dialog) {
                                is Dialog.ChangeCategory -> current.takeIf {
                                    it.anime.all(::visibleParent) && it.categoryLifetimes == latestCategoryLifetimes
                                }
                                is Dialog.DeleteAnime -> current.takeIf { it.anime.all(::visibleParent) }
                                else -> current
                            }
                            state.copy(
                                isLoading = false,
                                library = library,
                                dialog = dialog,
                                selection = selection,
                                selectionAnchors = state.selectionAnchors.filter { anchor ->
                                    anchor.id in selectedIds
                                }.toPersistentList(),
                            )
                        }
                    }
                }
        }

        combine(
            libraryPreferences.categoryTabs().changes(),
            libraryPreferences.categoryNumberOfItems().changes(),
            libraryPreferences.showContinueViewingButton().changes(),
        ) { a, b, c -> arrayOf(a, b, c) }
            .onEach { (showCategoryTabs, showAnimeCount, showAnimeContinueButton) ->
                mutableState.update { state ->
                    state.copy(
                        showCategoryTabs = showCategoryTabs,
                        showAnimeCount = showAnimeCount,
                        showAnimeContinueButton = showAnimeContinueButton,
                    )
                }
            }
            .launchIn(screenModelScope)

        combine(
            getAnimelibItemPreferencesFlow(),
            getTrackingFilterFlow(),
        ) { prefs, trackFilter ->
            (
                listOf(
                    prefs.filterDownloaded,
                    prefs.filterUnseen,
                    prefs.filterStarted,
                    prefs.filterBookmarked,
                    prefs.filterCompleted,
                    prefs.filterIntervalCustom,
                ) + trackFilter.values
                ).any { it != TriState.DISABLED }
        }
            .distinctUntilChanged()
            .onEach {
                mutableState.update { state ->
                    state.copy(hasActiveFilters = it)
                }
            }
            .launchIn(screenModelScope)
    }

    private suspend fun AnimeLibraryMap.applyFilters(
        trackMap: Map<Long, List<AnimeTrack>>,
        trackingFilter: Map<Long, TriState>,
    ): AnimeLibraryMap {
        val prefs = getAnimelibItemPreferencesFlow().first()
        val downloadedOnly = prefs.globalFilterDownloaded
        val skipOutsideReleasePeriod = prefs.skipOutsideReleasePeriod
        val filterDownloaded = if (downloadedOnly) TriState.ENABLED_IS else prefs.filterDownloaded
        val filterUnseen = prefs.filterUnseen
        val filterStarted = prefs.filterStarted
        val filterBookmarked = prefs.filterBookmarked
        val filterCompleted = prefs.filterCompleted
        val filterIntervalCustom = prefs.filterIntervalCustom

        val isNotLoggedInAnyTrack = trackingFilter.isEmpty()

        val excludedTracks = trackingFilter.mapNotNull { if (it.value == TriState.ENABLED_NOT) it.key else null }
        val includedTracks = trackingFilter.mapNotNull { if (it.value == TriState.ENABLED_IS) it.key else null }
        val trackFiltersIsIgnored = includedTracks.isEmpty() && excludedTracks.isEmpty()

        val filterFnDownloaded: (AnimeLibraryItem) -> Boolean = {
            applyFilter(filterDownloaded) {
                it.libraryAnime.anime.isLocal() ||
                    it.downloadCount > 0 ||
                    downloadManager.getDownloadCount(it.libraryAnime.anime) > 0
            }
        }

        val filterFnUnseen: (AnimeLibraryItem) -> Boolean = {
            applyFilter(filterUnseen) { it.libraryAnime.unseenCount > 0 }
        }

        val filterFnStarted: (AnimeLibraryItem) -> Boolean = {
            applyFilter(filterStarted) { it.libraryAnime.hasStarted }
        }

        val filterFnBookmarked: (AnimeLibraryItem) -> Boolean = {
            applyFilter(filterBookmarked) { it.libraryAnime.hasBookmarks }
        }

        val filterFnCompleted: (AnimeLibraryItem) -> Boolean = {
            applyFilter(filterCompleted) { it.libraryAnime.anime.status.toInt() == SAnime.COMPLETED }
        }

        val filterFnIntervalCustom: (AnimeLibraryItem) -> Boolean = {
            if (skipOutsideReleasePeriod) {
                applyFilter(filterIntervalCustom) { it.libraryAnime.anime.fetchInterval < 0 }
            } else {
                true
            }
        }

        val filterFnTracking: (AnimeLibraryItem) -> Boolean = tracking@{ item ->
            if (isNotLoggedInAnyTrack || trackFiltersIsIgnored) return@tracking true

            val animeTracks = trackMap[item.libraryAnime.id].orEmpty()

            val isExcluded = excludedTracks.isNotEmpty() && animeTracks.fastAny { it.trackerId in excludedTracks }
            val isIncluded = includedTracks.isEmpty() || animeTracks.fastAny { it.trackerId in includedTracks }

            !isExcluded && isIncluded
        }

        val filterFn: (AnimeLibraryItem) -> Boolean = {
            filterFnDownloaded(it) &&
                filterFnUnseen(it) &&
                filterFnStarted(it) &&
                filterFnBookmarked(it) &&
                filterFnCompleted(it) &&
                filterFnIntervalCustom(it) &&
                filterFnTracking(it)
        }

        return mapValues { (_, value) -> value.fastFilter(filterFn) }
    }

    private fun AnimeLibraryMap.applySort(
        trackMap: Map<Long, List<AnimeTrack>>,
        loggedInTrackerIds: Set<Long>,
    ): AnimeLibraryMap {
        val sortAlphabetically: (AnimeLibraryItem, AnimeLibraryItem) -> Int = { i1, i2 ->
            i1.libraryAnime.anime.title.lowercase().compareToWithCollator(i2.libraryAnime.anime.title.lowercase())
        }

        val defaultTrackerScoreSortValue = -1.0
        val trackerScores by lazy {
            val trackerMap = trackerManager.getAll(loggedInTrackerIds).associateBy { e -> e.id }
            trackMap.mapValues { entry ->
                when {
                    entry.value.isEmpty() -> null
                    else ->
                        entry.value
                            .mapNotNull { trackerMap[it.trackerId]?.animeService?.get10PointScore(it) }
                            .average()
                }
            }
        }

        fun AnimeLibrarySort.comparator(): Comparator<AnimeLibraryItem> = Comparator { i1, i2 ->
            when (this.type) {
                AnimeLibrarySort.Type.Alphabetical -> {
                    sortAlphabetically(i1, i2)
                }
                AnimeLibrarySort.Type.LastSeen -> {
                    i1.libraryAnime.lastSeen.compareTo(i2.libraryAnime.lastSeen)
                }
                AnimeLibrarySort.Type.LastUpdate -> {
                    i1.libraryAnime.anime.lastUpdate.compareTo(i2.libraryAnime.anime.lastUpdate)
                }
                AnimeLibrarySort.Type.UnseenCount -> when {
                    // Ensure unseen content comes first
                    i1.libraryAnime.unseenCount == i2.libraryAnime.unseenCount -> 0
                    i1.libraryAnime.unseenCount == 0L -> if (this.isAscending) 1 else -1
                    i2.libraryAnime.unseenCount == 0L -> if (this.isAscending) -1 else 1
                    else -> i1.libraryAnime.unseenCount.compareTo(i2.libraryAnime.unseenCount)
                }
                AnimeLibrarySort.Type.TotalEpisodes -> {
                    i1.libraryAnime.totalCount.compareTo(i2.libraryAnime.totalCount)
                }
                AnimeLibrarySort.Type.LatestEpisode -> {
                    i1.libraryAnime.latestUpload.compareTo(i2.libraryAnime.latestUpload)
                }
                AnimeLibrarySort.Type.EpisodeFetchDate -> {
                    i1.libraryAnime.episodeFetchedAt.compareTo(i2.libraryAnime.episodeFetchedAt)
                }
                AnimeLibrarySort.Type.DateAdded -> {
                    i1.libraryAnime.anime.dateAdded.compareTo(i2.libraryAnime.anime.dateAdded)
                }
                AnimeLibrarySort.Type.TrackerMean -> {
                    val item1Score = trackerScores[i1.libraryAnime.id] ?: defaultTrackerScoreSortValue
                    val item2Score = trackerScores[i2.libraryAnime.id] ?: defaultTrackerScoreSortValue
                    item1Score.compareTo(item2Score)
                }
                AnimeLibrarySort.Type.AiringTime -> when {
                    i1.libraryAnime.unseenCount != i2.libraryAnime.unseenCount ->
                        i1.libraryAnime.unseenCount.compareTo(i2.libraryAnime.unseenCount)
                    i1.libraryAnime.anime.nextEpisodeAiringAt == i2.libraryAnime.anime.nextEpisodeAiringAt -> 0
                    i1.libraryAnime.anime.nextEpisodeAiringAt == 0L -> if (this.isAscending) 1 else -1
                    i2.libraryAnime.anime.nextEpisodeAiringAt == 0L -> if (this.isAscending) -1 else 1
                    else -> i1.libraryAnime.anime.nextEpisodeAiringAt.compareTo(
                        i2.libraryAnime.anime.nextEpisodeAiringAt,
                    )
                }
                AnimeLibrarySort.Type.Random -> {
                    error("Why Are We Still Here? Just To Suffer?")
                }
            }
        }

        return mapValues { (key, value) ->
            if (key.sort.type == AnimeLibrarySort.Type.Random) {
                return@mapValues value.shuffled(Random(libraryPreferences.randomAnimeSortSeed().get()))
            }

            val comparator = key.sort.comparator()
                .let { if (key.sort.isAscending) it else it.reversed() }
                .thenComparator(sortAlphabetically)

            value.sortedWith(comparator)
        }
    }

    private fun getAnimelibItemPreferencesFlow(): Flow<ItemPreferences> {
        return combine(
            libraryPreferences.downloadBadge().changes(),
            libraryPreferences.unreadBadge().changes(),
            libraryPreferences.localBadge().changes(),
            libraryPreferences.languageBadge().changes(),
            libraryPreferences.autoUpdateItemRestrictions().changes(),

            preferences.downloadedOnly().changes(),
            libraryPreferences.filterDownloadedAnime().changes(),
            libraryPreferences.filterUnseen().changes(),
            libraryPreferences.filterStartedAnime().changes(),
            libraryPreferences.filterBookmarkedAnime().changes(),
            libraryPreferences.filterCompletedAnime().changes(),
            libraryPreferences.filterIntervalCustom().changes(),
            transform = {
                ItemPreferences(
                    downloadBadge = it[0] as Boolean,
                    unseenBadge = it[1] as Boolean,
                    localBadge = it[2] as Boolean,
                    languageBadge = it[3] as Boolean,
                    skipOutsideReleasePeriod = LibraryPreferences.ENTRY_OUTSIDE_RELEASE_PERIOD in (it[4] as Set<*>),
                    globalFilterDownloaded = it[5] as Boolean,
                    filterDownloaded = it[6] as TriState,
                    filterUnseen = it[7] as TriState,
                    filterStarted = it[8] as TriState,
                    filterBookmarked = it[9] as TriState,
                    filterCompleted = it[10] as TriState,
                    filterIntervalCustom = it[11] as TriState,
                )
            },
        )
    }

    /**
     * Get the categories and all its anime from the database.
     */
    private fun getLibraryFlow(): Flow<AnimeLibraryMap> {
        val projectedLibrary = combine(
            getLibraryAnime.changes().onStart { sourceManager.isInitialized.first { it } },
            contentContext.updates,
        ) { _, _ -> Unit }.transformLatest {
            val observation = eu.kanade.domain.sync.LibraryContentObservation.capture(Stack.ANIME)
            val publicLibrary = getLibraryAnime.await()
            val publicIds = publicLibrary.mapTo(mutableSetOf()) { it.id }
            val privateFavorites = contentContext.privateFavoriteIdentities().filter { it.editionId !in publicIds }
            val favoriteOrigin = if (privateFavorites.isEmpty()) {
                null
            } else {
                contentContext.capture(privateFavorites, reportBlocked = false)
            }
            if (privateFavorites.isNotEmpty() && favoriteOrigin == null) return@transformLatest
            val recoveredFavorites = if (favoriteOrigin == null) {
                emptyList()
            } else {
                SecondaryContentRows.missingAnimeFavorites(privateFavorites)
            }
            val missingFavorite = privateFavorites.any { expected ->
                recoveredFavorites.none { it.id == expected.editionId }
            }
            if (missingFavorite && favoriteOrigin != null) {
                contentContext.reject(favoriteOrigin, reportBlocked = false)
                return@transformLatest
            }
            val currentLibrary = publicLibrary + recoveredFavorites
            val categoryLifetimes = SecondaryContentRows.categoryLifetimes(Stack.ANIME)
            latestCategoryLifetimes = categoryLifetimes
            contentContext.observeCategories(categoryLifetimes)
            val childProofs = SecondaryContentRows.childSetProofs(Stack.ANIME, currentLibrary.map { it.anime.id })
            val childrenByParent = mutableMapOf<Long, List<Episode>>()
            currentLibrary.forEach { base ->
                val parent = base.anime
                if (getIncognitoState.await(parent.source) &&
                    parent.fetchType == FetchType.Episodes &&
                    contentContext.hasPrivateItemChanges(parent.id)
                ) {
                    childrenByParent[parent.id] = getEpisodesByAnimeId.await(parent.id)
                }
            }
            val rows: List<Pair<Any, SecondaryContentIdentity>> = currentLibrary.flatMap { base ->
                val parent = base.anime
                listOf(parent to SecondaryContentIdentity(parent.id, parent.source, parent.url)) +
                    childrenByParent[parent.id].orEmpty().map { child ->
                        child to SecondaryContentIdentity(parent.id, parent.source, parent.url, child.id, child.url)
                    }
            }
            val identities = SecondaryContentRows.identities(Stack.ANIME, rows.map { it.second })
            synchronized(renderedSelections) {
                rows.zip(identities).forEach { (row, identity) -> renderedIdentities[row.first] = identity }
            }
            val observed = contentContext.observe(identities)
            if (!observed) return@transformLatest
            val animelibAnimeList = mutableListOf<LibraryAnime>()
            for (base in currentLibrary) {
                val parent = base.anime
                val loadedChildren = childrenByParent[parent.id]
                val token = contentContext.capture(listOf(identity(parent)), reportBlocked = false)
                    ?: return@transformLatest
                val titleEdit = contentContext.project(identity(parent))
                val privateEpisodes = token.isPrivate &&
                    parent.fetchType == FetchType.Episodes &&
                    loadedChildren != null
                val projectedChildren = if (privateEpisodes) {
                    loadedChildren.map { child ->
                        val edit = contentContext.project(identity(parent, child))
                        child.copy(
                            seen = edit?.completion ?: child.seen,
                            bookmark = edit?.bookmark ?: child.bookmark,
                            fillermark = edit?.filler ?: child.fillermark,
                            lastSecondSeen = if (edit?.completion == false) 0 else child.lastSecondSeen,
                        )
                    }
                } else {
                    emptyList()
                }
                val projectedParent = parent.copy(favorite = titleEdit?.favorite ?: parent.favorite)
                synchronized(renderedSelections) {
                    renderedChildProofs[parent] = childProofs.getValue(parent.id)
                    renderedChildProofs[projectedParent] = childProofs.getValue(parent.id)
                    renderedSelections[parent] = token
                    renderedSelections[projectedParent] = token
                    renderedIdentities[projectedParent] = identity(parent)
                    renderedChildren[parent] = loadedChildren.orEmpty()
                    renderedChildren[projectedParent] = loadedChildren.orEmpty()
                }
                if (!projectedParent.favorite) continue
                val categories = (titleEdit?.memberships?.toList() ?: base.categories)
                    .filter { it != 0L }.ifEmpty { listOf(0L) }
                observedMemberships[parent.id] = categories.filter { it != 0L }.toSet()
                animelibAnimeList.add(
                    base.copy(
                        anime = projectedParent,
                        categories = categories,
                        totalCount = if (privateEpisodes) loadedChildren.size.toLong() else base.totalCount,
                        seenCount = if (privateEpisodes) {
                            projectedChildren.count { it.seen }.toLong()
                        } else {
                            base.seenCount
                        },
                        fillermarkCount = if (privateEpisodes) {
                            projectedChildren.count { it.fillermark }.toLong()
                        } else {
                            base.fillermarkCount
                        },
                        bookmarkCount = if (privateEpisodes) {
                            projectedChildren.count { it.bookmark }.toLong()
                        } else {
                            base.bookmarkCount
                        },
                    ),
                )
            }
            if (SecondaryContentRows.childSetProofs(Stack.ANIME, currentLibrary.map { it.anime.id }) != childProofs) {
                throw SecondaryContentSnapshotExpiredException()
            }
            observation.requireCurrent(contentContext)
            emit(animelibAnimeList)
        }.retryLibrarySnapshots()
        val animelibAnimesFlow = combine(
            projectedLibrary,
            getAnimelibItemPreferencesFlow(),
            downloadCache.changes,
        ) { animelibAnimeList, prefs, _ ->
            val sources = animelibAnimeList
                .mapTo(mutableSetOf()) { it.anime.source }
                .associateWith { sourceManager.getOrStub(it) }
            val sourceNames = sources.mapValues { (_, source) -> source.getNameForAnimeInfo() }
            val downloadCounts = mutableMapOf<Long, Long>()
            animelibAnimeList
                .flatMap { animelibAnime ->
                    animelibAnime.categories.map { category ->
                        // Display mode based on user preference: take it from global library setting or category
                        AnimeLibraryItem(
                            animelibAnime,
                            category = category,
                            downloadCount = if (prefs.downloadBadge) {
                                downloadCounts.getOrPut(animelibAnime.id) {
                                    downloadManager.getDownloadCount(animelibAnime.anime).toLong()
                                }
                            } else {
                                0
                            },
                            unseenCount = if (prefs.unseenBadge) animelibAnime.unseenCount else 0,
                            isLocal = if (prefs.localBadge) animelibAnime.anime.isLocal() else false,
                            sourceLanguage = if (prefs.languageBadge) {
                                sources.getValue(animelibAnime.anime.source).lang
                            } else {
                                ""
                            },
                            sourceManager = sourceManager,
                            cachedSourceName = sourceNames.getValue(animelibAnime.anime.source),
                            cachedSourceLang = sources.getValue(animelibAnime.anime.source).lang,
                            contentSelection = synchronized(renderedSelections) {
                                renderedSelections[animelibAnime.anime]
                            },
                        )
                    }
                }
                .groupBy { it.category }
        }

        return combine(getCategories.subscribe(), animelibAnimesFlow) { categories, animelibAnime ->
            val displayCategories = if (animelibAnime.isNotEmpty() && !animelibAnime.containsKey(0)) {
                categories.fastFilterNot { it.isSystemCategory }
            } else {
                categories
            }

            displayCategories.associateWith { animelibAnime[it.id].orEmpty() }
        }
    }

    /**
     * Flow of tracking filter preferences
     *
     * @return map of track id with the filter value
     */
    private fun getTrackingFilterFlow(): Flow<Map<Long, TriState>> {
        return trackerManager.loggedInTrackersFlow().flatMapLatest { loggedInTrackers ->
            if (loggedInTrackers.isEmpty()) return@flatMapLatest flowOf(emptyMap())

            val prefFlows = loggedInTrackers.map { tracker ->
                libraryPreferences.filterTrackedAnime(tracker.id.toInt()).changes()
            }
            combine(prefFlows) {
                loggedInTrackers
                    .mapIndexed { index, tracker -> tracker.id to it[index] }
                    .toMap()
            }
        }
    }

    private suspend fun membershipIds(parent: Anime): Set<Long> =
        (
            contentContext.project(identity(parent))?.memberships
                ?: getCategories.await(parent.id).mapTo(mutableSetOf()) { it.id }
            )
            .filterTo(mutableSetOf()) { it != 0L }

    private suspend fun getCommonCategories(animes: List<Anime>): Set<Long> {
        if (animes.isEmpty()) return emptySet()
        return animes.map { membershipIds(it) }.reduce { left, right -> left.intersect(right) }
    }

    suspend fun getNextUnseenEpisode(anime: Anime): Episode? {
        return getEpisodesByAnimeId.await(anime.id).map { child ->
            val observed = synchronized(renderedSelections) {
                renderedChildren[anime].orEmpty().firstOrNull { it.id == child.id && it.url == child.url }
            }
            val edit = observed?.let { contentContext.project(identity(anime, it)) }
            val progress = observed?.let {
                contentContext.projectProgress(identity(anime, it), child.lastSecondSeen, child.seen)
            }
            child.copy(
                seen = progress?.completed ?: edit?.completion ?: child.seen,
                lastSecondSeen = progress?.position ?: child.lastSecondSeen,
                bookmark = edit?.bookmark ?: child.bookmark,
                fillermark = edit?.filler ?: child.fillermark,
            )
        }.getNextUnseen(anime, downloadManager)
    }

    private suspend fun getMixCategories(animes: List<Anime>): Set<Long> {
        if (animes.isEmpty()) return emptySet()
        val memberships = animes.map { membershipIds(it) }
        val common = memberships.reduce { left, right -> left.intersect(right) }
        return memberships.flatten().toSet() - common
    }

    fun runDownloadActionSelection(action: DownloadAction) {
        if (!contentContext.allow(state.value.selection.map { identity(it.anime) })) return
        val selection = state.value.selection
        val animes = selection.map { it.anime }.toList()
        when (action) {
            DownloadAction.NEXT_1_ITEM -> downloadUnseenEpisodes(animes, 1)
            DownloadAction.NEXT_5_ITEMS -> downloadUnseenEpisodes(animes, 5)
            DownloadAction.NEXT_10_ITEMS -> downloadUnseenEpisodes(animes, 10)
            DownloadAction.NEXT_25_ITEMS -> downloadUnseenEpisodes(animes, 25)
            DownloadAction.UNVIEWED_ITEMS -> downloadUnseenEpisodes(animes, null)
        }
        clearSelection()
    }

    /**
     * Queues the amount specified of unseen episodes from the list of animes given.
     *
     * @param animes the list of anime.
     * @param amount the amount to queue or null to queue all
     */
    private fun downloadUnseenEpisodes(animes: List<Anime>, amount: Int?) {
        if (!contentContext.allow(animes.map { identity(it) })) return
        val origin = selection(animes) ?: return
        val captured = animes.associateWith { identity(it) }
        val expectedProofs = synchronized(renderedSelections) {
            animes.associate { it.id to (renderedChildProofs[it] ?: return) }
        }
        screenModelScope.launchNonCancellable {
            if (!contentContext.current(origin) ||
                SecondaryContentRows.childSetProofs(Stack.ANIME, animes.map { it.id }) != expectedProofs
            ) {
                contentContext.reject(origin)
                return@launchNonCancellable
            }
            animes.forEach { anime ->
                if (!contentContext.current(origin) ||
                    SecondaryContentRows.childSetProofs(
                        Stack.ANIME,
                        listOf(anime.id),
                    )[anime.id] != expectedProofs[anime.id]
                ) {
                    contentContext.reject(origin)
                    return@launchNonCancellable
                }
                if (!contentContext.allow(listOf(captured.getValue(anime)))) return@launchNonCancellable
                val episodes = getNextEpisodes.await(anime.id)
                    .fastFilterNot { episode ->
                        downloadManager.getQueuedDownloadOrNull(episode.id) != null ||
                            downloadManager.isEpisodeDownloaded(
                                episode.name,
                                episode.scanlator,
                                anime.title,
                                anime.source,
                            )
                    }
                    .let { if (amount != null) it.take(amount) else it }

                if (!contentContext.current(origin) ||
                    SecondaryContentRows.childSetProofs(
                        Stack.ANIME,
                        listOf(anime.id),
                    )[anime.id] != expectedProofs[anime.id]
                ) {
                    contentContext.reject(origin)
                    return@launchNonCancellable
                }
                if (!contentContext.allow(listOf(captured.getValue(anime)))) return@launchNonCancellable
                val current = getAnime.await(anime.id) ?: return@launchNonCancellable
                if (SecondaryContentRows.identity(Stack.ANIME, current.id, current.source, current.url) !=
                    captured.getValue(anime)
                ) {
                    contentContext.reject()
                    return@launchNonCancellable
                }
                if (!contentContext.allow(listOf(captured.getValue(anime)))) return@launchNonCancellable
                downloadManager.downloadEpisodes(
                    anime,
                    episodes,
                    isCurrent = {
                        contentContext.current(origin) &&
                            contentContext.allow(listOf(captured.getValue(anime)))
                    },
                )
            }
        }
    }

    /**
     * Marks animes' episodes seen status.
     */
    fun markSeenSelection(seen: Boolean) {
        val parents = state.value.selection.map { it.anime }
        val captured = selection(parents) ?: return
        if (captured.isPrivate && parents.any { it.fetchType == FetchType.Seasons }) {
            contentContext.allow(captured.identities)
            return
        }
        val expectedProofs = synchronized(renderedSelections) {
            parents.associate { it.id to (renderedChildProofs[it] ?: return) }
        }
        screenModelScope.launchNonCancellable {
            contentContext.mutate(captured) {
                if (!contentContext.validate(captured)) return@mutate
                verifyParents(parents, captured.identities)
                if (SecondaryContentRows.childSetProofs(Stack.ANIME, parents.map { it.id }) != expectedProofs) {
                    contentContext.reject(captured)
                    return@mutate
                }
                if (captured.isPrivate) {
                    val rawChildren = parents.flatMap { parent ->
                        getEpisodesByAnimeId.await(parent.id).map { child ->
                            SecondaryContentIdentity(parent.id, parent.source, parent.url, child.id, child.url)
                        }
                    }
                    val childIdentities = if (rawChildren.isEmpty()) {
                        emptyList()
                    } else {
                        SecondaryContentRows.identities(Stack.ANIME, rawChildren)
                    }
                    if (SecondaryContentRows.childSetProofs(Stack.ANIME, parents.map { it.id }) != expectedProofs) {
                        contentContext.reject(captured)
                        return@mutate
                    }
                    if (!contentContext.observeFor(captured, childIdentities)) return@mutate
                    contentContext.mutatePrivate(
                        captured,
                        childIdentities.map { SecondaryContentMutation(it, completion = seen) },
                    )
                    return@mutate
                }
                val publicIdentities = mutableMapOf<Pair<Long, Long>, SecondaryContentIdentity>()
                val children = parents.flatMap { parent ->
                    val publicChildren = getEpisodesByAnimeId.await(parent.id)
                    SecondaryContentRows.identities(
                        Stack.ANIME,
                        publicChildren.map { child ->
                            SecondaryContentIdentity(parent.id, parent.source, parent.url, child.id, child.url)
                        },
                    ).forEach { observed ->
                        publicIdentities[parent.id to observed.itemId] = observed
                    }
                    publicChildren.filter {
                        if (seen) !it.seen else it.seen || it.lastSecondSeen > 0
                    }.map { parent to it }
                }
                val identities = children.map { (parent, child) -> publicIdentities.getValue(parent.id to child.id) }
                if (SecondaryContentRows.childSetProofs(Stack.ANIME, parents.map { it.id }) != expectedProofs) {
                    contentContext.reject(captured)
                    return@mutate
                }
                if (!contentContext.observeFor(captured, identities)) return@mutate
                val decision =
                    contentContext.prepare(captured, identities.map { SecondaryContentMutation(it, completion = seen) })
                        ?: return@mutate
                val result = setSeenStatus.await(
                    seen = seen,
                    episodes = children.map { it.second }.toTypedArray(),
                    decision = decision,
                )
                if (result is SetSeenStatus.Result.InternalError) throw result.error
            }
        }
        clearSelection()
    }

    /**
     * Remove the selected anime.
     *
     * @param animeList the list of anime to delete.
     * @param deleteFromLibrary whether to delete anime from library.
     * @param deleteEpisodes whether to delete downloaded episodes.
     */
    fun removeAnimes(animeList: List<Anime>, deleteFromLibrary: Boolean, deleteEpisodes: Boolean) {
        val parents = animeList.distinctBy { it.id }
        val captured = selection(parents) ?: return
        val capturedById = captured.identities.associateBy { it.editionId }
        fun capturedIdentity(parent: Anime) = capturedById.getValue(parent.id)
        if (captured.isPrivate && deleteEpisodes) {
            contentContext.allow(parents.map { capturedIdentity(it) })
            return
        }
        screenModelScope.launchNonCancellable {
            contentContext.mutate(captured) {
                if (!contentContext.validate(captured)) return@mutate
                verifyParents(parents, captured.identities)
                var effectParents = parents
                if (deleteFromLibrary) {
                    val decision = contentContext.prepare(
                        captured,
                        parents.map {
                            SecondaryContentMutation(capturedIdentity(it), favorite = false)
                        },
                    ) ?: return@mutate
                    if (!contentContext.commit(decision)) return@mutate
                    effectParents = parents.filter { decision.permitsEffects(capturedIdentity(it)) }
                    verifyParents(effectParents, captured.identities)
                    effectParents.forEach { parent ->
                        if (!contentContext.current(captured)) return@mutate
                        parent.removeCovers(coverCache)
                    }
                }
                if (deleteEpisodes) {
                    effectParents.forEach { parent ->
                        val source = sourceManager.get(parent.source) as? AnimeHttpSource
                        if (!contentContext.allow(listOf(capturedIdentity(parent)))) return@mutate
                        if (source != null) {
                            downloadManager.deleteAnime(
                                parent,
                                source,
                                isCurrent = {
                                    contentContext.current(captured) &&
                                        contentContext.allow(listOf(capturedIdentity(parent)))
                                },
                                validate = {
                                    contentContext.validate(captured) &&
                                        contentContext.allow(listOf(capturedIdentity(parent)))
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Bulk update categories of anime using old and new common categories.
     *
     * @param animeList the list of anime to move.
     * @param addCategories the categories to add for all animes.
     * @param removeCategories the categories to remove in all animes.
     */
    fun setAnimeCategories(
        animeList: List<Anime>,
        addCategories: List<Long>,
        removeCategories: List<Long>,
        categoryLifetimes: Map<Long, String>,
    ) {
        val parents = animeList.distinctBy { it.id }
        val captured = selection(parents) ?: return
        val memberships = parents.associate { parent ->
            parent.id to (observedMemberships[parent.id].orEmpty() - removeCategories.toSet() + addCategories)
                .filter { it != 0L }.toSet()
        }
        screenModelScope.launchNonCancellable {
            contentContext.mutate(captured) {
                if (!contentContext.validate(captured)) return@mutate
                if (SecondaryContentRows.categoryLifetimes(Stack.ANIME) != categoryLifetimes) {
                    contentContext.reject()
                    return@mutate
                }
                verifyParents(parents, captured.identities)
                val capturedById = captured.identities.associateBy { it.editionId }
                val decision = contentContext.prepare(
                    captured,
                    parents.map { parent ->
                        SecondaryContentMutation(
                            capturedById.getValue(parent.id),
                            memberships = memberships.getValue(parent.id),
                        )
                    },
                ) ?: return@mutate
                if (contentContext.commit(decision)) {
                    observedMemberships.putAll(memberships)
                }
            }
        }
    }

    fun getDisplayMode(): PreferenceMutableState<LibraryDisplayMode> {
        return libraryPreferences.displayMode().asState(screenModelScope)
    }

    fun getColumnsPreferenceForCurrentOrientation(isLandscape: Boolean): PreferenceMutableState<Int> {
        return (
            if (isLandscape) {
                libraryPreferences.animeLandscapeColumns()
            } else {
                libraryPreferences.animePortraitColumns()
            }
            ).asState(
            screenModelScope,
        )
    }

    suspend fun getRandomAnimelibItemForCurrentCategory(): AnimeLibraryItem? {
        if (state.value.categories.isEmpty()) return null

        return withIOContext {
            state.value
                .getAnimelibItemsByCategoryId(state.value.categories[activeCategoryIndex].id)
                ?.randomOrNull()
        }
    }

    fun showSettingsDialog() {
        mutableState.update { it.copy(dialog = Dialog.SettingsSheet) }
    }

    fun clearSelection() {
        mutableState.update { it.clearSelection() }
    }

    private fun isCurrentSelectionItem(item: AnimeLibraryItem): Boolean {
        val captured = item.contentSelection ?: return false
        if (!contentContext.current(captured)) return false
        val displayed = state.value.library.entries.firstOrNull { it.key.id == item.category }?.value
            ?.firstOrNull { it.libraryAnime.id == item.libraryAnime.id } ?: return false
        val current = displayed.contentSelection ?: return false
        return displayed.libraryAnime.anime.fetchType == item.libraryAnime.anime.fetchType &&
            contentContext.current(current) &&
            current.identities == captured.identities &&
            renderedChildProofs[displayed.libraryAnime.anime] == renderedChildProofs[item.libraryAnime.anime]
    }

    fun toggleSelection(item: AnimeLibraryItem) {
        synchronized(renderedSelections) {
            if (!isCurrentSelectionItem(item)) return
            mutableState.update { it.toggleSelection(item) }
        }
    }

    fun toggleRangeSelection(item: AnimeLibraryItem) {
        synchronized(renderedSelections) {
            if (!isCurrentSelectionItem(item)) return
            mutableState.update { it.toggleRangeSelection(item) }
        }
    }

    fun selectAll(index: Int) {
        mutableState.update { it.selectAll(index) }
    }

    fun invertSelection(index: Int) {
        mutableState.update { it.invertSelection(index) }
    }

    fun search(query: String?) {
        mutableState.update { it.copy(searchQuery = query) }
    }

    fun canEditCategories(parents: List<Anime>): Boolean {
        val captured = selection(parents) ?: return false
        return contentContext.current(captured)
    }

    fun openChangeCategoryDialog() {
        val animeList = state.value.selection.map { it.anime }
        val captured = selection(animeList) ?: return
        screenModelScope.launchIO {
            val categoryLifetimes = SecondaryContentRows.categoryLifetimes(Stack.ANIME)
            // Create a copy of selected anime

            // Hide the default category because it has a different behavior than the ones from db.
            val categories = state.value.categories.filter { it.id != 0L }

            // Get indexes of the common categories to preselect.
            val common = getCommonCategories(animeList)
            // Get indexes of the mix categories to preselect.
            val mix = getMixCategories(animeList)
            val preselected = categories
                .map {
                    when (it.id) {
                        in common -> CheckboxState.State.Checked(it)
                        in mix -> CheckboxState.TriState.Exclude(it)
                        else -> CheckboxState.State.None(it)
                    }
                }
                .toImmutableList()
            if (!contentContext.validate(captured)) return@launchIO
            mutableState.update { it.copy(dialog = Dialog.ChangeCategory(animeList, preselected, categoryLifetimes)) }
        }
    }

    fun openDeleteAnimeDialog() {
        val animeList = state.value.selection.map { it.anime }
        val captured = selection(animeList) ?: return
        mutableState.update {
            if (contentContext.current(captured)) it.copy(dialog = Dialog.DeleteAnime(animeList)) else it
        }
    }

    fun closeDialog() {
        mutableState.update { it.copy(dialog = null) }
    }

    sealed interface Dialog {
        data object SettingsSheet : Dialog
        data class ChangeCategory(
            val anime: List<Anime>,
            val initialSelection: ImmutableList<CheckboxState<Category>>,
            val categoryLifetimes: Map<Long, String>,
        ) : Dialog
        data class DeleteAnime(val anime: List<Anime>) : Dialog
    }

    @Immutable
    private data class ItemPreferences(
        val downloadBadge: Boolean,
        val unseenBadge: Boolean,
        val localBadge: Boolean,
        val languageBadge: Boolean,
        val skipOutsideReleasePeriod: Boolean,

        val globalFilterDownloaded: Boolean,
        val filterDownloaded: TriState,
        val filterUnseen: TriState,
        val filterStarted: TriState,
        val filterBookmarked: TriState,
        val filterCompleted: TriState,
        val filterIntervalCustom: TriState,
    )

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val library: AnimeLibraryMap = emptyMap(),
        val searchQuery: String? = null,
        val selection: PersistentList<LibraryAnime> = persistentListOf(),
        val selectionAnchors: PersistentList<LibrarySelectionAnchor> = persistentListOf(),
        val hasActiveFilters: Boolean = false,
        val showCategoryTabs: Boolean = false,
        val showAnimeCount: Boolean = false,
        val showAnimeContinueButton: Boolean = false,
        val dialog: Dialog? = null,
    ) {
        internal fun clearSelection() = copy(selection = persistentListOf(), selectionAnchors = persistentListOf())

        internal fun toggleSelection(item: AnimeLibraryItem): State {
            val entry = item.libraryAnime
            val newSelection = if (selection.any { it.id == entry.id }) {
                selection.filterNot { it.id == entry.id }
            } else {
                selection + entry
            }
            return withSelection(newSelection, item.category)
        }

        internal fun toggleRangeSelection(item: AnimeLibraryItem): State {
            val anchor = selectionAnchors.lastOrNull()
            val newSelection = selectLibraryRange(
                items = getAnimelibItemsByCategoryId(item.category)?.map { it.libraryAnime }.orEmpty(),
                selection = selection,
                target = item.libraryAnime,
                sameCategory = anchor?.category == item.category,
                anchorId = anchor?.id,
                id = { it.id },
            )
            return withSelection(newSelection, item.category, item.libraryAnime.id)
        }

        internal fun selectAll(index: Int): State {
            val category = categories.getOrNull(index)?.id ?: return this
            val selectedIds = selection.mapTo(mutableSetOf()) { it.id }
            val additions = getAnimelibItemsByCategoryId(category).orEmpty()
                .mapNotNull { it.libraryAnime.takeIf { entry -> selectedIds.add(entry.id) } }
            return withSelection(selection + additions, category)
        }

        internal fun invertSelection(index: Int): State {
            val category = categories.getOrNull(index)?.id ?: return this
            val items = getAnimelibItemsByCategoryId(category).orEmpty().map { it.libraryAnime }
            val itemIds = items.mapTo(mutableSetOf()) { it.id }
            val selectedIds = selection.mapTo(mutableSetOf()) { it.id }
            val newSelection = selection.filterNot { it.id in itemIds } + items.filterNot { it.id in selectedIds }
            return withSelection(newSelection, category)
        }

        private fun withSelection(entries: List<LibraryAnime>, category: Long, targetId: Long? = null) = copy(
            selection = entries.toPersistentList(),
            selectionAnchors = updateLibrarySelectionAnchors(
                selectionAnchors,
                entries.map { it.id },
                category,
                targetId,
            ).toPersistentList(),
        )

        private val libraryCount by lazy {
            library.values
                .flatten()
                .fastDistinctBy { it.libraryAnime.anime.id }
                .size
        }

        val isLibraryEmpty by lazy { libraryCount == 0 }

        val selectionMode = selection.isNotEmpty()

        val categories = library.keys.toList()

        fun getAnimelibItemsByCategoryId(categoryId: Long): List<AnimeLibraryItem>? {
            return library.firstNotNullOfOrNull { (k, v) -> v.takeIf { k.id == categoryId } }
        }

        fun getAnimelibItemsByPage(page: Int): List<AnimeLibraryItem> {
            return library.values.toTypedArray().getOrNull(page).orEmpty()
        }

        fun getAnimeCountForCategory(category: Category): Int? {
            return if (showAnimeCount || !searchQuery.isNullOrEmpty()) library[category]?.size else null
        }

        fun getToolbarTitle(
            defaultTitle: String,
            defaultCategoryTitle: String,
            page: Int,
        ): LibraryToolbarTitle {
            val category = categories.getOrNull(page) ?: return LibraryToolbarTitle(defaultTitle)
            val categoryName = category.let {
                if (it.isSystemCategory) defaultCategoryTitle else it.name
            }
            val title = if (showCategoryTabs) defaultTitle else categoryName
            val count = when {
                !showAnimeCount -> null
                !showCategoryTabs -> getAnimeCountForCategory(category)
                // Whole library count
                else -> libraryCount
            }

            return LibraryToolbarTitle(title, count)
        }
    }
}
