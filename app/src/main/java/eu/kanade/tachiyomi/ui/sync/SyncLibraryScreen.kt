package eu.kanade.tachiyomi.ui.sync

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncStatus
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.core.common.Constants
import eu.kanade.tachiyomi.ui.category.CategoryReferenceReviewScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

internal class SyncLibraryScreen(
    private val stack: Stack,
    initialReview: Boolean = false,
    @Suppress("UNUSED_PARAMETER")
    initialProgress: Boolean = false,
) : Screen(), SyncDestination {
    override val syncDestination = "sync-library-${stack.name}"
    private var requestedTab = if (initialReview) 1 else 0

    @Transient
    private var mountedSelection: ((Int) -> Unit)? = null

    override fun selectSyncDestination(destination: SyncDestination) {
        if (destination is SyncLibraryScreen) selectTab(destination.requestedTab)
    }

    private fun selectTab(tab: Int) {
        requestedTab = tab.coerceIn(0, 1)
        mountedSelection?.invoke(requestedTab)
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val runtime = LibrarySyncPlatform.runtime()
        var selected by rememberSaveable { mutableStateOf(requestedTab) }
        DisposableEffect(Unit) {
            val selection: (Int) -> Unit = { selected = it }
            mountedSelection = selection
            onDispose {
                if (mountedSelection === selection) mountedSelection = null
            }
        }
        LaunchedEffect(requestedTab) { selected = requestedTab }
        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(AYMR.strings.sync_overhaul_library_title, stringResource(stack.label)),
                    navigateUp = navigator::pop,
                    scrollBehavior = it,
                )
            },
        ) { padding ->
            if (runtime == null) {
                Column(Modifier.padding(padding).padding(16.dp)) {
                    Text(stringResource(AYMR.strings.sync_overhaul_unavailable))
                    TextButton(onClick = { navigator.navigateSync(SyncBackupsScreen()) }) {
                        Text(stringResource(AYMR.strings.sync_overhaul_copies))
                    }
                }
                return@Scaffold
            }
            val state by runtime.state.collectAsStateWithLifecycle()
            val incorporationStates by runtime.localIncorporationState.collectAsStateWithLifecycle()
            val model = rememberScreenModel { SyncLibraryScreenModel(stack, runtime) }
            val summary by model.state.collectAsStateWithLifecycle()
            val progress = state.progress[stack]
            val status = state.stacks.getValue(stack)
            val stackConflicts = state.conflictSummary.forStack(stack)
            val connected = state.connected
            val incorporating = activeLocalIncorporationProgress(state, stack, incorporationStates[stack])
            val canShowLibrary = !state.switchingProfile &&
                !state.differentProfileOwner &&
                !state.profileReadFailed
            val active = state.progress.values.any {
                (it.working && !it.displayCurrent) || it.health == LibrarySyncHealth.RETRYING
            } ||
                Stack.entries.any {
                    activeLocalIncorporationProgress(state, it, incorporationStates[it]) != null
                }
            val reviewTabMode = resolveSyncLibraryReviewTabMode(
                state = state,
                stack = stack,
                canShowLibrary = canShowLibrary,
                runState = incorporationStates[stack],
            )
            LazyColumn(
                modifier = Modifier.padding(padding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "progress-section") {
                    SyncSection(
                        highlighted = !connected ||
                            incorporating != null ||
                            progress?.health != LibrarySyncHealth.CURRENT ||
                            stackConflicts.totalConflicts > 0,
                    ) {
                        when {
                            incorporating != null -> {
                                LocalIncorporationProgressContent(
                                    progress = incorporating,
                                    expanded = selected != 1,
                                )
                                if (selected != 1) {
                                    OutlinedButton(
                                        onClick = { navigator.navigateSync(LocalIncorporationScreen(stack)) },
                                    ) {
                                        Text(stringResource(AYMR.strings.sync_redesign_progress))
                                    }
                                }
                            }
                            connected && progress != null -> {
                                SyncProgressContent(
                                    progress = progress,
                                    stack = stack,
                                    expanded = selected != 1,
                                    conflictCount = stackConflicts.totalConflicts,
                                    stackStatus = state.stacks[stack],
                                    onRetry = { runtime.requestSync(stack, userInitiated = true) },
                                    onReview = { selectTab(1) },
                                )
                            }
                            else -> {
                                Text(stringResource(syncConnectionLabel(state)))
                            }
                        }
                        if (connected &&
                            incorporating == null &&
                            progress != null &&
                            !active &&
                            progress.health in setOf(
                                LibrarySyncHealth.CURRENT,
                                LibrarySyncHealth.WAITING_FOREGROUND,
                            )
                        ) {
                            OutlinedButton(onClick = { runtime.requestSync(stack, userInitiated = true) }) {
                                Text(stringResource(AYMR.strings.sync_library_sync_now))
                            }
                        }
                        if (stackConflicts.totalConflicts > 0 && canShowLibrary) {
                            OutlinedButton(
                                onClick = {
                                    val tab = if (stack == Stack.ANIME) {
                                        SyncConflictTab.ANIME
                                    } else {
                                        SyncConflictTab.MANGA
                                    }
                                    navigator.navigateSync(SyncConflictsScreen(tab))
                                },
                            ) {
                                Text(stringResource(AYMR.strings.sync_conflicts_review_action))
                            }
                        }
                        if (connected) {
                            Text(
                                stringResource(AYMR.strings.sync_overhaul_foreground_hint),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                item {
                    TabRow(selectedTabIndex = selected) {
                        Tab(
                            selected = selected == 0,
                            onClick = { selectTab(0) },
                            text = { Text(stringResource(AYMR.strings.sync_overhaul_summary)) },
                        )
                        Tab(
                            selected = selected == 1,
                            onClick = { selectTab(1) },
                            text = { Text(stringResource(AYMR.strings.sync_overhaul_to_review)) },
                        )
                    }
                }
                if (selected == 0) {
                    item {
                        SyncSection(highlighted = false) {
                            Text(
                                stringResource(AYMR.strings.sync_overhaul_local_catalogue),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            if (summary.loading && summary.summary == null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            val counts = summary.summary.takeIf {
                                summary.generation == state.catalogueGeneration &&
                                    !state.switchingProfile &&
                                    !state.differentProfileOwner &&
                                    !state.profileReadFailed
                            }
                            if (counts != null) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    SummaryCount(
                                        counts.titles,
                                        stringResource(AYMR.strings.sync_overhaul_titles),
                                    )
                                    SummaryCount(
                                        counts.items,
                                        stringResource(
                                            if (stack == Stack.MANGA) {
                                                AYMR.strings.sync_overhaul_chapters
                                            } else {
                                                AYMR.strings.sync_overhaul_episodes
                                            },
                                        ),
                                    )
                                }
                                Text(
                                    stringResource(
                                        AYMR.strings.sync_overhaul_favorites_categories,
                                        counts.favorites,
                                        counts.categories,
                                    ),
                                )
                                Text(
                                    stringResource(AYMR.strings.sync_overhaul_includes_nonfavorites),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            } else if (!summary.loading) {
                                Text(
                                    stringResource(
                                        if (summary.failed) {
                                            AYMR.strings.sync_overhaul_summary_failed
                                        } else {
                                            AYMR.strings.sync_overhaul_summary_unavailable
                                        },
                                    ),
                                )
                            }
                            TextButton(onClick = model::refresh, enabled = !summary.loading && canShowLibrary) {
                                Text(stringResource(AYMR.strings.sync_incorporation_refresh))
                            }
                        }
                    }
                    item {
                        Column(
                            Modifier.padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(stringResource(AYMR.strings.sync_overhaul_shared_content))
                            Text(
                                stringResource(AYMR.strings.sync_overhaul_local_components),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedButton(
                                enabled = canShowLibrary,
                                onClick = { openSyncLibrary(context, stack) },
                            ) {
                                Text(stringResource(AYMR.strings.sync_overhaul_open_library))
                            }
                        }
                    }
                } else {
                    item {
                        SyncSection(
                            highlighted = reviewTabMode in setOf(
                                SyncLibraryReviewTabMode.DELIVERY_REVIEW,
                                SyncLibraryReviewTabMode.INCORPORATING,
                                SyncLibraryReviewTabMode.INCORPORATE_REVIEW,
                            ),
                        ) {
                            when (reviewTabMode) {
                                SyncLibraryReviewTabMode.UNAVAILABLE ->
                                    Text(stringResource(AYMR.strings.sync_overhaul_summary_unavailable))
                                SyncLibraryReviewTabMode.DISCONNECTED ->
                                    Text(stringResource(syncConnectionLabel(state)))
                                SyncLibraryReviewTabMode.DELIVERY_REVIEW -> LibrarySyncDeliveryReview(runtime, stack)
                                SyncLibraryReviewTabMode.INCORPORATING -> {
                                    incorporating?.let { LocalIncorporationProgressContent(progress = it) }
                                    Text(
                                        text = stringResource(AYMR.strings.sync_incorporation_in_progress_body),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    OutlinedButton(
                                        onClick = { navigator.navigateSync(LocalIncorporationScreen(stack)) },
                                    ) {
                                        Text(stringResource(AYMR.strings.sync_redesign_progress))
                                    }
                                }
                                SyncLibraryReviewTabMode.INCORPORATE_REVIEW -> {
                                    Text(stringResource(AYMR.strings.sync_redesign_incorporation_scope))
                                    Button(onClick = { navigator.navigateSync(LocalIncorporationScreen(stack)) }) {
                                        Text(stringResource(AYMR.strings.sync_manage_review_libraries))
                                    }
                                }
                                SyncLibraryReviewTabMode.CURRENT -> {
                                    Text(stringResource(AYMR.strings.sync_overhaul_no_review))
                                    CompletedCategoryReferences(
                                        stack = stack,
                                        complete = true,
                                        busy = false,
                                        privateMode = false,
                                        onReview = { navigator.push(CategoryReferenceReviewScreen(it)) },
                                    )
                                }
                                SyncLibraryReviewTabMode.WAITING_CHECK ->
                                    Text(stringResource(AYMR.strings.sync_overhaul_review_after_check))
                            }
                        }
                    }
                    if (connected && canShowLibrary && status == LibrarySyncStatus.CURRENT) {
                        item {
                            TextPreferenceWidget(
                                title = stringResource(AYMR.strings.sync_redesign_incorporated_titles),
                                subtitle = stringResource(AYMR.strings.sync_redesign_incorporated_titles_summary),
                                onPreferenceClick = {
                                    navigator.navigateSync(LocalIncorporationScreen(stack, allowIncorporation = false))
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryCount(count: Long, label: String) {
    Column {
        Text(count.toString(), style = MaterialTheme.typography.headlineSmall)
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

internal fun openSyncLibrary(context: Context, stack: Stack) {
    context.startActivity(
        Intent(context, MainActivity::class.java)
            .setAction(if (stack == Stack.MANGA) Constants.SHORTCUT_LIBRARY else Constants.SHORTCUT_ANIMELIB)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
    )
}
