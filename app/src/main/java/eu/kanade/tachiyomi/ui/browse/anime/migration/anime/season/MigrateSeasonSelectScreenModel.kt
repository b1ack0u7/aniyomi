package eu.kanade.tachiyomi.ui.browse.anime.migration.anime.season

import android.content.res.Configuration
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.core.preference.asState
import eu.kanade.domain.entries.anime.model.toDomainAnime
import eu.kanade.domain.entries.anime.model.toSAnime
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.BrowseResult
import eu.kanade.domain.sync.MigrationEntry
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.presentation.util.ioCoroutineScope
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.ui.library.WeakIdentityMap
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.interactor.NetworkToLocalAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class MigrateSeasonSelectScreenModel(
    private val anime: Anime,
    sourceManager: AnimeSourceManager = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val networkToLocalAnime: NetworkToLocalAnime = Injekt.get(),
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
) : StateScreenModel<MigrateSeasonSelectScreenModel.State>(State()) {

    private val mutationGate = SecondaryRouteGate(
        privateNow = { getIncognitoState.await(anime.source) },
        allowScoped = true,
    ).watch(screenModelScope, getIncognitoState.subscribe(anime.source)).also {
        it.observeIdentity(anime.id, anime.source, anime.url)
    }

    private val context = SecondaryContentContext(
        Stack.ANIME,
        screenModelScope,
        getIncognitoState::await,
        getIncognitoState::subscribe,
    )
    private val origins = WeakIdentityMap<Anime, SecondaryContentContext.Selection>()
    private val destinations = WeakIdentityMap<Anime, SecondaryContentContext.Selection>()

    suspend fun observeMigrationOrigin(old: Anime): Boolean {
        origins[old]?.let { return context.current(it) }
        if (getIncognitoState.await(old.source)) return false
        val identity = SecondaryContentRows.identity(Stack.ANIME, old.id, old.source, old.url)
        if (!SecondaryContentRows.current(Stack.ANIME, listOf(identity)) ||
            !context.observe(listOf(identity))
        ) {
            return false
        }
        val selection = context.capture(listOf(identity), reportBlocked = false) ?: return false
        if (selection.isPrivate || !context.validate(selection)) return false
        origins[old] = selection
        return true
    }

    override fun onDispose() {
        context.close()
        mutationGate.close()
        super.onDispose()
    }

    var displayMode by sourcePreferences.sourceDisplayMode().asState(screenModelScope)
    val source = sourceManager.getOrStub(anime.source)

    fun getColumnsPreference(orientation: Int): GridCells {
        val isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        val columns = if (isLandscape) {
            libraryPreferences.animeLandscapeColumns()
        } else {
            libraryPreferences.animePortraitColumns()
        }.get()
        return if (columns == 0) GridCells.Adaptive(128.dp) else GridCells.Fixed(columns)
    }

    private val hideInLibraryItems = sourcePreferences.hideInAnimeLibraryItems().get()
    val seasonPagerFlowFlow = flow { emit(anime) }
        .map { anime ->
            Pager(
                config = PagingConfig(pageSize = 25),
                pagingSourceFactory = {
                    SeasonListPagingSource {
                        check(mutationGate.allow() && observeMigrationOrigin(anime))
                        val origin = requireNotNull(origins[anime])
                        check(context.validate(origin) && context.current(origin))
                        source.getSeasonList(anime.toSAnime()).also {
                            check(mutationGate.allow() && context.validate(origin) && context.current(origin))
                        }
                    }
                },
            ).flow.map { pagingData ->
                pagingData.map {
                    check(mutationGate.allow()) { "Season migration requires incorporation" }
                    networkToLocalAnime.await(it.toDomainAnime(anime.source)) { mutationGate.allow() }
                        .let { localAnime -> getAnime.subscribe(localAnime.url, localAnime.source) }
                        .filterNotNull()
                        .map { row ->
                            val shown = row.copy()
                            val identity = SecondaryContentRows.identity(Stack.ANIME, shown.id, shown.source, shown.url)
                            if (context.observe(listOf(identity))) {
                                context.capture(listOf(identity), reportBlocked = false)?.let { selection ->
                                    if (!selection.isPrivate &&
                                        context.validate(selection)
                                    ) {
                                        destinations[shown] = selection
                                    }
                                }
                            }
                            BrowseResult(shown)
                        }
                        .stateIn(ioCoroutineScope)
                }
                    .filter { !hideInLibraryItems || !it.value.entry.favorite }
            }
                .cachedIn(ioCoroutineScope)
        }
        .stateIn(ioCoroutineScope, SharingStarted.Lazily, emptyFlow())

    private class SeasonListPagingSource(
        private val loadSeasonList: suspend () -> List<SAnime>,
    ) : PagingSource<Int, SAnime>() {
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, SAnime> {
            return try {
                val seasonList = loadSeasonList()

                LoadResult.Page(
                    data = seasonList,
                    prevKey = null,
                    nextKey = null,
                )
            } catch (e: Exception) {
                LoadResult.Error(e)
            }
        }

        override fun getRefreshKey(state: PagingState<Int, SAnime>): Int? {
            return null
        }
    }

    fun dismissDialog(dialog: Dialog) {
        mutableState.update { if (it.dialog === dialog) it.copy(dialog = null) else it }
    }

    fun showMigration(old: Anime, new: Anime) {
        val origin = origins[old] ?: return
        val destination = destinations[new] ?: return
        if (!context.current(origin) || !context.current(destination)) return
        val previous = state.value.dialog
        screenModelScope.launchIO {
            val selection = context.combineSelections(listOf(origin, destination)) ?: return@launchIO
            if (selection.isPrivate || !context.validate(selection) || !context.current(selection)) return@launchIO
            lateinit var dialog: Dialog.Migrate
            fun current() = state.value.dialog === dialog && context.current(selection) && mutationGate.allow()
            val entry = MigrationEntry(
                origin.identities.single(),
                destination.identities.single(),
                ::current,
                { current() && context.validate(selection) && current() },
            )
            entry.ownedBy { state.value.dialog === dialog }
            dialog = Dialog.Migrate(new, old, entry)
            mutableState.update {
                if (it.dialog === previous && context.current(selection)) it.copy(dialog = dialog) else it
            }
        }
    }

    sealed interface Dialog {
        data class Migrate(val newAnime: Anime, val oldAnime: Anime, val entry: MigrationEntry) : Dialog
    }

    @Immutable
    data class State(
        val dialog: Dialog? = null,
    )
}
