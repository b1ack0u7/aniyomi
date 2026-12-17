package eu.kanade.tachiyomi.ui.browse.anime.migration.search

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.browse.anime.MigrateAnimeSearchScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.anime.migration.anime.season.MigrateSeasonSelectScreen
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen

class MigrateAnimeSearchScreen(private val animeId: Long) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow

        val screenModel = rememberScreenModel { MigrateAnimeSearchScreenModel(animeId = animeId) }
        val state by screenModel.state.collectAsState()

        val dialogScreenModel = rememberScreenModel {
            AnimeMigrateSearchScreenDialogScreenModel(
                animeId = animeId,
            )
        }
        val dialogState by dialogScreenModel.state.collectAsState()

        MigrateAnimeSearchScreen(
            state = state,
            fromSourceId = dialogState.anime?.source,
            navigateUp = navigator::pop,
            onChangeSearchQuery = screenModel::updateSearchQuery,
            onSearch = { screenModel.search() },
            getAnime = { dialogScreenModel.getAnime(it) },
            onChangeSearchFilter = screenModel::setSourceFilter,
            onToggleResults = screenModel::toggleFilterResults,
            onClickSource = { source ->
                dialogState.anime?.let { anime ->
                    navigator.push(
                        AnimeSourceSearchScreen(anime, source.id, screenModel.getSourceQuery(source)),
                    )
                }
            },
            onClickItem = dialogScreenModel::showMigration,
            onLongClickItem = { navigator.push(AnimeScreen(it.id, true)) },
        )

        when (val dialog = dialogState.dialog) {
            is AnimeMigrateSearchScreenDialogScreenModel.Dialog.Migrate -> {
                dialogState.anime?.let { oldAnime ->
                    MigrateAnimeDialog(
                        oldAnime = oldAnime,
                        newAnime = dialog.anime,
                        screenModel = rememberScreenModel(tag = dialog.entry.id) { MigrateAnimeDialogScreenModel() },
                        entry = dialog.entry,
                        onDismissRequest = { dialogScreenModel.dismissDialog(dialog) },
                        onClickTitle = {
                            navigator.push(AnimeScreen(dialog.anime.id, true))
                        },
                        onClickSeasons = { navigator.push(MigrateSeasonSelectScreen(oldAnime, dialog.anime)) },
                        onPopScreen = {
                            if (navigator.lastItem is AnimeScreen) {
                                val lastItem = navigator.lastItem
                                navigator.popUntil { navigator.items.contains(lastItem) }
                                navigator.push(AnimeScreen(dialog.anime.id))
                            } else {
                                navigator.replace(AnimeScreen(dialog.anime.id))
                            }
                        },
                    )
                }
            }
            else -> {}
        }
    }
}
