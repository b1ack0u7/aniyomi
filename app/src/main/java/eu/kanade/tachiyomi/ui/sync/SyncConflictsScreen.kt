package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.ConflictedSeasonSummary
import aniyomi.domain.sync.causal.ConflictedTitleSummary
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.SyncConflictSummary
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.domain.sync.settingsLibrariesReady
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.data.CloudSettingsReviewScreen
import eu.kanade.presentation.more.settings.screen.data.syncSettingLabel
import eu.kanade.presentation.more.settings.screen.data.syncSettingValue
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsConflict
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreen
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

enum class SyncConflictTab {
    ANIME,
    MANGA,
    SETTINGS,
}

internal fun defaultSyncConflictTab(summary: SyncConflictSummary): SyncConflictTab = when {
    summary.anime.totalConflicts > 0 -> SyncConflictTab.ANIME
    summary.manga.totalConflicts > 0 -> SyncConflictTab.MANGA
    summary.settingsConflictCount > 0 -> SyncConflictTab.SETTINGS
    else -> SyncConflictTab.ANIME
}

internal class SyncConflictsScreen(
    private val initialTab: SyncConflictTab? = null,
) : Screen(), SyncDestination {
    override val syncDestination = "sync-conflicts"
    private var requestedTab = initialTab

    @Transient
    private var mountedSelection: ((SyncConflictTab) -> Unit)? = null

    override fun selectSyncDestination(destination: SyncDestination) {
        if (destination is SyncConflictsScreen && destination.requestedTab != null) {
            requestedTab = destination.requestedTab
            mountedSelection?.invoke(destination.requestedTab!!)
        }
    }

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val runtime = LibrarySyncPlatform.runtime()
        val state = runtime?.state?.collectAsStateWithLifecycle()?.value
        val summary = state?.conflictSummary ?: SyncConflictSummary()
        var selectedTab by rememberSaveable {
            mutableStateOf(requestedTab ?: defaultSyncConflictTab(summary))
        }
        var userSelectedTab by rememberSaveable {
            mutableStateOf(requestedTab != null)
        }
        DisposableEffect(Unit) {
            val listener: (SyncConflictTab) -> Unit = {
                selectedTab = it
                userSelectedTab = true
            }
            mountedSelection = listener
            onDispose {
                if (mountedSelection === listener) mountedSelection = null
            }
        }
        LaunchedEffect(summary, userSelectedTab) {
            if (!userSelectedTab && summary.hasConflicts) {
                selectedTab = defaultSyncConflictTab(summary)
            }
        }
        LaunchedEffect(runtime) {
            runtime?.refreshConflictSummary()
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(AYMR.strings.sync_conflicts_title),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                    actions = {
                        if (runtime != null) {
                            IconButton(onClick = runtime::refreshConflictSummary) {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = stringResource(AYMR.strings.sync_incorporation_refresh),
                                )
                            }
                        }
                    },
                )
            },
        ) { padding ->
            if (runtime == null || state == null) {
                Column(Modifier.padding(padding).padding(16.dp)) {
                    Text(stringResource(AYMR.strings.sync_overhaul_unavailable))
                }
                return@Scaffold
            }

            BoxWithConstraints(modifier = Modifier.padding(padding).fillMaxSize()) {
                if (maxWidth >= 600.dp) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(0.36f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            ConflictsOverviewBanner(summary = summary)
                            ConflictTabSelectorCard(
                                label = stringResource(AYMR.strings.label_anime),
                                count = summary.anime.totalConflicts,
                                selected = selectedTab == SyncConflictTab.ANIME,
                                onClick = {
                                    userSelectedTab = true
                                    selectedTab = SyncConflictTab.ANIME
                                },
                            )
                            ConflictTabSelectorCard(
                                label = stringResource(AYMR.strings.label_manga),
                                count = summary.manga.totalConflicts,
                                selected = selectedTab == SyncConflictTab.MANGA,
                                onClick = {
                                    userSelectedTab = true
                                    selectedTab = SyncConflictTab.MANGA
                                },
                            )
                            ConflictTabSelectorCard(
                                label = stringResource(AYMR.strings.sync_conflicts_settings_section),
                                count = summary.settingsConflictCount,
                                selected = selectedTab == SyncConflictTab.SETTINGS,
                                onClick = {
                                    userSelectedTab = true
                                    selectedTab = SyncConflictTab.SETTINGS
                                },
                            )
                        }
                        VerticalDivider()
                        LazyColumn(
                            modifier = Modifier.weight(0.64f).fillMaxHeight(),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            conflictTabContent(
                                tab = selectedTab,
                                state = state,
                                summary = summary,
                                navigator = navigator,
                            )
                        }
                    }
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        TabRow(selectedTabIndex = selectedTab.ordinal) {
                            SyncConflictTab.entries.forEach { tab ->
                                val count = when (tab) {
                                    SyncConflictTab.ANIME -> summary.anime.totalConflicts
                                    SyncConflictTab.MANGA -> summary.manga.totalConflicts
                                    SyncConflictTab.SETTINGS -> summary.settingsConflictCount
                                }
                                val baseLabel = when (tab) {
                                    SyncConflictTab.ANIME -> stringResource(AYMR.strings.label_anime)
                                    SyncConflictTab.MANGA -> stringResource(AYMR.strings.label_manga)
                                    SyncConflictTab.SETTINGS -> stringResource(
                                        AYMR.strings.sync_conflicts_settings_section,
                                    )
                                }
                                Tab(
                                    selected = selectedTab == tab,
                                    onClick = {
                                        userSelectedTab = true
                                        selectedTab = tab
                                    },
                                    text = {
                                        Text(
                                            text = if (count > 0) {
                                                stringResource(AYMR.strings.sync_conflicts_tab_count, baseLabel, count)
                                            } else {
                                                baseLabel
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                            }
                        }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (summary.hasConflicts) {
                                item(key = "overview-banner") {
                                    Column(Modifier.padding(horizontal = 16.dp)) {
                                        ConflictsOverviewBanner(summary = summary)
                                    }
                                }
                            }
                            conflictTabContent(
                                tab = selectedTab,
                                state = state,
                                summary = summary,
                                navigator = navigator,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.conflictTabContent(
    tab: SyncConflictTab,
    state: LibrarySyncState,
    summary: SyncConflictSummary,
    navigator: Navigator,
) {
    when (tab) {
        SyncConflictTab.ANIME -> stackConflictsItems(
            stack = Stack.ANIME,
            state = state,
            stackSummary = summary.anime,
            navigator = navigator,
        )
        SyncConflictTab.MANGA -> stackConflictsItems(
            stack = Stack.MANGA,
            state = state,
            stackSummary = summary.manga,
            navigator = navigator,
        )
        SyncConflictTab.SETTINGS -> settingsConflictsItems(
            state = state,
            navigator = navigator,
        )
    }
}

private fun LazyListScope.stackConflictsItems(
    stack: Stack,
    state: LibrarySyncState,
    stackSummary: StackConflictSummary,
    navigator: Navigator,
) {
    val isPrivate = isStackConflictsPrivate(state, stack)
    val unavailable = !state.enabled ||
        state.profileReadFailed ||
        state.differentProfileOwner ||
        state.switchingProfile
    if (isPrivate || unavailable) {
        item(key = "${stack.name}-unavailable") {
            SyncSection(highlighted = false) {
                Text(
                    stringResource(
                        if (isPrivate) {
                            AYMR.strings.sync_conflicts_paused_private
                        } else {
                            AYMR.strings.sync_conflicts_unavailable
                        },
                        stringResource(stack.label),
                    ),
                )
            }
        }
        return
    }
    if (stackSummary.totalConflicts == 0) {
        item(key = "${stack.name}-caught-up") {
            AllCaughtUpCard(
                title = stringResource(AYMR.strings.sync_conflicts_all_caught_up),
                body = stringResource(AYMR.strings.sync_conflicts_stack_caught_up, stringResource(stack.label)),
            )
        }
        return
    }
    if (stackSummary.contentConflicts.isNotEmpty()) {
        item(key = "${stack.name}-content-header") {
            Text(
                text = stringResource(AYMR.strings.sync_conflicts_content_section),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        items(
            stackSummary.contentConflicts,
            key = { "${stack.name}-content-${it.editionStableId}" },
        ) { title ->
            ConflictedTitleCard(
                stack = stack,
                title = title,
                onResolve = {
                    val localId = title.editionLocalId
                    if (localId != null) {
                        navigator.push(
                            if (stack == Stack.ANIME) {
                                AnimeScreen(localId, initialResolveConflicts = true)
                            } else {
                                MangaScreen(localId, initialResolveConflicts = true)
                            },
                        )
                    } else {
                        navigator.navigateSync(LocalIncorporationScreen(stack))
                    }
                },
            )
        }
    }
    if (stackSummary.categoryConflictCount > 0) {
        item(key = "${stack.name}-category-header") {
            Text(
                text = stringResource(AYMR.strings.sync_conflicts_organization_section),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        item(key = "${stack.name}-category-card") {
            SyncSection(highlighted = true) {
                val count = stackSummary.categoryConflictCount
                Text(
                    text = if (count == 1) {
                        stringResource(AYMR.strings.sync_conflicts_category_count_one)
                    } else {
                        stringResource(AYMR.strings.sync_conflicts_category_count_other, count)
                    },
                    style = MaterialTheme.typography.titleSmall,
                )
                val shownMemberships = stackSummary.membershipConflicts.take(CATEGORY_CONFLICT_PREVIEW_LIMIT)
                shownMemberships.forEach { membership ->
                    Text(
                        text = stringResource(
                            AYMR.strings.sync_conflicts_membership_summary,
                            membership.titleName,
                            membership.categoryName,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val remainingCategoryConflicts = categoryConflictPreviewRemainder(
                    totalCategoryConflicts = count,
                    shownPreviewCount = shownMemberships.size,
                )
                if (remainingCategoryConflicts > 0) {
                    Text(
                        text = stringResource(AYMR.strings.sync_conflicts_more_count, remainingCategoryConflicts),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = {
                        CategoriesTab.openConflicts(stack)
                        navigator.push(CategoriesTab)
                    },
                ) {
                    Text(stringResource(AYMR.strings.sync_conflicts_resolve_categories))
                }
            }
        }
    }
    if (stack == Stack.ANIME && stackSummary.seasonConflicts.isNotEmpty()) {
        item(key = "${stack.name}-season-header") {
            Text(
                text = stringResource(AYMR.strings.sync_conflicts_seasons_section),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        items(
            stackSummary.seasonConflicts,
            key = { "season-${it.editionStableId}" },
        ) { season ->
            ConflictedSeasonCard(
                season = season,
                onResolve = {
                    val localId = season.editionLocalId
                    if (localId != null) {
                        navigator.push(AnimeScreen(localId, initialResolveSeasonConflicts = true))
                    } else {
                        navigator.navigateSync(LocalIncorporationScreen(Stack.ANIME))
                    }
                },
            )
        }
    }
    if (stackSummary.migrationReviewCount > 0) {
        item(key = "${stack.name}-migration-header") {
            Text(
                text = stringResource(AYMR.strings.sync_conflicts_migrations_section),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        item(key = "${stack.name}-migration-card") {
            SyncSection(highlighted = true) {
                val count = stackSummary.migrationReviewCount
                Text(
                    text = if (count == 1) {
                        stringResource(AYMR.strings.sync_conflicts_migration_count_one)
                    } else {
                        stringResource(AYMR.strings.sync_conflicts_migration_count_other, count)
                    },
                    style = MaterialTheme.typography.titleSmall,
                )
                Button(onClick = { navigator.push(MigrationContinuityScreen()) }) {
                    Text(stringResource(AYMR.strings.sync_conflicts_review_migrations))
                }
            }
        }
    }
}

private fun LazyListScope.settingsConflictsItems(
    state: LibrarySyncState,
    navigator: Navigator,
) {
    val conflicts = state.settingsSync.conflicts
    if (conflicts.isEmpty()) {
        item(key = "settings-caught-up") {
            val isPrivate = isSettingsConflictsPrivate(state)
            val body = when {
                isPrivate -> stringResource(AYMR.strings.sync_library_private)
                !state.settingsLibrariesReady -> stringResource(AYMR.strings.sync_settings_waiting_libraries)
                state.settingsSync.failed -> stringResource(AYMR.strings.sync_manage_settings_failed)
                else -> stringResource(AYMR.strings.sync_conflicts_settings_caught_up)
            }
            AllCaughtUpCard(
                title = stringResource(
                    if (isSettingsConflictsCaughtUp(state)) {
                        AYMR.strings.sync_conflicts_all_caught_up
                    } else {
                        AYMR.strings.sync_conflicts_settings_section
                    },
                ),
                body = body,
            )
        }
        return
    }
    item(key = "settings-summary") {
        SyncSection(highlighted = true) {
            Text(
                text = stringResource(AYMR.strings.sync_redesign_settings_differences),
                style = MaterialTheme.typography.titleSmall,
            )
            Button(onClick = { navigator.navigateSync(CloudSettingsReviewScreen()) }) {
                Text(stringResource(AYMR.strings.sync_conflicts_review_settings))
            }
        }
    }
    items(conflicts, key = { "setting-${it.token}" }) { conflict ->
        SettingsConflictPreviewCard(
            conflict = conflict,
            onReview = { navigator.navigateSync(CloudSettingsReviewScreen()) },
        )
    }
}

@Composable
private fun ConflictsOverviewBanner(summary: SyncConflictSummary) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (summary.hasConflicts) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (summary.hasConflicts) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (summary.hasConflicts) Icons.Outlined.Warning else Icons.Outlined.CheckCircle,
                contentDescription = null,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = when (summary.totalConflicts) {
                        0 -> stringResource(AYMR.strings.sync_conflicts_all_caught_up)
                        1 -> stringResource(AYMR.strings.sync_conflicts_need_review_one)
                        else -> stringResource(AYMR.strings.sync_conflicts_need_review_other, summary.totalConflicts)
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                val breakdown = syncConflictBreakdownLine(summary)
                if (breakdown.isNotBlank()) {
                    Text(text = breakdown, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun ConflictTabSelectorCard(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = label, style = MaterialTheme.typography.titleSmall)
            Text(
                text = when (count) {
                    0 -> stringResource(AYMR.strings.sync_conflicts_all_caught_up)
                    1 -> stringResource(AYMR.strings.sync_conflicts_count_one)
                    else -> stringResource(AYMR.strings.sync_conflicts_count_other, count)
                },
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun androidx.compose.foundation.lazy.LazyItemScope.ConflictedTitleCard(
    stack: Stack,
    title: ConflictedTitleSummary,
    onResolve: () -> Unit,
) {
    SyncSection(highlighted = true) {
        Text(text = title.titleName, style = MaterialTheme.typography.titleSmall)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = if (title.conflictCount == 1) {
                    stringResource(AYMR.strings.sync_conflicts_count_one)
                } else {
                    stringResource(AYMR.strings.sync_conflicts_count_other, title.conflictCount)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            if (title.affectedItemCount > 0) {
                Text(
                    text = "·",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = when {
                        stack == Stack.ANIME && title.affectedItemCount == 1 ->
                            stringResource(AYMR.strings.sync_conflicts_episodes_affected_one)
                        stack == Stack.ANIME ->
                            stringResource(AYMR.strings.sync_conflicts_episodes_affected_other, title.affectedItemCount)
                        title.affectedItemCount == 1 ->
                            stringResource(AYMR.strings.sync_conflicts_chapters_affected_one)
                        else ->
                            stringResource(AYMR.strings.sync_conflicts_chapters_affected_other, title.affectedItemCount)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (title.hasTitleLevelConflict) {
                Text(
                    text = "·",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(AYMR.strings.sync_conflicts_title_level_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Button(onClick = onResolve) {
            Text(
                stringResource(
                    if (title.editionLocalId != null) {
                        AYMR.strings.sync_conflicts_resolve_button
                    } else {
                        AYMR.strings.sync_conflicts_open_incorporation
                    },
                ),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun androidx.compose.foundation.lazy.LazyItemScope.ConflictedSeasonCard(
    season: ConflictedSeasonSummary,
    onResolve: () -> Unit,
) {
    SyncSection(highlighted = true) {
        Text(text = season.titleName, style = MaterialTheme.typography.titleSmall)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(
                    if (season.isCycle) {
                        AYMR.strings.sync_conflicts_cycle_badge
                    } else {
                        AYMR.strings.sync_conflicts_parent_order_badge
                    },
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                text = "·",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (season.conflictCount == 1) {
                    stringResource(AYMR.strings.sync_conflicts_count_one)
                } else {
                    stringResource(AYMR.strings.sync_conflicts_count_other, season.conflictCount)
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Button(onClick = onResolve) {
            Text(
                stringResource(
                    if (season.editionLocalId != null) {
                        AYMR.strings.sync_conflicts_resolve_button
                    } else {
                        AYMR.strings.sync_conflicts_open_incorporation
                    },
                ),
            )
        }
    }
}

@Composable
private fun androidx.compose.foundation.lazy.LazyItemScope.SettingsConflictPreviewCard(
    conflict: CloudSettingsConflict,
    onReview: () -> Unit,
) {
    SyncSection(highlighted = false) {
        Text(text = syncSettingLabel(conflict), style = MaterialTheme.typography.titleSmall)
        Text(
            text = stringResource(
                AYMR.strings.sync_settings_row_values,
                syncSettingValue(conflict, conflict.device),
                syncSettingValue(conflict, conflict.cloud),
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = onReview) {
            Text(stringResource(AYMR.strings.sync_conflicts_resolve_button))
        }
    }
}

@Composable
private fun androidx.compose.foundation.lazy.LazyItemScope.AllCaughtUpCard(
    title: String,
    body: String,
) {
    SyncSection(highlighted = false) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Outlined.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text = title, style = MaterialTheme.typography.titleSmall)
                Text(text = body, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal fun isStackConflictsPrivate(state: LibrarySyncState, stack: Stack): Boolean = false

internal fun isSettingsConflictsPrivate(state: LibrarySyncState): Boolean = false

internal fun isSettingsConflictsCaughtUp(state: LibrarySyncState): Boolean =
    state.settingsLibrariesReady && !state.settingsSync.failed

internal fun conflictedTitleCount(summary: SyncConflictSummary): Int =
    summary.anime.contentConflicts.size + summary.manga.contentConflicts.size

@Composable
internal fun syncConflictBreakdownLine(summary: SyncConflictSummary): String {
    val parts = buildList {
        val titles = conflictedTitleCount(summary)
        val categories = summary.anime.categoryConflictCount + summary.manga.categoryConflictCount
        val seasons = summary.anime.seasonConflictCount
        val migrations = summary.anime.migrationReviewCount + summary.manga.migrationReviewCount
        val settings = summary.settingsConflictCount
        if (titles > 0) add(stringResource(AYMR.strings.sync_conflicts_breakdown_titles, titles))
        if (categories > 0) add(stringResource(AYMR.strings.sync_conflicts_breakdown_categories, categories))
        if (seasons > 0) add(stringResource(AYMR.strings.sync_conflicts_breakdown_seasons, seasons))
        if (migrations > 0) add(stringResource(AYMR.strings.sync_conflicts_breakdown_migrations, migrations))
        if (settings > 0) add(stringResource(AYMR.strings.sync_conflicts_breakdown_settings, settings))
    }
    return parts.joinToString(" · ")
}

internal const val CATEGORY_CONFLICT_PREVIEW_LIMIT = 2

internal fun categoryConflictPreviewRemainder(
    totalCategoryConflicts: Int,
    shownPreviewCount: Int,
): Int = if (shownPreviewCount > 0) {
    (totalCategoryConflicts - shownPreviewCount).coerceAtLeast(0)
} else {
    0
}
