package eu.kanade.tachiyomi.ui.updates.manga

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
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.presentation.entries.manga.components.ChapterDownloadAction
import eu.kanade.presentation.updates.manga.MangaUpdatesUiModel
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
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
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.updates.manga.interactor.GetMangaUpdates
import tachiyomi.domain.updates.manga.model.MangaUpdatesWithRelations
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.ZonedDateTime

class MangaUpdatesScreenModel(
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val getIncognitoState: GetMangaIncognitoState = Injekt.get(),
    private val downloadManager: MangaDownloadManager = Injekt.get(),
    private val downloadCache: MangaDownloadCache = Injekt.get(),
    private val setReadStatus: SetReadStatus = Injekt.get(),
    private val getUpdates: GetMangaUpdates = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getChapter: GetChapter = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    val snackbarHostState: SnackbarHostState = SnackbarHostState(),
    private val loadUpdateRows: (
        suspend (List<Long>, List<Long>) -> Pair<Map<Long, SecondaryContentRows.UpdateParent>, Map<Long, Chapter>>
    )? = null,
) : StateScreenModel<MangaUpdatesScreenModel.State>(State()) {

    constructor() : this(
        loadUpdateRows = SecondaryContentRows::mangaUpdateRows,
    )

    private val contentContext = SecondaryContentContext(
        Stack.MANGA,
        screenModelScope,
        getIncognitoState::await,
        getIncognitoState::subscribe,
    )

    private suspend fun identity(parent: Manga, child: Chapter) = SecondaryContentRows.identity(
        Stack.MANGA,
        parent.id,
        parent.source,
        parent.url,
        child.id,
        child.url,
    )

    private fun selection(
        updates: List<MangaUpdatesItem>,
        reportBlocked: Boolean = true,
    ): SecondaryContentContext.Selection? {
        if (updates.isEmpty() || updates.any { it.contentIdentity == null }) return null
        return contentContext.combineSelections(updates.map { it.contentSelection }, reportBlocked = reportBlocked)
    }

    private fun allowUpdates(updates: List<MangaUpdatesItem>): Boolean {
        val captured = selection(updates) ?: return false
        return contentContext.current(captured) && contentContext.allow(updates.mapNotNull { it.contentIdentity })
    }

    private suspend fun verifyUpdates(updates: List<MangaUpdatesItem>, reportBlocked: Boolean = true) {
        val captured = requireNotNull(selection(updates, reportBlocked = reportBlocked))
        val parents = mutableMapOf<Long, Manga?>()
        val children = mutableMapOf<Long, Chapter?>()
        updates.forEach { update ->
            val child = requireNotNull(
                children.getOrPut(update.update.chapterId) { getChapter.await(update.update.chapterId) },
            )
            val parent = requireNotNull(
                parents.getOrPut(update.update.mangaId) { getManga.await(update.update.mangaId) },
            )
            require(child.mangaId == parent.id && update.contentIdentity == identity(parent, child)) {
                "Secondary identity changed"
            }
        }
        check(contentContext.validate(captured))
    }

    private suspend fun privateTitleSelection(
        item: MangaUpdatesItem,
        reportBlocked: Boolean = false,
    ): Pair<SecondaryContentContext.Selection, SecondaryContentIdentity>? {
        val captured = selection(listOf(item), reportBlocked = reportBlocked) ?: return null
        verifyUpdates(listOf(item), reportBlocked = reportBlocked)
        if (!captured.isPrivate) return null
        val parent = requireNotNull(getManga.await(item.update.mangaId))
        val identity = SecondaryContentRows.identity(Stack.MANGA, parent.id, parent.source, parent.url)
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

    suspend fun navigation(item: MangaUpdatesItem): eu.kanade.presentation.util.Screen? {
        val captured = selection(listOf(item), reportBlocked = false) ?: return null
        try {
            verifyUpdates(listOf(item), reportBlocked = false)
            return if (contentContext.current(captured)) {
                eu.kanade.tachiyomi.ui.entries.manga.MangaScreen(item.update.mangaId)
            } else {
                null
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            contentContext.reject(captured, reportBlocked = false)
            return null
        }
    }

    fun isPrivateNavigation(item: MangaUpdatesItem): Boolean? =
        selection(listOf(item), reportBlocked = false)?.isPrivate

    suspend fun progressLaunch(
        item: MangaUpdatesItem,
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
            val child = requireNotNull(item.chapterSnapshot)
            val children = SecondaryContentRows.titleChildren(Stack.MANGA, parent)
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
                eu.kanade.domain.sync.PrivateProgressSession.Item(child.id, child.mangaId, child.url),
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

    val lastUpdated by libraryPreferences.mangaLastUpdatedTimestamp().asState(screenModelScope)

    // First and last selected index in list
    private val selectedPositions: Array<Int> = arrayOf(-1, -1)
    private val selectedChapterIds: HashSet<Long> = HashSet()

    init {
        screenModelScope.launchIO {
            // Set date limit for recent chapters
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
                .collect(this@MangaUpdatesScreenModel::updateDownloadState)
        }
    }

    private suspend fun List<MangaUpdatesWithRelations>.toUpdateItems(): PersistentList<MangaUpdatesItem>? {
        val queuedDownloads = downloadManager.getQueuedDownloadsByChapterId()
        val (parents, children) = if (loadUpdateRows != null) {
            loadUpdateRows.invoke(map { it.mangaId }, map { it.chapterId })
        } else {
            val loadedParents = mutableMapOf<Long, SecondaryContentRows.UpdateParent?>()
            val loadedChildren = mutableMapOf<Long, Chapter?>()
            for (update in this) {
                loadedParents.getOrPut(update.mangaId) {
                    getManga.await(update.mangaId)?.let {
                        SecondaryContentRows.UpdateParent(it.id, it.source, it.url)
                    }
                }
                loadedChildren.getOrPut(update.chapterId) { getChapter.await(update.chapterId) }
            }
            loadedParents to loadedChildren
        }
        val rawRows = map { update ->
            val parent = parents[update.mangaId]
            val child = children[update.chapterId]
            val candidate = if (parent != null && child != null && child.mangaId == parent.id) {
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
                candidates.zip(SecondaryContentRows.identities(Stack.MANGA, candidates)).toMap()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                candidates.mapNotNull { candidate ->
                    try {
                        candidate to SecondaryContentRows.identities(Stack.MANGA, listOf(candidate)).single()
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
        val items = mutableListOf<MangaUpdatesItem>()
        for ((update, child, contentIdentity) in observations) {
            val captured = if (contentIdentity != null) {
                contentContext.capture(listOf(contentIdentity), reportBlocked = false) ?: return null
            } else {
                null
            }
            val overlay = contentIdentity?.let(contentContext::project)
            val progress = if (contentIdentity != null && child != null) {
                contentContext.projectProgress(contentIdentity, child.lastPageRead, child.read)
            } else {
                null
            }
            val projectedChild = child?.copy(
                read = progress?.completed ?: overlay?.completion ?: child.read,
                lastPageRead = progress?.position ?: if (overlay?.completion == false) 0 else child.lastPageRead,
                bookmark = overlay?.bookmark ?: child.bookmark,
            )
            val projectedUpdate = update.copy(
                read = projectedChild?.read ?: update.read,
                lastPageRead = projectedChild?.lastPageRead ?: update.lastPageRead,
                bookmark = projectedChild?.bookmark ?: update.bookmark,
            )
            val activeDownload = queuedDownloads[update.chapterId]
            val downloaded = downloadManager.isChapterDownloaded(
                update.chapterName,
                update.scanlator,
                update.mangaTitle,
                update.sourceId,
            )
            val downloadState = when {
                activeDownload != null -> activeDownload.status
                downloaded -> MangaDownload.State.DOWNLOADED
                else -> MangaDownload.State.NOT_DOWNLOADED
            }
            items.add(
                MangaUpdatesItem(
                    update = projectedUpdate,
                    contentSelection = captured,
                    contentIdentity = contentIdentity,
                    chapterSnapshot = projectedChild,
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
        val started = MangaLibraryUpdateJob.startNow(Injekt.get<Application>())
        screenModelScope.launch {
            _events.send(Event.LibraryUpdateTriggered(started))
        }
        return started
    }

    /**
     * Update status of chapters.
     *
     * @param download download object containing progress.
     */
    private fun updateDownloadState(download: MangaDownload) {
        mutableState.update { state ->
            val newItems = state.items.mutate { list ->
                val modifiedIndex = list.indexOfFirst { it.update.chapterId == download.chapter.id }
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

    fun downloadChapters(items: List<MangaUpdatesItem>, action: ChapterDownloadAction) {
        val captured = selection(items) ?: return
        if (!allowUpdates(items)) return
        if (items.isEmpty()) return
        screenModelScope.launch {
            contentContext.mutate(captured) {
                verifyUpdates(items)
                if (!allowUpdates(items)) return@mutate
                when (action) {
                    ChapterDownloadAction.START -> {
                        downloadChapters(items)
                        if (items.any { it.downloadStateProvider() == MangaDownload.State.ERROR }) {
                            if (allowUpdates(items)) downloadManager.startDownloads()
                        }
                    }
                    ChapterDownloadAction.START_NOW -> {
                        val chapterId = items.singleOrNull()?.update?.chapterId ?: return@mutate
                        startDownloadingNow(chapterId)
                    }
                    ChapterDownloadAction.CANCEL -> {
                        val chapterId = items.singleOrNull()?.update?.chapterId ?: return@mutate
                        cancelDownload(chapterId)
                    }
                    ChapterDownloadAction.DELETE -> {
                        deleteChapters(items)
                    }
                }
                toggleAllSelection(false)
            }
        }
    }

    private fun startDownloadingNow(chapterId: Long) {
        downloadManager.startDownloadNow(chapterId)
    }

    private fun cancelDownload(chapterId: Long) {
        val activeDownload = downloadManager.getQueuedDownloadOrNull(chapterId) ?: return
        downloadManager.cancelQueuedDownloads(listOf(activeDownload))
        updateDownloadState(activeDownload.apply { status = MangaDownload.State.NOT_DOWNLOADED })
    }

    /**
     * Mark the selected updates list as read/unread.
     * @param updates the list of selected updates.
     * @param read whether to mark chapters as read or unread.
     */
    fun markUpdatesRead(updates: List<MangaUpdatesItem>, read: Boolean) {
        val captured = selection(updates) ?: return
        val selected = updates.filter { update ->
            update.chapterSnapshot?.let { if (read) !it.read else it.read || it.lastPageRead > 0 } == true
        }
        val identities = selected.mapNotNull { it.contentIdentity }
        if (identities.size != selected.size) return
        screenModelScope.launchIO {
            contentContext.mutate(captured) {
                verifyUpdates(updates)
                if (captured.isPrivate) {
                    contentContext.mutatePrivate(
                        captured,
                        identities.map { SecondaryContentMutation(it, completion = read) },
                    )
                    return@mutate
                }
                if (!contentContext.current(captured)) return@mutate
                val decision =
                    contentContext.prepare(captured, identities.map { SecondaryContentMutation(it, completion = read) })
                        ?: return@mutate
                val result = setReadStatus.await(
                    read = read,
                    chapters = selected.mapNotNull { it.chapterSnapshot }.toTypedArray(),
                    decision = decision,
                )
                if (result is SetReadStatus.Result.InternalError) throw result.error
            }
        }
        toggleAllSelection(false)
    }

    /**
     * Bookmarks the given list of chapters.
     * @param updates the list of chapters to bookmark.
     */
    fun bookmarkUpdates(updates: List<MangaUpdatesItem>, bookmark: Boolean) {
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
     * Downloads the given list of chapters with the manager.
     * @param updatesItem the list of chapters to download.
     */
    private fun downloadChapters(updatesItem: List<MangaUpdatesItem>) {
        screenModelScope.launchNonCancellable {
            val groupedUpdates = updatesItem.groupBy { it.update.mangaId }.values
            for (updates in groupedUpdates) {
                val mangaId = updates.first().update.mangaId
                if (!allowUpdates(updates)) return@launchNonCancellable
                val manga = getManga.await(mangaId) ?: continue
                // Don't download if source isn't available
                sourceManager.get(manga.source) ?: continue
                val chapters = updates.mapNotNull { getChapter.await(it.update.chapterId) }
                if (!allowUpdates(updates)) return@launchNonCancellable
                if (chapters.size != updates.size ||
                    updates.any { update ->
                        val child = chapters.singleOrNull { it.id == update.update.chapterId }
                        child == null || update.contentIdentity != identity(manga, child)
                    }
                ) {
                    contentContext.reject()
                    return@launchNonCancellable
                }
                val captured = selection(updates) ?: return@launchNonCancellable
                downloadManager.downloadChapters(manga, chapters, isCurrent = {
                    contentContext.current(captured) && allowUpdates(updates)
                })
            }
        }
    }

    /**
     * Delete selected chapters
     *
     * @param updatesItem list of chapters
     */
    fun deleteChapters(updatesItem: List<MangaUpdatesItem>) {
        if (!allowUpdates(updatesItem)) return
        val captured = selection(updatesItem) ?: return
        screenModelScope.launchNonCancellable {
            updatesItem
                .groupBy { it.update.mangaId }
                .entries
                .forEach { (mangaId, updates) ->
                    if (!allowUpdates(updates)) return@launchNonCancellable
                    val manga = getManga.await(mangaId) ?: return@forEach
                    val source = sourceManager.get(manga.source) ?: return@forEach
                    val chapters = updates.mapNotNull { getChapter.await(it.update.chapterId) }
                    if (!allowUpdates(updates)) return@launchNonCancellable
                    if (chapters.size != updates.size ||
                        updates.any { update ->
                            val child = chapters.singleOrNull { it.id == update.update.chapterId }
                            child == null || update.contentIdentity != identity(manga, child)
                        }
                    ) {
                        contentContext.reject()
                        return@launchNonCancellable
                    }
                    downloadManager.deleteChapters(
                        chapters,
                        manga,
                        source,
                        isCurrent = { contentContext.current(captured) && allowUpdates(updatesItem) },
                        validate = { contentContext.validate(captured) && allowUpdates(updatesItem) },
                    )
                }
        }
        toggleAllSelection(false)
    }

    fun showConfirmDeleteChapters(updatesItem: List<MangaUpdatesItem>) {
        setDialog(Dialog.DeleteConfirmation(updatesItem))
    }

    fun toggleSelection(
        item: MangaUpdatesItem,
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
                selectedChapterIds.addOrRemove(item.update.chapterId, selected)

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
                                selectedChapterIds.add(inbetweenItem.update.chapterId)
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
                selectedChapterIds.addOrRemove(it.update.chapterId, selected)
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
                selectedChapterIds.addOrRemove(it.update.chapterId, !it.selected)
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
        libraryPreferences.resetNewMangaUpdatesCount()
    }

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val items: PersistentList<MangaUpdatesItem> = persistentListOf(),
        val dialog: Dialog? = null,
    ) {
        val selected = items.filter { it.selected }
        val selectionMode = selected.isNotEmpty()

        fun getUiModel(): List<MangaUpdatesUiModel> {
            return items
                .map { MangaUpdatesUiModel.Item(it) }
                .insertSeparators { before, after ->
                    val beforeDate = before?.item?.update?.dateFetch?.toLocalDate()
                    val afterDate = after?.item?.update?.dateFetch?.toLocalDate()
                    when {
                        beforeDate != afterDate && afterDate != null -> MangaUpdatesUiModel.Header(afterDate)
                        // Return null to avoid adding a separator between two items.
                        else -> null
                    }
                }
        }
    }

    sealed interface Dialog {
        data class DeleteConfirmation(val toDelete: List<MangaUpdatesItem>) : Dialog
    }

    sealed interface Event {
        data object InternalError : Event
        data class LibraryUpdateTriggered(val started: Boolean) : Event
    }
}

@Immutable
data class MangaUpdatesItem(
    val update: MangaUpdatesWithRelations,
    val contentIdentity: SecondaryContentIdentity? = null,
    val contentSelection: SecondaryContentContext.Selection? = null,
    val chapterSnapshot: Chapter? = null,
    val downloadStateProvider: () -> MangaDownload.State,
    val downloadProgressProvider: () -> Int,
    val selected: Boolean = false,
)
