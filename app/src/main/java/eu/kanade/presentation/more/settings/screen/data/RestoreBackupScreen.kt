package eu.kanade.presentation.more.settings.screen.data

import android.content.Context
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.work.WorkInfo
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupRead
import eu.kanade.tachiyomi.data.backup.restore.RestoreWorkUnavailableException
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupContents
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupEntry
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupEntryId
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupFailureReason
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupKind
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPlan
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupProgress
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPublicationJob
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupRestore
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupRestoreJob
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupResult
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupSection
import eu.kanade.tachiyomi.data.backup.restore.observeRestoreWork
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreFailure
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreOutcome
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreState
import eu.kanade.tachiyomi.data.backup.restore.reviewedRestoreChoices
import eu.kanade.tachiyomi.ui.browse.LibraryExtensionsScreen
import eu.kanade.tachiyomi.ui.category.CategoryReferenceReviewScreen
import eu.kanade.tachiyomi.ui.sync.CompletedCategoryReferences
import eu.kanade.tachiyomi.ui.sync.ManageLibrarySyncScreen
import eu.kanade.tachiyomi.ui.sync.SyncBackupsScreen
import eu.kanade.tachiyomi.ui.sync.SyncDestination
import eu.kanade.tachiyomi.ui.sync.SyncSection
import eu.kanade.tachiyomi.ui.sync.navigateSync
import eu.kanade.tachiyomi.ui.sync.openSyncLibrary
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.UUID

class RestoreBackupScreen(
    private val uri: String?,
    private val cloudCopyId: String? = null,
    private val jobId: String? = null,
    private val fromOnboarding: Boolean = false,
    private val archivedRecoveryVolume: Boolean = false,
) : Screen(), SyncDestination {
    private var observedJobId: String? = jobId

    override val syncDestination: String
        get() = observedJobId?.let { "restore-job:$it" } ?: key

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val model =
            rememberScreenModel {
                RestoreBackupScreenModel(
                    context.applicationContext,
                    uri,
                    cloudCopyId,
                    observedJobId,
                    fromOnboarding,
                    archivedRecoveryVolume,
                )
            }
        val state by model.state.collectAsState()
        SideEffect { state.restoreJob?.let { observedJobId = it.toString() } }
        val openFile = rememberRestoreBackupFile(fromOnboarding)
        LaunchedEffect(state.result) {
            if (fromOnboarding && state.result?.canFinishOnboarding == true) {
                Injekt.get<BasePreferences>().shownOnboardingFlow().set(true)
            }
        }
        val runtime = LibrarySyncPlatform.runtime()
        val isArchivedVolume = archivedRecoveryVolume || state.archivedRecoveryVolume
        val isReviewStep = state.progress == null && state.result == null && state.step == BackupImportStep.REVIEW
        BackHandler(state.progress == null && state.result == null && state.step != BackupImportStep.SETUP) {
            model.previousStep()
        }

        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(
                        when {
                            isReviewStep -> AYMR.strings.import_review_heading
                            isArchivedVolume -> AYMR.strings.import_archived_volume_title
                            else -> AYMR.strings.import_title
                        },
                    ),
                    subtitle = if (isReviewStep) {
                        if (isArchivedVolume) {
                            stringResource(AYMR.strings.import_archived_volume_title)
                        } else {
                            state.fileName
                        }
                    } else {
                        null
                    },
                    navigateUp = {
                        if (state.progress == null && state.result == null && state.step != BackupImportStep.SETUP) {
                            model.previousStep()
                        } else {
                            navigator.pop()
                        }
                    },
                    actions = {
                        if (isReviewStep) {
                            ImportReviewHelp()
                        }
                    },
                    scrollBehavior = it,
                )
            },
        ) { contentPadding ->
            Column(Modifier.padding(contentPadding).fillMaxSize()) {
                when {
                    state.progress != null -> {
                        RestoreProgress(
                            progress = checkNotNull(state.progress),
                            plan = state.plan,
                            lastProgressAt = state.lastProgressAt,
                            workState = state.workState,
                            cloudAvailable = runtime != null,
                            onCancel = { ReviewedBackupRestoreJob.stop(context) },
                        )
                        if (runtime != null) {
                            TextButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { navigator.navigateSync(ManageLibrarySyncScreen()) },
                            ) { Text(stringResource(AYMR.strings.import_view_sync)) }
                        }
                    }
                    state.result != null -> RestoreResult(
                        state = state,
                        onReview = { navigator.navigateSync(CloudBackupRestoreReviewScreen()) },
                        onClose = { navigator.closeRestoreReview() },
                        onSync = runtime?.let { { navigator.navigateSync(ManageLibrarySyncScreen()) } },
                        onOpenExtensions = { stack -> navigator.push(LibraryExtensionsScreen(stack)) },
                        onReviewCategoryReferences = { stack -> navigator.push(CategoryReferenceReviewScreen(stack)) },
                        onOpenLibrary = {
                            openSyncLibrary(context, if ((state.contents?.manga ?: 0) > 0) Stack.MANGA else Stack.ANIME)
                        },
                    )
                    state.step == BackupImportStep.SETUP -> {
                        val basePreferences = remember { Injekt.get<BasePreferences>() }
                        val sourcePreferences = remember { Injekt.get<SourcePreferences>() }
                        val globalIncognito by basePreferences.incognitoMode().collectAsState()
                        val incognitoManga by sourcePreferences.incognitoMangaExtensions().collectAsState()
                        val incognitoAnime by sourcePreferences.incognitoAnimeExtensions().collectAsState()
                        ImportSetupOverview(
                            contents = state.sourceContents ?: state.contents,
                            name = state.fileName,
                            size = state.fileSize,
                            included = state.included,
                            includePrivate = state.options.includePrivate,
                            includeExtensions = state.options.includeExtensions,
                            includeOutside = state.options.includeOutsideLibrary,
                            includeHistory = state.options.includeHistory,
                            archivedRecoveryVolume = isArchivedVolume,
                            loading = state.loading,
                            failed = state.failed,
                            accountIndependent = uri != null || isArchivedVolume || jobId != null,
                            contextChanged = state.contextChanged,
                            interrupted = state.restoreJob != null && state.failed,
                            blockedPublication = state.blockedPublication,
                            omittedPlan = state.plan,
                            globalIncognitoActive = globalIncognito,
                            hasIncognitoExtensions = incognitoManga.isNotEmpty() || incognitoAnime.isNotEmpty(),
                            onSections = model::includeSections,
                            onPrivate = { model.updateOptions { options -> options.copy(includePrivate = it) } },
                            onExtensions = { model.updateOptions { options -> options.copy(includeExtensions = it) } },
                            onOutside = { model.updateOptions { options -> options.copy(includeOutsideLibrary = it) } },
                            onHistory = { model.updateOptions { options -> options.copy(includeHistory = it) } },
                            onContinue = model::continueToReview,
                            onRetry = { model.preview(state.options, advanceToReview = true) },
                            onChooseAnother = openFile.takeIf { (uri != null || jobId != null) && !isArchivedVolume },
                            onSync = runtime?.let { { navigator.navigateSync(ManageLibrarySyncScreen()) } },
                        )
                    }
                    else -> RestoreReview(
                        state = state,
                        onPreview = { model.preview(it) },
                        onChoose = model::choose,
                        onApply = {
                            if (state.plan?.publicationPending == true && runtime != null) {
                                navigator.navigateSync(ManageLibrarySyncScreen())
                            } else {
                                model.apply()
                            }
                        },
                        onClose = { navigator.closeRestoreReview() },
                    )
                }
            }
        }
    }
}

private fun Navigator.closeRestoreReview() {
    if (items.any { it is SyncBackupsScreen }) {
        navigateSync(SyncBackupsScreen())
    } else {
        pop()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.RestoreReview(
    state: RestoreBackupScreenModel.State,
    onPreview: (RestoreReviewOptions) -> Unit,
    onChoose: (List<ReviewedBackupEntryId>, ReviewedBackupChoice) -> Unit,
    onApply: () -> Unit,
    onClose: () -> Unit,
) {
    val plan = state.plan
    val groups = remember(plan, state.included) {
        backupImportReviewGroups(plan?.entries.orEmpty(), state.included)
    }
    val ordered = remember(groups) { groups.flatMap { it.entries } }
    val order = remember(ordered) { ordered.mapIndexed { index, entry -> entry.id to index }.toMap() }
    val allConflicts = remember(ordered) { ordered.filter { it.kind == ReviewedBackupKind.CONFLICT } }
    val pending = remember(allConflicts, state.choices) {
        allConflicts.filter { it.id !in state.choices }
    }
    val restoreCount = remember(ordered, state.choices) {
        ordered.count { (state.choices[it.id] ?: it.kind.defaultRestoreChoice) != ReviewedBackupChoice.SKIP }
    }
    val pendingBySection = remember(pending) { pending.groupingBy { it.section }.eachCount() }
    val commonConflictChoice = remember(allConflicts, state.choices) {
        val first = allConflicts.firstOrNull()?.id?.let(state.choices::get)
        if (first != null && allConflicts.all { state.choices[it.id] == first }) first else null
    }
    val missingParents = remember(plan, state.choices, state.included) {
        plan?.let { backupImportMissingAnimeParents(it, state.choices, state.included) }.orEmpty()
    }
    var inspectItems by remember(plan) { mutableStateOf(false) }
    var expanded by remember(plan) { mutableStateOf(emptySet<String>()) }
    var comparison by remember(plan) { mutableStateOf<ReviewedBackupEntry?>(null) }
    var pendingBulkChoice by remember(plan) { mutableStateOf<ReviewedBackupChoice?>(null) }
    var target by remember(plan) { mutableStateOf<ReviewedBackupEntryId?>(null) }
    var jump by remember { mutableStateOf<ReviewedBackupEntryId?>(null) }
    val listState = rememberLazyListState()
    val groupStarts = remember(groups, expanded) { backupImportGroupStarts(groups, expanded) }
    val scrolledGroup by remember(ordered, groups, expanded, listState) {
        derivedStateOf {
            val first = listState.layoutInfo.visibleItemsInfo
                .firstOrNull { it.index == listState.firstVisibleItemIndex }
            val entry = (first?.key as? Int)?.let(ordered::getOrNull)
            groups.firstOrNull { it.section == entry?.section && it.kind == entry?.kind && it.key in expanded }
        }
    }

    if (!inspectItems &&
        !state.loading &&
        !state.failed &&
        plan != null &&
        !plan.publicationPending &&
        allConflicts.isEmpty() &&
        restoreCount > 0
    ) {
        RestoreQuickConfirm(
            plan = plan,
            included = state.included,
            groups = groups,
            restoreCount = restoreCount,
            excludedOutsideLibrary = excludedOutsideLibraryCount(plan, state.sourceContents, state.included),
            onApply = onApply,
            onInspect = { inspectItems = true },
        )
        return
    }

    LaunchedEffect(jump, plan) {
        val id = jump ?: return@LaunchedEffect
        val group = groups.firstOrNull { group -> group.entries.any { it.id == id } }
        val header = group?.let { groupStarts[it.key] }
        val row = group?.entries.orEmpty().indexOfFirst { it.id == id }
        if (header != null && row >= 0 && group?.key in expanded) {
            listState.requestScrollToItem(header + 1 + row)
        }
        jump = null
    }

    Box(modifier = Modifier.weight(1f)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(bottom = if (expanded.isEmpty()) 0.dp else 64.dp),
        ) {
            item {
                if (DeviceUtil.isMiui && DeviceUtil.isMiuiOptimizationDisabled()) {
                    WarningBanner(MR.strings.restore_miui_warning)
                }
                val hasStatus = missingParents.isNotEmpty() ||
                    state.loading ||
                    state.failed ||
                    plan != null &&
                    (
                        plan.isLegacy ||
                            plan.publicationPending ||
                            plan.hasOmittedProgress ||
                            ordered.isEmpty()
                        )
                if (hasStatus) {
                    Column(modifier = reviewPadding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (missingParents.isNotEmpty()) {
                            Text(
                                stringResource(AYMR.strings.import_missing_anime_parent),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (state.loading) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        if (state.failed) {
                            Text(
                                stringResource(AYMR.strings.backup_sync_restore_error),
                                color = MaterialTheme.colorScheme.error,
                            )
                            TextButton(onClick = { onPreview(state.options) }) {
                                Text(stringResource(MR.strings.action_retry))
                            }
                        }
                        if (plan != null) {
                            if (plan.hasOmittedProgress) {
                                IncognitoOmissionNotice(plan = plan)
                            }
                            if (plan.isLegacy) Text(stringResource(AYMR.strings.backup_sync_legacy_file))
                            if (plan.publicationPending) {
                                Text(stringResource(AYMR.strings.backup_sync_result_cloud_pending))
                            } else if (ordered.isEmpty()) {
                                Text(stringResource(AYMR.strings.backup_sync_no_differences))
                            }
                        }
                    }
                }
            }

            groups.forEachIndexed { index, group ->
                val section = group.section
                val entries = group.entries
                val isConflict = group.kind == ReviewedBackupKind.CONFLICT
                val isExpanded = group.key in expanded
                if (index == 0 || groups[index - 1].kind != group.kind) {
                    item(key = group.kind.name) {
                        Column(modifier = reviewPadding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                stringResource(
                                    if (isConflict) {
                                        AYMR.strings.import_review_differences
                                    } else {
                                        AYMR.strings.import_review_additions
                                    },
                                ),
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                stringResource(
                                    if (isConflict) {
                                        AYMR.strings.import_review_differences_hint
                                    } else {
                                        AYMR.strings.import_review_additions_hint
                                    },
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (isConflict && allConflicts.size > 1) {
                                BulkDifferencesCard(
                                    conflictCount = allConflicts.size,
                                    selectedChoice = commonConflictChoice,
                                    onSelect = { choice ->
                                        if (choice != commonConflictChoice) {
                                            val overridesExisting = allConflicts.any {
                                                val existing = state.choices[it.id]
                                                existing != null && existing != choice
                                            }
                                            if (overridesExisting) {
                                                pendingBulkChoice = choice
                                            } else {
                                                onChoose(allConflicts.map { it.id }, choice)
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                item(key = group.key) {
                    HorizontalDivider()
                    ReviewHeader(
                        title = stringResource(section.label),
                        subtitle = pluralStringResource(
                            if (isConflict) {
                                AYMR.plurals.import_review_section_differences
                            } else {
                                AYMR.plurals.import_review_section_additions
                            },
                            entries.size,
                            entries.size,
                        ),
                        pending = if (isConflict) pendingBySection[section] ?: 0 else 0,
                        expanded = isExpanded,
                        onClick = { expanded = if (isExpanded) expanded - group.key else expanded + group.key },
                    )
                    if (isExpanded && entries.size > 1) {
                        Column(modifier = reviewPadding) {
                            Text(
                                stringResource(AYMR.strings.backup_sync_batch),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (isConflict) {
                                    ReviewedBackupChoice.entries.forEach { choice ->
                                        TextButton(onClick = { onChoose(entries.map { it.id }, choice) }) {
                                            Text(stringResource(choice.label))
                                        }
                                    }
                                } else {
                                    TextButton(
                                        onClick = {
                                            onChoose(entries.map { it.id }, ReviewedBackupChoice.USE_BACKUP)
                                        },
                                    ) {
                                        Text(stringResource(AYMR.strings.import_batch_additions_use))
                                    }
                                    TextButton(
                                        onClick = {
                                            onChoose(entries.map { it.id }, ReviewedBackupChoice.SKIP)
                                        },
                                    ) {
                                        Text(stringResource(AYMR.strings.import_batch_additions_skip))
                                    }
                                }
                            }
                        }
                    }
                }
                if (isExpanded) {
                    items(entries, key = { order.getValue(it.id) }, contentType = { it.kind }) { entry ->
                        val highlighted = target == entry.id && entry.id !in state.choices
                        val selected = state.choices[entry.id] ?: entry.kind.defaultRestoreChoice
                        Surface(
                            color = if (highlighted) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                Color.Transparent
                            },
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().then(reviewPadding)) {
                                Text(
                                    if (entry.section == ReviewedBackupSection.APP_SETTINGS ||
                                        entry.section == ReviewedBackupSection.SOURCE_SETTINGS
                                    ) {
                                        syncSettingLabel(entry.label)
                                    } else {
                                        entry.label
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                if (entry.kind == ReviewedBackupKind.CONFLICT) {
                                    TextButton(onClick = { comparison = entry }) {
                                        Text(stringResource(AYMR.strings.import_compare))
                                    }
                                }
                                Text(
                                    stringResource(
                                        if (entry.kind == ReviewedBackupKind.ADDITION) {
                                            AYMR.strings.backup_sync_addition
                                        } else {
                                            AYMR.strings.backup_sync_difference
                                        },
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ReviewedBackupChoice.entries.forEach { choice ->
                                        if (entry.kind == ReviewedBackupKind.CONFLICT ||
                                            choice != ReviewedBackupChoice.KEEP_DEVICE
                                        ) {
                                            FilterChip(
                                                selected = selected == choice,
                                                onClick = { onChoose(listOf(entry.id), choice) },
                                                label = { Text(stringResource(choice.label)) },
                                            )
                                        }
                                    }
                                }
                                if (selected != null) {
                                    Text(
                                        stringResource(
                                            when (selected) {
                                                ReviewedBackupChoice.USE_BACKUP ->
                                                    AYMR.strings.import_choice_backup_hint
                                                ReviewedBackupChoice.SKIP -> AYMR.strings.import_choice_skip_hint
                                                ReviewedBackupChoice.KEEP_DEVICE ->
                                                    if (
                                                        section == ReviewedBackupSection.MANGA ||
                                                        section == ReviewedBackupSection.ANIME
                                                    ) {
                                                        AYMR.strings.import_choice_keep_title_hint
                                                    } else {
                                                        AYMR.strings.import_choice_keep_component_hint
                                                    }
                                            },
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        scrolledGroup?.let { group ->
            val header = groupStarts.getValue(group.key)
            SmallFloatingActionButton(
                onClick = { listState.requestScrollToItem(header) },
                modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
            ) {
                Icon(
                    Icons.Default.ArrowUpward,
                    stringResource(AYMR.strings.backup_sync_section_top, stringResource(group.section.label)),
                )
            }
        }
    }

    HorizontalDivider()
    if (pending.isNotEmpty()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                pendingLabel(pending.size),
                modifier = Modifier
                    .align(Alignment.CenterVertically)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(
                modifier = Modifier.align(Alignment.CenterVertically),
                onClick = {
                    val current = target?.let(order::getValue) ?: -1
                    val next = pending.firstOrNull { order.getValue(it.id) > current } ?: pending.first()
                    val group = groups.first { it.section == next.section && it.kind == next.kind }
                    expanded = expanded + group.key
                    target = next.id
                    jump = next.id
                },
            ) {
                Text(stringResource(AYMR.strings.backup_sync_next_pending))
            }
        }
    } else if (ordered.isNotEmpty()) {
        Text(
            stringResource(AYMR.strings.backup_sync_review_complete),
            modifier = reviewPadding.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (plan != null && ordered.isEmpty() && !state.loading && !state.failed) {
        RestoreButton(stringResource(MR.strings.action_close), onClick = onClose)
    } else {
        RestoreButton(
            label = stringResource(
                if (plan?.publicationPending == true) {
                    AYMR.strings.backup_sync_result_view_sync
                } else {
                    AYMR.strings.import_apply_local
                },
            ),
            enabled = !state.loading &&
                !state.failed &&
                (plan?.publicationPending == true || ordered.isNotEmpty() && pending.isEmpty()),
            onClick = onApply,
        )
    }
    comparison?.let { entry ->
        ImportComparisonDialog(entry, plan?.comparisons?.get(entry.id)) { comparison = null }
    }
    pendingBulkChoice?.let { choice ->
        val overriddenCount = allConflicts.count {
            val existing = state.choices[it.id]
            existing != null && existing != choice
        }
        val choiceLabel = stringResource(choice.label)
        AlertDialog(
            onDismissRequest = { pendingBulkChoice = null },
            title = { Text(stringResource(AYMR.strings.import_batch_confirm_title)) },
            text = {
                Text(
                    pluralStringResource(
                        AYMR.plurals.import_batch_confirm_body,
                        overriddenCount,
                        allConflicts.size,
                        choiceLabel,
                        overriddenCount,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingBulkChoice = null
                        onChoose(allConflicts.map { it.id }, choice)
                    },
                ) {
                    Text(choiceLabel)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingBulkChoice = null }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun BulkDifferencesCard(
    conflictCount: Int,
    selectedChoice: ReviewedBackupChoice?,
    onSelect: (ReviewedBackupChoice) -> Unit,
) {
    val options = listOf(
        ReviewedBackupChoice.USE_BACKUP to stringResource(AYMR.strings.import_batch_choice_backup),
        ReviewedBackupChoice.KEEP_DEVICE to stringResource(AYMR.strings.import_batch_choice_device),
    )
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = pluralStringResource(
                        AYMR.plurals.import_batch_all_differences_title,
                        conflictCount,
                        conflictCount,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(AYMR.strings.import_batch_all_differences_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                options.forEachIndexed { index, (choice, label) ->
                    SegmentedButton(
                        selected = selectedChoice == choice,
                        onClick = { onSelect(choice) },
                        shape = SegmentedButtonDefaults.itemShape(index, options.size),
                    ) {
                        Text(
                            text = label,
                            maxLines = 2,
                            textAlign = TextAlign.Center,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.RestoreQuickConfirm(
    plan: ReviewedBackupPlan,
    included: Set<ReviewedBackupSection>,
    groups: List<BackupImportReviewGroup>,
    restoreCount: Int,
    excludedOutsideLibrary: Int,
    onApply: () -> Unit,
    onInspect: () -> Unit,
) {
    val selectedContents = remember(plan, included) { ReviewedBackupContents.from(plan.payload, included) }
    LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            if (DeviceUtil.isMiui && DeviceUtil.isMiuiOptimizationDisabled()) {
                WarningBanner(MR.strings.restore_miui_warning)
            }
            SyncSection(highlighted = false) {
                Text(
                    stringResource(AYMR.strings.backup_sync_review_complete),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleLarge,
                )
                if (plan.isLegacy) {
                    Text(stringResource(AYMR.strings.backup_sync_legacy_file))
                }
                if (plan.hasOmittedProgress) {
                    IncognitoOmissionNotice(plan = plan)
                }
                Text(
                    stringResource(AYMR.strings.import_review_additions_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ImportContentsSummary(selectedContents)
                if (excludedOutsideLibrary > 0) {
                    Text(
                        stringResource(AYMR.strings.import_outside_excluded_count, excludedOutsideLibrary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                groups.forEach { group ->
                    Text(
                        "${stringResource(group.section.label)}: ${group.entries.size}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
    HorizontalDivider()
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            modifier = Modifier.fillMaxWidth(),
            onClick = onApply,
        ) {
            Text(stringResource(AYMR.strings.import_restore_now, restoreCount))
        }
        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            onClick = onInspect,
        ) {
            Text(stringResource(AYMR.strings.import_review_items_optional))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImportReviewHelp() {
    val tooltipState = rememberTooltipState(isPersistent = true)
    val scope = rememberCoroutineScope()
    TooltipBox(
        positionProvider = TooltipDefaults.rememberRichTooltipPositionProvider(),
        state = tooltipState,
        tooltip = {
            RichTooltip(
                title = { Text(stringResource(AYMR.strings.import_review_help)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(AYMR.strings.import_review_hint))
                        Text(stringResource(AYMR.strings.import_sync_effect_hint))
                        Text(stringResource(AYMR.strings.backup_sync_review_summary))
                    }
                },
                action = {
                    TextButton(onClick = tooltipState::dismiss) {
                        Text(stringResource(MR.strings.action_close))
                    }
                },
            )
        },
    ) {
        IconButton(
            onClick = {
                if (tooltipState.isVisible) tooltipState.dismiss() else scope.launch { tooltipState.show() }
            },
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
                contentDescription = stringResource(AYMR.strings.import_review_help),
            )
        }
    }
}

@Composable
internal fun ReviewHeader(
    title: String,
    expanded: Boolean,
    onClick: () -> Unit,
    subtitle: String? = null,
    pending: Int? = null,
) {
    val description = stringResource(
        if (expanded) AYMR.strings.backup_sync_expanded else AYMR.strings.backup_sync_collapsed,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                heading()
                stateDescription = description
            }
            .heightIn(min = 48.dp)
            .then(reviewPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (pending != null && pending > 0) {
            Text(
                pendingLabel(pending),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
    }
}

@Composable
private fun pendingLabel(count: Int): String = pluralStringResource(
    AYMR.plurals.backup_sync_pending_count,
    count,
    count,
)

@Composable
private fun ColumnScope.RestoreProgress(
    progress: RestoreProgress,
    plan: ReviewedBackupPlan?,
    lastProgressAt: Long?,
    workState: WorkInfo.State?,
    cloudAvailable: Boolean,
    onCancel: () -> Unit,
) {
    var cancelling by remember { mutableStateOf(false) }
    val localProgress = (progress as? RestoreProgress.Local)?.progress
    val labels = remember(plan) { plan?.entries.orEmpty().associate { it.id to it.label } }
    val title = when (progress) {
        RestoreProgress.Checking -> stringResource(AYMR.strings.backup_sync_progress_checking)
        is RestoreProgress.Local -> when (val local = progress.progress) {
            ReviewedBackupProgress.Applying -> stringResource(AYMR.strings.backup_sync_progress_applying)
            is ReviewedBackupProgress.Section -> stringResource(
                AYMR.strings.backup_sync_progress_section,
                stringResource(local.section.label),
            )
            is ReviewedBackupProgress.Libraries -> stringResource(AYMR.strings.backup_sync_progress_libraries)
            ReviewedBackupProgress.Finalizing -> stringResource(AYMR.strings.backup_sync_progress_finalizing)
        }
    }
    LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            SyncSection {
                Text(
                    title,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(stringResource(AYMR.strings.backup_sync_background_hint))
                if (workState == WorkInfo.State.ENQUEUED || workState == WorkInfo.State.BLOCKED) {
                    Text(stringResource(AYMR.strings.import_waiting_android))
                }
                lastProgressAt?.let { ImportLastProgress(it) }
                Text(
                    stringResource(
                        if (cloudAvailable) {
                            AYMR.strings.import_local_not_cloud
                        } else {
                            AYMR.strings.import_local_account_independent
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                when (localProgress) {
                    is ReviewedBackupProgress.Section -> SectionProgress(localProgress, labels)
                    is ReviewedBackupProgress.Libraries -> {
                        LibraryProgress(stringResource(AYMR.strings.label_anime), localProgress.anime, labels)
                        HorizontalDivider()
                        LibraryProgress(stringResource(AYMR.strings.label_manga), localProgress.manga, labels)
                    }
                    else -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
    HorizontalDivider()
    OutlinedButton(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
        enabled = !cancelling,
        onClick = {
            cancelling = true
            onCancel()
        },
    ) {
        Text(stringResource(AYMR.strings.import_cancel_restore))
    }
}

@Composable
private fun LibraryProgress(
    title: String,
    library: ReviewedBackupProgress.Library,
    labels: Map<ReviewedBackupEntryId, String>,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        when {
            library.complete -> Text(stringResource(AYMR.strings.backup_sync_progress_library_complete))
            library.section == null -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            else -> {
                val section = library.section
                if (section.section == ReviewedBackupSection.ANIME_CATEGORIES ||
                    section.section == ReviewedBackupSection.MANGA_CATEGORIES
                ) {
                    Text(stringResource(section.section.label), style = MaterialTheme.typography.bodyMedium)
                }
                SectionProgress(section, labels)
            }
        }
    }
}

@Composable
private fun SectionProgress(
    section: ReviewedBackupProgress.Section,
    labels: Map<ReviewedBackupEntryId, String>,
) {
    section.currentTitle?.let(labels::get)?.let { title ->
        Text(title, style = MaterialTheme.typography.bodyMedium)
    }
    Text(stringResource(AYMR.strings.backup_sync_progress_count, section.processed, section.total))
    LinearProgressIndicator(
        progress = { section.processed.toFloat() / section.total.coerceAtLeast(1) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ExtensionRestoreResult(outcome: ExtensionRestoreOutcome) {
    val label = when (outcome.state) {
        ExtensionRestoreState.ALREADY_INSTALLED -> AYMR.strings.backup_extension_already_installed
        ExtensionRestoreState.INSTALLED -> AYMR.strings.backup_extension_installed
        ExtensionRestoreState.PENDING_TRUST -> AYMR.strings.backup_extension_pending_trust
        ExtensionRestoreState.KEPT_NEWER_VERSION -> AYMR.strings.backup_extension_kept_newer
        ExtensionRestoreState.INSTALLATION_REQUESTED -> AYMR.strings.backup_extension_requested
        ExtensionRestoreState.CANCELLED -> AYMR.strings.backup_extension_cancelled
        ExtensionRestoreState.INCOMPATIBLE -> AYMR.strings.backup_extension_incompatible
        ExtensionRestoreState.FAILED -> AYMR.strings.backup_extension_failed
    }
    Text(stringResource(label))
    if (outcome.pendingTrust && outcome.state != ExtensionRestoreState.PENDING_TRUST) {
        Text(stringResource(AYMR.strings.backup_extension_pending_trust))
    }
    outcome.failure?.let { failure ->
        val description = when (failure) {
            ExtensionRestoreFailure.INVALID_APK -> AYMR.strings.backup_extension_invalid_apk
            ExtensionRestoreFailure.UNSUPPORTED_EXTENSION -> AYMR.strings.backup_extension_unsupported
            ExtensionRestoreFailure.SIGNATURE_MISMATCH -> AYMR.strings.backup_extension_signature_mismatch
            ExtensionRestoreFailure.SAME_VERSION_DIFFERENT_APK -> AYMR.strings.backup_extension_content_mismatch
            ExtensionRestoreFailure.INSTALLATION_FAILED -> AYMR.strings.backup_extension_install_failed
            ExtensionRestoreFailure.INSTALLATION_BUSY -> AYMR.strings.backup_extension_install_busy
        }
        Text(stringResource(description), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun ColumnScope.RestoreResult(
    state: RestoreBackupScreenModel.State,
    onReview: () -> Unit,
    onClose: () -> Unit,
    onSync: (() -> Unit)?,
    onOpenLibrary: () -> Unit,
    onOpenExtensions: (Stack) -> Unit,
    onReviewCategoryReferences: (Stack) -> Unit,
) {
    val result = checkNotNull(state.result)
    var showExtensions by rememberSaveable { mutableStateOf(false) }
    var showIncidents by rememberSaveable { mutableStateOf(false) }
    LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            SyncSection(highlighted = result.failed > 0 || state.cloudReviewNeeded || state.syncPending) {
                val title = if (result.failed > 0) {
                    AYMR.strings.backup_sync_result_partial
                } else {
                    AYMR.strings.import_local_complete
                }
                Text(
                    stringResource(title),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleLarge,
                )
                if (state.cloudReviewNeeded) {
                    Text(stringResource(AYMR.strings.backup_sync_cloud_conflict))
                } else if (state.syncPending) {
                    Text(stringResource(AYMR.strings.backup_sync_result_cloud_pending))
                }
                Text(
                    stringResource(
                        if (onSync != null) {
                            AYMR.strings.import_local_not_cloud
                        } else {
                            AYMR.strings.import_local_account_independent
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                state.contents?.let {
                    Text(
                        stringResource(AYMR.strings.import_selected_contents),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    ImportContentsSummary(it)
                }
                Text(stringResource(AYMR.strings.backup_sync_result_applied, result.applied))
                if (result.preserved.isNotEmpty()) {
                    Text(stringResource(AYMR.strings.backup_sync_result_preserved, result.preserved.size))
                    Text(
                        stringResource(AYMR.strings.import_preserved_count_hint),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                result.skipped?.let { Text(stringResource(AYMR.strings.backup_sync_result_skipped, it)) }
                if (result.failed > 0) Text(stringResource(AYMR.strings.backup_sync_result_failed, result.failed))
            }
        }
        item {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(AYMR.strings.label_manga), style = MaterialTheme.typography.titleSmall)
                CompletedCategoryReferences(
                    stack = Stack.MANGA,
                    complete = true,
                    busy = false,
                    privateMode = false,
                    onReview = onReviewCategoryReferences,
                )
                Text(stringResource(AYMR.strings.label_anime), style = MaterialTheme.typography.titleSmall)
                CompletedCategoryReferences(
                    stack = Stack.ANIME,
                    complete = true,
                    busy = false,
                    privateMode = false,
                    onReview = onReviewCategoryReferences,
                )
            }
        }
        if (result.extensions.isNotEmpty()) {
            item {
                HorizontalDivider()
                ReviewHeader(
                    title = stringResource(AYMR.strings.backup_extension_results_title),
                    expanded = showExtensions,
                    onClick = { showExtensions = !showExtensions },
                )
                val pendingTrust = result.extensions.values.count { it.pendingTrust }
                if (pendingTrust > 0) {
                    Text(
                        stringResource(AYMR.strings.backup_extension_pending_count, pendingTrust),
                        modifier = reviewPadding,
                    )
                    TextButton(onClick = { onOpenExtensions(Stack.ANIME) }) {
                        Text(stringResource(AYMR.strings.sync_extensions_review_anime))
                    }
                    TextButton(onClick = { onOpenExtensions(Stack.MANGA) }) {
                        Text(stringResource(AYMR.strings.sync_extensions_review_manga))
                    }
                }
            }
            if (showExtensions) {
                items(result.extensions.entries.toList(), key = { it.key }) { (pkg, outcome) ->
                    Column(modifier = reviewPadding, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val label = state.plan?.entries?.firstOrNull {
                            it.section == ReviewedBackupSection.EXTENSIONS && it.id.key == pkg
                        }?.label ?: pkg
                        Text(label, style = MaterialTheme.typography.titleSmall)
                        ExtensionRestoreResult(outcome)
                    }
                }
            }
        }
        if (state.incidents.isNotEmpty()) {
            item {
                HorizontalDivider()
                ReviewHeader(
                    title = stringResource(AYMR.strings.backup_sync_result_view_incidents),
                    expanded = showIncidents,
                    onClick = { showIncidents = !showIncidents },
                )
            }
            if (showIncidents) {
                items(state.incidents) { entry ->
                    Column(modifier = reviewPadding) {
                        Text(entry.label, style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(entry.section.label), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    HorizontalDivider()
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.cloudReviewNeeded) {
            Button(modifier = Modifier.fillMaxWidth(), onClick = onReview) {
                Text(stringResource(AYMR.strings.backup_sync_result_review_cloud))
            }
        } else {
            Button(modifier = Modifier.fillMaxWidth(), onClick = onOpenLibrary) {
                Text(stringResource(AYMR.strings.import_open_library))
            }
        }
        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = onClose) {
            Text(stringResource(MR.strings.action_close))
        }
        onSync?.let { action ->
            TextButton(modifier = Modifier.fillMaxWidth(), onClick = action) {
                Text(stringResource(AYMR.strings.import_view_sync))
            }
        }
    }
}

@Composable
private fun ImportLastProgress(timestamp: Long) {
    var now by remember(timestamp) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(timestamp) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    Text(
        stringResource(AYMR.strings.import_last_progress, ((now - timestamp).coerceAtLeast(0) / 1_000).toString()),
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun RestoreButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
        enabled = enabled,
        onClick = onClick,
    ) {
        Text(label)
    }
}

private val reviewPadding = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)

private sealed interface RestoreProgress {
    data object Checking : RestoreProgress
    data class Local(val progress: ReviewedBackupProgress) : RestoreProgress
}

private val ReviewedBackupKind.defaultRestoreChoice: ReviewedBackupChoice?
    get() = if (this == ReviewedBackupKind.ADDITION) ReviewedBackupChoice.USE_BACKUP else null

private val ReviewedBackupChoice.label
    get() = when (this) {
        ReviewedBackupChoice.KEEP_DEVICE -> AYMR.strings.backup_sync_keep_device
        ReviewedBackupChoice.USE_BACKUP -> AYMR.strings.backup_sync_use_backup
        ReviewedBackupChoice.SKIP -> AYMR.strings.backup_sync_skip
    }

private val ReviewedBackupSection.label
    get() = when (this) {
        ReviewedBackupSection.MANGA -> AYMR.strings.label_manga
        ReviewedBackupSection.ANIME -> AYMR.strings.label_anime
        ReviewedBackupSection.MANGA_CATEGORIES -> AYMR.strings.backup_sync_manga_categories
        ReviewedBackupSection.ANIME_CATEGORIES -> AYMR.strings.backup_sync_anime_categories
        ReviewedBackupSection.APP_SETTINGS -> MR.strings.app_settings
        ReviewedBackupSection.SOURCE_SETTINGS -> MR.strings.source_settings
        ReviewedBackupSection.MANGA_EXTENSION_REPOS -> AYMR.strings.label_manga_extension_repos
        ReviewedBackupSection.ANIME_EXTENSION_REPOS -> AYMR.strings.label_anime_extension_repos
        ReviewedBackupSection.CUSTOM_BUTTONS -> AYMR.strings.custom_button_settings
        ReviewedBackupSection.EXTENSIONS -> MR.strings.label_extensions
    }

private data class RestoreReviewOptions(
    val includePrivate: Boolean = true,
    val includeExtensions: Boolean = true,
    val includeOutsideLibrary: Boolean = false,
    val includeHistory: Boolean = true,
)

private class RestoreBackupScreenModel(
    private val context: Context,
    private val uri: String?,
    private val cloudCopyId: String?,
    private val jobId: String?,
    private val fromOnboarding: Boolean,
    private val archivedRecoveryVolume: Boolean,
) : StateScreenModel<RestoreBackupScreenModel.State>(
    State(
        options = RestoreReviewOptions(includeHistory = !archivedRecoveryVolume),
        archivedRecoveryVolume = archivedRecoveryVolume,
    ),
) {
    private val restore = ReviewedBackupRestore(context)
    private val cloud get() = LibrarySyncPlatform.cloudBackup()
    private var cloudRead: CloudBackupRead? = null
    private var publishedPlan: ReviewedBackupPlan? = null
    private var previewedOptions: RestoreReviewOptions? = null
    private var previewedSections: Set<ReviewedBackupSection>? = null
    private var presentationRevision = 0L

    init {
        screenModelScope.launch {
            val revision = presentationRevision
            try {
                if (uri != null) {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.query(
                            uri.toUri(),
                            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                            null,
                            null,
                            null,
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                                mutableState.update {
                                    it.copy(
                                        fileName = name.takeIf { it >= 0 }?.let(cursor::getString),
                                        fileSize = size.takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getLong),
                                    )
                                }
                            }
                        }
                    }
                }
                val active = jobId?.let(UUID::fromString) ?: ReviewedBackupRestoreJob.active(context)
                if (active != null) {
                    observeRestore(active, null)
                } else if (uri != null) {
                    val inspected = runCatching { restore.inspectSourceContents(uri.toUri()) }.getOrNull()
                    if (inspected != null && revision == presentationRevision) {
                        mutableState.update { current ->
                            if (revision != presentationRevision || current.sourceContents != null) {
                                current
                            } else {
                                current.copy(sourceContents = inspected)
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (revision != presentationRevision) return@launch
                if (error is RestorePresentationUnavailable) {
                    invalidatePresentation()
                    return@launch
                }
                mutableState.update {
                    it.copy(
                        loading = false,
                        failed = true,
                        progress = null,
                    )
                }
            }
        }
        screenModelScope.launch {
            ReviewedBackupPublicationJob.journalChanges.collect { updatePublication() }
        }
        screenModelScope.launch {
            ContentSessions.providerChanges.drop(1).collect {
                invalidatePresentation()
            }
        }
        screenModelScope.launch {
            ContentPrivacyBoundary.changes.drop(1).filter { !ContentPrivacyBoundary.isChanging }.collect {
                handlePrivacyBoundaryChange()
            }
        }
    }

    private fun handlePrivacyBoundaryChange(forceRepreview: Boolean = false) {
        if (ContentPrivacyBoundary.isChanging) return
        val current = state.value
        if (current.applying || current.result != null) return
        val shouldRepreview = forceRepreview ||
            current.plan != null ||
            current.step == BackupImportStep.REVIEW ||
            current.loading
        presentationRevision++
        previewedOptions = null
        previewedSections = null
        mutableState.update {
            it.copy(
                plan = null,
                choices = emptyMap(),
                loading = false,
                failed = false,
                contextChanged = false,
            )
        }
        if (shouldRepreview) {
            preview(current.options, advanceToReview = current.step == BackupImportStep.REVIEW)
        }
    }

    private fun invalidatePresentation() {
        presentationRevision++
        publishedPlan = null
        cloudRead = null
        previewedOptions = null
        previewedSections = null
        mutableState.update {
            it.copy(
                plan = null,
                choices = emptyMap(),
                contents = null,
                sourceContents = null,
                result = null,
                incidents = emptyList(),
                progress = null,
                failed = true,
                contextChanged = true,
                blockedPublication = false,
                loading = false,
                step = BackupImportStep.SETUP,
                included = ReviewedBackupSection.entries.toSet(),
                options = RestoreReviewOptions(includeHistory = !archivedRecoveryVolume),
            )
        }
    }

    fun updateOptions(transform: (RestoreReviewOptions) -> RestoreReviewOptions) {
        if (state.value.loading || state.value.applying) return
        mutableState.update { current ->
            val updated = transform(current.options)
            var included = if (updated.includeExtensions) {
                current.included + ReviewedBackupSection.EXTENSIONS
            } else {
                current.included - ReviewedBackupSection.EXTENSIONS
            }
            if (updated.includePrivate && !current.options.includePrivate) {
                included = included + backupSettingsSections
            }
            current.copy(
                options = updated,
                included = included,
                failed = false,
                contextChanged = false,
            )
        }
    }

    fun continueToReview() {
        val current = state.value
        if (current.loading || current.applying || current.included.isEmpty() || current.blockedPublication) return
        val plan = current.plan
        if (plan != null &&
            !current.failed &&
            previewedOptions == current.options &&
            previewedSections == current.included &&
            plan.providerGeneration == ContentSessions.providerGeneration &&
            plan.privacyGeneration == ContentPrivacyBoundary.generation
        ) {
            mutableState.update { it.copy(step = BackupImportStep.REVIEW) }
        } else {
            preview(current.options, advanceToReview = true)
        }
    }

    fun preview(options: RestoreReviewOptions, advanceToReview: Boolean = false) {
        if (state.value.loading || state.value.applying) return
        val revision = presentationRevision
        mutableState.update {
            val included = if (options.includeExtensions) {
                it.included + ReviewedBackupSection.EXTENSIONS
            } else {
                it.included - ReviewedBackupSection.EXTENSIONS
            }
            it.copy(
                loading = true,
                failed = false,
                contextChanged = false,
                blockedPublication = false,
                options = options,
                plan = null,
                choices = emptyMap(),
                included = if (options.includePrivate &&
                    !it.options.includePrivate
                ) {
                    included + backupSettingsSections
                } else {
                    included
                },
                restoreJob = null,
            )
        }
        val includedSections = state.value.included.toSet()
        screenModelScope.launch {
            try {
                var capturedSourceContents: ReviewedBackupContents? = null
                val plan = when {
                    uri != null -> restore.preview(
                        uri.toUri(),
                        options.includePrivate,
                        options.includeExtensions,
                        options.includeOutsideLibrary,
                        includedSections = includedSections,
                        onSourceContents = { capturedSourceContents = it },
                    )
                    archivedRecoveryVolume -> {
                        val bytes = withContext(Dispatchers.IO) { LibrarySyncPlatform.archivedEpochImport() }
                        mutableState.update {
                            if (revision == presentationRevision) it.copy(fileSize = bytes.size.toLong()) else it
                        }
                        restore.preview(
                            bytes,
                            options.includePrivate,
                            options.includeExtensions,
                            options.includeOutsideLibrary,
                            includedSections = includedSections,
                            includeHistory = options.includeHistory,
                            onSourceContents = { capturedSourceContents = it },
                        )
                    }
                    else -> {
                        val read = checkNotNull(cloud).read(
                            cloudCopyId,
                            options.includePrivate,
                            options.includeExtensions,
                        )
                        cloudRead = read
                        restore.preview(
                            read.backup,
                            read.identity,
                            options.includePrivate,
                            options.includeExtensions,
                            options.includeOutsideLibrary,
                            includedSections = includedSections,
                            onSourceContents = { capturedSourceContents = it },
                        )
                    }
                }
                if (revision != presentationRevision || ContentPrivacyBoundary.isChanging) {
                    throw RestorePresentationUnavailable(privacyDrift = ContentPrivacyBoundary.isChanging)
                }
                val contents = ReviewedBackupContents.from(plan.payload)
                if (plan.providerGeneration != ContentSessions.providerGeneration ||
                    plan.privacyGeneration != ContentPrivacyBoundary.generation ||
                    revision != presentationRevision
                ) {
                    throw RestorePresentationUnavailable(
                        privacyDrift = plan.privacyGeneration != ContentPrivacyBoundary.generation,
                    )
                }
                previewedOptions = options
                previewedSections = includedSections
                mutableState.update {
                    if (revision != presentationRevision ||
                        plan.providerGeneration != ContentSessions.providerGeneration ||
                        plan.privacyGeneration != ContentPrivacyBoundary.generation
                    ) {
                        return@update it
                    }
                    it.copy(
                        loading = false,
                        plan = plan,
                        choices = plan.retainedChoices,
                        contents = contents,
                        sourceContents = capturedSourceContents ?: it.sourceContents ?: contents,
                        step = if (advanceToReview) BackupImportStep.REVIEW else it.step,
                    )
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (revision != presentationRevision) return@launch
                if (error is RestorePresentationUnavailable) {
                    if (error.privacyDrift) {
                        if (!ContentPrivacyBoundary.isChanging) {
                            handlePrivacyBoundaryChange(forceRepreview = true)
                        } else {
                            mutableState.update { it.copy(loading = false, failed = false, contextChanged = false) }
                        }
                    } else {
                        invalidatePresentation()
                    }
                    return@launch
                }
                mutableState.update {
                    it.copy(loading = false, failed = true)
                }
            }
        }
    }

    fun choose(ids: List<ReviewedBackupEntryId>, choice: ReviewedBackupChoice) {
        val current = state.value
        val plan = current.plan ?: return
        if (current.applying || current.loading) return
        val allowed = plan.entries.mapTo(hashSetOf()) { it.id }
        mutableState.update { it.copy(choices = it.choices + ids.filter(allowed::contains).associateWith { choice }) }
    }

    fun previousStep() {
        mutableState.update { it.copy(step = BackupImportStep.SETUP) }
    }

    fun includeSections(sections: Set<ReviewedBackupSection>, enabled: Boolean) {
        if (state.value.loading || state.value.applying) return
        mutableState.update { it.copy(included = if (enabled) it.included + sections else it.included - sections) }
    }

    fun apply() {
        val current = state.value
        val revision = presentationRevision
        val plan = current.plan ?: return
        if (current.loading || current.applying || current.failed || current.included.isEmpty()) return
        if (plan.entries.any {
                it.section in current.included && it.kind == ReviewedBackupKind.CONFLICT && it.id !in current.choices
            }
        ) {
            return
        }
        if (plan.providerGeneration == ContentSessions.providerGeneration &&
            (plan.privacyGeneration != ContentPrivacyBoundary.generation || ContentPrivacyBoundary.isChanging)
        ) {
            if (!ContentPrivacyBoundary.isChanging) {
                handlePrivacyBoundaryChange(forceRepreview = true)
            }
            return
        }
        mutableState.update { it.copy(progress = RestoreProgress.Checking) }
        screenModelScope.launch {
            try {
                cloudRead?.let { checkNotNull(cloud).validate(it) }
                val active = ReviewedBackupRestoreJob.active(context)
                if (active != null) {
                    observeRestore(active, null)
                    return@launch
                }
                if (plan.providerGeneration == ContentSessions.providerGeneration &&
                    (plan.privacyGeneration != ContentPrivacyBoundary.generation || ContentPrivacyBoundary.isChanging)
                ) {
                    throw RestorePresentationUnavailable(privacyDrift = true)
                }
                val choices = reviewedRestoreChoices(plan.entries, current.included, current.choices)
                val work = ReviewedBackupRestoreJob.enqueue(
                    context,
                    plan,
                    choices,
                    cloudRead,
                    ReviewedBackupContents.from(plan.payload, current.included),
                    fromOnboarding = fromOnboarding,
                    archivedRecoveryVolume = archivedRecoveryVolume || current.archivedRecoveryVolume,
                )
                observeRestore(work, plan)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (revision != presentationRevision) return@launch
                val privacyDrifted = plan.providerGeneration == ContentSessions.providerGeneration &&
                    (plan.privacyGeneration != ContentPrivacyBoundary.generation || ContentPrivacyBoundary.isChanging)
                if (privacyDrifted || (error is RestorePresentationUnavailable && error.privacyDrift)) {
                    mutableState.update { it.copy(progress = null, failed = false, contextChanged = false) }
                    if (!ContentPrivacyBoundary.isChanging) {
                        handlePrivacyBoundaryChange(forceRepreview = true)
                    }
                    return@launch
                }
                if (error is RestorePresentationUnavailable) {
                    invalidatePresentation()
                    return@launch
                }
                mutableState.update {
                    it.copy(
                        progress = null,
                        plan = null,
                        choices = emptyMap(),
                        failed = true,
                        step = BackupImportStep.SETUP,
                    )
                }
            }
        }
    }

    private suspend fun observeRestore(work: UUID, plan: ReviewedBackupPlan?) {
        val revision = presentationRevision
        val provider = ContentSessions.providerGeneration
        fun current(): Boolean = revision == presentationRevision &&
            provider == ContentSessions.providerGeneration
        mutableState.update { it.copy(progress = RestoreProgress.Checking, restoreJob = work) }
        val presentation = ReviewedBackupRestoreJob.presentation(context, work)
        if (presentation == null || !current()) {
            throw RestorePresentationUnavailable()
        }
        val observedPlan = plan ?: presentation.plan
        mutableState.update {
            if (current()) {
                it.copy(
                    contents = presentation.contents,
                    archivedRecoveryVolume = it.archivedRecoveryVolume || presentation.archivedRecoveryVolume,
                )
            } else {
                it
            }
        }
        val completed = ReviewedBackupRestoreJob.completed(context, work)
        val failure = ReviewedBackupRestoreJob.failureReason(context, work)
        val final = if (completed != null || failure != null) {
            null
        } else {
            try {
                val workInfo = context.workManager.getWorkInfoByIdFlow(work)
                observeRestoreWork(workInfo, { it.state.isFinished }) { observed ->
                    if (!current()) throw RestorePresentationUnavailable()
                    val progress = ReviewedBackupRestoreJob.progress(observed)
                    mutableState.update {
                        if (!current()) return@update it
                        it.copy(
                            progress = progress?.let { value -> RestoreProgress.Local(value) } ?: it.progress,
                            lastProgressAt = ReviewedBackupRestoreJob.lastProgressAt(observed),
                            workState = observed.state,
                        )
                    }
                }
            } catch (_: RestoreWorkUnavailableException) {
                null
            }
        }
        val durableResult = completed ?: ReviewedBackupRestoreJob.completed(context, work)
        if (durableResult != null || final?.state == WorkInfo.State.SUCCEEDED) {
            if (!current() || ReviewedBackupRestoreJob.presentation(context, work) == null) {
                throw RestorePresentationUnavailable()
            }
            val result = durableResult ?: ReviewedBackupRestoreJob.result(context, work)
            if (ReviewedBackupRestoreJob.presentation(context, work) == null || !current()) {
                throw RestorePresentationUnavailable()
            }
            publishedPlan = observedPlan.takeIf { result.syncPending }
            mutableState.update {
                if (!current()) return@update it
                it.copy(
                    progress = null,
                    plan = null,
                    choices = emptyMap(),
                    result = result,
                    syncPending = result.syncPending,
                    incidents = (plan?.entries ?: presentation.entries)
                        .filter { entry -> entry.id in result.incidents },
                )
            }
            updatePublication()
        } else {
            val failureReason = failure ?: ReviewedBackupRestoreJob.failureReason(context, work)
                ?: ReviewedBackupFailureReason.fromName(
                    final?.outputData?.getString(ReviewedBackupRestoreJob.FAILURE_REASON),
                )
            if (!current()) throw RestorePresentationUnavailable()
            if (final == null && failureReason == null) throw RestoreWorkUnavailableException()
            mutableState.update {
                if (!current()) return@update it
                it.copy(
                    progress = null,
                    plan = null,
                    choices = emptyMap(),
                    failed = true,
                    step = BackupImportStep.SETUP,
                    blockedPublication = failureReason == ReviewedBackupFailureReason.PUBLICATION_PENDING,
                )
            }
        }
    }

    private suspend fun updatePublication() {
        val plan = publishedPlan ?: return
        val publication = restore.backgroundPublication(plan)
        if (publishedPlan !== plan) return
        mutableState.update {
            it.copy(
                syncPending = publication != null,
                cloudReviewNeeded = publication?.requiresReview.orEmpty().isNotEmpty(),
            )
        }
    }

    data class State(
        val loading: Boolean = false,
        val progress: RestoreProgress? = null,
        val failed: Boolean = false,
        val syncPending: Boolean = false,
        val cloudReviewNeeded: Boolean = false,
        val options: RestoreReviewOptions = RestoreReviewOptions(),
        val plan: ReviewedBackupPlan? = null,
        val choices: Map<ReviewedBackupEntryId, ReviewedBackupChoice> = emptyMap(),
        val result: ReviewedBackupResult.Applied? = null,
        val incidents: List<ReviewedBackupEntry> = emptyList(),
        val step: BackupImportStep = BackupImportStep.SETUP,
        val included: Set<ReviewedBackupSection> = ReviewedBackupSection.entries.toSet(),
        val contents: ReviewedBackupContents? = null,
        val sourceContents: ReviewedBackupContents? = null,
        val fileName: String? = null,
        val fileSize: Long? = null,
        val lastProgressAt: Long? = null,
        val workState: WorkInfo.State? = null,
        val contextChanged: Boolean = false,
        val restoreJob: UUID? = null,
        val blockedPublication: Boolean = false,
        val archivedRecoveryVolume: Boolean = false,
    ) {
        val applying: Boolean get() = progress != null
    }
}

private class RestorePresentationUnavailable(
    val privacyDrift: Boolean = false,
) : IllegalStateException()

internal fun excludedOutsideLibraryCount(
    plan: ReviewedBackupPlan,
    sourceContents: ReviewedBackupContents?,
    included: Set<ReviewedBackupSection>,
): Int {
    if (plan.includeOutsideLibrary) return 0
    val hasLibrarySection = ReviewedBackupSection.MANGA in included || ReviewedBackupSection.ANIME in included
    if (!hasLibrarySection) return 0
    return (sourceContents?.outsideLibrary ?: 0).coerceAtLeast(0)
}
