package eu.kanade.tachiyomi.ui.category

import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.res.rememberAnimatedVectorPainter
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.tab.LocalTabNavigator
import cafe.adriel.voyager.navigator.tab.TabOptions
import eu.kanade.domain.sync.showCategoryDecisionBlocked
import eu.kanade.presentation.components.TabbedScreen
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryEvent
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryScreenModel
import eu.kanade.tachiyomi.ui.category.anime.animeCategoryTab
import eu.kanade.tachiyomi.ui.category.manga.MangaCategoryEvent
import eu.kanade.tachiyomi.ui.category.manga.MangaCategoryScreenModel
import eu.kanade.tachiyomi.ui.category.manga.mangaCategoryTab
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.concurrent.atomic.AtomicReference

data object CategoriesTab : Tab {

    override val options: TabOptions
        @Composable
        get() {
            val isSelected = LocalTabNavigator.current.current.key == key
            val image = AnimatedImageVector.animatedVectorResource(R.drawable.anim_updates_enter)
            return TabOptions(
                index = 7u,
                title = stringResource(AYMR.strings.general_categories),
                icon = rememberAnimatedVectorPainter(image, isSelected),
            )
        }

    private val switchToCategoryTabChannel = Channel<Int>(1, BufferOverflow.DROP_OLDEST)
    private val pendingOpenConflicts = AtomicReference<Stack?>(null)

    fun showAnimeCategory() {
        switchToCategoryTabChannel.trySend(0)
    }

    fun showMangaCategory() {
        switchToCategoryTabChannel.trySend(1)
    }

    fun openConflicts(stack: Stack) {
        pendingOpenConflicts.set(stack)
        switchToCategoryTabChannel.trySend(if (stack == Stack.MANGA) 1 else 0)
    }

    internal fun consumePendingOpenConflicts(stack: Stack): Boolean =
        pendingOpenConflicts.compareAndSet(stack, null)

    @Composable
    override fun Content() {
        val context = LocalContext.current

        val animeCategoryScreenModel =
            rememberScreenModel { AnimeCategoryScreenModel(onDecisionBlocked = ::showCategoryDecisionBlocked) }
        val mangaCategoryScreenModel =
            rememberScreenModel { MangaCategoryScreenModel(onDecisionBlocked = ::showCategoryDecisionBlocked) }

        val tabs = persistentListOf(
            animeCategoryTab(),
            mangaCategoryTab(),
        )

        val state = rememberPagerState { tabs.size }

        TabbedScreen(
            titleRes = AYMR.strings.general_categories,
            tabs = tabs,
            state = state,
        )
        LaunchedEffect(Unit) {
            switchToCategoryTabChannel.receiveAsFlow()
                .collectLatest { page -> state.scrollToPage(page) }
        }

        LaunchedEffect(Unit) {
            (context as? MainActivity)?.ready = true
        }

        LaunchedEffect(Unit) {
            launch {
                mangaCategoryScreenModel.events.collectLatest { event ->
                    if (event is MangaCategoryEvent.LocalizedMessage) {
                        context.toast(event.stringRes)
                    }
                }
            }
            launch {
                animeCategoryScreenModel.events.collectLatest { event ->
                    if (event is AnimeCategoryEvent.LocalizedMessage) {
                        context.toast(event.stringRes)
                    }
                }
            }
        }
    }
}
