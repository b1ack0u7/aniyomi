package eu.kanade.tachiyomi.ui.browse.anime.source.globalsearch

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.core.util.ifAnimeSourcesLoaded
import eu.kanade.presentation.browse.anime.GlobalAnimeSearchScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.anime.source.browse.BrowseAnimeSourceScreen
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import java.util.concurrent.atomic.AtomicBoolean

class GlobalAnimeSearchScreen(
    val searchQuery: String = "",
    private val extensionFilter: String? = null,
) : Screen() {

    @Composable
    override fun Content() {
        if (!ifAnimeSourcesLoaded()) {
            LoadingScreen()
            return
        }

        val navigator = LocalNavigator.currentOrThrow
        val navigating = remember { AtomicBoolean(false) }
        fun pushGuarded(destination: Screen) {
            val host = navigator.lastItem
            if (host == this@GlobalAnimeSearchScreen && navigating.compareAndSet(false, true)) {
                try {
                    if (navigator.lastItem == host) {
                        navigator.push(destination)
                    }
                } finally {
                    navigating.set(false)
                }
            }
        }

        val screenModel = rememberScreenModel {
            GlobalAnimeSearchScreenModel(
                initialQuery = searchQuery,
                initialExtensionFilter = extensionFilter,
            )
        }
        val state by screenModel.state.collectAsState()

        // Retry the source's search when returning from its WebView (e.g. after solving Cloudflare).
        LaunchedEffect(navigator.lastItem) {
            if (navigator.lastItem == this@GlobalAnimeSearchScreen) {
                screenModel.consumeWebViewRetry()
            }
        }

        var showSingleLoadingScreen by remember {
            mutableStateOf(
                searchQuery.isNotEmpty() && !extensionFilter.isNullOrEmpty() && state.total == 1,
            )
        }

        if (showSingleLoadingScreen) {
            LoadingScreen()

            LaunchedEffect(state.items) {
                when (val result = state.items.values.singleOrNull()) {
                    AnimeSearchItemResult.Loading -> return@LaunchedEffect
                    is AnimeSearchItemResult.Success -> {
                        val anime = result.result.singleOrNull()
                        if (anime != null) {
                            navigator.replace(AnimeScreen(anime.id, true))
                        } else {
                            // Backoff to result screen
                            showSingleLoadingScreen = false
                        }
                    }
                    else -> showSingleLoadingScreen = false
                }
            }
        } else {
            GlobalAnimeSearchScreen(
                state = state,
                navigateUp = navigator::pop,
                onChangeSearchQuery = screenModel::updateSearchQuery,
                onSearch = { screenModel.search() },
                getAnime = { screenModel.getAnime(it) },
                onChangeSearchFilter = screenModel::setSourceFilter,
                onToggleResults = screenModel::toggleFilterResults,
                onClickSource = {
                    pushGuarded(BrowseAnimeSourceScreen(it.id, screenModel.getSourceQuery(it)))
                },
                onClickItem = { pushGuarded(AnimeScreen(it.id, true)) },
                onLongClickItem = { pushGuarded(AnimeScreen(it.id, true)) },
                onRetryClick = screenModel::retrySource,
                onClickWebView = { source ->
                    val host = navigator.lastItem
                    if (host == this@GlobalAnimeSearchScreen && navigating.compareAndSet(false, true)) {
                        try {
                            if (navigator.lastItem == host) {
                                screenModel.scheduleWebViewRetry(source.id)
                                navigator.push(
                                    WebViewScreen(
                                        url = source.baseUrl,
                                        initialTitle = source.name,
                                        sourceId = source.id,
                                        isAnime = true,
                                    ),
                                )
                            }
                        } finally {
                            navigating.set(false)
                        }
                    }
                },
            )
        }
    }
}
