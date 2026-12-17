package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.data.sync.causal.AnimeMigrationRepository
import aniyomi.data.sync.causal.MangaMigrationRepository
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.MigrationContinuityManifest
import aniyomi.domain.sync.causal.MigrationContinuityPair
import aniyomi.domain.sync.causal.MigrationContinuityStatus
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.MigrationPositionReview
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.DialogChoiceContent
import eu.kanade.presentation.components.DialogChoiceRow
import eu.kanade.presentation.components.formatPositionMilliseconds
import eu.kanade.presentation.more.settings.widget.InfoWidget
import eu.kanade.presentation.util.Screen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Immutable
internal data class MigrationItemInfo(
    val label: String,
    val position: Long,
)

@Immutable
internal data class MigrationPairDisplay(
    val label: String,
    val sourcePosition: Long? = null,
    val destinationPosition: Long? = null,
)

internal enum class MigrationContinuityGroup {
    NEEDS_ATTENTION,
    ACTIVE,
    STOPPED,
}

internal fun classifyMigrationContinuityEntry(manifest: MigrationContinuityManifest): MigrationContinuityGroup = when {
    manifest.followingDisabled || manifest.serverRetired -> MigrationContinuityGroup.STOPPED
    manifest.serverRejection != null ||
        manifest.followingPaused ||
        !manifest.serverValidated ||
        manifest.pairs.any {
            it.status == MigrationContinuityStatus.NEEDS_REVIEW ||
                it.status == MigrationContinuityStatus.NEEDS_POSITION_REVIEW
        } -> MigrationContinuityGroup.NEEDS_ATTENTION
    else -> MigrationContinuityGroup.ACTIVE
}

@Immutable
internal data class MigrationReviewEntry(
    val stack: Stack,
    val manifest: MigrationContinuityManifest,
    val sourceName: String,
    val destinationName: String,
    val isCurrent: () -> Boolean,
    val pairDisplays: Map<String, MigrationPairDisplay> = emptyMap(),
    val sourceSourceName: String? = null,
    val destinationSourceName: String? = null,
    val group: MigrationContinuityGroup = classifyMigrationContinuityEntry(manifest),
    val pendingReviewCount: Int = manifest.pairs.count {
        it.status == MigrationContinuityStatus.NEEDS_REVIEW ||
            it.status == MigrationContinuityStatus.NEEDS_POSITION_REVIEW
    },
    val reviewablePairs: List<MigrationContinuityPair> = manifest.pairs.filter {
        it.status in REVIEWABLE_MIGRATION_PAIR_STATUSES
    },
)

private val REVIEWABLE_MIGRATION_PAIR_STATUSES = setOf(
    MigrationContinuityStatus.NEEDS_REVIEW,
    MigrationContinuityStatus.NEEDS_POSITION_REVIEW,
    MigrationContinuityStatus.WAITING_FOR_CATALOG,
)

private fun migrationPairKey(source: MigrationLocator, destination: MigrationLocator): String =
    "${source.itemUrl.orEmpty()}|${destination.itemUrl.orEmpty()}"

private fun formatMigrationItemNumber(number: Double): String =
    if (number % 1.0 == 0.0) number.toLong().toString() else number.toString()

internal class MigrationContinuityScreenModel(
    private val preferences: BasePreferences = Injekt.get(),
    private val sources: SourcePreferences = Injekt.get(),
    private val legacyRepository: (Stack) -> MigrationPersistence = { stack ->
        when (stack) {
            Stack.MANGA -> MangaMigrationRepository(Injekt.get<MangaDatabaseHandler>())
            Stack.ANIME -> AnimeMigrationRepository(Injekt.get<AnimeDatabaseHandler>())
        }
    },
    private val requestSync: (Stack) -> Unit = { stack ->
        LibrarySyncPlatform.runtime()?.requestSync(stack, userInitiated = true)
    },
    private val titleLookup: suspend (Stack, Long, String) -> String? = { stack, source, url ->
        when (stack) {
            Stack.MANGA -> Injekt.get<MangaRepository>().getMangaByUrlAndSourceId(url, source)?.title
            Stack.ANIME -> Injekt.get<AnimeRepository>().getAnimeByUrlAndSourceId(url, source)?.title
        }
    },
    private val itemLookup: (suspend (Stack, MigrationLocator) -> MigrationItemInfo?)? = null,
    private val sourceNameLookup: (Stack, Long) -> String? = ::resolveContinuitySourceName,
) : StateScreenModel<MigrationContinuityScreenModel.State>(State()) {
    @Immutable
    data class State(
        val entries: List<MigrationReviewEntry> = emptyList(),
        val hiddenStacks: Set<Stack> = emptySet(),
        val failed: Boolean = false,
        val dialog: PositionDialog? = null,
        val stopEntry: MigrationReviewEntry? = null,
    )

    @Immutable
    data class PositionDialog(
        val entry: MigrationReviewEntry,
        val review: MigrationPositionReview,
        val conflict: Boolean,
        val itemLabel: String = "",
    )
    private data class Lease(val repository: MigrationPersistence, val current: () -> Boolean)
    val visibleState = combine(
        state,
        combine(
            ContentSessions.providerChanges,
            ContentPrivacyBoundary.changes,
            preferences.incognitoMode().changes(),
            sources.incognitoMangaExtensions().changes(),
            sources.incognitoAnimeExtensions().changes(),
        ) { _, _, _, _, _ -> Unit },
    ) { current, _ ->
        val stackPublic = Stack.entries.associateWith(::public)
        val hidden = stackPublic.filterValues { !it }.keys
        current.copy(
            entries = current.entries.filter { stackPublic[it.stack] == true && it.isCurrent() },
            hiddenStacks = hidden,
            dialog = current.dialog?.takeIf { stackPublic[it.entry.stack] == true && it.entry.isCurrent() },
            stopEntry = current.stopEntry?.takeIf { stackPublic[it.stack] == true && it.isCurrent() },
        )
    }.stateIn(screenModelScope, SharingStarted.Eagerly, State())

    private val loading = Mutex()

    @Volatile
    private var leases: Map<Stack, Lease> = emptyMap()

    init {
        screenModelScope.launchIO {
            combine(
                ContentSessions.providerChanges,
                ContentPrivacyBoundary.changes,
                preferences.incognitoMode().changes(),
                sources.incognitoMangaExtensions().changes(),
                sources.incognitoAnimeExtensions().changes(),
            ) { _, _, _, _, _ -> Unit }.collectLatest { load() }
        }
    }

    private fun public(stack: Stack) = !ContentPrivacyBoundary.isChanging

    fun refresh() {
        screenModelScope.launchIO { load() }
    }

    private suspend fun load() = loading.withLock {
        mutableState.value = State(hiddenStacks = Stack.entries.filterNot(::public).toSet())
        leases = emptyMap()
        try {
            val entries = mutableListOf<MigrationReviewEntry>()
            val nextLeases = mutableMapOf<Stack, Lease>()
            for (stack in Stack.entries) {
                if (!public(stack)) continue
                val provider = ContentSessions.provider
                val generation = ContentSessions.providerGeneration
                val privacy = ContentPrivacyBoundary.generation
                val owner = provider?.historyIntentOwner(stack)
                val scoped = provider?.organizationTarget(stack)
                val scope = scoped?.scope
                val repository: MigrationPersistence = scoped ?: legacyRepository(stack)
                fun current() = public(stack) &&
                    provider === ContentSessions.provider &&
                    generation == ContentSessions.providerGeneration &&
                    privacy == ContentPrivacyBoundary.generation &&
                    owner == provider?.historyIntentOwner(stack) &&
                    (scoped == null || scoped.scope == scope)
                if (!current()) continue
                val titleCache = HashMap<Pair<Long, String>, String>()
                val itemsByTitleCache = HashMap<Pair<Long, String>, Map<String, MigrationItemInfo>>()
                suspend fun lookupTitle(source: Long, url: String): String =
                    titleCache.getOrPut(source to url) { titleLookup(stack, source, url) ?: url }
                suspend fun lookupBatchItem(locator: MigrationLocator): MigrationItemInfo? {
                    val itemUrl = locator.itemUrl ?: return null
                    val custom = itemLookup
                    if (custom != null) return custom(stack, locator)
                    val map = itemsByTitleCache.getOrPut(locator.sourceId to locator.url) {
                        loadBatchItems(stack, locator.sourceId, locator.url)
                    }
                    return map[itemUrl]
                }
                repository.pendingMigrationContinuity().forEach { manifest ->
                    val reviewablePairs = manifest.pairs.filter { it.status in REVIEWABLE_MIGRATION_PAIR_STATUSES }
                    val pairDisplays = buildMap(reviewablePairs.size) {
                        reviewablePairs.forEach { pair ->
                            val sourceInfo = lookupBatchItem(pair.source)
                            val destinationInfo = lookupBatchItem(pair.destination)
                            val sourceLabel = sourceInfo?.label
                            val destinationLabel = destinationInfo?.label
                            val label = when {
                                sourceLabel != null &&
                                    destinationLabel != null &&
                                    sourceLabel != destinationLabel -> "$sourceLabel → $destinationLabel"
                                destinationLabel != null -> destinationLabel
                                sourceLabel != null -> sourceLabel
                                else -> pair.destination.itemUrl ?: pair.source.itemUrl.orEmpty()
                            }
                            put(
                                migrationPairKey(pair.source, pair.destination),
                                MigrationPairDisplay(
                                    label = label,
                                    sourcePosition = sourceInfo?.position,
                                    destinationPosition = destinationInfo?.position,
                                ),
                            )
                        }
                    }
                    val pendingReviewCount = reviewablePairs.count {
                        it.status == MigrationContinuityStatus.NEEDS_REVIEW ||
                            it.status == MigrationContinuityStatus.NEEDS_POSITION_REVIEW
                    }
                    entries += MigrationReviewEntry(
                        stack = stack,
                        manifest = manifest,
                        sourceName = lookupTitle(manifest.source.sourceId, manifest.source.url),
                        destinationName = lookupTitle(manifest.destination.sourceId, manifest.destination.url),
                        isCurrent = ::current,
                        pairDisplays = pairDisplays,
                        sourceSourceName = sourceNameLookup(stack, manifest.source.sourceId),
                        destinationSourceName = sourceNameLookup(stack, manifest.destination.sourceId),
                        group = classifyMigrationContinuityEntry(manifest),
                        pendingReviewCount = pendingReviewCount,
                        reviewablePairs = reviewablePairs,
                    )
                }
                check(current())
                nextLeases[stack] = Lease(repository, ::current)
            }
            check(nextLeases.values.all { it.current() })
            leases = nextLeases.toMap()
            mutableState.value = State(
                entries = entries.toList(),
                hiddenStacks = Stack.entries.filterNot(::public).toSet(),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            leases = emptyMap()
            mutableState.value = State(
                hiddenStacks = Stack.entries.filterNot(::public).toSet(),
                failed = true,
            )
        }
    }

    fun review(entry: MigrationReviewEntry, sourceItemUrl: String, conflict: Boolean) = screenModelScope.launchIO {
        try {
            val lease = checkNotNull(leases[entry.stack])
            check(lease.current() && entry in state.value.entries)
            val review = lease.repository.previewMigrationPositionReview(entry.manifest.migrationId, sourceItemUrl)
            check(lease.current())
            val itemLabel = entry.pairDisplays[migrationPairKey(review.source, review.destination)]?.label
                ?: review.destination.itemUrl
                ?: review.source.itemUrl.orEmpty()
            mutableState.update {
                if (lease.current() && entry.isCurrent() && entry in it.entries) {
                    it.copy(dialog = PositionDialog(entry, review, conflict, itemLabel))
                } else {
                    it
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            mutableState.update { it.copy(dialog = null, failed = true) }
        }
    }

    fun dismiss() = mutableState.update { it.copy(dialog = null, stopEntry = null) }

    fun confirmStop(entry: MigrationReviewEntry) {
        if (entry.isCurrent() && entry in state.value.entries) {
            mutableState.update { it.copy(stopEntry = entry) }
        }
    }

    fun stopFollowing() {
        val entry = state.value.stopEntry ?: return
        mutableState.update { if (it.stopEntry === entry) it.copy(stopEntry = null) else it }
        screenModelScope.launchIO {
            val shouldWakeSync = try {
                val lease = checkNotNull(leases[entry.stack])
                check(lease.current() && entry.isCurrent() && entry in state.value.entries)
                lease.repository.stopFollowingMigration(entry.manifest.migrationId, lease.current)
                check(lease.current())
                load()
                entry.manifest.collectionId != null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                mutableState.update { it.copy(stopEntry = null, failed = true) }
                false
            }
            if (shouldWakeSync) {
                try {
                    requestSync(entry.stack)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    Unit
                }
            }
        }
    }

    fun retry(entry: MigrationReviewEntry) = screenModelScope.launchIO {
        mutableState.update { if (it.stopEntry != null) it.copy(stopEntry = null) else it }
        val shouldWakeSync = try {
            val lease = checkNotNull(leases[entry.stack])
            check(lease.current() && entry.isCurrent() && entry in state.value.entries)
            val transport = lease.repository as MigrationTransferPersistence
            transport.retryRejectedMigrationTransfer(entry.manifest.migrationId, lease.current)
            check(lease.current())
            load()
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            mutableState.update { it.copy(failed = true) }
            false
        }
        if (shouldWakeSync) {
            try {
                requestSync(entry.stack)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Unit
            }
        }
    }

    fun resolve(copyPosition: Boolean) {
        val dialog = state.value.dialog ?: return
        screenModelScope.launchIO {
            try {
                val lease = checkNotNull(leases[dialog.entry.stack])
                check(
                    lease.current() &&
                        dialog.entry.isCurrent() &&
                        dialog.entry in state.value.entries &&
                        (!dialog.conflict || !copyPosition),
                )
                lease.repository.resolveMigrationPositionReview(dialog.review, copyPosition, lease.current)
                check(lease.current())
                load()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                mutableState.update { it.copy(dialog = null, failed = true) }
            }
        }
    }
}

internal class MigrationContinuityScreen : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val model = rememberScreenModel { MigrationContinuityScreenModel() }
        val state by model.visibleState.collectAsStateWithLifecycle()
        val visibleEntries = state.entries
        val groupedEntries = remember(visibleEntries) { visibleEntries.groupBy { it.group } }
        val attentionEntries = groupedEntries[MigrationContinuityGroup.NEEDS_ATTENTION].orEmpty()
        val activeEntries = groupedEntries[MigrationContinuityGroup.ACTIVE].orEmpty()
        val stoppedEntries = groupedEntries[MigrationContinuityGroup.STOPPED].orEmpty()
        var showStopped by remember { mutableStateOf(false) }
        Scaffold(topBar = {
            AppBar(
                stringResource(AYMR.strings.sync_migration_continuity_title),
                navigateUp = navigator::pop,
                scrollBehavior = it,
            )
        }) { padding ->
            LazyColumn(contentPadding = padding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    InfoWidget(stringResource(AYMR.strings.sync_migration_continuity_pending))
                    TextButton(onClick = model::refresh) {
                        Text(stringResource(AYMR.strings.sync_incorporation_refresh))
                    }
                }
                if (state.failed) item { InfoWidget(stringResource(AYMR.strings.sync_migration_review_stale)) }
                state.hiddenStacks.forEach { stack ->
                    item(key = "hidden:$stack") {
                        InfoWidget(
                            stringResource(
                                AYMR.strings.sync_migration_continuity_private,
                                stringResource(migrationStackLabel(stack)),
                            ),
                        )
                    }
                }
                if (!state.failed && visibleEntries.isEmpty() && state.hiddenStacks.isEmpty()) {
                    item(key = "empty") {
                        InfoWidget(stringResource(AYMR.strings.sync_migration_continuity_empty))
                    }
                }
                if (attentionEntries.isNotEmpty()) {
                    item(key = "section-attention") {
                        ContinuitySectionHeader(
                            stringResource(AYMR.strings.sync_migration_continuity_section_attention),
                        )
                    }
                    continuityEntryItems(entries = attentionEntries, model = model)
                }
                if (activeEntries.isNotEmpty()) {
                    item(key = "section-active") {
                        ContinuitySectionHeader(stringResource(AYMR.strings.sync_migration_continuity_section_active))
                    }
                    continuityEntryItems(entries = activeEntries, model = model)
                }
                if (stoppedEntries.isNotEmpty()) {
                    item(key = "section-stopped") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(
                                    AYMR.strings.sync_migration_continuity_section_stopped,
                                    stoppedEntries.size,
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = { showStopped = !showStopped }) {
                                Text(
                                    stringResource(
                                        if (showStopped) {
                                            AYMR.strings.sync_migration_continuity_hide_stopped
                                        } else {
                                            AYMR.strings.sync_migration_continuity_show_stopped
                                        },
                                    ),
                                )
                            }
                        }
                    }
                    if (showStopped) {
                        continuityEntryItems(entries = stoppedEntries, model = model)
                    }
                }
            }
        }
        state.stopEntry?.takeIf { it.isCurrent() }?.let { _ ->
            AlertDialog(
                onDismissRequest = model::dismiss,
                title = { Text(stringResource(AYMR.strings.sync_migration_stop_following)) },
                text = { Text(stringResource(AYMR.strings.sync_migration_stop_explained)) },
                confirmButton = {
                    Button(onClick = model::stopFollowing) {
                        Text(stringResource(AYMR.strings.sync_migration_stop_following))
                    }
                },
                dismissButton = {
                    TextButton(onClick = model::dismiss) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
        state.dialog?.takeIf { it.entry.isCurrent() }?.let { dialog ->
            var copyPositionChoice by remember(dialog) { mutableStateOf<Boolean?>(null) }
            val sourcePositionText = formatMigrationPosition(dialog.entry.stack, dialog.review.sourcePosition)
            val destinationPositionText = formatMigrationPosition(dialog.entry.stack, dialog.review.destinationPosition)
            AlertDialog(
                onDismissRequest = model::dismiss,
                title = { Text(dialog.entry.destinationName) },
                text = {
                    DialogChoiceContent {
                        if (dialog.itemLabel.isNotBlank()) {
                            Text(dialog.itemLabel, style = MaterialTheme.typography.titleSmall)
                        }
                        Text(
                            "${stringResource(AYMR.strings.sync_migration_2b18_origin)}: $sourcePositionText · " +
                                "${stringResource(AYMR.strings.sync_migration_2b18_destination)}: " +
                                destinationPositionText,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            stringResource(
                                if (dialog.conflict) {
                                    AYMR.strings.sync_migration_keep_destination_explained
                                } else {
                                    AYMR.strings.sync_migration_position_explained
                                },
                            ),
                        )
                        if (!dialog.conflict) {
                            Text(
                                stringResource(AYMR.strings.sync_migration_position_choose),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            DialogChoiceRow(
                                label = "${stringResource(AYMR.strings.sync_migration_keep_destination)} " +
                                    "($destinationPositionText)",
                                selected = copyPositionChoice == false,
                                onClick = { copyPositionChoice = false },
                            )
                            DialogChoiceRow(
                                label = "${stringResource(AYMR.strings.sync_migration_copy_position)} " +
                                    "($sourcePositionText)",
                                selected = copyPositionChoice == true,
                                onClick = { copyPositionChoice = true },
                            )
                        }
                    }
                },
                confirmButton = {
                    if (dialog.conflict) {
                        Button(onClick = { model.resolve(false) }) {
                            Text(stringResource(AYMR.strings.sync_migration_keep_destination))
                        }
                    } else {
                        Button(
                            enabled = copyPositionChoice != null,
                            onClick = { copyPositionChoice?.let(model::resolve) },
                        ) {
                            Text(stringResource(MR.strings.action_apply))
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = model::dismiss) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
    }
}

private fun migrationStackLabel(stack: Stack) = when (stack) {
    Stack.ANIME -> AYMR.strings.label_anime
    Stack.MANGA -> AYMR.strings.label_manga
}

@Composable
private fun ContinuitySectionHeader(title: String) {
    Text(
        text = title,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

@OptIn(ExperimentalLayoutApi::class)
private fun LazyListScope.continuityEntryItems(
    entries: List<MigrationReviewEntry>,
    model: MigrationContinuityScreenModel,
) {
    items(
        items = entries,
        key = { entry -> "${entry.stack}:${entry.manifest.migrationId}" },
    ) { entry ->
        val manifest = entry.manifest
        val stopped = manifest.followingDisabled || manifest.serverRetired
        val pendingReviewPairs = entry.pendingReviewCount
        val titleText = if (entry.sourceName == entry.destinationName) {
            entry.sourceName
        } else {
            "${entry.sourceName} → ${entry.destinationName}"
        }
        val originSourceLabel = entry.sourceSourceName ?: stringResource(
            AYMR.strings.sync_migration_2b18_source_id,
            manifest.source.sourceId,
        )
        val destinationSourceLabel = entry.destinationSourceName ?: stringResource(
            AYMR.strings.sync_migration_2b18_source_id,
            manifest.destination.sourceId,
        )
        val (badgeRes, badgeIsError) = continuityStatusBadge(manifest, pendingReviewPairs)
        val linkedCountText = stringResource(
            if (entry.stack == Stack.ANIME) {
                AYMR.strings.sync_migration_continuity_episodes_linked
            } else {
                AYMR.strings.sync_migration_continuity_chapters_linked
            },
            manifest.pairs.size,
        )
        val summaryText = if (pendingReviewPairs > 0 && !stopped) {
            "$linkedCountText · " + stringResource(
                AYMR.strings.sync_migration_continuity_pending_count,
                pendingReviewPairs,
            )
        } else {
            linkedCountText
        }
        var visiblePairLimit by remember(entry.stack, manifest.migrationId) { mutableStateOf(10) }
        SyncSection {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = stringResource(migrationStackLabel(entry.stack)),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (badgeIsError) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ) {
                    Text(
                        text = stringResource(badgeRes),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (badgeIsError) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            Text(
                text = titleText,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = "$originSourceLabel → $destinationSourceLabel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = summaryText,
                style = MaterialTheme.typography.bodySmall,
                color = if (pendingReviewPairs > 0 && !stopped) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(
                text = stringResource(
                    when {
                        stopped -> AYMR.strings.sync_migration_stopped
                        manifest.followingPaused -> AYMR.strings.sync_migration_route_paused
                        !manifest.serverValidated -> AYMR.strings.sync_migration_server_revalidation
                        manifest.serverRejection != null -> AYMR.strings.sync_migration_server_rejected
                        !manifest.replacesSource -> AYMR.strings.sync_migration_continuity_copy_note
                        manifest.serverRevision == null -> AYMR.strings.sync_migration_server_pending
                        else -> AYMR.strings.sync_migration_server_confirmed
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            if (manifest.serverRejection != null) {
                InfoWidget(stringResource(AYMR.strings.sync_migration_server_rejected_explained))
            }
            if (!stopped) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (manifest.serverRejection != null) {
                        TextButton(onClick = { model.retry(entry) }) {
                            Text(stringResource(AYMR.strings.sync_migration_retry_sharing))
                        }
                    }
                    TextButton(onClick = { model.confirmStop(entry) }) {
                        Text(stringResource(AYMR.strings.sync_migration_stop_following))
                    }
                }
            }
            val reviewable = manifest.serverRejection == null &&
                manifest.serverValidated &&
                !stopped &&
                !manifest.followingPaused
            if (reviewable && entry.reviewablePairs.isNotEmpty()) {
                HorizontalDivider()
                val shownPairs = entry.reviewablePairs.take(visiblePairLimit)
                shownPairs.forEach { pair ->
                    val display = entry.pairDisplays[migrationPairKey(pair.source, pair.destination)]
                    val itemLabel = display?.label
                        ?: pair.destination.itemUrl
                        ?: pair.source.itemUrl.orEmpty()
                    val positionsText = formatMigrationPositionSummary(
                        stack = entry.stack,
                        sourcePosition = display?.sourcePosition,
                        destinationPosition = display?.destinationPosition,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (itemLabel.isNotBlank()) {
                            Text(itemLabel, style = MaterialTheme.typography.titleSmall)
                        }
                        if (positionsText != null) {
                            Text(positionsText, style = MaterialTheme.typography.bodySmall)
                        }
                        when (pair.status) {
                            MigrationContinuityStatus.NEEDS_REVIEW,
                            MigrationContinuityStatus.NEEDS_POSITION_REVIEW,
                            -> TextButton(onClick = {
                                model.review(
                                    entry,
                                    requireNotNull(pair.source.itemUrl),
                                    pair.status == MigrationContinuityStatus.NEEDS_REVIEW,
                                )
                            }) { Text(stringResource(AYMR.strings.sync_migration_review_progress)) }
                            MigrationContinuityStatus.WAITING_FOR_CATALOG ->
                                Text(
                                    stringResource(AYMR.strings.sync_migration_catalog_pending),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            else -> Unit
                        }
                    }
                }
                val remaining = entry.reviewablePairs.size - shownPairs.size
                if (remaining > 0) {
                    TextButton(onClick = { visiblePairLimit += 25 }) {
                        Text(stringResource(AYMR.strings.sync_category_members_more, remaining))
                    }
                }
            }
        }
    }
}

private suspend fun loadBatchItems(
    stack: Stack,
    sourceId: Long,
    url: String,
): Map<String, MigrationItemInfo> = try {
    when (stack) {
        Stack.MANGA -> {
            val manga = Injekt.get<MangaRepository>().getMangaByUrlAndSourceId(url, sourceId)
            if (manga == null) {
                emptyMap()
            } else {
                Injekt.get<ChapterRepository>().getChapterByMangaId(manga.id).associate { chapter ->
                    val label = chapter.name.takeIf(String::isNotBlank)
                        ?: chapter.chapterNumber.takeIf { it >= 0.0 }?.let(::formatMigrationItemNumber)
                        ?: chapter.url
                    chapter.url to MigrationItemInfo(label, chapter.lastPageRead)
                }
            }
        }
        Stack.ANIME -> {
            val anime = Injekt.get<AnimeRepository>().getAnimeByUrlAndSourceId(url, sourceId)
            if (anime == null) {
                emptyMap()
            } else {
                Injekt.get<EpisodeRepository>().getEpisodeByAnimeId(anime.id).associate { episode ->
                    val label = episode.name.takeIf(String::isNotBlank)
                        ?: episode.episodeNumber.takeIf { it >= 0.0 }?.let(::formatMigrationItemNumber)
                        ?: episode.url
                    episode.url to MigrationItemInfo(label, episode.lastSecondSeen)
                }
            }
        }
    }
} catch (error: CancellationException) {
    throw error
} catch (_: Throwable) {
    emptyMap()
}

private fun continuityStatusBadge(
    manifest: MigrationContinuityManifest,
    pendingReviewPairs: Int,
) = when {
    manifest.followingDisabled || manifest.serverRetired ->
        AYMR.strings.sync_migration_continuity_status_stopped to false
    manifest.serverRejection != null ->
        AYMR.strings.sync_migration_continuity_status_conflict to true
    manifest.followingPaused ->
        AYMR.strings.sync_migration_continuity_status_paused to true
    !manifest.serverValidated ->
        AYMR.strings.sync_migration_continuity_status_verifying to true
    pendingReviewPairs > 0 ->
        AYMR.strings.sync_migration_continuity_status_review to true
    !manifest.replacesSource ->
        AYMR.strings.sync_migration_continuity_status_copy to false
    manifest.collectionId == null ->
        AYMR.strings.sync_migration_continuity_status_local to false
    manifest.serverRevision == null ->
        AYMR.strings.sync_migration_continuity_status_pending to false
    else -> AYMR.strings.sync_migration_continuity_status_shared to false
}

private fun resolveContinuitySourceName(stack: Stack, sourceId: Long): String? = runCatching {
    when (stack) {
        Stack.ANIME -> Injekt.get<AnimeSourceManager>().getOrStub(sourceId).name
        Stack.MANGA -> Injekt.get<MangaSourceManager>().getOrStub(sourceId).name
    }
}.getOrNull()?.takeIf(String::isNotBlank)

@Composable
private fun formatMigrationPosition(stack: Stack, position: Long): String = when (stack) {
    Stack.MANGA -> stringResource(AYMR.strings.sync_content_page, position + 1)
    Stack.ANIME -> formatPositionMilliseconds(position)
}

@Composable
private fun formatMigrationPositionSummary(
    stack: Stack,
    sourcePosition: Long?,
    destinationPosition: Long?,
): String? = when {
    sourcePosition != null && destinationPosition != null ->
        "${stringResource(AYMR.strings.sync_migration_2b18_origin)}: " +
            "${formatMigrationPosition(stack, sourcePosition)} · " +
            "${stringResource(AYMR.strings.sync_migration_2b18_destination)}: " +
            formatMigrationPosition(stack, destinationPosition)
    sourcePosition != null ->
        "${stringResource(AYMR.strings.sync_migration_2b18_origin)}: " +
            formatMigrationPosition(stack, sourcePosition)
    destinationPosition != null ->
        "${stringResource(AYMR.strings.sync_migration_2b18_destination)}: " +
            formatMigrationPosition(stack, destinationPosition)
    else -> null
}
