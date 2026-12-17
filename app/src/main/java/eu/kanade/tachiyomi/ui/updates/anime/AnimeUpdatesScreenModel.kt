package eu.kanade.tachiyomi.ui.updates.anime

import android.app.Application
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.core.preference.asState
import eu.kanade.core.util.addOrRemove
import eu.kanade.core.util.insertSeparators
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.presentation.entries.anime.components.EpisodeDownloadAction
import eu.kanade.presentation.updates.anime.AnimeUpdatesUiModel
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.util.lang.toLocalDate
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.updates.anime.interactor.GetAnimeUpdates
import tachiyomi.domain.updates.anime.model.AnimeUpdatesWithRelations
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.ZonedDateTime

class AnimeUpdatesScreenModel(
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
    private val downloadManager: AnimeDownloadManager = Injekt.get(),
    private val downloadCache: AnimeDownloadCache = Injekt.get(),
    private val setSeenStatus: SetSeenStatus = Injekt.get(),
    private val getUpdates: GetAnimeUpdates = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val getEpisode: GetEpisode = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    val snackbarHostState: SnackbarHostState = SnackbarHostState(),
    downloadPreferences: DownloadPreferences = Injekt.get(),
    private val loadUpdateRows: (
        suspend (List<Long>, List<Long>) -> Pair<Map<Long, SecondaryContentRows.UpdateParent>, Map<Long, Episode>>
    )? = null,
) : StateScreenModel<AnimeUpdatesScreenModel.State>(State()) {

    constructor() : this(
        loadUpdateRows = SecondaryContentRows::animeUpdateRows,
    )

    private val contentContext = SecondaryContentContext(
        Stack.ANIME,
        screenModelScope,
        getIncognitoState::await,
        getIncognitoState::subscribe,
    )

    private suspend fun identity(parent: Anime, child: Episode) = SecondaryContentRows.identity(
        Stack.ANIME,
        parent.id,
        parent.source,
        parent.url,
        child.id,
        child.url,
    )

    private fun selection(
        updates: List<AnimeUpdatesItem>,
        reportBlocked: Boolean = true,
    ): SecondaryContentContext.Selection? {
        if (updates.isEmpty() || updates.any { it.contentIdentity == null }) return null
        return contentContext.combineSelections(updates.map { it.contentSelection }, reportBlocked = reportBlocked)
    }

    private fun allowUpdates(updates: List<AnimeUpdatesItem>): Boolean {
        val captured = selection(updates) ?: return false
        return contentContext.current(captured) && contentContext.allow(updates.mapNotNull { it.contentIdentity })
    }

    private suspend fun verifyUpdates(updates: List<AnimeUpdatesItem>, reportBlocked: Boolean = true) {
        val captured = requireNotNull(selection(updates, reportBlocked = reportBlocked))
        val parents = mutableMapOf<Long, Anime?>()
        val children = mutableMapOf<Long, Episode?>()
        updates.forEach { update ->
            val child = requireNotNull(
                children.getOrPut(update.update.episodeId) { getEpisode.await(update.update.episodeId) },
            )
            val parent = requireNotNull(
                parents.getOrPut(update.update.animeId) { getAnime.await(update.update.animeId) },
            )
            require(child.animeId == parent.id && update.contentIdentity == identity(parent, child)) {
                "Secondary identity changed"
            }
        }
        check(contentContext.validate(captured))
    }

    private suspend fun privateTitleSelection(
        item: AnimeUpdatesItem,
        reportBlocked: Boolean = false,
    ): Pair<SecondaryContentContext.Selection, SecondaryContentIdentity>? {
        val captured = selection(listOf(item), reportBlocked = reportBlocked) ?: return null
        verifyUpdates(listOf(item), reportBlocked = reportBlocked)
        if (!captured.isPrivate) return null
        val parent = requireNotNull(getAnime.await(item.update.animeId))
        val identity = SecondaryContentRows.identity(Stack.ANIME, parent.id, parent.source, parent.url)
        val original = requireNotNull(item.contentIdentity)
        if (identity.editionId != original.editionId ||
            identity.sourceId != original.sourceId ||
            identity.url != original.url ||
            identity.editionGeneration != original.editionGeneration ||
            !contentContext.validate(captured) ||
            !contentContext.observeFor(captured, listOf(identity))
        ) {
            return null
        }
        val titleSelection = contentContext.capture(listOf(identity), reportBlocked = reportBlocked) ?: return null
        return titleSelection to identity
    }

    suspend fun navigation(item: AnimeUpdatesItem): eu.kanade.presentation.util.Screen? {
        val captured = selection(listOf(item), reportBlocked = false) ?: return null
        try {
            verifyUpdates(listOf(item), reportBlocked = false)
            return if (contentContext.current(captured)) {
                eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen(item.update.animeId)
            } else {
                null
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            contentContext.reject(captured, reportBlocked = false)
            return null
        }
    }

    fun isPrivateNavigation(item: AnimeUpdatesItem): Boolean? =
        selection(listOf(item), reportBlocked = false)?.isPrivate

    suspend fun progressLaunch(
        item: AnimeUpdatesItem,
        onStale: () -> Unit = {},
    ): eu.kanade.domain.sync.PrivateProgressLaunches.Request? {
        val captured = selection(listOf(item), reportBlocked = false) ?: run {
            onStale()
            return null
        }
        try {
            val (titleSelection, parent) = privateTitleSelection(item, reportBlocked = false) ?: run {
                onStale()
                return null
            }
            val child = requireNotNull(item.episodeSnapshot)
            val children = SecondaryContentRows.titleChildren(Stack.ANIME, parent)
            if (!contentContext.validate(titleSelection) || !contentContext.observeFor(titleSelection, children)) {
                onStale()
                return null
            }
            val progress = contentContext.progress(titleSelection, parent) ?: run {
                onStale()
                return null
            }
            return eu.kanade.domain.sync.PrivateProgressLaunches.offer(
                progress,
                eu.kanade.domain.sync.PrivateProgressSession.Item(child.id, child.animeId, child.url),
            )
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (error is eu.kanade.domain.sync.PrivateProgressLaunchPendingException) return null
            contentContext.reject(captured, reportBlocked = false)
            onStale()
            return null
        }
    }

    override fun onDispose() {
        contentContext.close()
        super.onDispose()
    }

    private val _events: Channel<Event> = Channel(Int.MAX_VALUE)
    val events: Flow<Event> = _events.receiveAsFlow()

    val lastUpdated by libraryPreferences.animeLastUpdatedTimestamp().asState(screenModelScope)

    val useExternalDownloader = downloadPreferences.useExternalDownloader().get()

    // First and last selected index in list
    private val selectedPositions: Array<Int> = arrayOf(-1, -1)
    private val selectedEpisodeIds: HashSet<Long> = HashSet()

    init {
        screenModelScope.launchIO {
            // Set date limit for recent episodes

            val limit = ZonedDateTime.now().minusMonths(3).toInstant()
            combine(
                getUpdates.subscribe(limit).distinctUntilChanged(),
                downloadCache.changes,
                downloadManager.queueState,
                contentContext.updates,
            ) { updates, _, _, _ -> updates }
                .catch {
                    logcat(LogPriority.ERROR, it)
                    _events.send(Event.InternalError)
                }
                .collectLatest { updates ->
                    val items = updates.toUpdateItems() ?: return@collectLatest
                    currentCoroutineContext().ensureActive()
                    if (items.any { item ->
                            item.contentIdentity != null &&
                                item.contentSelection?.let(contentContext::current) != true
                        }
                    ) {
                        return@collectLatest
                    }
                    mutableState.update {
                        if (items.any { item ->
                                item.contentIdentity != null &&
                                    item.contentSelection?.let(contentContext::current) != true
                            }
                        ) {
                            return@update it
                        }
                        it.copy(
                            isLoading = false,
                            items = items,
                        )
                    }
                }
        }

        screenModelScope.launchIO {
            merge(downloadManager.statusFlow(), downloadManager.progressFlow())
                .catch { logcat(LogPriority.ERROR, it) }
                .collect(this@AnimeUpdatesScreenModel::updateDownloadState)
        }
    }

    private suspend fun List<AnimeUpdatesWithRelations>.toUpdateItems(): PersistentList<AnimeUpdatesItem>? {
        val queuedDownloads = downloadManager.getQueuedDownloadsByEpisodeId()
        val (parents, children) = if (loadUpdateRows != null) {
            loadUpdateRows.invoke(map { it.animeId }, map { it.episodeId })
        } else {
            val loadedParents = mutableMapOf<Long, SecondaryContentRows.UpdateParent?>()
            val loadedChildren = mutableMapOf<Long, Episode?>()
            for (update in this) {
                loadedParents.getOrPut(update.animeId) {
                    getAnime.await(update.animeId)?.let {
                        SecondaryContentRows.UpdateParent(it.id, it.source, it.url)
                    }
                }
                loadedChildren.getOrPut(update.episodeId) { getEpisode.await(update.episodeId) }
            }
            loadedParents to loadedChildren
        }
        val rawRows = map { update ->
            val parent = parents[update.animeId]
            val child = children[update.episodeId]
            val candidate = if (parent != null && child != null && child.animeId == parent.id) {
                SecondaryContentIdentity(parent.id, parent.sourceId, parent.url, child.id, child.url)
            } else {
                null
            }
            Triple(update, child, candidate)
        }
        val candidates = rawRows.mapNotNull { it.third }
        val resolvedByCandidate = if (candidates.isEmpty()) {
            emptyMap()
        } else {
            try {
                candidates.zip(SecondaryContentRows.identities(Stack.ANIME, candidates)).toMap()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                candidates.mapNotNull { candidate ->
                    try {
                        candidate to SecondaryContentRows.identities(Stack.ANIME, listOf(candidate)).single()
                    } catch (itemError: Exception) {
                        if (itemError is CancellationException) throw itemError
                        null
                    }
                }.toMap()
            }
        }
        val observations = rawRows.map { (update, child, candidate) ->
            Triple(update, child, candidate?.let { resolvedByCandidate[it] })
        }
        val observed = contentContext.observe(observations.mapNotNull { it.third })
        if (!observed) return null
        val items = mutableListOf<AnimeUpdatesItem>()
        for ((update, child, contentIdentity) in observations) {
            val captured = if (contentIdentity != null) {
                contentContext.capture(listOf(contentIdentity), reportBlocked = false) ?: return null
            } else {
                null
            }
            val overlay = contentIdentity?.let(contentContext::project)
            val progress = if (contentIdentity != null && child != null) {
                contentContext.projectProgress(contentIdentity, child.lastSecondSeen, child.seen)
            } else {
                null
            }
            val projectedChild = child?.copy(
                seen = progress?.completed ?: overlay?.completion ?: child.seen,
                lastSecondSeen = progress?.position ?: if (overlay?.completion == false) {
                    0
                } else {
                    child.lastSecondSeen
                },
                bookmark = overlay?.bookmark ?: child.bookmark,
                fillermark = overlay?.filler ?: child.fillermark,
            )
            val projectedUpdate = update.copy(
                seen = projectedChild?.seen ?: update.seen,
                lastSecondSeen = projectedChild?.lastSecondSeen ?: update.lastSecondSeen,
                bookmark = projectedChild?.bookmark ?: update.bookmark,
                fillermark = projectedChild?.fillermark ?: update.fillermark,
            )
            val activeDownload = queuedDownloads[update.episodeId]
            val downloaded = downloadManager.isEpisodeDownloaded(
                update.episodeName,
                update.scanlator,
                update.animeTitle,
                update.sourceId,
            )
            val downloadState = when {
                activeDownload != null -> activeDownload.status
                downloaded -> AnimeDownload.State.DOWNLOADED
                else -> AnimeDownload.State.NOT_DOWNLOADED
            }
            items.add(
                AnimeUpdatesItem(
                    update = projectedUpdate,
                    contentSelection = captured,
                    contentIdentity = contentIdentity,
                    episodeSnapshot = projectedChild,
                    downloadStateProvider = { downloadState },
                    downloadProgressProvider = { activeDownload?.progress ?: 0 },
                    selected = state.value.items.any { previous ->
                        previous.selected &&
                            previous.contentIdentity == contentIdentity &&
                            previous.contentSelection?.let(contentContext::current) == true
                    },
                ),
            )
        }
        return items.toPersistentList()
    }

    fun updateLibrary(): Boolean {
        val started = AnimeLibraryUpdateJob.startNow(Injekt.get<Application>())
        screenModelScope.launch {
            _events.send(Event.LibraryUpdateTriggered(started))
        }
        return started
    }

    /**
     * Update status of episodes.
     *
     * @param download download object containing progress.
     */
    private fun updateDownloadState(download: AnimeDownload) {
        mutableState.update { state ->
            val newItems = state.items.mutate { list ->
                val modifiedIndex = list.indexOfFirst { it.update.episodeId == download.episode.id }
                if (modifiedIndex < 0) return@mutate

                val item = list[modifiedIndex]
                list[modifiedIndex] = item.copy(
                    downloadStateProvider = { download.status },
                    downloadProgressProvider = { download.progress },
                )
            }
            state.copy(items = newItems)
        }
    }

    fun downloadEpisodes(items: List<AnimeUpdatesItem>, action: EpisodeDownloadAction) {
        val captured = selection(items) ?: return
        if (!allowUpdates(items)) return
        if (items.isEmpty()) return
        screenModelScope.launch {
            contentContext.mutate(captured) {
                verifyUpdates(items)
                if (!allowUpdates(items)) return@mutate
                when (action) {
                    EpisodeDownloadAction.START -> {
                        downloadEpisodes(items)
                        if (items.any { it.downloadStateProvider() == AnimeDownload.State.ERROR }) {
                            if (allowUpdates(items)) downloadManager.startDownloads()
                        }
                    }
                    EpisodeDownloadAction.START_NOW -> {
                        val episodeId = items.singleOrNull()?.update?.episodeId ?: return@mutate
                        startDownloadingNow(episodeId)
                    }
                    EpisodeDownloadAction.CANCEL -> {
                        val episodeId = items.singleOrNull()?.update?.episodeId ?: return@mutate
                        cancelDownload(episodeId)
                    }
                    EpisodeDownloadAction.DELETE -> {
                        deleteEpisodes(items)
                    }
                    EpisodeDownloadAction.SHOW_QUALITIES -> {
                        val item = items.singleOrNull() ?: return@mutate
                        showQualitiesDialog(item)
                    }
                }
                toggleAllSelection(false)
            }
        }
    }

    private fun startDownloadingNow(episodeId: Long) {
        downloadManager.startDownloadNow(episodeId)
    }

    private fun cancelDownload(episodeId: Long) {
        val activeDownload = downloadManager.getQueuedDownloadOrNull(episodeId) ?: return
        downloadManager.cancelQueuedDownloads(listOf(activeDownload))
        updateDownloadState(activeDownload.apply { status = AnimeDownload.State.NOT_DOWNLOADED })
    }

    /**
     * Mark the selected updates list as seen/unseen.
     * @param updates the list of selected updates.
     * @param seen whether to mark episodes as seen or unseen.
     */
    fun markUpdatesSeen(updates: List<AnimeUpdatesItem>, seen: Boolean) {
        val captured = selection(updates) ?: return
        val selected = updates.filter { update ->
            update.episodeSnapshot?.let { if (seen) !it.seen else it.seen || it.lastSecondSeen > 0 } == true
        }
        val identities = selected.mapNotNull { it.contentIdentity }
        if (identities.size != selected.size) return
        screenModelScope.launchIO {
            contentContext.mutate(captured) {
                verifyUpdates(updates)
                if (captured.isPrivate) {
                    contentContext.mutatePrivate(
                        captured,
                        identities.map { SecondaryContentMutation(it, completion = seen) },
                    )
                    return@mutate
                }
                if (!contentContext.current(captured)) return@mutate
                val decision =
                    contentContext.prepare(captured, identities.map { SecondaryContentMutation(it, completion = seen) })
                        ?: return@mutate
                val result = setSeenStatus.await(
                    seen = seen,
                    episodes = selected.mapNotNull { it.episodeSnapshot }.toTypedArray(),
                    decision = decision,
                )
                if (result is SetSeenStatus.Result.InternalError) throw result.error
            }
        }
        toggleAllSelection(false)
    }

    /**
     * Bookmarks the given list of episodes.
     * @param updates the list of episodes to bookmark.
     */
    fun bookmarkUpdates(updates: List<AnimeUpdatesItem>, bookmark: Boolean) {
        val captured = selection(updates) ?: return
        val selected = updates.filterNot { it.update.bookmark == bookmark }
        val identities = selected.mapNotNull { it.contentIdentity }
        if (identities.size != selected.size) return
        screenModelScope.launchIO {
            contentContext.mutate(captured) {
                verifyUpdates(updates)
                if (captured.isPrivate) {
                    contentContext.mutatePrivate(
                        captured,
                        identities.map { SecondaryContentMutation(it, bookmark = bookmark) },
                    )
                    return@mutate
                }
                if (!contentContext.current(captured)) return@mutate
                val decision =
                    contentContext.prepare(
                        captured,
                        identities.map {
                            SecondaryContentMutation(it, bookmark = bookmark)
                        },
                    )
                        ?: return@mutate
                contentContext.commit(decision)
            }
        }
        toggleAllSelection(false)
    }

    /**
     * Fillermarks the given list of episodes.
     * @param updates the list of episodes to fillermark.
     */
    fun fillermarkUpdates(updates: List<AnimeUpdatesItem>, fillermark: Boolean) {
        val captured = selection(updates) ?: return
        val selected = updates.filterNot { it.update.fillermark == fillermark }
        val identities = selected.mapNotNull { it.contentIdentity }
        if (identities.size != selected.size) return
        screenModelScope.launchIO {
            contentContext.mutate(captured) {
                verifyUpdates(updates)
                if (captured.isPrivate) {
                    contentContext.mutatePrivate(
                        captured,
                        identities.map { SecondaryContentMutation(it, filler = fillermark) },
                    )
                    return@mutate
                }
                if (!contentContext.current(captured)) return@mutate
                val decision =
                    contentContext.prepare(
                        captured,
                        identities.map {
                            SecondaryContentMutation(it, filler = fillermark)
                        },
                    )
                        ?: return@mutate
                contentContext.commit(decision)
            }
        }
        toggleAllSelection(false)
    }

    /**
     * Downloads the given list of episodes with the manager.
     * @param updatesItem the list of episodes to download.
     */
    private fun downloadEpisodes(updatesItem: List<AnimeUpdatesItem>, alt: Boolean = false) {
        screenModelScope.launchNonCancellable {
            val groupedUpdates = updatesItem.groupBy { it.update.animeId }.values
            for (updates in groupedUpdates) {
                val animeId = updates.first().update.animeId
                if (!allowUpdates(updates)) return@launchNonCancellable
                val anime = getAnime.await(animeId) ?: continue
                // Don't download if source isn't available
                sourceManager.get(anime.source) ?: continue
                val episodes = updates.mapNotNull { getEpisode.await(it.update.episodeId) }
                if (!allowUpdates(updates)) return@launchNonCancellable
                if (episodes.size != updates.size ||
                    updates.any { update ->
                        val child = episodes.singleOrNull { it.id == update.update.episodeId }
                        child == null || update.contentIdentity != identity(anime, child)
                    }
                ) {
                    contentContext.reject()
                    return@launchNonCancellable
                }
                val captured = selection(updates) ?: return@launchNonCancellable
                downloadManager.downloadEpisodes(anime, episodes, true, alt, isCurrent = {
                    contentContext.current(captured) && allowUpdates(updates)
                })
            }
        }
    }

    /**
     * Delete selected episodes
     *
     * @param updatesItem list of episodes
     */
    fun deleteEpisodes(updatesItem: List<AnimeUpdatesItem>) {
        if (!allowUpdates(updatesItem)) return
        val captured = selection(updatesItem) ?: return
        screenModelScope.launchNonCancellable {
            updatesItem
                .groupBy { it.update.animeId }
                .entries
                .forEach { (animeId, updates) ->
                    if (!allowUpdates(updates)) return@launchNonCancellable
                    val anime = getAnime.await(animeId) ?: return@forEach
                    val source = sourceManager.get(anime.source) ?: return@forEach
                    val episodes = updates.mapNotNull { getEpisode.await(it.update.episodeId) }
                    if (!allowUpdates(updates)) return@launchNonCancellable
                    if (episodes.size != updates.size ||
                        updates.any { update ->
                            val child = episodes.singleOrNull { it.id == update.update.episodeId }
                            child == null || update.contentIdentity != identity(anime, child)
                        }
                    ) {
                        contentContext.reject()
                        return@launchNonCancellable
                    }
                    downloadManager.deleteEpisodes(
                        episodes,
                        anime,
                        source,
                        isCurrent = { contentContext.current(captured) && allowUpdates(updatesItem) },
                        validate = { contentContext.validate(captured) && allowUpdates(updatesItem) },
                    )
                }
        }
        toggleAllSelection(false)
    }

    fun showConfirmDeleteEpisodes(updatesItem: List<AnimeUpdatesItem>) {
        setDialog(Dialog.DeleteConfirmation(updatesItem))
    }

    fun qualityAction(item: AnimeUpdatesItem): eu.kanade.domain.sync.PublicListAction? =
        selection(listOf(item))?.takeUnless { it.isPrivate }?.let {
            eu.kanade.domain.sync.PublicListAction(contentContext, it)
        }

    private fun showQualitiesDialog(item: AnimeUpdatesItem) {
        val update = item.update
        setDialog(
            Dialog.ShowQualities(
                item,
                update.episodeName,
                update.episodeId,
                update.animeId,
                update.sourceId,
            ),
        )
    }

    fun toggleSelection(
        item: AnimeUpdatesItem,
        selected: Boolean,
        userSelected: Boolean = false,
        fromLongPress: Boolean = false,
    ) {
        val captured = selection(listOf(item)) ?: return
        mutableState.update { state ->
            val newItems = state.items.toMutableList().apply {
                val selectedIndex = indexOfFirst {
                    it.contentIdentity == item.contentIdentity &&
                        it.contentSelection?.let { current ->
                            current.owner === captured.owner &&
                                current.identities == captured.identities &&
                                current.isPrivate == captured.isPrivate &&
                                contentContext.current(captured) &&
                                contentContext.current(current)
                        } == true
                }
                if (selectedIndex < 0) return@apply

                val selectedItem = get(selectedIndex)
                if (selectedItem.selected == selected) return@apply

                val firstSelection = none { it.selected }
                set(selectedIndex, selectedItem.copy(selected = selected))
                selectedEpisodeIds.addOrRemove(item.update.episodeId, selected)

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
                                selectedEpisodeIds.add(inbetweenItem.update.episodeId)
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
            state.copy(items = newItems.toPersistentList())
        }
    }

    fun toggleAllSelection(selected: Boolean) {
        mutableState.update { state ->
            val newItems = state.items.map {
                selectedEpisodeIds.addOrRemove(it.update.episodeId, selected)
                it.copy(selected = selected)
            }
            state.copy(items = newItems.toPersistentList())
        }

        selectedPositions[0] = -1
        selectedPositions[1] = -1
    }

    fun invertSelection() {
        mutableState.update { state ->
            val newItems = state.items.map {
                selectedEpisodeIds.addOrRemove(it.update.episodeId, !it.selected)
                it.copy(selected = !it.selected)
            }
            state.copy(items = newItems.toPersistentList())
        }
        selectedPositions[0] = -1
        selectedPositions[1] = -1
    }

    fun setDialog(dialog: Dialog?) {
        mutableState.update { it.copy(dialog = dialog) }
    }

    fun resetNewUpdatesCount() {
        libraryPreferences.resetNewAnimeUpdatesCount()
    }

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val items: PersistentList<AnimeUpdatesItem> = persistentListOf(),
        val dialog: Dialog? = null,
    ) {
        val selected = items.filter { it.selected }
        val selectionMode = selected.isNotEmpty()

        fun getUiModel(): List<AnimeUpdatesUiModel> {
            return items
                .map { AnimeUpdatesUiModel.Item(it) }
                .insertSeparators { before, after ->
                    val beforeDate = before?.item?.update?.dateFetch?.toLocalDate()
                    val afterDate = after?.item?.update?.dateFetch?.toLocalDate()
                    when {
                        beforeDate != afterDate && afterDate != null -> AnimeUpdatesUiModel.Header(afterDate)
                        // Return null to avoid adding a separator between two items.
                        else -> null
                    }
                }
        }
    }

    sealed interface Dialog {
        data class DeleteConfirmation(val toDelete: List<AnimeUpdatesItem>) : Dialog
        data class ShowQualities(
            val item: AnimeUpdatesItem,
            val episodeTitle: String,
            val episodeId: Long,
            val animeId: Long,
            val sourceId: Long,
        ) : Dialog
    }

    sealed interface Event {
        data object InternalError : Event
        data class LibraryUpdateTriggered(val started: Boolean) : Event
    }
}

@Immutable
data class AnimeUpdatesItem(
    val update: AnimeUpdatesWithRelations,
    val contentIdentity: SecondaryContentIdentity? = null,
    val contentSelection: SecondaryContentContext.Selection? = null,
    val episodeSnapshot: Episode? = null,
    val downloadStateProvider: () -> AnimeDownload.State,
    val downloadProgressProvider: () -> Int,
    val selected: Boolean = false,
)
