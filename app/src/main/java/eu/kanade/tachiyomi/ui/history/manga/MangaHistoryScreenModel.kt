package eu.kanade.tachiyomi.ui.history.manga

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Immutable
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.HistoryDeletionDecision
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.core.util.insertSeparators
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.CategoryReferenceUse
import eu.kanade.domain.sync.HistoryLibraryAction
import eu.kanade.domain.sync.MigrationEntry
import eu.kanade.domain.sync.NotificationContentRows
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.domain.track.manga.interactor.AddMangaTracks
import eu.kanade.presentation.history.manga.MangaHistoryUiModel
import eu.kanade.tachiyomi.ui.library.WeakIdentityMap
import eu.kanade.tachiyomi.util.lang.toLocalDate
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.history.manga.interactor.GetMangaHistory
import tachiyomi.domain.history.manga.interactor.GetNextChapters
import tachiyomi.domain.history.manga.interactor.RemoveMangaHistory
import tachiyomi.domain.history.manga.model.MangaHistoryWithRelations
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class MangaHistoryScreenModel(
    private val addTracks: AddMangaTracks = Injekt.get(),
    private val getCategories: GetMangaCategories = Injekt.get(),
    private val getDuplicateLibraryManga: GetDuplicateLibraryManga = Injekt.get(),
    private val getHistory: GetMangaHistory = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getNextChapters: GetNextChapters = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val removeHistory: RemoveMangaHistory = Injekt.get(),
    val snackbarHostState: SnackbarHostState = SnackbarHostState(),
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val getIncognitoState: GetMangaIncognitoState = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
) : StateScreenModel<MangaHistoryScreenModel.State>(State()) {

    private val contentContext = SecondaryContentContext(
        Stack.MANGA,
        screenModelScope,
        getIncognitoState::await,
        getIncognitoState::subscribe,
    )
    private val renderedActions = WeakIdentityMap<MangaHistoryWithRelations, HistoryLibraryAction>()
    private val renderedTitles = WeakIdentityMap<MangaHistoryWithRelations, Manga>()

    @Volatile
    private var libraryRequest = 0L

    @Volatile
    private var libraryAction: HistoryLibraryAction? = null

    private data class DeletionGateContext(
        val privacyGeneration: Long,
        val providerGeneration: Long,
        val provider: Any?,
    )

    private class ManagedDeletionGate(
        val gate: SecondaryRouteGate,
        val context: DeletionGateContext,
    )

    private val deletionGateLock = Any()

    @Volatile
    private var disposed = false

    @Volatile
    private var managedDeletionGate = createDeletionGate()

    private val deletionGate: SecondaryRouteGate
        get() = managedDeletionGate.gate

    @Volatile
    private var deletionRequest = 0L

    private fun currentDeletionGateContext(): DeletionGateContext = DeletionGateContext(
        privacyGeneration = ContentPrivacyBoundary.generation,
        providerGeneration = ContentSessions.providerGeneration,
        provider = ContentSessions.provider,
    )

    private fun createDeletionGate(): ManagedDeletionGate {
        val context = currentDeletionGateContext()
        val gate = SecondaryRouteGate(privateNow = { false }, allowScoped = true)
        return ManagedDeletionGate(gate, context)
    }

    private fun renewDeletionGateIfNeeded() {
        if (ContentPrivacyBoundary.isChanging) return
        val previous = synchronized(deletionGateLock) {
            if (disposed) return
            val current = managedDeletionGate
            val nextContext = currentDeletionGateContext()
            if (current.context == nextContext) return
            managedDeletionGate = createDeletionGate()
            current.gate
        }
        previous.close()
        ++deletionRequest
        mutableState.update { current ->
            if (current.dialog is Dialog.Delete || current.dialog is Dialog.DeleteAll) {
                current.copy(
                    dialog = null,
                    childDeletion = null,
                    titleDeletion = null,
                    stackDeletion = null,
                )
            } else {
                current
            }
        }
    }

    override fun onDispose() {
        val gate = synchronized(deletionGateLock) {
            disposed = true
            managedDeletionGate.gate
        }
        contentContext.close()
        gate.close()
        super.onDispose()
    }

    private val _events: Channel<Event> = Channel(Channel.UNLIMITED)
    val events: Flow<Event> = _events.receiveAsFlow()

    private val _query: MutableStateFlow<String?> = MutableStateFlow(null)
    val query: StateFlow<String?> = _query.asStateFlow()

    init {
        screenModelScope.launch {
            _query.collectLatest { query ->
                getHistory.subscribe(query ?: "")
                    .distinctUntilChanged()
                    .catch { error ->
                        logcat(LogPriority.ERROR, error)
                        _events.send(Event.InternalError)
                    }
                    .combine(
                        combine(
                            contentContext.updates,
                            combine(
                                getIncognitoState.subscribe(null),
                                sourcePreferences.incognitoMangaExtensions().changes(),
                            ) { global, sources -> global || sources.isNotEmpty() },
                            getCategories.subscribe(),
                            CategoryReferenceSafety.changes(Stack.MANGA),
                            CategoryReferenceSafety.availabilityChanges(Stack.MANGA),
                        ) { _, _, _, _, _ -> Unit },
                    ) { history, _ ->
                        renewDeletionGateIfNeeded()
                        val categories = getCategories()
                        val lifetimes = SecondaryContentRows.categoryLifetimes(Stack.MANGA)
                        contentContext.observeCategories(lifetimes)
                        val parents = mutableMapOf<Long, Manga?>()
                        val candidates = history.map { row ->
                            val identity = row.contentIdentity
                            val parent = if (identity != null) {
                                parents.getOrPut(row.mangaId) { getManga.await(row.mangaId) }
                            } else {
                                null
                            }
                            val matchedIdentity = if (
                                identity != null &&
                                parent != null &&
                                parent.source == identity.sourceId &&
                                parent.url == identity.url
                            ) {
                                identity
                            } else {
                                null
                            }
                            Triple(row, parent, matchedIdentity)
                        }
                        val candidateIdentities = candidates.mapNotNull { it.third }.distinct()
                        val validIdentities = when {
                            candidateIdentities.isEmpty() -> emptySet()
                            SecondaryContentRows.current(Stack.MANGA, candidateIdentities) -> {
                                candidateIdentities.toSet()
                            }
                            else -> candidateIdentities.filterTo(mutableSetOf()) { identity ->
                                SecondaryContentRows.current(Stack.MANGA, listOf(identity))
                            }
                        }
                        val observed = if (validIdentities.isEmpty()) {
                            false
                        } else {
                            contentContext.observe(validIdentities.toList())
                        }
                        val categoriesByParent = mutableMapOf<Long, Set<Long>>()
                        val rendered = candidates.map { (row, parent, identity) ->
                            if (!observed || parent == null || identity == null || identity !in validIdentities) {
                                return@map row
                            }
                            val selection = contentContext.capture(listOf(identity), reportBlocked = false)
                                ?: return@map row
                            val edit = contentContext.project(identity)
                            val projected = parent.copy(favorite = edit?.favorite ?: parent.favorite)
                            val selected = edit?.memberships ?: categoriesByParent.getOrPut(parent.id) {
                                getCategories.await(parent.id).map { it.id }.toSet()
                            }
                            val shown = row.copy(coverData = row.coverData.copy(isMangaFavorite = projected.favorite))
                            val references = CategoryReferenceUse.capture(Stack.MANGA)
                            val defaultCategory = if (references != null) {
                                libraryPreferences.defaultMangaCategory().get()
                            } else {
                                -1
                            }
                            renderedTitles[shown] = projected
                            renderedActions[shown] = HistoryLibraryAction(
                                contentContext, selection, Stack.MANGA, categories, lifetimes, selected,
                                projected.favorite, references, defaultCategory,
                            )
                            shown
                        }
                        rendered.toHistoryUiModels()
                    }
                    .flowOn(Dispatchers.IO)
                    .collect { newList ->
                        val dialog = state.value.dialog
                        val action = when (dialog) {
                            is Dialog.ChangeCategory -> dialog.action
                            is Dialog.DuplicateManga -> dialog.action
                            else -> null
                        }
                        val validDialog = action == null || action.validate(getCategories())
                        mutableState.update {
                            it.copy(
                                list = newList,
                                dialog = if (!validDialog &&
                                    it.dialog === dialog
                                ) {
                                    null
                                } else {
                                    it.dialog
                                },
                            )
                        }
                    }
            }
        }
    }

    fun search(query: String?) {
        screenModelScope.launchIO {
            _query.emit(query)
        }
    }

    private fun List<MangaHistoryWithRelations>.toHistoryUiModels(): List<MangaHistoryUiModel> {
        return map { MangaHistoryUiModel.Item(it, renderedActions[it]) }
            .insertSeparators { before, after ->
                val beforeDate = before?.item?.readAt?.time?.toLocalDate()
                val afterDate = after?.item?.readAt?.time?.toLocalDate()
                when {
                    beforeDate != afterDate && afterDate != null -> MangaHistoryUiModel.Header(afterDate)
                    // Return null to avoid adding a separator between two items.
                    else -> null
                }
            }
    }

    suspend fun getNextChapter(): Chapter? {
        return withIOContext { getNextChapters.await(onlyUnread = false).firstOrNull() }
    }

    suspend fun findNextChapterForManga(mangaId: Long, chapterId: Long): Chapter? {
        return withIOContext { getNextChapters.await(mangaId, chapterId, onlyUnread = false).firstOrNull() }
    }

    fun getNextChapterForManga(mangaId: Long, chapterId: Long) {
        screenModelScope.launchIO {
            sendNextChapterEvent(getNextChapters.await(mangaId, chapterId, onlyUnread = false))
        }
    }

    private suspend fun sendNextChapterEvent(chapters: List<Chapter>) {
        val chapter = chapters.firstOrNull()
        _events.send(Event.OpenChapter(chapter))
    }

    fun removeFromHistory(dialog: Dialog.Delete) {
        executeDeletion(dialog, dialog.childDeletion) { decision ->
            removeHistory.await(dialog.history, decision)
        }
    }

    fun removeAllFromHistory(dialog: Dialog.Delete) {
        executeDeletion(dialog, dialog.titleDeletion) { decision ->
            removeHistory.awaitTitle(dialog.history, decision)
        }
    }

    fun removeAllHistory(dialog: Dialog.DeleteAll) {
        executeDeletion(dialog, dialog.deletion) { decision ->
            check(removeHistory.awaitAll(decision))
        }
    }

    fun dismissDeletion(dialog: Dialog) {
        if (dialog !is Dialog.Delete && dialog !is Dialog.DeleteAll) return
        while (true) {
            val current = state.value
            if (current.dialog !== dialog) return
            if (!mutableState.compareAndSet(
                    current,
                    current.copy(dialog = null, childDeletion = null, titleDeletion = null, stackDeletion = null),
                )
            ) {
                continue
            }
            ++deletionRequest
            return
        }
    }

    private fun executeDeletion(
        dialog: Dialog,
        decision: HistoryDeletionDecision?,
        action: suspend (HistoryDeletionDecision) -> Unit,
    ) {
        val gate = when (dialog) {
            is Dialog.Delete -> dialog.gate
            is Dialog.DeleteAll -> dialog.gate
            else -> null
        } ?: deletionGate
        if (decision == null || !gate.allow()) return
        var consumed = false
        mutableState.update { current ->
            consumed = current.dialog === dialog
            if (consumed) {
                current.copy(dialog = null, childDeletion = null, titleDeletion = null, stackDeletion = null)
            } else {
                current
            }
        }
        if (!consumed) return
        screenModelScope.launchIO {
            try {
                if (!gate.allow()) return@launchIO
                check(decision.isCurrent())
                action(decision)
                _events.send(if (decision.durable) Event.HistoryPending else Event.HistoryCleared)
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                _events.send(Event.InternalError)
            }
        }
    }

    fun updateSearchQuery(query: String?) {
        mutableState.update { it.copy(searchQuery = query) }
    }

    fun setDialog(dialog: Dialog?) {
        if (dialog !is Dialog.Delete && dialog !is Dialog.DeleteAll) return
        val row = (dialog as? Dialog.Delete)?.history
        val gate = deletionGate
        if (!gate.allow() ||
            row != null &&
            state.value.list?.any { it is MangaHistoryUiModel.Item && it.item === row } != true
        ) {
            return
        }
        val libraryStamp = ++libraryRequest
        val request = ++deletionRequest
        libraryAction?.cancel()
        libraryAction = null
        mutableState.update {
            if (request == deletionRequest &&
                libraryStamp == libraryRequest &&
                gate === deletionGate &&
                gate.allow()
            ) {
                it.copy(
                    dialog = null,
                    libraryOwner = null,
                    childDeletion = null,
                    titleDeletion = null,
                    stackDeletion = null,
                )
            } else {
                it
            }
        }
        screenModelScope.launchIO {
            try {
                if (row != null) {
                    row.contentIdentity?.let {
                        check(SecondaryContentRows.current(Stack.MANGA, listOf(it))) { "History row changed" }
                    }
                    val identity = checkNotNull(row.identity) { "History identity must be observed" }
                    val entry = getManga.await(row.mangaId) ?: error("History destination missing")
                    check(identity.sourceId == entry.source && identity.editionUrl == entry.url) {
                        "Observed history title changed"
                    }
                    check(gate.observeIdentity(entry.id, entry.source, entry.url))
                }
                val child = row?.let {
                    removeHistory.previewObserved(
                        it.mangaId,
                        it.chapterId,
                        checkNotNull(it.identity),
                    )
                }
                val title = row?.let {
                    removeHistory.previewObserved(it.mangaId, null, checkNotNull(it.identity))
                }
                val all = if (row == null) removeHistory.preview() else null
                withUIContext {
                    if (request != deletionRequest ||
                        libraryStamp != libraryRequest ||
                        gate !== deletionGate ||
                        !gate.allow()
                    ) {
                        return@withUIContext
                    }
                    val resolved = when (dialog) {
                        is Dialog.Delete -> dialog.copy(
                            childDeletion = child,
                            titleDeletion = title,
                            gate = gate,
                        )
                        is Dialog.DeleteAll -> dialog.copy(deletion = all, gate = gate)
                        else -> error("Unsupported history dialog")
                    }
                    mutableState.update {
                        if (request == deletionRequest &&
                            libraryStamp == libraryRequest &&
                            gate === deletionGate &&
                            gate.allow()
                        ) {
                            it.copy(
                                dialog = resolved,
                                childDeletion = child,
                                titleDeletion = title,
                                stackDeletion = all,
                            )
                        } else {
                            it
                        }
                    }
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                _events.send(Event.InternalError)
            }
        }
    }

    /**
     * Get user categories.
     *
     * @return List of categories, not including the default category
     */
    suspend fun getCategories(): List<Category> {
        return getCategories.await().filterNot { it.isSystemCategory }
    }

    suspend fun navigation(row: MangaHistoryWithRelations): eu.kanade.presentation.util.Screen? {
        val action = renderedActions[row] ?: return null
        if (!action.validate(getCategories())) return null
        return eu.kanade.tachiyomi.ui.entries.manga.MangaScreen(row.mangaId)
    }

    fun dismissLibraryDialog(dialog: Dialog): Boolean {
        while (true) {
            val current = state.value
            if (current.dialog !== dialog) return false
            if (!mutableState.compareAndSet(current, current.copy(dialog = null))) continue
            when (dialog) {
                is Dialog.ChangeCategory -> dialog.action?.cancel()
                is Dialog.DuplicateManga -> dialog.action?.cancel()
                else -> Unit
            }
            return true
        }
    }

    fun addFavorite(row: MangaHistoryWithRelations) {
        val observed = renderedActions[row] ?: return
        if (state.value.list?.any { it is MangaHistoryUiModel.Item && it.item === row } != true ||
            !observed.isCurrent
        ) {
            return
        }
        val parent = renderedTitles[row] ?: return
        ++deletionRequest
        val action = observed.decision()
        libraryAction?.cancel()
        libraryAction = action
        val request = ++libraryRequest
        mutableState.update { it.copy(dialog = null, libraryOwner = action) }
        screenModelScope.launchIO {
            contentContext.mutate(action.selection, isCurrent = { action.isCurrent && libraryAction === action }) {
                if (!action.validate(getCategories())) return@mutate
                val candidate = if (action.isPrivate) null else getDuplicateLibraryManga.await(parent).firstOrNull()
                if (candidate != null && getIncognitoState.await(candidate.source)) {
                    action.cancel()
                    _events.send(Event.InternalError)
                    return@mutate
                }
                val duplicate = candidate?.let { SecondaryContentRows.observeMangaDuplicate(it) }
                if (duplicate != null && getIncognitoState.await(duplicate.first.source)) {
                    action.cancel()
                    _events.send(Event.InternalError)
                    return@mutate
                }
                if (!action.validate(getCategories()) || request != libraryRequest) return@mutate
                if (duplicate != null) {
                    if (!contentContext.observeFor(action.selection, listOf(duplicate.second)) {
                            action.isCurrent && libraryAction === action && request == libraryRequest
                        } ||
                        getIncognitoState.await(duplicate.first.source)
                    ) {
                        action.cancel()
                        _events.send(Event.InternalError)
                        return@mutate
                    }
                    publishLibraryDialog(
                        action,
                        request,
                        Dialog.DuplicateManga(parent, duplicate.first, action, duplicate.second),
                    )
                } else {
                    addFavorite(parent, action, request)
                }
            }
        }
    }

    fun confirmDuplicate(dialog: Dialog.DuplicateManga) {
        val action = dialog.action ?: return
        if (state.value.dialog !== dialog || !action.isCurrent) return
        screenModelScope.launchIO {
            contentContext.mutate(action.selection, isCurrent = { action.isCurrent && libraryAction === action }) {
                val selection = duplicateSelection(dialog) ?: return@mutate
                if (!duplicateDispatchCurrent(dialog, selection)) return@mutate
                val replacement = handoffDuplicate(dialog) ?: return@mutate
                addFavorite(dialog.manga, replacement, libraryRequest)
            }
        }
    }

    private suspend fun validDuplicate(dialog: Dialog.DuplicateManga): Boolean {
        val action = dialog.action ?: return false
        val identity = dialog.duplicateIdentity ?: return false
        return state.value.dialog === dialog &&
            action.isCurrent &&
            !getIncognitoState.await(identity.sourceId) &&
            SecondaryContentRows.current(Stack.MANGA, listOf(identity)) &&
            action.validate(getCategories()) &&
            state.value.dialog === dialog &&
            action.isCurrent &&
            !getIncognitoState.await(identity.sourceId)
    }

    private suspend fun duplicateSelection(
        dialog: Dialog.DuplicateManga,
    ): SecondaryContentContext.Selection? {
        val action = dialog.action ?: return null
        val duplicate = dialog.duplicateIdentity ?: return null
        if (!validDuplicate(dialog)) return null
        val selection = contentContext.capture(listOf(action.identity, duplicate), reportBlocked = false) ?: return null
        return selection.takeIf { contentContext.validate(it) }
    }

    private fun duplicateDispatchCurrent(
        dialog: Dialog.DuplicateManga,
        selection: SecondaryContentContext.Selection,
    ): Boolean {
        val action = dialog.action ?: return false
        fun current() = state.value.dialog === dialog &&
            state.value.libraryOwner === action &&
            libraryAction === action &&
            action.isCurrent &&
            !selection.isPrivate &&
            contentContext.current(selection)
        if (!current()) return false
        return runBlocking(Dispatchers.IO) {
            NotificationContentRows.dispatchCurrent(Stack.MANGA, selection.identities, ::current)
        } &&
            current()
    }

    private fun handoffDuplicate(dialog: Dialog.DuplicateManga): HistoryLibraryAction? {
        val old = dialog.action ?: return null
        val replacement = old.decision()
        while (true) {
            val current = state.value
            if (current.dialog !== dialog || current.libraryOwner !== old || libraryAction !== old || !old.isCurrent) {
                replacement.cancel()
                return null
            }
            if (!mutableState.compareAndSet(current, current.copy(dialog = null, libraryOwner = replacement))) continue
            libraryAction = replacement
            old.cancel()
            return replacement
        }
    }

    private suspend fun addFavorite(parent: Manga, action: HistoryLibraryAction, request: Long) {
        if (!action.validate(getCategories()) || request != libraryRequest) return
        val default = action.defaultCategory.toLong()
        val automatic = action.references?.isCurrent() == true &&
            (default == 0L || action.categories.isEmpty() || action.categories.any { it.id == default })
        if (automatic) {
            val selected = if (default > 0L &&
                action.categories.any { it.id == default }
            ) {
                setOf(default)
            } else {
                emptySet()
            }
            commitFavorite(parent, action, selected, true, state.value.dialog)
        } else {
            publishLibraryDialog(
                action,
                request,
                Dialog.ChangeCategory(
                    parent,
                    action.categories.mapAsCheckboxState { it.id in action.memberships }.toImmutableList(),
                    action,
                ),
            )
        }
    }

    private fun publishLibraryDialog(action: HistoryLibraryAction, request: Long, dialog: Dialog) {
        mutableState.update {
            if (it.libraryOwner === action &&
                libraryAction === action &&
                request == libraryRequest &&
                action.isCurrent
            ) {
                it.copy(dialog = dialog)
            } else {
                it
            }
        }
    }

    fun confirmCategories(dialog: Dialog.ChangeCategory, include: List<Long>) {
        if (state.value.dialog !== dialog) return
        val action = dialog.action ?: return
        screenModelScope.launchIO {
            contentContext.mutate(action.selection, isCurrent = { action.isCurrent && libraryAction === action }) {
                commitFavorite(dialog.manga, action, include.toSet(), false, dialog)
            }
        }
    }

    private suspend fun commitFavorite(
        parent: Manga,
        action: HistoryLibraryAction,
        include: Set<Long>,
        usingDefault: Boolean,
        dialog: Dialog?,
    ) {
        val result = try {
            action.confirm(
                include,
                getCategories(),
                usingDefault,
                if (usingDefault) libraryPreferences.defaultMangaCategory().get() else action.defaultCategory,
                { if (usingDefault) libraryPreferences.defaultMangaCategory().get() else action.defaultCategory },
            )
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (action.isCurrent && libraryAction === action) {
                mutableState.update {
                    if (it.dialog === dialog &&
                        it.libraryOwner === action &&
                        libraryAction === action &&
                        action.isCurrent
                    ) {
                        it.copy(
                            dialog = Dialog.ChangeCategory(
                                parent,
                                action.categories.mapAsCheckboxState { it.id in include }.toImmutableList(),
                                action,
                            ),
                        )
                    } else {
                        it
                    }
                }
            } else if (!action.isCurrent) {
                mutableState.update { if (it.dialog === dialog) it.copy(dialog = null) else it }
            }
            _events.send(Event.InternalError)
            return
        }
        if (!result) {
            if (!action.isCurrent) {
                mutableState.update { if (it.dialog === dialog) it.copy(dialog = null) else it }
            }
            _events.send(Event.InternalError)
            return
        }
        mutableState.update { if (it.dialog === dialog) it.copy(dialog = null) else it }
        if (action.allowsLegacyEffects &&
            !action.favorite &&
            !getIncognitoState.await(parent.source) &&
            action.context.validate(action.selection)
        ) {
            addTracks.bindEnhancedTrackers(parent, sourceManager.getOrStub(parent.source), isCurrent = {
                !getIncognitoState.await(parent.source) &&
                    action.isCurrent &&
                    action.context.validate(action.selection)
            })
        }
    }

    fun showMigrateDialog(dialog: Dialog.DuplicateManga) {
        val action = dialog.action ?: return
        if (state.value.dialog !== dialog || action.isPrivate || !action.isCurrent) return
        screenModelScope.launchIO {
            val selection = duplicateSelection(dialog) ?: return@launchIO
            if (!duplicateDispatchCurrent(dialog, selection)) return@launchIO
            lateinit var destination: Dialog.Migrate
            fun current() = state.value.dialog === destination &&
                state.value.libraryOwner === action &&
                libraryAction === action &&
                action.isCurrent &&
                !selection.isPrivate &&
                contentContext.current(selection)
            val entry = MigrationEntry(
                requireNotNull(dialog.duplicateIdentity),
                action.identity,
                ::current,
                { current() && contentContext.validate(selection, ::current) && current() },
            ).ownedBy {
                state.value.dialog === destination && state.value.libraryOwner === action && libraryAction === action
            }
            destination = Dialog.Migrate(dialog.manga, dialog.duplicate, entry)
            mutableState.update {
                if (it.dialog === dialog &&
                    it.libraryOwner === action &&
                    libraryAction === action &&
                    action.isCurrent
                ) {
                    it.copy(dialog = destination)
                } else {
                    it
                }
            }
        }
    }

    fun leaveForCategories(dialog: Dialog.ChangeCategory, navigate: () -> Unit) {
        val action = dialog.action ?: return
        if (state.value.dialog !== dialog || !action.isCurrent) return
        screenModelScope.launch {
            if (action.validate(getCategories()) &&
                action.isCurrent &&
                state.value.dialog === dialog &&
                dismissLibraryDialog(dialog)
            ) {
                navigate()
            }
        }
    }

    fun openDuplicate(dialog: Dialog.DuplicateManga, navigate: () -> Unit) {
        val action = dialog.action ?: return
        if (state.value.dialog !== dialog || action.isPrivate || !action.isCurrent) return
        screenModelScope.launch {
            val selection = duplicateSelection(dialog) ?: return@launch
            if (duplicateDispatchCurrent(dialog, selection) && dismissLibraryDialog(dialog)) {
                navigate()
            }
        }
    }

    @Immutable
    data class State(
        val libraryOwner: HistoryLibraryAction? = null,
        val childDeletion: HistoryDeletionDecision? = null,
        val titleDeletion: HistoryDeletionDecision? = null,
        val stackDeletion: HistoryDeletionDecision? = null,
        val searchQuery: String? = null,
        val list: List<MangaHistoryUiModel>? = null,
        val dialog: Dialog? = null,
    )

    sealed interface Dialog {
        data class DeleteAll(
            val deletion: HistoryDeletionDecision? = null,
            internal val gate: SecondaryRouteGate? = null,
        ) : Dialog
        data class Delete(
            val history: MangaHistoryWithRelations,
            val childDeletion: HistoryDeletionDecision? = null,
            val titleDeletion: HistoryDeletionDecision? = null,
            internal val gate: SecondaryRouteGate? = null,
        ) : Dialog
        data class DuplicateManga(
            val manga: Manga,
            val duplicate: Manga,
            val action: HistoryLibraryAction? = null,
            val duplicateIdentity: SecondaryContentIdentity? = null,
        ) : Dialog
        data class ChangeCategory(
            val manga: Manga,
            val initialSelection: ImmutableList<CheckboxState<Category>>,
            val action: HistoryLibraryAction? = null,
        ) : Dialog
        data class Migrate(val newManga: Manga, val oldManga: Manga, val entry: MigrationEntry) : Dialog
    }

    sealed interface Event {
        data class OpenChapter(val chapter: Chapter?) : Event
        data object InternalError : Event
        data object HistoryCleared : Event
        data object HistoryPending : Event
    }
}
