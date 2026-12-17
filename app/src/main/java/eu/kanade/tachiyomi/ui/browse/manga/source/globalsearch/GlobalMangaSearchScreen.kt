package eu.kanade.tachiyomi.ui.browse.manga.source.globalsearch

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
import eu.kanade.core.util.ifMangaSourcesLoaded
import eu.kanade.presentation.browse.manga.GlobalMangaSearchScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.manga.source.browse.BrowseMangaSourceScreen
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreen
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import java.util.concurrent.atomic.AtomicBoolean

class GlobalMangaSearchScreen(
    val searchQuery: String = "",
    private val extensionFilter: String? = null,
) : Screen() {

    @Composable
    override fun Content() {
        if (!ifMangaSourcesLoaded()) {
            LoadingScreen()
            return
        }

        val navigator = LocalNavigator.currentOrThrow
        val navigating = remember { AtomicBoolean(false) }
        fun pushGuarded(destination: Screen) {
            val host = navigator.lastItem
            if (host == this@GlobalMangaSearchScreen && navigating.compareAndSet(false, true)) {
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
            GlobalMangaSearchScreenModel(
                initialQuery = searchQuery,
                initialExtensionFilter = extensionFilter,
            )
        }
        val state by screenModel.state.collectAsState()

        // Retry the source's search when returning from its WebView (e.g. after solving Cloudflare).
        LaunchedEffect(navigator.lastItem) {
            if (navigator.lastItem == this@GlobalMangaSearchScreen) {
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
                    MangaSearchItemResult.Loading -> return@LaunchedEffect
                    is MangaSearchItemResult.Success -> {
                        val manga = result.result.singleOrNull()
                        if (manga != null) {
                            navigator.replace(MangaScreen(manga.id, true))
                        } else {
                            // Backoff to result screen
                            showSingleLoadingScreen = false
                        }
                    }
                    else -> showSingleLoadingScreen = false
                }
            }
        } else {
            GlobalMangaSearchScreen(
                state = state,
                navigateUp = navigator::pop,
                onChangeSearchQuery = screenModel::updateSearchQuery,
                onSearch = { screenModel.search() },
                getManga = { screenModel.getManga(it) },
                onChangeSearchFilter = screenModel::setSourceFilter,
                onToggleResults = screenModel::toggleFilterResults,
                onClickSource = {
                    pushGuarded(BrowseMangaSourceScreen(it.id, screenModel.getSourceQuery(it)))
                },
                onClickItem = { pushGuarded(MangaScreen(it.id, true)) },
                onLongClickItem = { pushGuarded(MangaScreen(it.id, true)) },
                onRetryClick = screenModel::retrySource,
                onClickWebView = { source ->
                    val host = navigator.lastItem
                    if (host == this@GlobalMangaSearchScreen && navigating.compareAndSet(false, true)) {
                        try {
                            if (navigator.lastItem == host) {
                                screenModel.scheduleWebViewRetry(source.id)
                                navigator.push(
                                    WebViewScreen(
                                        url = source.getHomeUrl(),
                                        initialTitle = source.name,
                                        sourceId = source.id,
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
