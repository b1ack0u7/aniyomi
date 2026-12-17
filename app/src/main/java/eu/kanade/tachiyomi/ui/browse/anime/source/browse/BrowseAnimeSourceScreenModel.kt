package eu.kanade.tachiyomi.ui.browse.anime.source.browse

import android.content.res.Configuration
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.core.preference.asState
import eu.kanade.domain.entries.anime.model.toDomainAnime
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.BrowseLibraryAction
import eu.kanade.domain.sync.BrowseLibraryEffects
import eu.kanade.domain.sync.BrowseResult
import eu.kanade.domain.sync.BrowseResultLifetime
import eu.kanade.domain.sync.CategoryReferenceUse
import eu.kanade.domain.sync.MigrationEntry
import eu.kanade.domain.sync.NotificationContentRows
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showSecondaryRouteBlocked
import eu.kanade.domain.track.anime.interactor.AddAnimeTracks
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.ui.library.WeakIdentityMap
import eu.kanade.tachiyomi.util.source.copyStatesFrom
import eu.kanade.tachiyomi.util.source.mapWithLatestScope
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.interactor.GetDuplicateLibraryAnime
import tachiyomi.domain.entries.anime.interactor.NetworkToLocalAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.interactor.GetRemoteAnime
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import eu.kanade.tachiyomi.animesource.model.AnimeFilter as AnimeSourceModelFilter

class BrowseAnimeSourceScreenModel(
    private val sourceId: Long,
    listingQuery: String?,
    sourceManager: AnimeSourceManager = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val getRemoteAnime: GetRemoteAnime = Injekt.get(),
    private val getDuplicateAnimelibAnime: GetDuplicateLibraryAnime = Injekt.get(),
    private val getCategories: GetAnimeCategories = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val networkToLocalAnime: NetworkToLocalAnime = Injekt.get(),
    private val addTracks: AddAnimeTracks = Injekt.get(),
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
) : StateScreenModel<BrowseAnimeSourceScreenModel.State>(State(Listing.valueOf(listingQuery))) {

    var displayMode by sourcePreferences.sourceDisplayMode().asState(screenModelScope)

    val source = sourceManager.getOrStub(sourceId)

    private val contentContext = SecondaryContentContext(
        Stack.ANIME,
        screenModelScope,
        getIncognitoState::await,
        getIncognitoState::subscribe,
    )
    private val results = BrowseResultLifetime()
    private val observations = WeakIdentityMap<Anime, BrowseLibraryAction>()
    private val migrationOrigins = WeakIdentityMap<Anime, SecondaryContentContext.Selection>()
    private val leases = WeakIdentityMap<Anime, BrowseResultLifetime.Lease>()

    @Volatile
    private var libraryAction: BrowseLibraryAction? = null

    override fun onDispose() {
        results.close()
        libraryAction?.cancel()
        contentContext.close()
        super.onDispose()
    }

    private fun invalidateResults(preserveFilter: Dialog.Filter? = null) {
        results.close()
        libraryAction?.cancel()
        mutableState.update {
            it.copy(
                dialog = preserveFilter?.takeIf { filter -> filter === it.dialog },
                libraryOwner = null,
                resultGeneration = it.resultGeneration + 1,
            )
        }
    }

    init {
        if (source is AnimeCatalogueSource) {
            mutableState.update {
                var query: String? = null
                var listing = it.listing

                if (listing is Listing.Search) {
                    query = listing.query
                    listing = Listing.Search(query, source.getFilterList())
                }

                it.copy(
                    listing = listing,
                    filters = source.getFilterList(),
                    toolbarQuery = query,
                )
            }
        }

        if (!getIncognitoState.await(source.id)) {
            sourcePreferences.lastUsedAnimeSource().set(source.id)
        }
    }

    /**
     * Flow of Pager flow tied to [State.listing]
     */
    private val hideInLibraryItems = sourcePreferences.hideInAnimeLibraryItems().get()
    private val sharedCategories = combine(
        contentContext.updates,
        getCategories.subscribe(),
        CategoryReferenceSafety.changes(Stack.ANIME),
        CategoryReferenceSafety.availabilityChanges(Stack.ANIME),
    ) { _, categories, _, _ ->
        categories.filterNot { it.isSystemCategory } to SecondaryContentRows.categoryLifetimes(Stack.ANIME)
    }.shareIn(screenModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)
    val animePagerFlowFlow = state.map { it.listing to it.resultGeneration }
        .distinctUntilChanged()
        .mapWithLatestScope { (listing, _) ->
            val listingScope = this
            Pager(PagingConfig(pageSize = 25)) {
                getRemoteAnime.subscribe(sourceId, listing.query ?: "", listing.filters)
            }.flow.map { pagingData ->
                val lease = results.replace()
                libraryAction?.cancel()
                mutableState.update {
                    when (it.dialog) {
                        is Dialog.RemoveAnime, is Dialog.AddDuplicateAnime, is Dialog.ChangeAnimeCategory ->
                            it.copy(dialog = null, libraryOwner = null)
                        else -> it
                    }
                }
                pagingData.map { remote ->
                    // Catalog insertion is public cache work; a favorite callback never creates a row.
                    val local = networkToLocalAnime.await(remote.toDomainAnime(sourceId))
                    var shownOwner: Any? = null
                    getAnime.subscribe(local.url, local.source)
                        .combine(sharedCategories) { row, (categories, lifetimes) ->
                            shownOwner = Any()
                            val rowOwner = shownOwner
                            val current = row ?: return@combine BrowseResult(local.copy())
                            val identity = SecondaryContentRows.identity(
                                Stack.ANIME,
                                current.id,
                                current.source,
                                current.url,
                            )
                            if (!lease.isCurrent ||
                                !SecondaryContentRows.current(Stack.ANIME, listOf(identity)) ||
                                !contentContext.observe(listOf(identity)) ||
                                !contentContext.observeCategories(lifetimes)
                            ) {
                                return@combine BrowseResult(current.copy())
                            }
                            val selection = contentContext.capture(listOf(identity), reportBlocked = false)
                                ?: return@combine BrowseResult(current.copy())
                            val edit = contentContext.project(identity)
                            val shown = current.copy(favorite = edit?.favorite ?: current.favorite)
                            val memberships = edit?.memberships ?: getCategories.await(current.id).map { it.id }.toSet()
                            val references = CategoryReferenceUse.capture(Stack.ANIME)
                            val default = if (references != null) {
                                libraryPreferences.defaultAnimeCategory().get()
                            } else {
                                -1
                            }
                            observations[shown] = BrowseLibraryAction(
                                contentContext, selection, Stack.ANIME, categories, lifetimes, memberships,
                                shown.favorite, references, default,
                                { lease.isCurrent && shownOwner === rowOwner },
                            )
                            leases[shown] = lease
                            BrowseResult(shown)
                        }
                        .stateIn(listingScope, SharingStarted.WhileSubscribed(5_000), BrowseResult(local.copy()))
                }.filter { !hideInLibraryItems || !it.value.entry.favorite }
            }
                .cachedIn(listingScope)
        }
        .stateIn(screenModelScope, SharingStarted.Lazily, emptyFlow())

    fun getColumnsPreference(orientation: Int): GridCells {
        val isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        val columns = if (isLandscape) {
            libraryPreferences.animeLandscapeColumns()
        } else {
            libraryPreferences.animePortraitColumns()
        }.get()
        return if (columns == 0) GridCells.Adaptive(128.dp) else GridCells.Fixed(columns)
    }

    // returns the number from the size slider
    fun getColumnsPreferenceForCurrentOrientation(orientation: Int): Int {
        val isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        return if (isLandscape) {
            libraryPreferences.animeLandscapeColumns()
        } else {
            libraryPreferences.animePortraitColumns()
        }.get()
    }

    fun resetFilters() {
        if (source !is AnimeCatalogueSource) return

        mutableState.update { it.copy(filters = source.getFilterList()) }
    }

    fun setListing(listing: Listing) {
        invalidateResults()
        mutableState.update { it.copy(listing = listing, toolbarQuery = null) }
    }

    fun resetFilters(dialog: Dialog.Filter) {
        if (state.value.dialog !== dialog || source !is AnimeCatalogueSource) return
        dialog.filters = source.getFilterList()
        invalidateResults(dialog)
    }

    fun setFilters(dialog: Dialog.Filter, filters: AnimeFilterList) {
        if (state.value.dialog !== dialog || dialog.filters !== filters || source !is AnimeCatalogueSource) return
        dialog.filters = source.getFilterList().copyStatesFrom(filters)
        invalidateResults(dialog)
    }

    fun applyFilters(dialog: Dialog.Filter) {
        if (state.value.dialog !== dialog || source !is AnimeCatalogueSource) return
        val applied = source.getFilterList().copyStatesFrom(dialog.filters)
        mutableState.update {
            if (it.dialog === dialog) it.copy(filters = applied) else it
        }
        if (state.value.dialog !== dialog) return
        search(filters = applied)
    }

    fun search(query: String? = null, filters: AnimeFilterList? = null) {
        invalidateResults()
        if (source !is AnimeCatalogueSource) return

        val input = state.value.listing as? Listing.Search
            ?: Listing.Search(query = null, filters = source.getFilterList())

        mutableState.update {
            it.copy(
                listing = input.copy(
                    query = query ?: input.query,
                    filters = filters?.let { source.getFilterList().copyStatesFrom(it) } ?: input.filters,
                ),
                toolbarQuery = query ?: input.query,
            )
        }
    }

    fun searchGenre(genreName: String) {
        invalidateResults()
        if (source !is AnimeCatalogueSource) return

        val defaultFilters = source.getFilterList()
        var genreExists = false

        filter@ for (sourceFilter in defaultFilters) {
            if (sourceFilter is AnimeSourceModelFilter.Group<*>) {
                for (filter in sourceFilter.state) {
                    if (filter is AnimeSourceModelFilter<*> && filter.name.equals(genreName, true)) {
                        when (filter) {
                            is AnimeSourceModelFilter.TriState -> filter.state = 1
                            is AnimeSourceModelFilter.CheckBox -> filter.state = true
                            else -> {}
                        }
                        genreExists = true
                        break@filter
                    }
                }
            } else if (sourceFilter is AnimeSourceModelFilter.Select<*>) {
                val index = sourceFilter.values.filterIsInstance<String>()
                    .indexOfFirst { it.equals(genreName, true) }

                if (index != -1) {
                    sourceFilter.state = index
                    genreExists = true
                    break
                }
            }
        }
        mutableState.update {
            val listing = if (genreExists) {
                Listing.Search(query = null, filters = defaultFilters)
            } else {
                Listing.Search(query = genreName, filters = defaultFilters)
            }
            it.copy(
                filters = source.getFilterList().copyStatesFrom(defaultFilters),
                listing = listing,
                toolbarQuery = listing.query,
            )
        }
    }

    suspend fun navigation(parent: Anime): eu.kanade.presentation.util.Screen? {
        val action = observations[parent] ?: return null
        if (!action.validate(getCategories())) return null
        return eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen(parent.id, true)
    }

    fun favoriteClicked(parent: Anime) {
        val observed = observations[parent] ?: return
        val lease = leases[parent] ?: return
        if (!observed.isCurrent || !lease.isCurrent) return
        val action = observed.decision { lease.isCurrent }
        libraryAction?.cancel()
        libraryAction = action
        mutableState.update { it.copy(dialog = null, libraryOwner = action) }
        screenModelScope.launchIO {
            contentContext.mutate(action.selection, isCurrent = { action.isCurrent && libraryAction === action }) {
                if (!action.validate(getCategories()) || libraryAction !== action) return@mutate
                if (parent.favorite) {
                    publish(action, Dialog.RemoveAnime(parent, action))
                    return@mutate
                }
                val candidate = if (action.isPrivate) null else getDuplicateAnimelibAnime.await(parent).firstOrNull()
                if (candidate != null && getIncognitoState.await(candidate.source)) {
                    showSecondaryRouteBlocked()
                    return@mutate
                }
                val duplicate = candidate?.let { SecondaryContentRows.observeAnimeDuplicate(it) }
                if (!action.validate(getCategories()) || libraryAction !== action) return@mutate
                if (duplicate != null) {
                    if (!contentContext.observeFor(action.selection, listOf(duplicate.second)) {
                            action.isCurrent && libraryAction === action
                        } ||
                        getIncognitoState.await(duplicate.first.source)
                    ) {
                        showSecondaryRouteBlocked()
                        return@mutate
                    }
                    publish(action, Dialog.AddDuplicateAnime(parent, duplicate.first, action, duplicate.second))
                } else {
                    offerCategories(parent, action)
                }
            }
        }
    }

    private fun publish(action: BrowseLibraryAction, dialog: Dialog) {
        mutableState.update {
            if (it.libraryOwner === action && libraryAction === action && action.isCurrent) {
                it.copy(dialog = dialog)
            } else {
                it
            }
        }
    }

    private suspend fun offerCategories(parent: Anime, action: BrowseLibraryAction) {
        if (!action.validate(getCategories()) || libraryAction !== action) return
        val default = action.defaultCategory.toLong()
        if (action.references?.isCurrent() == true &&
            (default == 0L || action.categories.isEmpty() || action.categories.any { it.id == default })
        ) {
            commit(parent, action, if (default > 0) setOf(default) else emptySet(), true, true, state.value.dialog)
        } else {
            publish(
                action,
                Dialog.ChangeAnimeCategory(
                    parent,
                    action.categories.mapAsCheckboxState { it.id in action.memberships }.toImmutableList(),
                    action,
                ),
            )
        }
    }

    private suspend fun validDuplicate(dialog: Dialog.AddDuplicateAnime): Boolean {
        val identity = dialog.duplicateIdentity ?: return false
        val action = dialog.action ?: return false
        return state.value.dialog === dialog &&
            action.isCurrent &&
            !getIncognitoState.await(identity.sourceId) &&
            SecondaryContentRows.current(Stack.ANIME, listOf(identity)) &&
            action.validate(getCategories()) &&
            state.value.dialog === dialog &&
            action.isCurrent &&
            !getIncognitoState.await(identity.sourceId)
    }

    private suspend fun duplicateSelection(
        dialog: Dialog.AddDuplicateAnime,
    ): SecondaryContentContext.Selection? {
        val action = dialog.action ?: return null
        val duplicate = dialog.duplicateIdentity ?: return null
        if (!validDuplicate(dialog)) return null
        val selection = contentContext.capture(listOf(action.identity, duplicate), reportBlocked = false) ?: return null
        return selection.takeIf { contentContext.validate(it) }
    }

    private fun duplicateDispatchCurrent(
        dialog: Dialog.AddDuplicateAnime,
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
            NotificationContentRows.dispatchCurrent(Stack.ANIME, selection.identities, ::current)
        } &&
            current()
    }

    private fun handoffDuplicate(dialog: Dialog.AddDuplicateAnime): BrowseLibraryAction? {
        val old = dialog.action ?: return null
        val replacement = old.decision()
        while (true) {
            val current = mutableState.value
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

    fun confirmDuplicate(dialog: Dialog.AddDuplicateAnime) {
        val action = dialog.action ?: return
        if (state.value.dialog !== dialog || !action.isCurrent) return
        screenModelScope.launch {
            contentContext.mutate(action.selection, isCurrent = { action.isCurrent && libraryAction === action }) {
                val selection = duplicateSelection(dialog) ?: return@mutate
                if (!duplicateDispatchCurrent(dialog, selection)) return@mutate
                val replacement = handoffDuplicate(dialog) ?: return@mutate
                offerCategories(dialog.anime, replacement)
            }
        }
    }

    fun openDuplicate(dialog: Dialog.AddDuplicateAnime, navigate: () -> Unit) {
        screenModelScope.launch {
            val selection = duplicateSelection(dialog) ?: return@launch
            if (duplicateDispatchCurrent(dialog, selection) && dismissDialog(dialog)) navigate()
        }
    }

    fun leaveForCategories(dialog: Dialog.ChangeAnimeCategory, navigate: () -> Unit) {
        val action = dialog.action ?: return
        if (state.value.dialog !== dialog) {
            showSecondaryRouteBlocked()
            return
        }
        screenModelScope.launch {
            if (action.validate(getCategories()) && dismissDialog(dialog)) navigate()
        }
    }

    fun confirmRemoval(dialog: Dialog.RemoveAnime) {
        val action = dialog.action ?: return
        if (state.value.dialog !== dialog || !action.isCurrent) return
        screenModelScope.launchIO {
            contentContext.mutate(action.selection, isCurrent = { action.isCurrent && libraryAction === action }) {
                commit(dialog.anime, action, action.memberships, false, false, dialog)
            }
        }
    }

    fun confirmCategories(dialog: Dialog.ChangeAnimeCategory, include: List<Long>) {
        val action = dialog.action ?: return
        if (state.value.dialog !== dialog || !action.isCurrent) return
        screenModelScope.launchIO {
            contentContext.mutate(action.selection, isCurrent = { action.isCurrent && libraryAction === action }) {
                commit(dialog.anime, action, include.toSet(), true, false, dialog)
            }
        }
    }

    private suspend fun commit(
        parent: Anime,
        action: BrowseLibraryAction,
        included: Set<Long>,
        targetFavorite: Boolean,
        usingDefault: Boolean,
        dialog: Dialog?,
    ) {
        if (libraryAction !== action || state.value.libraryOwner !== action || state.value.dialog !== dialog) return
        val accepted = try {
            action.confirm(
                included,
                targetFavorite,
                getCategories(),
                usingDefault,
                if (usingDefault) libraryPreferences.defaultAnimeCategory().get() else action.defaultCategory,
                { if (usingDefault) libraryPreferences.defaultAnimeCategory().get() else action.defaultCategory },
            )
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            false
        }
        if (!accepted) {
            showSecondaryRouteBlocked()
            return
        }
        mutableState.update { if (it.dialog === dialog) it.copy(dialog = null) else it }
        if (action.allowsLegacyEffects &&
            action.isCurrent &&
            contentContext.validate(action.selection) &&
            BrowseLibraryEffects.applyAnime(action, parent.copy(favorite = targetFavorite)) &&
            targetFavorite &&
            !getIncognitoState.await(parent.source) &&
            action.isCurrent &&
            contentContext.validate(action.selection)
        ) {
            addTracks.bindEnhancedTrackers(parent, source, isCurrent = {
                !getIncognitoState.await(parent.source) &&
                    action.isCurrent &&
                    contentContext.validate(action.selection)
            })
        }
    }

    suspend fun getCategories(): List<Category> = getCategories.subscribe().firstOrNull()
        ?.filterNot { it.isSystemCategory }.orEmpty()

    fun dismissDialog(dialog: Dialog?): Boolean {
        if (dialog == null) return false
        while (true) {
            val current = mutableState.value
            if (current.dialog !== dialog) return false
            if (!mutableState.compareAndSet(current, current.copy(dialog = null, libraryOwner = null))) continue
            when (dialog) {
                is Dialog.RemoveAnime -> dialog.action?.cancel()
                is Dialog.AddDuplicateAnime -> dialog.action?.cancel()
                is Dialog.ChangeAnimeCategory -> dialog.action?.cancel()
                else -> {}
            }
            return true
        }
    }

    fun openFilterSheet() {
        if (source !is AnimeCatalogueSource) return
        libraryAction?.cancel()
        val dialog = Dialog.Filter(source.getFilterList().copyStatesFrom(state.value.filters))
        mutableState.update { it.copy(dialog = dialog, libraryOwner = null) }
    }

    fun setDialog(dialog: Dialog?) {
        when (dialog) {
            is Dialog.Filter -> showSecondaryRouteBlocked()
            null -> Unit
            is Dialog.Migrate -> showSecondaryRouteBlocked()
            else -> showSecondaryRouteBlocked()
        }
    }

    suspend fun observeMigrationOrigin(parent: Anime): Boolean {
        migrationOrigins[parent]?.let { return contentContext.current(it) }
        if (getIncognitoState.await(parent.source)) return false
        val identity = SecondaryContentRows.identity(Stack.ANIME, parent.id, parent.source, parent.url)
        if (!SecondaryContentRows.current(Stack.ANIME, listOf(identity)) ||
            !contentContext.observe(listOf(identity))
        ) {
            return false
        }
        val selection = contentContext.capture(listOf(identity), reportBlocked = false) ?: return false
        if (selection.isPrivate || !contentContext.validate(selection)) return false
        migrationOrigins[parent] = selection
        return true
    }

    fun showMigration(old: Anime, new: Anime) {
        val origin = migrationOrigins[old] ?: return
        val action = observations[new] ?: return
        val lease = leases[new] ?: return
        if (origin.isPrivate ||
            action.isPrivate ||
            !action.isCurrent ||
            !lease.isCurrent ||
            !contentContext.current(origin)
        ) {
            return
        }
        val previousDialog = state.value.dialog
        val previousAction = libraryAction
        val previousGeneration = state.value.resultGeneration
        screenModelScope.launchIO {
            val selection = contentContext.combineSelections(listOf(origin, action.selection)) ?: return@launchIO
            fun openCurrent() = lease.isCurrent &&
                state.value.resultGeneration == previousGeneration &&
                contentContext.current(selection) &&
                !selection.isPrivate
            if (!contentContext.validate(selection, ::openCurrent) || !openCurrent()) return@launchIO
            if (!NotificationContentRows.dispatchCurrent(Stack.ANIME, selection.identities, ::openCurrent)) {
                return@launchIO
            }
            lateinit var destination: Dialog.Migrate
            fun entryCurrent() = contentContext.current(selection) &&
                !selection.isPrivate &&
                state.value.dialog === destination
            val entry = MigrationEntry(
                origin.identities.single(),
                action.identity,
                ::entryCurrent,
                { entryCurrent() && contentContext.validate(selection, ::entryCurrent) && entryCurrent() },
            ).ownedBy { state.value.dialog === destination }
            destination = Dialog.Migrate(new, old, entry)
            mutableState.update {
                if (openCurrent() && it.dialog === previousDialog && libraryAction === previousAction) {
                    it.copy(dialog = destination)
                } else {
                    it
                }
            }
        }
    }

    fun showMigrateDialog(dialog: Dialog.AddDuplicateAnime) {
        val action = dialog.action ?: return
        if (action.isPrivate || !action.isCurrent || state.value.dialog !== dialog) return
        screenModelScope.launch {
            val selection = duplicateSelection(dialog) ?: return@launch
            if (!duplicateDispatchCurrent(dialog, selection)) return@launch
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
            destination = Dialog.Migrate(dialog.anime, dialog.duplicate, entry)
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

    fun setToolbarQuery(query: String?) {
        mutableState.update { it.copy(toolbarQuery = query) }
    }

    sealed class Listing(open val query: String?, open val filters: AnimeFilterList) {
        data object Popular : Listing(
            query = GetRemoteAnime.QUERY_POPULAR,
            filters = AnimeFilterList(),
        )
        data object Latest : Listing(
            query = GetRemoteAnime.QUERY_LATEST,
            filters = AnimeFilterList(),
        )
        data class Search(override val query: String?, override val filters: AnimeFilterList) : Listing(
            query = query,
            filters = filters,
        )

        companion object {
            fun valueOf(query: String?): Listing {
                return when (query) {
                    GetRemoteAnime.QUERY_POPULAR -> Popular
                    GetRemoteAnime.QUERY_LATEST -> Latest
                    else -> Search(query = query, filters = AnimeFilterList()) // filters are filled in later
                }
            }
        }
    }

    sealed interface Dialog {
        class Filter(filters: AnimeFilterList) : Dialog {
            var filters: AnimeFilterList = filters
                internal set
        }
        data class RemoveAnime(val anime: Anime, val action: BrowseLibraryAction? = null) : Dialog
        data class AddDuplicateAnime(
            val anime: Anime,
            val duplicate: Anime,
            val action: BrowseLibraryAction? = null,
            val duplicateIdentity: SecondaryContentIdentity? = null,
        ) : Dialog
        data class ChangeAnimeCategory(
            val anime: Anime,
            val initialSelection: ImmutableList<CheckboxState.State<Category>>,
            val action: BrowseLibraryAction? = null,
        ) : Dialog
        data class Migrate(val newAnime: Anime, val oldAnime: Anime, val entry: MigrationEntry? = null) : Dialog
    }

    @Immutable
    data class State(
        val listing: Listing,
        val filters: AnimeFilterList = AnimeFilterList(),
        val toolbarQuery: String? = null,
        val resultGeneration: Long = 0,
        val dialog: Dialog? = null,
        val libraryOwner: BrowseLibraryAction? = null,
    ) {
        val isUserQuery get() = listing is Listing.Search && !listing.query.isNullOrEmpty()
    }
}
