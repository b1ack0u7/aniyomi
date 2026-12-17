package eu.kanade.tachiyomi.ui.browse

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.TabContent
import eu.kanade.presentation.more.settings.screen.browse.AnimeExtensionStoresScreen
import eu.kanade.presentation.more.settings.screen.browse.MangaExtensionStoresScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.anime.extension.AnimeExtensionsScreenModel
import eu.kanade.tachiyomi.ui.browse.anime.extension.animeExtensionsTab
import eu.kanade.tachiyomi.ui.browse.manga.extension.MangaExtensionsScreenModel
import eu.kanade.tachiyomi.ui.browse.manga.extension.mangaExtensionsTab
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

internal class LibraryExtensionsScreen(
    private val stack: Stack,
    private val sources: Set<Long>? = null,
    private val fromSyncOnly: Boolean = false,
) : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val requiredSources = sources.takeUnless { fromSyncOnly }
        when (stack) {
            Stack.ANIME -> {
                val model = rememberScreenModel {
                    AnimeExtensionsScreenModel(
                        requiredSources = requiredSources,
                        fromSyncOnly = fromSyncOnly,
                    )
                }
                val state by model.state.collectAsState()
                ExtensionReview(
                    tab = animeExtensionsTab(model, showAccountFilter = requiredSources == null),
                    unavailableCount = state.unavailableSources.size.takeUnless {
                        state.isLoading || state.isRefreshing
                    },
                    showRepositoryAction = !state.isEmpty,
                    openRepositories = { navigator.push(AnimeExtensionStoresScreen()) },
                )
            }
            Stack.MANGA -> {
                val model = rememberScreenModel {
                    MangaExtensionsScreenModel(
                        requiredSources = requiredSources,
                        fromSyncOnly = fromSyncOnly,
                    )
                }
                val state by model.state.collectAsState()
                ExtensionReview(
                    tab = mangaExtensionsTab(model, showAccountFilter = requiredSources == null),
                    unavailableCount = state.unavailableSources.size.takeUnless {
                        state.isLoading || state.isRefreshing
                    },
                    showRepositoryAction = !state.isEmpty,
                    openRepositories = { navigator.push(MangaExtensionStoresScreen()) },
                )
            }
        }
    }
}

@Composable
private fun ExtensionReview(
    tab: TabContent,
    unavailableCount: Int?,
    showRepositoryAction: Boolean,
    openRepositories: () -> Unit,
) {
    val navigator = LocalNavigator.currentOrThrow
    val snackbar = remember { SnackbarHostState() }
    Scaffold(
        topBar = {
            AppBar(
                title = stringResource(tab.titleRes),
                navigateUp = navigator::pop,
                actions = { AppBarActions(tab.actions) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { contentPadding ->
        Column(Modifier.fillMaxSize().padding(contentPadding)) {
            if (unavailableCount != null && unavailableCount > 0) {
                Text(
                    text = stringResource(AYMR.strings.sync_extensions_unavailable, unavailableCount),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                if (showRepositoryAction) {
                    TextButton(onClick = openRepositories, modifier = Modifier.padding(horizontal = 16.dp)) {
                        Text(stringResource(MR.strings.label_extension_repos))
                    }
                }
            }
            Box(Modifier.weight(1f)) {
                tab.content(PaddingValues(), snackbar)
            }
        }
    }
}
