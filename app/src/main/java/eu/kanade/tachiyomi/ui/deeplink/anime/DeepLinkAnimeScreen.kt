package eu.kanade.tachiyomi.ui.deeplink.anime

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.anime.source.globalsearch.GlobalAnimeSearchScreen
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen

class DeepLinkAnimeScreen(
    val query: String = "",
) : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow

        val screenModel = rememberScreenModel {
            DeepLinkAnimeScreenModel(query = query)
        }
        val state by screenModel.state.collectAsState()
        var handled by remember { mutableStateOf(false) }

        LaunchedEffect(state) {
            if (handled || navigator.lastItem != this@DeepLinkAnimeScreen) return@LaunchedEffect
            when (val currentState = state) {
                is DeepLinkAnimeScreenModel.State.Loading -> Unit
                is DeepLinkAnimeScreenModel.State.NoResults -> {
                    handled = true
                    navigator.replace(GlobalAnimeSearchScreen(query))
                }
                is DeepLinkAnimeScreenModel.State.Result -> {
                    handled = true
                    if (currentState.episodeId == null) {
                        navigator.replace(
                            AnimeScreen(
                                currentState.anime.id,
                                true,
                            ),
                        )
                    } else {
                        navigator.pop()
                        PlayerActivity.newIntent(
                            context,
                            currentState.anime.id,
                            currentState.episodeId,
                            sourceId = currentState.anime.source,
                        ).also(context::startActivity)
                    }
                }
            }
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(MR.strings.action_search_hint),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            if (state is DeepLinkAnimeScreenModel.State.Loading) {
                LoadingScreen(Modifier.padding(contentPadding))
            }
        }
    }
}
