package eu.kanade.tachiyomi.ui.library.manga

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
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.SecondaryContentSnapshotExpiredException
import eu.kanade.presentation.components.SEARCH_DEBOUNCE_MILLIS
import eu.kanade.presentation.entries.DownloadAction
import eu.kanade.presentation.library.components.LibraryToolbarTitle
import eu.kanade.tachiyomi.data.cache.MangaCoverCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.manga.getNameForMangaInfo
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.library.LibrarySelectionAnchor
import eu.kanade.tachiyomi.ui.library.WeakIdentityMap
import eu.kanade.tachiyomi.ui.library.libraryTracksFlow
import eu.kanade.tachiyomi.ui.library.retryLibrarySnapshots
import eu.kanade.tachiyomi.ui.library.selectLibraryRange
import eu.kanade.tachiyomi.ui.library.updateLibrarySelectionAnchors
import eu.kanade.tachiyomi.util.chapter.getNextUnread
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
import tachiyomi.domain.category.manga.interactor.GetVisibleMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.applyFilter
import tachiyomi.domain.entries.manga.interactor.GetLibraryManga
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.history.manga.interactor.GetNextChapters
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.library.manga.LibraryManga
import tachiyomi.domain.library.manga.model.MangaLibrarySort
import tachiyomi.domain.library.manga.model.sort
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.track.manga.interactor.GetTracksPerManga
import tachiyomi.domain.track.manga.model.MangaTrack
import tachiyomi.source.local.entries.manga.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Typealias for the library manga, using the category as keys, and list of manga as values.
 */
typealias MangaLibraryMap = Map<Category, List<MangaLibraryItem>>

class MangaLibraryScreenModel(
    private val getLibraryManga: GetLibraryManga = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getIncognitoState: GetMangaIncognitoState = Injekt.get(),
    private val getCategories: GetVisibleMangaCategories = Injekt.get(),
    private val getTracksPerManga: GetTracksPerManga = Injekt.get(),
    private val getNextChapters: GetNextChapters = Injekt.get(),
    private val getChaptersByMangaId: GetChaptersByMangaId = Injekt.get(),
    private val setReadStatus: SetReadStatus = Injekt.get(),
    private val preferences: BasePreferences = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val coverCache: MangaCoverCache = Injekt.get(),
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val downloadManager: MangaDownloadManager = Injekt.get(),
    private val downloadCache: MangaDownloadCache = Injekt.get(),
    private val trackerManager: TrackerManager = Injekt.get(),
) : StateScreenModel<MangaLibraryScreenModel.State>(State()) {

    private val contentContext = SecondaryContentContext(
        Stack.MANGA,
        screenModelScope,
        getIncognitoState::await,
        getIncognitoState::subscribe,
        deferContent = true,
    )
    private val renderedChildProofs = WeakIdentityMap<Manga, String>()
    private val renderedIdentities = WeakIdentityMap<Any, SecondaryContentIdentity>()
    private val renderedSelections = WeakIdentityMap<Manga, SecondaryContentContext.Selection>()
    private val renderedChildren = WeakIdentityMap<Manga, List<Chapter>>()

    private fun selection(parents: List<Manga>, reportBlocked: Boolean = true) = contentContext.combineSelections(
        synchronized(renderedSelections) { parents.map { renderedSelections[it] } },
        reportBlocked = reportBlocked,
    )

    @Volatile
    private var latestCategoryLifetimes = emptyMap<Long, String>()
    private val observedMemberships = ConcurrentHashMap<Long, Set<Long>>()

    private fun identity(parent: Manga, child: Chapter? = null): SecondaryContentIdentity =
        synchronized(renderedSelections) {
            renderedIdentities[child ?: parent] ?: SecondaryContentIdentity(
                parent.id,
                parent.source,
                parent.url,
                child?.id ?: -1,
                child?.url,
            )
        }

    suspend fun navigation(parent: Manga): eu.kanade.presentation.util.Screen? {
        val captured = selection(listOf(parent), reportBlocked = false) ?: return null
        try {
            if (!contentContext.validate(captured)) return null
            return eu.kanade.tachiyomi.ui.entries.manga.MangaScreen(parent.id)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            contentContext.reject(captured, reportBlocked = false)
            return null
        }
    }

    suspend fun progressLaunch(
        parent: Manga,
        child: Chapter,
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
            if (SecondaryContentRows.childSetProofs(Stack.MANGA, listOf(parent.id))[parent.id] != expectedProof) {
                contentContext.reject(captured, reportBlocked = false)
                onStale()
                return null
            }
            val playlist = SecondaryContentRows.titleChildren(Stack.MANGA, captured.identities.single())
            if (playlist.none { it.itemId == child.id && it.itemUrl == child.url }) {
                contentContext.reject(captured, reportBlocked = false)
                onStale()
                return null
            }
            if (SecondaryContentRows.childSetProofs(Stack.MANGA, listOf(parent.id))[parent.id] != expectedProof) {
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

    fun isPrivateNavigation(parent: Manga): Boolean? = selection(listOf(parent), reportBlocked = false)?.isPrivate

    private suspend fun verifyParents(
        parents: List<Manga>,
        expected: List<SecondaryContentIdentity>,
    ) {
        parents.forEach { parent ->
            val current = requireNotNull(getManga.await(parent.id))
            require(
                SecondaryContentRows.identity(Stack.MANGA, current.id, current.source, current.url) ==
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

    var activeCategoryIndex: Int by libraryPreferences.lastUsedMangaCategory().asState(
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
                    usesTrackerSort = { it.sort.type == MangaLibrarySort.Type.TrackerMean },
                    subscribeTracks = getTracksPerManga::subscribe,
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
                    val visible = library.values.flatten().associateBy { it.libraryManga.id }
                    synchronized(renderedSelections) {
                        fun visibleParent(parent: Manga): Boolean {
                            val origin = renderedSelections[parent] ?: return false
                            if (!contentContext.current(origin)) return false
                            val item = visible[parent.id] ?: return false
                            val current = item.contentSelection ?: return false
                            return contentContext.current(current) &&
                                current.identities == origin.identities &&
                                renderedChildProofs[item.libraryManga.manga] == renderedChildProofs[parent]
                        }
                        mutableState.update { state ->
                            val selection = state.selection.filter { visibleParent(it.manga) }.toPersistentList()
                            val selectedIds = selection.mapTo(mutableSetOf()) { it.id }
                            val dialog = when (val current = state.dialog) {
                                is Dialog.ChangeCategory -> current.takeIf {
                                    it.manga.all(::visibleParent) && it.categoryLifetimes == latestCategoryLifetimes
                                }
                                is Dialog.DeleteManga -> current.takeIf { it.manga.all(::visibleParent) }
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
            .onEach { (showCategoryTabs, showMangaCount, showMangaContinueButton) ->
                mutableState.update { state ->
                    state.copy(
                        showCategoryTabs = showCategoryTabs,
                        showMangaCount = showMangaCount,
                        showMangaContinueButton = showMangaContinueButton,
                    )
                }
            }
            .launchIn(screenModelScope)

        combine(
            getLibraryItemPreferencesFlow(),
            getTrackingFilterFlow(),
        ) { prefs, trackFilter ->
            (
                listOf(
                    prefs.filterDownloaded,
                    prefs.filterUnread,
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

    private suspend fun MangaLibraryMap.applyFilters(
        trackMap: Map<Long, List<MangaTrack>>,
        trackingFilter: Map<Long, TriState>,
    ): MangaLibraryMap {
        val prefs = getLibraryItemPreferencesFlow().first()
        val downloadedOnly = prefs.globalFilterDownloaded
        val skipOutsideReleasePeriod = prefs.skipOutsideReleasePeriod
        val filterDownloaded = if (downloadedOnly) TriState.ENABLED_IS else prefs.filterDownloaded
        val filterUnread = prefs.filterUnread
        val filterStarted = prefs.filterStarted
        val filterBookmarked = prefs.filterBookmarked
        val filterCompleted = prefs.filterCompleted
        val filterIntervalCustom = prefs.filterIntervalCustom

        val isNotLoggedInAnyTrack = trackingFilter.isEmpty()

        val excludedTracks = trackingFilter.mapNotNull { if (it.value == TriState.ENABLED_NOT) it.key else null }
        val includedTracks = trackingFilter.mapNotNull { if (it.value == TriState.ENABLED_IS) it.key else null }
        val trackFiltersIsIgnored = includedTracks.isEmpty() && excludedTracks.isEmpty()

        val filterFnDownloaded: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterDownloaded) {
                it.libraryManga.manga.isLocal() ||
                    it.downloadCount > 0 ||
                    downloadManager.getDownloadCount(it.libraryManga.manga) > 0
            }
        }

        val filterFnUnread: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterUnread) { it.libraryManga.unreadCount > 0 }
        }

        val filterFnStarted: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterStarted) { it.libraryManga.hasStarted }
        }

        val filterFnBookmarked: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterBookmarked) { it.libraryManga.hasBookmarks }
        }

        val filterFnCompleted: (MangaLibraryItem) -> Boolean = {
            applyFilter(filterCompleted) { it.libraryManga.manga.status.toInt() == SManga.COMPLETED }
        }

        val filterFnIntervalCustom: (MangaLibraryItem) -> Boolean = {
            if (skipOutsideReleasePeriod) {
                applyFilter(filterIntervalCustom) { it.libraryManga.manga.fetchInterval < 0 }
            } else {
                true
            }
        }

        val filterFnTracking: (MangaLibraryItem) -> Boolean = tracking@{ item ->
            if (isNotLoggedInAnyTrack || trackFiltersIsIgnored) return@tracking true

            val mangaTracks = trackMap[item.libraryManga.id].orEmpty()

            val isExcluded = excludedTracks.isNotEmpty() && mangaTracks.fastAny { it.trackerId in excludedTracks }
            val isIncluded = includedTracks.isEmpty() || mangaTracks.fastAny { it.trackerId in includedTracks }

            !isExcluded && isIncluded
        }

        val filterFn: (MangaLibraryItem) -> Boolean = {
            filterFnDownloaded(it) &&
                filterFnUnread(it) &&
                filterFnStarted(it) &&
                filterFnBookmarked(it) &&
                filterFnCompleted(it) &&
                filterFnIntervalCustom(it) &&
                filterFnTracking(it)
        }

        return mapValues { (_, value) -> value.fastFilter(filterFn) }
    }

    private fun MangaLibraryMap.applySort(
        trackMap: Map<Long, List<MangaTrack>>,
        loggedInTrackerIds: Set<Long>,
    ): MangaLibraryMap {
        val sortAlphabetically: (MangaLibraryItem, MangaLibraryItem) -> Int = { i1, i2 ->
            i1.libraryManga.manga.title.lowercase().compareToWithCollator(i2.libraryManga.manga.title.lowercase())
        }

        val defaultTrackerScoreSortValue = -1.0
        val trackerScores by lazy {
            val trackerMap = trackerManager.getAll(loggedInTrackerIds).associateBy { e -> e.id }
            trackMap.mapValues { entry ->
                when {
                    entry.value.isEmpty() -> null
                    else ->
                        entry.value
                            .mapNotNull { trackerMap[it.trackerId]?.mangaService?.get10PointScore(it) }
                            .average()
                }
            }
        }

        fun MangaLibrarySort.comparator(): Comparator<MangaLibraryItem> = Comparator { i1, i2 ->
            when (this.type) {
                MangaLibrarySort.Type.Alphabetical -> {
                    sortAlphabetically(i1, i2)
                }
                MangaLibrarySort.Type.LastRead -> {
                    i1.libraryManga.lastRead.compareTo(i2.libraryManga.lastRead)
                }
                MangaLibrarySort.Type.LastUpdate -> {
                    i1.libraryManga.manga.lastUpdate.compareTo(i2.libraryManga.manga.lastUpdate)
                }
                MangaLibrarySort.Type.UnreadCount -> when {
                    // Ensure unread content comes first
                    i1.libraryManga.unreadCount == i2.libraryManga.unreadCount -> 0
                    i1.libraryManga.unreadCount == 0L -> if (this.isAscending) 1 else -1
                    i2.libraryManga.unreadCount == 0L -> if (this.isAscending) -1 else 1
                    else -> i1.libraryManga.unreadCount.compareTo(i2.libraryManga.unreadCount)
                }
                MangaLibrarySort.Type.TotalChapters -> {
                    i1.libraryManga.totalChapters.compareTo(i2.libraryManga.totalChapters)
                }
                MangaLibrarySort.Type.LatestChapter -> {
                    i1.libraryManga.latestUpload.compareTo(i2.libraryManga.latestUpload)
                }
                MangaLibrarySort.Type.ChapterFetchDate -> {
                    i1.libraryManga.chapterFetchedAt.compareTo(i2.libraryManga.chapterFetchedAt)
                }
                MangaLibrarySort.Type.DateAdded -> {
                    i1.libraryManga.manga.dateAdded.compareTo(i2.libraryManga.manga.dateAdded)
                }
                MangaLibrarySort.Type.TrackerMean -> {
                    val item1Score = trackerScores[i1.libraryManga.id] ?: defaultTrackerScoreSortValue
                    val item2Score = trackerScores[i2.libraryManga.id] ?: defaultTrackerScoreSortValue
                    item1Score.compareTo(item2Score)
                }
                MangaLibrarySort.Type.Random -> {
                    error("Why Are We Still Here? Just To Suffer?")
                }
            }
        }

        return mapValues { (key, value) ->
            if (key.sort.type == MangaLibrarySort.Type.Random) {
                return@mapValues value.shuffled(Random(libraryPreferences.randomMangaSortSeed().get()))
            }

            val comparator = key.sort.comparator()
                .let { if (key.sort.isAscending) it else it.reversed() }
                .thenComparator(sortAlphabetically)

            value.sortedWith(comparator)
        }
    }

    private fun getLibraryItemPreferencesFlow(): Flow<ItemPreferences> {
        return combine(
            libraryPreferences.downloadBadge().changes(),
            libraryPreferences.unreadBadge().changes(),
            libraryPreferences.localBadge().changes(),
            libraryPreferences.languageBadge().changes(),
            libraryPreferences.autoUpdateItemRestrictions().changes(),

            preferences.downloadedOnly().changes(),
            libraryPreferences.filterDownloadedManga().changes(),
            libraryPreferences.filterUnread().changes(),
            libraryPreferences.filterStartedManga().changes(),
            libraryPreferences.filterBookmarkedManga().changes(),
            libraryPreferences.filterCompletedManga().changes(),
            libraryPreferences.filterIntervalCustom().changes(),
        ) {
            ItemPreferences(
                downloadBadge = it[0] as Boolean,
                unreadBadge = it[1] as Boolean,
                localBadge = it[2] as Boolean,
                languageBadge = it[3] as Boolean,
                skipOutsideReleasePeriod = LibraryPreferences.ENTRY_OUTSIDE_RELEASE_PERIOD in (it[4] as Set<*>),
                globalFilterDownloaded = it[5] as Boolean,
                filterDownloaded = it[6] as TriState,
                filterUnread = it[7] as TriState,
                filterStarted = it[8] as TriState,
                filterBookmarked = it[9] as TriState,
                filterCompleted = it[10] as TriState,
                filterIntervalCustom = it[11] as TriState,
            )
        }
    }

    /**
     * Get the categories and all its manga from the database.
     */
    private fun getLibraryFlow(): Flow<MangaLibraryMap> {
        val projectedLibrary = combine(
            getLibraryManga.changes().onStart { sourceManager.isInitialized.first { it } },
            contentContext.updates,
        ) { _, _ -> Unit }.transformLatest {
            val observation = eu.kanade.domain.sync.LibraryContentObservation.capture(Stack.MANGA)
            val publicLibrary = getLibraryManga.await()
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
                SecondaryContentRows.missingMangaFavorites(privateFavorites)
            }
            val missingFavorite = privateFavorites.any { expected ->
                recoveredFavorites.none { it.id == expected.editionId }
            }
            if (missingFavorite && favoriteOrigin != null) {
                contentContext.reject(favoriteOrigin, reportBlocked = false)
                return@transformLatest
            }
            val currentLibrary = publicLibrary + recoveredFavorites
            val categoryLifetimes = SecondaryContentRows.categoryLifetimes(Stack.MANGA)
            latestCategoryLifetimes = categoryLifetimes
            contentContext.observeCategories(categoryLifetimes)
            val childProofs = SecondaryContentRows.childSetProofs(Stack.MANGA, currentLibrary.map { it.manga.id })
            val childrenByParent = mutableMapOf<Long, List<Chapter>>()
            currentLibrary.forEach { base ->
                val parent = base.manga
                if (getIncognitoState.await(parent.source) && contentContext.hasPrivateItemChanges(parent.id)) {
                    childrenByParent[parent.id] = getChaptersByMangaId.await(parent.id)
                }
            }
            val rows: List<Pair<Any, SecondaryContentIdentity>> = currentLibrary.flatMap { base ->
                val parent = base.manga
                listOf(parent to SecondaryContentIdentity(parent.id, parent.source, parent.url)) +
                    childrenByParent[parent.id].orEmpty().map { child ->
                        child to SecondaryContentIdentity(parent.id, parent.source, parent.url, child.id, child.url)
                    }
            }
            val identities = SecondaryContentRows.identities(Stack.MANGA, rows.map { it.second })
            synchronized(renderedSelections) {
                rows.zip(identities).forEach { (row, identity) -> renderedIdentities[row.first] = identity }
            }
            val observed = contentContext.observe(identities)
            if (!observed) return@transformLatest
            val libraryMangaList = mutableListOf<LibraryManga>()
            for (base in currentLibrary) {
                val parent = base.manga
                val loadedChildren = childrenByParent[parent.id]
                val token = contentContext.capture(listOf(identity(parent)), reportBlocked = false)
                    ?: return@transformLatest
                val titleEdit = contentContext.project(identity(parent))
                val projectPrivateChildren = token.isPrivate && loadedChildren != null
                val projectedChildren = if (projectPrivateChildren) {
                    val visibleChildIds = getChaptersByMangaId
                        .await(parent.id, applyScanlatorFilter = true)
                        .mapTo(mutableSetOf()) { it.id }
                    loadedChildren.filter { it.id in visibleChildIds }.map { child ->
                        val edit = contentContext.project(identity(parent, child))
                        child.copy(
                            read = edit?.completion ?: child.read,
                            bookmark = edit?.bookmark ?: child.bookmark,
                            lastPageRead = if (edit?.completion == false) 0 else child.lastPageRead,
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
                libraryMangaList.add(
                    base.copy(
                        manga = projectedParent,
                        categories = categories,
                        totalChapters = if (projectPrivateChildren) {
                            projectedChildren.size.toLong()
                        } else {
                            base.totalChapters
                        },
                        readCount = if (projectPrivateChildren) {
                            projectedChildren.count { it.read }.toLong()
                        } else {
                            base.readCount
                        },
                        bookmarkCount = if (projectPrivateChildren) {
                            projectedChildren.count { it.bookmark }.toLong()
                        } else {
                            base.bookmarkCount
                        },
                    ),
                )
            }
            if (SecondaryContentRows.childSetProofs(Stack.MANGA, currentLibrary.map { it.manga.id }) != childProofs) {
                throw SecondaryContentSnapshotExpiredException()
            }
            observation.requireCurrent(contentContext)
            emit(libraryMangaList)
        }.retryLibrarySnapshots()
        val libraryMangasFlow = combine(
            projectedLibrary,
            getLibraryItemPreferencesFlow(),
            downloadCache.changes,
        ) { libraryMangaList, prefs, _ ->
            val sources = libraryMangaList
                .mapTo(mutableSetOf()) { it.manga.source }
                .associateWith { sourceManager.getOrStub(it) }
            val sourceNames = sources.mapValues { (_, source) -> source.getNameForMangaInfo() }
            val downloadCounts = mutableMapOf<Long, Long>()
            libraryMangaList
                .flatMap { libraryManga ->
                    libraryManga.categories.map { category ->
                        // Display mode based on user preference: take it from global library setting or category
                        MangaLibraryItem(
                            libraryManga,
                            category = category,
                            downloadCount = if (prefs.downloadBadge) {
                                downloadCounts.getOrPut(libraryManga.id) {
                                    downloadManager.getDownloadCount(libraryManga.manga).toLong()
                                }
                            } else {
                                0
                            },
                            unreadCount = if (prefs.unreadBadge) libraryManga.unreadCount else 0,
                            isLocal = if (prefs.localBadge) libraryManga.manga.isLocal() else false,
                            sourceLanguage = if (prefs.languageBadge) {
                                sources.getValue(libraryManga.manga.source).lang
                            } else {
                                ""
                            },
                            sourceManager = sourceManager,
                            cachedSourceName = sourceNames.getValue(libraryManga.manga.source),
                            cachedSourceLang = sources.getValue(libraryManga.manga.source).lang,
                            contentSelection = synchronized(renderedSelections) {
                                renderedSelections[libraryManga.manga]
                            },
                        )
                    }
                }
                .groupBy { it.category }
        }

        return combine(getCategories.subscribe(), libraryMangasFlow) { categories, libraryManga ->
            val displayCategories = if (libraryManga.isNotEmpty() && !libraryManga.containsKey(0)) {
                categories.fastFilterNot { it.isSystemCategory }
            } else {
                categories
            }

            displayCategories.associateWith { libraryManga[it.id].orEmpty() }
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
                libraryPreferences.filterTrackedManga(tracker.id.toInt()).changes()
            }
            combine(prefFlows) {
                loggedInTrackers
                    .mapIndexed { index, tracker -> tracker.id to it[index] }
                    .toMap()
            }
        }
    }

    private suspend fun membershipIds(parent: Manga): Set<Long> =
        (
            contentContext.project(identity(parent))?.memberships
                ?: getCategories.await(parent.id).mapTo(mutableSetOf()) { it.id }
            )
            .filterTo(mutableSetOf()) { it != 0L }

    private suspend fun getCommonCategories(mangas: List<Manga>): Set<Long> {
        if (mangas.isEmpty()) return emptySet()
        return mangas.map { membershipIds(it) }.reduce { left, right -> left.intersect(right) }
    }

    suspend fun getNextUnreadChapter(manga: Manga): Chapter? {
        return getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true).map { child ->
            val observed = synchronized(renderedSelections) {
                renderedChildren[manga].orEmpty().firstOrNull { it.id == child.id && it.url == child.url }
            }
            val edit = observed?.let { contentContext.project(identity(manga, it)) }
            val progress = observed?.let {
                contentContext.projectProgress(identity(manga, it), child.lastPageRead, child.read)
            }
            child.copy(
                read = progress?.completed ?: edit?.completion ?: child.read,
                lastPageRead = progress?.position ?: child.lastPageRead,
                bookmark = edit?.bookmark ?: child.bookmark,
            )
        }.getNextUnread(manga, downloadManager)
    }

    private suspend fun getMixCategories(mangas: List<Manga>): Set<Long> {
        if (mangas.isEmpty()) return emptySet()
        val memberships = mangas.map { membershipIds(it) }
        val common = memberships.reduce { left, right -> left.intersect(right) }
        return memberships.flatten().toSet() - common
    }

    fun runDownloadActionSelection(action: DownloadAction) {
        if (!contentContext.allow(state.value.selection.map { identity(it.manga) })) return
        val selection = state.value.selection
        val mangas = selection.map { it.manga }.toList()
        when (action) {
            DownloadAction.NEXT_1_ITEM -> downloadUnreadChapters(mangas, 1)
            DownloadAction.NEXT_5_ITEMS -> downloadUnreadChapters(mangas, 5)
            DownloadAction.NEXT_10_ITEMS -> downloadUnreadChapters(mangas, 10)
            DownloadAction.NEXT_25_ITEMS -> downloadUnreadChapters(mangas, 25)
            DownloadAction.UNVIEWED_ITEMS -> downloadUnreadChapters(mangas, null)
        }
        clearSelection()
    }

    /**
     * Queues the amount specified of unread chapters from the list of mangas given.
     *
     * @param mangas the list of manga.
     * @param amount the amount to queue or null to queue all
     */
    private fun downloadUnreadChapters(mangas: List<Manga>, amount: Int?) {
        if (!contentContext.allow(mangas.map { identity(it) })) return
        val origin = selection(mangas) ?: return
        val captured = mangas.associateWith { identity(it) }
        val expectedProofs = synchronized(renderedSelections) {
            mangas.associate { it.id to (renderedChildProofs[it] ?: return) }
        }
        screenModelScope.launchNonCancellable {
            if (!contentContext.current(origin) ||
                SecondaryContentRows.childSetProofs(Stack.MANGA, mangas.map { it.id }) != expectedProofs
            ) {
                contentContext.reject(origin)
                return@launchNonCancellable
            }
            mangas.forEach { manga ->
                if (!contentContext.current(origin) ||
                    SecondaryContentRows.childSetProofs(
                        Stack.MANGA,
                        listOf(manga.id),
                    )[manga.id] != expectedProofs[manga.id]
                ) {
                    contentContext.reject(origin)
                    return@launchNonCancellable
                }
                if (!contentContext.allow(listOf(captured.getValue(manga)))) return@launchNonCancellable
                val chapters = getNextChapters.await(manga.id)
                    .fastFilterNot { chapter ->
                        downloadManager.getQueuedDownloadOrNull(chapter.id) != null ||
                            downloadManager.isChapterDownloaded(
                                chapter.name,
                                chapter.scanlator,
                                manga.title,
                                manga.source,
                            )
                    }
                    .let { if (amount != null) it.take(amount) else it }

                if (!contentContext.current(origin) ||
                    SecondaryContentRows.childSetProofs(
                        Stack.MANGA,
                        listOf(manga.id),
                    )[manga.id] != expectedProofs[manga.id]
                ) {
                    contentContext.reject(origin)
                    return@launchNonCancellable
                }
                if (!contentContext.allow(listOf(captured.getValue(manga)))) return@launchNonCancellable
                val current = getManga.await(manga.id) ?: return@launchNonCancellable
                if (SecondaryContentRows.identity(Stack.MANGA, current.id, current.source, current.url) !=
                    captured.getValue(manga)
                ) {
                    contentContext.reject()
                    return@launchNonCancellable
                }
                if (!contentContext.allow(listOf(captured.getValue(manga)))) return@launchNonCancellable
                downloadManager.downloadChapters(
                    manga,
                    chapters,
                    isCurrent = {
                        contentContext.current(origin) &&
                            contentContext.allow(listOf(captured.getValue(manga)))
                    },
                )
            }
        }
    }

    /**
     * Marks mangas' chapters read status.
     */
    fun markReadSelection(read: Boolean) {
        val parents = state.value.selection.map { it.manga }
        val captured = selection(parents) ?: return
        val expectedProofs = synchronized(renderedSelections) {
            parents.associate { it.id to (renderedChildProofs[it] ?: return) }
        }
        screenModelScope.launchNonCancellable {
            contentContext.mutate(captured) {
                if (!contentContext.validate(captured)) return@mutate
                verifyParents(parents, captured.identities)
                if (SecondaryContentRows.childSetProofs(Stack.MANGA, parents.map { it.id }) != expectedProofs) {
                    contentContext.reject(captured)
                    return@mutate
                }
                if (captured.isPrivate) {
                    val rawChildren = parents.flatMap { parent ->
                        getChaptersByMangaId.await(parent.id).map { child ->
                            SecondaryContentIdentity(parent.id, parent.source, parent.url, child.id, child.url)
                        }
                    }
                    val childIdentities = if (rawChildren.isEmpty()) {
                        emptyList()
                    } else {
                        SecondaryContentRows.identities(Stack.MANGA, rawChildren)
                    }
                    if (SecondaryContentRows.childSetProofs(Stack.MANGA, parents.map { it.id }) != expectedProofs) {
                        contentContext.reject(captured)
                        return@mutate
                    }
                    if (!contentContext.observeFor(captured, childIdentities)) return@mutate
                    contentContext.mutatePrivate(
                        captured,
                        childIdentities.map { SecondaryContentMutation(it, completion = read) },
                    )
                    return@mutate
                }
                val publicIdentities = mutableMapOf<Pair<Long, Long>, SecondaryContentIdentity>()
                val children = parents.flatMap { parent ->
                    val publicChildren = getChaptersByMangaId.await(parent.id)
                    SecondaryContentRows.identities(
                        Stack.MANGA,
                        publicChildren.map { child ->
                            SecondaryContentIdentity(parent.id, parent.source, parent.url, child.id, child.url)
                        },
                    ).forEach { observed ->
                        publicIdentities[parent.id to observed.itemId] = observed
                    }
                    publicChildren.filter {
                        if (read) !it.read else it.read || it.lastPageRead > 0
                    }.map { parent to it }
                }
                val identities = children.map { (parent, child) -> publicIdentities.getValue(parent.id to child.id) }
                if (SecondaryContentRows.childSetProofs(Stack.MANGA, parents.map { it.id }) != expectedProofs) {
                    contentContext.reject(captured)
                    return@mutate
                }
                if (!contentContext.observeFor(captured, identities)) return@mutate
                val decision =
                    contentContext.prepare(captured, identities.map { SecondaryContentMutation(it, completion = read) })
                        ?: return@mutate
                val result = setReadStatus.await(
                    read = read,
                    chapters = children.map { it.second }.toTypedArray(),
                    decision = decision,
                )
                if (result is SetReadStatus.Result.InternalError) throw result.error
            }
        }
        clearSelection()
    }

    /**
     * Remove the selected manga.
     *
     * @param mangaList the list of manga to delete.
     * @param deleteFromLibrary whether to delete manga from library.
     * @param deleteChapters whether to delete downloaded chapters.
     */
    fun removeMangas(mangaList: List<Manga>, deleteFromLibrary: Boolean, deleteChapters: Boolean) {
        val parents = mangaList.distinctBy { it.id }
        val captured = selection(parents) ?: return
        val capturedById = captured.identities.associateBy { it.editionId }
        fun capturedIdentity(parent: Manga) = capturedById.getValue(parent.id)
        if (captured.isPrivate && deleteChapters) {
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
                if (deleteChapters) {
                    effectParents.forEach { parent ->
                        val source = sourceManager.get(parent.source) as? HttpSource
                        if (!contentContext.allow(listOf(capturedIdentity(parent)))) return@mutate
                        if (source != null) {
                            downloadManager.deleteManga(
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
     * Bulk update categories of manga using old and new common categories.
     *
     * @param mangaList the list of manga to move.
     * @param addCategories the categories to add for all mangas.
     * @param removeCategories the categories to remove in all mangas.
     */
    fun setMangaCategories(
        mangaList: List<Manga>,
        addCategories: List<Long>,
        removeCategories: List<Long>,
        categoryLifetimes: Map<Long, String>,
    ) {
        val parents = mangaList.distinctBy { it.id }
        val captured = selection(parents) ?: return
        val memberships = parents.associate { parent ->
            parent.id to (observedMemberships[parent.id].orEmpty() - removeCategories.toSet() + addCategories)
                .filter { it != 0L }.toSet()
        }
        screenModelScope.launchNonCancellable {
            contentContext.mutate(captured) {
                if (!contentContext.validate(captured)) return@mutate
                if (SecondaryContentRows.categoryLifetimes(Stack.MANGA) != categoryLifetimes) {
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
                libraryPreferences.mangaLandscapeColumns()
            } else {
                libraryPreferences.mangaPortraitColumns()
            }
            ).asState(
            screenModelScope,
        )
    }

    suspend fun getRandomLibraryItemForCurrentCategory(): MangaLibraryItem? {
        if (state.value.categories.isEmpty()) return null

        return withIOContext {
            state.value
                .getLibraryItemsByCategoryId(state.value.categories[activeCategoryIndex].id)
                ?.randomOrNull()
        }
    }

    fun showSettingsDialog() {
        mutableState.update { it.copy(dialog = Dialog.SettingsSheet) }
    }

    fun clearSelection() {
        mutableState.update { it.clearSelection() }
    }

    private fun isCurrentSelectionItem(item: MangaLibraryItem): Boolean {
        val captured = item.contentSelection ?: return false
        if (!contentContext.current(captured)) return false
        val displayed = state.value.library.entries.firstOrNull { it.key.id == item.category }?.value
            ?.firstOrNull { it.libraryManga.id == item.libraryManga.id } ?: return false
        val current = displayed.contentSelection ?: return false
        return contentContext.current(current) &&
            current.identities == captured.identities &&
            renderedChildProofs[displayed.libraryManga.manga] == renderedChildProofs[item.libraryManga.manga]
    }

    fun toggleSelection(item: MangaLibraryItem) {
        synchronized(renderedSelections) {
            if (!isCurrentSelectionItem(item)) return
            mutableState.update { it.toggleSelection(item) }
        }
    }

    fun toggleRangeSelection(item: MangaLibraryItem) {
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

    fun canEditCategories(parents: List<Manga>): Boolean {
        val captured = selection(parents) ?: return false
        return contentContext.current(captured)
    }

    fun openChangeCategoryDialog() {
        val mangaList = state.value.selection.map { it.manga }
        val captured = selection(mangaList) ?: return
        screenModelScope.launchIO {
            val categoryLifetimes = SecondaryContentRows.categoryLifetimes(Stack.MANGA)
            // Create a copy of selected manga

            // Hide the default category because it has a different behavior than the ones from db.
            val categories = state.value.categories.filter { it.id != 0L }

            // Get indexes of the common categories to preselect.
            val common = getCommonCategories(mangaList)
            // Get indexes of the mix categories to preselect.
            val mix = getMixCategories(mangaList)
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
            mutableState.update { it.copy(dialog = Dialog.ChangeCategory(mangaList, preselected, categoryLifetimes)) }
        }
    }

    fun openDeleteMangaDialog() {
        val mangaList = state.value.selection.map { it.manga }
        if (selection(mangaList) == null) return
        mutableState.update { it.copy(dialog = Dialog.DeleteManga(mangaList)) }
    }

    fun closeDialog() {
        mutableState.update { it.copy(dialog = null) }
    }

    sealed interface Dialog {
        data object SettingsSheet : Dialog
        data class ChangeCategory(
            val manga: List<Manga>,
            val initialSelection: ImmutableList<CheckboxState<Category>>,
            val categoryLifetimes: Map<Long, String>,
        ) : Dialog
        data class DeleteManga(val manga: List<Manga>) : Dialog
    }

    @Immutable
    private data class ItemPreferences(
        val downloadBadge: Boolean,
        val unreadBadge: Boolean,
        val localBadge: Boolean,
        val languageBadge: Boolean,
        val skipOutsideReleasePeriod: Boolean,

        val globalFilterDownloaded: Boolean,
        val filterDownloaded: TriState,
        val filterUnread: TriState,
        val filterStarted: TriState,
        val filterBookmarked: TriState,
        val filterCompleted: TriState,
        val filterIntervalCustom: TriState,
    )

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val library: MangaLibraryMap = emptyMap(),
        val searchQuery: String? = null,
        val selection: PersistentList<LibraryManga> = persistentListOf(),
        val selectionAnchors: PersistentList<LibrarySelectionAnchor> = persistentListOf(),
        val hasActiveFilters: Boolean = false,
        val showCategoryTabs: Boolean = false,
        val showMangaCount: Boolean = false,
        val showMangaContinueButton: Boolean = false,
        val dialog: Dialog? = null,
    ) {
        internal fun clearSelection() = copy(selection = persistentListOf(), selectionAnchors = persistentListOf())

        internal fun toggleSelection(item: MangaLibraryItem): State {
            val entry = item.libraryManga
            val newSelection = if (selection.any { it.id == entry.id }) {
                selection.filterNot { it.id == entry.id }
            } else {
                selection + entry
            }
            return withSelection(newSelection, item.category)
        }

        internal fun toggleRangeSelection(item: MangaLibraryItem): State {
            val anchor = selectionAnchors.lastOrNull()
            val newSelection = selectLibraryRange(
                items = getLibraryItemsByCategoryId(item.category)?.map { it.libraryManga }.orEmpty(),
                selection = selection,
                target = item.libraryManga,
                sameCategory = anchor?.category == item.category,
                anchorId = anchor?.id,
                id = { it.id },
            )
            return withSelection(newSelection, item.category, item.libraryManga.id)
        }

        internal fun selectAll(index: Int): State {
            val category = categories.getOrNull(index)?.id ?: return this
            val selectedIds = selection.mapTo(mutableSetOf()) { it.id }
            val additions = getLibraryItemsByCategoryId(category).orEmpty()
                .mapNotNull { it.libraryManga.takeIf { entry -> selectedIds.add(entry.id) } }
            return withSelection(selection + additions, category)
        }

        internal fun invertSelection(index: Int): State {
            val category = categories.getOrNull(index)?.id ?: return this
            val items = getLibraryItemsByCategoryId(category).orEmpty().map { it.libraryManga }
            val itemIds = items.mapTo(mutableSetOf()) { it.id }
            val selectedIds = selection.mapTo(mutableSetOf()) { it.id }
            val newSelection = selection.filterNot { it.id in itemIds } + items.filterNot { it.id in selectedIds }
            return withSelection(newSelection, category)
        }

        private fun withSelection(entries: List<LibraryManga>, category: Long, targetId: Long? = null) = copy(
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
                .fastDistinctBy { it.libraryManga.manga.id }
                .size
        }

        val isLibraryEmpty by lazy { libraryCount == 0 }

        val selectionMode = selection.isNotEmpty()

        val categories = library.keys.toList()

        fun getLibraryItemsByCategoryId(categoryId: Long): List<MangaLibraryItem>? {
            return library.firstNotNullOfOrNull { (k, v) -> v.takeIf { k.id == categoryId } }
        }

        fun getLibraryItemsByPage(page: Int): List<MangaLibraryItem> {
            return library.values.toTypedArray().getOrNull(page).orEmpty()
        }

        fun getMangaCountForCategory(category: Category): Int? {
            return if (showMangaCount || !searchQuery.isNullOrEmpty()) library[category]?.size else null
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
                !showMangaCount -> null
                !showCategoryTabs -> getMangaCountForCategory(category)
                // Whole library count
                else -> libraryCount
            }

            return LibraryToolbarTitle(title, count)
        }
    }
}
