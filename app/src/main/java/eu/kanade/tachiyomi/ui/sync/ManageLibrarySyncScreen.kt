package eu.kanade.tachiyomi.ui.sync

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.domain.sync.LibrarySyncV3Platform
import eu.kanade.domain.sync.LocalIncorporationRunState
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.data.CloudSettingsReviewScreen
import eu.kanade.presentation.more.settings.screen.data.RestoreBackupScreen
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupRestoreJob
import eu.kanade.tachiyomi.sync.v3.LatteSyncSignInActivity
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

internal class ManageLibrarySyncScreen(private val fromOnboarding: Boolean = false) : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val runtime = LibrarySyncPlatform.runtime()
        val state = runtime?.state?.collectAsStateWithLifecycle()?.value
        val accountStatus = LibrarySyncV3Platform.account?.status?.collectAsStateWithLifecycle()?.value
        val incorporationStates = runtime?.localIncorporationState?.collectAsStateWithLifecycle()?.value.orEmpty()
        val pendingOutbox by produceState<Map<Stack, Long>>(
            initialValue = emptyMap(),
            runtime,
            state?.authenticated,
            accountStatus,
        ) {
            value = if (runtime != null && state?.authenticated == false && accountStatus == "unauthenticated") {
                withContext(Dispatchers.IO) { runtime.pendingOutboxCounts() }
            } else {
                emptyMap()
            }
        }
        val restoreGate = rememberLibraryRestoreGate()
        var signInLaunched by rememberSaveable { mutableStateOf(false) }
        var signInSucceeded by rememberSaveable { mutableStateOf(false) }
        var autoEnabledFromOnboarding by rememberSaveable { mutableStateOf(false) }
        var confirmDisable by remember(state?.enabled, restoreGate.blocked) { mutableStateOf(false) }
        val signIn = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (fromOnboarding) {
                if (result.resultCode == Activity.RESULT_OK) {
                    signInSucceeded = true
                } else {
                    navigator.pop()
                }
            }
        }
        val hasLocalLibrary by produceState<Boolean?>(
            initialValue = null,
            runtime,
            state?.authenticated,
            state?.enabled,
            state?.ready,
            state?.catalogueGeneration,
        ) {
            val activeRuntime = runtime ?: run {
                value = null
                return@produceState
            }
            value = try {
                val anime = activeRuntime.summary(Stack.ANIME)
                val manga = activeRuntime.summary(Stack.MANGA)
                if (anime == null || manga == null) {
                    null
                } else {
                    (
                        anime.titles +
                            manga.titles +
                            anime.favorites +
                            manga.favorites +
                            anime.categories +
                            manga.categories
                        ) > 0L
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        }
        val hasPendingHistoryClear by produceState(false, context, state?.enabled) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    HistoryClearJournal(
                        File(context.applicationContext.noBackupFilesDir, HISTORY_CLEAR_JOURNAL_FILE),
                    ).read().isNotEmpty()
                }.getOrDefault(false)
            }
        }
        LaunchedEffect(fromOnboarding, state?.authenticated) {
            if (fromOnboarding && state?.authenticated == false && !signInLaunched) {
                signInLaunched = true
                signIn.launch(
                    Intent(context, LatteSyncSignInActivity::class.java)
                        .putExtra(LatteSyncSignInActivity.EXTRA_FINISH_AFTER_SIGN_IN, true)
                        .putExtra(LatteSyncSignInActivity.EXTRA_AUTO_LAUNCH_OAUTH, true),
                )
            }
        }
        LaunchedEffect(
            fromOnboarding,
            signInSucceeded,
            autoEnabledFromOnboarding,
            runtime,
            state?.authenticated,
            state?.enabled,
            state?.ready,
            state?.differentProfileOwner,
            state?.switchingProfile,
            hasLocalLibrary,
            restoreGate.blocked,
        ) {
            if (fromOnboarding &&
                signInSucceeded &&
                !autoEnabledFromOnboarding &&
                runtime != null &&
                state != null &&
                state.authenticated &&
                !state.enabled &&
                state.ready &&
                !state.differentProfileOwner &&
                !state.switchingProfile &&
                hasLocalLibrary == false &&
                !restoreGate.blocked
            ) {
                autoEnabledFromOnboarding = true
                runtime.enable(true, recoverEmptyDevice = true)
            }
        }
        val restoreWork by remember(context) {
            context.workManager.getWorkInfosForUniqueWorkFlow(ReviewedBackupRestoreJob.NAME)
        }.collectAsState(initial = emptyList())
        val activeRestore = restoreWork.firstOrNull { !it.state.isFinished }
        val syncing = state?.let { current ->
            current.progress.values.any {
                (it.working && !it.displayCurrent) || it.health == LibrarySyncHealth.RETRYING
            } ||
                Stack.entries.any { stack ->
                    activeLocalIncorporationProgress(current, stack, incorporationStates[stack]) != null
                }
        } == true

        if (confirmDisable && runtime != null && state?.enabled == true && !restoreGate.blocked) {
            AlertDialog(
                onDismissRequest = { confirmDisable = false },
                title = { Text(stringResource(AYMR.strings.sync_overhaul_disable_confirm)) },
                text = { Text(stringResource(AYMR.strings.sync_overhaul_disable_explained)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmDisable = false
                            runtime.enable(false)
                        },
                    ) { Text(stringResource(AYMR.strings.sync_library_disable)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDisable = false }) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(AYMR.strings.sync_overhaul_title),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                    actions = {
                        if (runtime != null && state?.connected == true && !syncing) {
                            IconButton(onClick = { runtime.requestSync(userInitiated = true) }) {
                                Icon(
                                    Icons.Outlined.Sync,
                                    contentDescription = stringResource(AYMR.strings.sync_library_sync_now),
                                )
                            }
                        }
                    },
                )
            },
        ) { contentPadding ->
            BoxWithConstraints(modifier = Modifier.padding(contentPadding).fillMaxSize()) {
                val twoColumn = maxWidth >= 600.dp
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (fromOnboarding && state?.enabled == true && state.authenticated) {
                        item(key = "onboarding-continue") {
                            SyncSection(highlighted = true) {
                                Button(
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        Injekt.get<BasePreferences>().shownOnboardingFlow().set(true)
                                        navigator.pop()
                                    },
                                ) {
                                    Text(stringResource(AYMR.strings.onboarding_continue_to_library))
                                }
                            }
                        }
                    }
                    if (state != null && state.authenticated && LibrarySyncPlatform.available) {
                        item(key = "account-linked") {
                            TextPreferenceWidget(
                                title = stringResource(AYMR.strings.sync_overhaul_account_linked),
                                subtitle = stringResource(AYMR.strings.sync_overhaul_account_linked_summary),
                                icon = Icons.Outlined.AccountCircle,
                                onPreferenceClick = { LibrarySyncPlatform.openSignIn(context) },
                            )
                        }
                    }
                    if (activeRestore != null) {
                        item(key = "active-restore") {
                            SyncSection {
                                Text(
                                    stringResource(AYMR.strings.sync_overhaul_import_active),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(stringResource(AYMR.strings.sync_overhaul_import_independent))
                                OutlinedButton(
                                    onClick = {
                                        navigator.navigateSync(
                                            RestoreBackupScreen(null, jobId = activeRestore.id.toString()),
                                        )
                                    },
                                ) {
                                    Text(stringResource(AYMR.strings.sync_overhaul_view_import))
                                }
                            }
                        }
                    }
                    if (runtime != null && state != null) {
                        val connected = state.connected
                        val conflictSummary = state.conflictSummary
                        if (conflictSummary.hasConflicts) {
                            item(key = "conflicts-action-required") {
                                SyncSection(highlighted = true) {
                                    Text(
                                        text = if (conflictSummary.totalConflicts == 1) {
                                            stringResource(AYMR.strings.sync_conflicts_need_review_one)
                                        } else {
                                            stringResource(
                                                AYMR.strings.sync_conflicts_need_review_other,
                                                conflictSummary.totalConflicts,
                                            )
                                        },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                    val breakdown = syncConflictBreakdownLine(conflictSummary)
                                    if (breakdown.isNotBlank()) {
                                        Text(breakdown, style = MaterialTheme.typography.bodyMedium)
                                    }
                                    Button(onClick = { navigator.navigateSync(SyncConflictsScreen()) }) {
                                        Text(stringResource(AYMR.strings.sync_conflicts_review_action))
                                    }
                                }
                            }
                        }
                        if (!connected) {
                            item(key = "connection-cta") {
                                SyncSection {
                                    Text(
                                        stringResource(syncConnectionLabel(state, accountStatus)),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    if (!state.authenticated &&
                                        accountStatus == "unauthenticated" &&
                                        pendingOutbox.isNotEmpty()
                                    ) {
                                        listOf(Stack.MANGA, Stack.ANIME).forEach { stack ->
                                            val count = pendingOutbox[stack] ?: 0L
                                            if (count > 0L) {
                                                Text(
                                                    text = "${stringResource(stack.label)}: ${
                                                        stringResource(AYMR.strings.sync_status_pending_changes, count)
                                                    }",
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            }
                                        }
                                    }
                                    when {
                                        !state.authenticated && LibrarySyncPlatform.available -> Button(
                                            onClick = { LibrarySyncPlatform.openSignIn(context) },
                                        ) { Text(stringResource(state.accountActionLabel)) }
                                        state.authenticated &&
                                            !state.enabled &&
                                            state.ready &&
                                            !state.differentProfileOwner &&
                                            !state.switchingProfile -> {
                                            Text(stringResource(AYMR.strings.sync_redesign_recover_or_review))
                                            Button(
                                                enabled = !restoreGate.blocked,
                                                onClick = { runtime.enable(true, recoverEmptyDevice = true) },
                                            ) {
                                                Text(
                                                    stringResource(
                                                        if (hasLocalLibrary == true) {
                                                            AYMR.strings.sync_manage_enable_existing
                                                        } else {
                                                            AYMR.strings.sync_restore_start
                                                        },
                                                    ),
                                                )
                                            }
                                            if (restoreGate.blocked) {
                                                Text(
                                                    stringResource(
                                                        if (restoreGate.ready) {
                                                            AYMR.strings.sync_overhaul_import_blocks_changes
                                                        } else {
                                                            AYMR.strings.sync_overhaul_checking_import
                                                        },
                                                    ),
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        val stacks = listOf(Stack.ANIME, Stack.MANGA)
                        if (twoColumn) {
                            item(key = "stacks-tablet-row") {
                                val density = LocalDensity.current
                                val stackHeights = remember { mutableStateMapOf<Stack, Int>() }
                                val minContentHeight = equalizedStackCardMinHeightPx(stackHeights)
                                    ?.let { with(density) { it.toDp() } }
                                    ?: Dp.Unspecified
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    stacks.forEach { stack ->
                                        Box(modifier = Modifier.weight(1f)) {
                                            StackSyncOverviewCard(
                                                stack = stack,
                                                runtime = runtime,
                                                state = state,
                                                incorporationState = incorporationStates[stack],
                                                connected = connected,
                                                navigator = navigator,
                                                minContentHeight = minContentHeight,
                                                onContentHeightChanged = { height ->
                                                    if (height > 0 && stackHeights[stack] != height) {
                                                        stackHeights[stack] = height
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            stacks.forEach { stack ->
                                item(key = "stack-${stack.name}") {
                                    StackSyncOverviewCard(
                                        stack = stack,
                                        runtime = runtime,
                                        state = state,
                                        incorporationState = incorporationStates[stack],
                                        connected = connected,
                                        navigator = navigator,
                                    )
                                }
                            }
                        }
                        item(key = "tools-header") {
                            PreferenceGroupHeader(stringResource(AYMR.strings.sync_manage_tools_group))
                        }
                        item(key = "tool-settings") {
                            TextPreferenceWidget(
                                title = stringResource(AYMR.strings.sync_manage_settings),
                                subtitle = syncSettingsSummary(runtime, state),
                                icon = Icons.Outlined.Tune,
                                onPreferenceClick = { navigator.navigateSync(CloudSettingsReviewScreen()) },
                            )
                        }
                        item(key = "tool-extensions") {
                            TextPreferenceWidget(
                                title = stringResource(AYMR.strings.sync_extensions_title),
                                subtitle = stringResource(AYMR.strings.sync_extensions_entry_summary),
                                icon = Icons.Outlined.Extension,
                                onPreferenceClick = { navigator.navigateSync(SyncExtensionsScreen()) },
                            )
                        }
                        item(key = "tool-migrations") {
                            TextPreferenceWidget(
                                title = stringResource(AYMR.strings.sync_migration_continuity_title),
                                subtitle = stringResource(AYMR.strings.sync_migration_continuity_summary),
                                icon = Icons.Outlined.CompareArrows,
                                onPreferenceClick = { navigator.navigateSync(MigrationContinuityScreen()) },
                            )
                        }
                        if (state.enabled || hasPendingHistoryClear) {
                            item(key = "tool-history-clear") {
                                TextPreferenceWidget(
                                    title = stringResource(AYMR.strings.sync_history_title),
                                    subtitle = stringResource(AYMR.strings.sync_history_summary),
                                    icon = Icons.Outlined.DeleteSweep,
                                    onPreferenceClick = { navigator.navigateSync(HistoryClearScreen()) },
                                )
                            }
                        }
                        if (state.enabled) {
                            item(key = "control-header") {
                                PreferenceGroupHeader(stringResource(AYMR.strings.sync_manage_control_group))
                            }
                            item(key = "control-disable") {
                                TextPreferenceWidget(
                                    title = stringResource(AYMR.strings.sync_library_disable),
                                    subtitle = stringResource(
                                        when {
                                            !restoreGate.blocked -> AYMR.strings.sync_overhaul_disable_explained
                                            restoreGate.ready -> AYMR.strings.sync_overhaul_import_blocks_changes
                                            else -> AYMR.strings.sync_overhaul_checking_import
                                        },
                                    ),
                                    onPreferenceClick = if (restoreGate.blocked) {
                                        null
                                    } else {
                                        { confirmDisable = true }
                                    },
                                )
                            }
                        }
                        if (state.enabled && state.authenticated) {
                            item(key = "foreground-hint") {
                                Text(
                                    stringResource(AYMR.strings.sync_overhaul_foreground_hint),
                                    Modifier.padding(horizontal = 16.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    } else {
                        item {
                            Text(
                                stringResource(AYMR.strings.sync_overhaul_unavailable),
                                Modifier.padding(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LazyItemScope.StackSyncOverviewCard(
    stack: Stack,
    runtime: LibrarySyncRuntime,
    state: LibrarySyncState,
    incorporationState: LocalIncorporationRunState?,
    connected: Boolean,
    navigator: Navigator,
    minContentHeight: Dp = Dp.Unspecified,
    onContentHeightChanged: ((Int) -> Unit)? = null,
) {
    val stackConflicts = state.conflictSummary.forStack(stack)
    val visualState = resolveStackOverviewVisualState(state, stack, incorporationState)
    SyncSection(
        minContentHeight = minContentHeight,
        onContentHeightChanged = onContentHeightChanged,
    ) {
        Text(
            stringResource(stack.label),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        when (visualState) {
            is StackOverviewVisualState.Incorporating -> {
                LocalIncorporationProgressContent(progress = visualState.progress)
            }
            is StackOverviewVisualState.SyncProgress -> {
                SyncProgressContent(
                    progress = visualState.progress,
                    stack = stack,
                    conflictCount = stackConflicts.totalConflicts,
                    showChangeCounts = false,
                    stackStatus = state.stacks[stack],
                    onRetry = { runtime.requestSync(stack, userInitiated = true) },
                    onReview = { navigator.navigateSync(SyncLibraryScreen(stack, initialReview = true)) },
                )
            }
            is StackOverviewVisualState.StatusOnly -> {
                Text(
                    stringResource(
                        when {
                            connected -> state.stacks.getValue(stack).labelFor(state.progress[stack])
                            else -> AYMR.strings.sync_overhaul_library_disconnected
                        },
                    ),
                )
            }
        }
        OutlinedButton(
            onClick = {
                val destination = if (visualState is StackOverviewVisualState.Incorporating) {
                    LocalIncorporationScreen(stack)
                } else {
                    SyncLibraryScreen(stack, initialProgress = true)
                }
                navigator.navigateSync(destination)
            },
        ) { Text(stringResource(AYMR.strings.sync_redesign_progress)) }
        if (stackConflicts.totalConflicts > 0) {
            AssistChip(
                onClick = {
                    val tab = if (stack == Stack.ANIME) {
                        SyncConflictTab.ANIME
                    } else {
                        SyncConflictTab.MANGA
                    }
                    navigator.navigateSync(SyncConflictsScreen(tab))
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                label = {
                    Text(
                        if (stackConflicts.totalConflicts == 1) {
                            stringResource(AYMR.strings.sync_conflicts_need_review_one)
                        } else {
                            stringResource(
                                AYMR.strings.sync_conflicts_need_review_other,
                                stackConflicts.totalConflicts,
                            )
                        },
                    )
                },
            )
        }
        if (visualState is StackOverviewVisualState.StatusOnly && visualState.showReviewAction) {
            TextButton(
                onClick = {
                    navigator.navigateSync(SyncLibraryScreen(stack, initialReview = true))
                },
            ) { Text(stringResource(AYMR.strings.sync_library_review_action)) }
        }
    }
}

internal fun equalizedStackCardMinHeightPx(stackHeights: Map<Stack, Int>): Int? =
    stackHeights.values.maxOrNull()?.takeIf { it > 0 }

internal fun syncConnectionLabel(state: LibrarySyncState, accountStatus: String? = null) = when {
    state.profileReadFailed -> AYMR.strings.sync_library_profile_unavailable
    state.switchingProfile -> AYMR.strings.sync_library_switching_profile
    state.differentProfileOwner -> AYMR.strings.sync_library_other_owner
    !state.ready -> AYMR.strings.sync_status_preparing
    !state.authenticated && accountStatus == "unauthenticated" -> AYMR.strings.sync_v3_session_expired
    !state.authenticated && state.capturingOffline -> AYMR.strings.sync_library_offline
    !state.authenticated -> AYMR.strings.sync_library_waiting_account
    !state.enabled -> AYMR.strings.sync_manage_disabled
    else -> AYMR.strings.sync_manage_connected
}

internal val LibrarySyncState.connected: Boolean
    get() = ready && authenticated && enabled && !profileReadFailed && !differentProfileOwner && !switchingProfile

internal val LibrarySyncState.accountActionLabel
    get() = if (capturingOffline) AYMR.strings.sync_overhaul_reconnect_account else AYMR.strings.sync_manage_sign_in
