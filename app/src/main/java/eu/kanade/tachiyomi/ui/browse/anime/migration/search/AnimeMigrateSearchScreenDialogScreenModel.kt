package eu.kanade.tachiyomi.ui.browse.anime.migration.search

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.sync.MigrationEntry
import eu.kanade.domain.sync.NotificationContentRows
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.SecondaryContentSnapshotExpiredException
import eu.kanade.tachiyomi.ui.library.WeakIdentityMap
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AnimeMigrateSearchScreenDialogScreenModel(
    val animeId: Long,
    private val getAnime: GetAnime = Injekt.get(),
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
) : StateScreenModel<AnimeMigrateSearchScreenDialogScreenModel.State>(State()) {

    private val contentContext = SecondaryContentContext(
        Stack.ANIME,
        screenModelScope,
        getIncognitoState::await,
        getIncognitoState::subscribe,
    )
    private val origins = WeakIdentityMap<Anime, SecondaryContentContext.Selection>()
    private val destinations = WeakIdentityMap<Anime, SecondaryContentContext.Selection>()

    init {
        screenModelScope.launch {
            val anime = getAnime.await(animeId) ?: return@launch
            mutableState.update {
                it.copy(anime = anime)
            }
            observeMigrationOrigin(anime)
        }
    }

    @Composable
    fun getAnime(initialAnime: Anime): androidx.compose.runtime.State<Anime> {
        val state = remember(initialAnime.url, initialAnime.source) {
            // Referential equality keeps each copied observation distinct for WeakIdentityMap lookup.
            mutableStateOf(initialAnime, referentialEqualityPolicy())
        }
        LaunchedEffect(initialAnime.url, initialAnime.source) {
            getAnime.subscribe(initialAnime.url, initialAnime.source)
                .filterNotNull()
                .collectLatest { row ->
                    state.value = observeDestination(row)
                }
        }
        return state
    }

    suspend fun observeMigrationOrigin(parent: Anime): Boolean {
        origins[parent]?.let { if (contentContext.current(it)) return true }
        if (getIncognitoState.await(parent.source)) return false
        val identity = try {
            SecondaryContentRows.identity(Stack.ANIME, parent.id, parent.source, parent.url)
        } catch (_: SecondaryContentSnapshotExpiredException) {
            return false
        }
        if (!SecondaryContentRows.current(Stack.ANIME, listOf(identity)) ||
            !contentContext.observe(listOf(identity))
        ) {
            return false
        }
        val selection = contentContext.capture(listOf(identity), reportBlocked = false) ?: return false
        if (selection.isPrivate || !contentContext.validate(selection)) return false
        origins[parent] = selection
        return true
    }

    internal suspend fun observeDestination(row: Anime): Anime {
        val shown = row.copy()
        if (getIncognitoState.await(shown.source)) return shown
        val identity = try {
            SecondaryContentRows.identity(Stack.ANIME, shown.id, shown.source, shown.url)
        } catch (_: SecondaryContentSnapshotExpiredException) {
            return shown
        }
        if (SecondaryContentRows.current(Stack.ANIME, listOf(identity)) &&
            contentContext.observe(listOf(identity))
        ) {
            contentContext.capture(listOf(identity), reportBlocked = false)?.let { selection ->
                if (!selection.isPrivate && contentContext.validate(selection)) {
                    destinations[shown] = selection
                }
            }
        }
        return shown
    }

    fun showMigration(new: Anime) {
        val old = state.value.anime ?: return
        val origin = origins[old] ?: return
        val destination = destinations[new] ?: return
        if (origin.isPrivate ||
            destination.isPrivate ||
            !contentContext.current(origin) ||
            !contentContext.current(destination)
        ) {
            return
        }
        val previous = state.value.dialog
        screenModelScope.launchIO {
            val selection = contentContext.combineSelections(listOf(origin, destination)) ?: return@launchIO
            fun current() = contentContext.current(selection) && !selection.isPrivate
            if (!contentContext.validate(selection) || !current()) return@launchIO
            if (!NotificationContentRows.dispatchCurrent(Stack.ANIME, selection.identities, ::current)) {
                return@launchIO
            }
            lateinit var destinationDialog: Dialog.Migrate
            fun entryCurrent() = current() && state.value.dialog === destinationDialog
            val entry = MigrationEntry(
                origin.identities.single(),
                destination.identities.single(),
                ::entryCurrent,
                { entryCurrent() && contentContext.validate(selection, ::entryCurrent) && entryCurrent() },
            ).ownedBy { state.value.dialog === destinationDialog }
            destinationDialog = Dialog.Migrate(new, entry)
            mutableState.update {
                if (current() && it.dialog === previous) it.copy(dialog = destinationDialog) else it
            }
        }
    }

    fun dismissDialog(dialog: Dialog) {
        mutableState.update { if (it.dialog === dialog) it.copy(dialog = null) else it }
    }

    override fun onDispose() {
        contentContext.close()
        super.onDispose()
    }

    @Immutable
    data class State(
        val anime: Anime? = null,
        val dialog: Dialog? = null,
    )

    sealed interface Dialog {
        data class Migrate(val anime: Anime, val entry: MigrationEntry) : Dialog
    }
}
