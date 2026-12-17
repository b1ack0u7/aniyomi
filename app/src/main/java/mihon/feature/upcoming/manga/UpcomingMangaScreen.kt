package mihon.feature.upcoming.manga

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreen
import java.util.concurrent.atomic.AtomicBoolean

class UpcomingMangaScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val navigating = remember { AtomicBoolean(false) }

        val screenModel = rememberScreenModel { UpcomingMangaScreenModel() }
        val state by screenModel.state.collectAsState()

        UpcomingMangaScreenContent(
            state = state,
            setSelectedYearMonth = screenModel::setSelectedYearMonth,
            onClickUpcoming = {
                val host = navigator.lastItem
                if (host == this@UpcomingMangaScreen && navigating.compareAndSet(false, true)) {
                    try {
                        if (navigator.lastItem == host) {
                            navigator.push(MangaScreen(it.id))
                        }
                    } finally {
                        navigating.set(false)
                    }
                }
            },
        )
    }
}
