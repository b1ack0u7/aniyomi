package eu.kanade.tachiyomi.ui.deeplink.manga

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
import eu.kanade.tachiyomi.ui.browse.manga.source.globalsearch.GlobalMangaSearchScreen
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreen
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen

class DeepLinkMangaScreen(
    val query: String = "",
) : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow

        val screenModel = rememberScreenModel {
            DeepLinkMangaScreenModel(query = query)
        }
        val state by screenModel.state.collectAsState()
        var handled by remember { mutableStateOf(false) }

        LaunchedEffect(state) {
            if (handled || navigator.lastItem != this@DeepLinkMangaScreen) return@LaunchedEffect
            when (val currentState = state) {
                is DeepLinkMangaScreenModel.State.Loading -> Unit
                is DeepLinkMangaScreenModel.State.NoResults -> {
                    handled = true
                    navigator.replace(GlobalMangaSearchScreen(query))
                }
                is DeepLinkMangaScreenModel.State.Result -> {
                    handled = true
                    if (currentState.chapterId == null) {
                        navigator.replace(
                            MangaScreen(
                                currentState.manga.id,
                                true,
                            ),
                        )
                    } else {
                        navigator.pop()
                        ReaderActivity.newIntent(
                            context,
                            currentState.manga.id,
                            currentState.chapterId,
                            sourceId = currentState.manga.source,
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
            if (state is DeepLinkMangaScreenModel.State.Loading) {
                LoadingScreen(Modifier.padding(contentPadding))
            }
        }
    }
}
