package eu.kanade.tachiyomi.ui.browse.manga.migration.search

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import aniyomi.data.sync.causal.MangaMigrationRepository
import aniyomi.domain.sync.causal.MigrationCatalogItem
import aniyomi.domain.sync.causal.MigrationPlan
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.entries.manga.model.toSManga
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.MigrationCoordinator
import eu.kanade.domain.sync.MigrationEntry
import eu.kanade.domain.sync.TrackerIncomingPolicy
import eu.kanade.presentation.browse.migration.MigrationPreviewDialog
import eu.kanade.tachiyomi.data.track.EnhancedMangaTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.service.ChapterRecognition
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Composable
internal fun MigrateMangaDialog(
    oldManga: Manga,
    newManga: Manga,
    screenModel: MigrateMangaDialogScreenModel,
    onDismissRequest: () -> Unit,
    onClickTitle: () -> Unit,
    onPopScreen: () -> Unit,
    entry: MigrationEntry?,
) {
    val state by screenModel.coordinator.state.collectAsState()
    var dismissedPlan by remember(state.snapshot) { mutableStateOf<MigrationPlan?>(null) }
    LaunchedEffect(state.plan) {
        if (state.plan !== dismissedPlan) {
            dismissedPlan = null
        }
    }
    val displayState = if (!state.complete && state.plan != null && state.plan === dismissedPlan) {
        state.copy(plan = null)
    } else {
        state
    }
    val scope = rememberCoroutineScope()
    var autoNavigated by remember(screenModel) { mutableStateOf(false) }
    val handleComplete: () -> Unit = {
        screenModel.screenModelScope.launch {
            screenModel.coordinator.completeNavigation(
                onDestination = {
                    screenModel.coordinator.close()
                    onPopScreen()
                },
                onReceiptOnly = {
                    screenModel.coordinator.close()
                    onDismissRequest()
                },
                onFallback = {
                    screenModel.coordinator.close()
                    onDismissRequest()
                },
            )
        }
    }
    val resolveSourceName = remember(screenModel) {
        { _: Stack, sourceId: Long -> screenModel.resolveSourceName(sourceId) }
    }
    DisposableEffect(screenModel) { onDispose { screenModel.coordinator.close() } }
    LaunchedEffect(screenModel, entry) {
        withContext(Dispatchers.IO) { screenModel.observe(oldManga, newManga, entry) }
    }
    LaunchedEffect(state.complete) {
        if (state.complete && !autoNavigated) {
            autoNavigated = true
            handleComplete()
        }
    }
    if (!displayState.closed) {
        MigrationPreviewDialog(
            state = displayState,
            onDismissRequest = {
                val currentOwner = entry?.ownerCurrent?.invoke() != false
                screenModel.coordinator.close()
                if (currentOwner) onDismissRequest()
            },
            onSubmit = { choices, autoCommitIf ->
                scope.launch(Dispatchers.IO) { screenModel.coordinator.submit(choices, autoCommitIf) }
            },
            onConfirm = { recovery -> scope.launch(Dispatchers.IO) { screenModel.coordinator.confirm(recovery) } },
            onComplete = handleComplete,
            onInspect = {
                scope.launch {
                    screenModel.coordinator.inspect {
                        screenModel.coordinator.close()
                        onDismissRequest()
                        onClickTitle()
                    }
                }
            },
            onEditSelection = { dismissedPlan = state.plan },
            copyAssociationsAllowed = screenModel::canCopyAssociations,
            resolveSourceName = resolveSourceName,
        )
    }
}

internal class MigrateMangaDialogScreenModel(
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val getIncognitoState: GetMangaIncognitoState = Injekt.get(),
) : ScreenModel {
    val coordinator = MigrationCoordinator(
        Stack.MANGA,
        getIncognitoState::await,
        legacy = { MangaMigrationRepository(Injekt.get()) },
        scope = screenModelScope,
        privateChanges = getIncognitoState::subscribe,
        copyAssociationsAllowed = ::canCopyAssociations,
    )

    fun canCopyAssociations(services: Set<Long>): Boolean =
        services.all(TrackerIncomingPolicy::permits) &&
            Injekt.get<TrackerManager>().getAll(services).none { it is EnhancedMangaTracker }

    fun resolveSourceName(sourceId: Long): String? = runCatching {
        sourceManager.getOrStub(sourceId).name
    }.getOrNull()?.takeIf(String::isNotBlank)

    suspend fun observe(oldManga: Manga, newManga: Manga, entry: MigrationEntry?) {
        coordinator.observe(oldManga.id, newManga.id, entry) { initial, persistence, current ->
            check(current())
            val source = requireNotNull(sourceManager.get(newManga.source))
            val items = source.getMangaUpdate(
                manga = newManga.toSManga(),
                chapters = initial.destination.items.map { item ->
                    SChapter.create().apply {
                        url = requireNotNull(item.identity.itemUrl)
                        name = item.name
                        chapter_number = item.number.toFloat()
                    }
                },
                fetchDetails = false,
                fetchChapters = true,
            ).chapters
            check(current() && entry?.validate?.invoke() == true && current())
            persistence.refreshMigrationCatalog(
                initial,
                items.mapIndexed { index, item ->
                    val rawNumber = item.chapter_number.toDouble().takeIf(Double::isFinite) ?: -1.0
                    val parsedNumber = ChapterRecognition.parseChapterNumber(newManga.title, item.name, rawNumber)
                        .takeIf(Double::isFinite) ?: -1.0
                    MigrationCatalogItem(
                        item.url,
                        item.name,
                        parsedNumber,
                        index.toLong(),
                        item.date_upload,
                    )
                },
                current,
            )
        }
    }

    override fun onDispose() {
        coordinator.close()
    }
}
