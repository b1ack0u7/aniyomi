package eu.kanade.presentation.more.settings.screen.data

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupComparison
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupContents
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupEntry
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPlan
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupSection
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupTitleFacts
import eu.kanade.tachiyomi.ui.sync.SyncSection
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.LazyColumnWithAction
import tachiyomi.presentation.core.i18n.stringResource

internal fun shouldHoistOutsideLibraryOption(contents: ReviewedBackupContents?): Boolean =
    (contents?.outsideLibrary ?: 0) > 0

internal enum class BackupImportStep { SETUP, REVIEW }

internal val backupLibrarySections = setOf(
    ReviewedBackupSection.MANGA,
    ReviewedBackupSection.ANIME,
    ReviewedBackupSection.MANGA_CATEGORIES,
    ReviewedBackupSection.ANIME_CATEGORIES,
)

internal val backupSettingsSections = ReviewedBackupSection.entries.toSet() - backupLibrarySections -
    ReviewedBackupSection.EXTENSIONS

@Composable
internal fun ImportSetupOverview(
    contents: ReviewedBackupContents?,
    name: String?,
    size: Long?,
    included: Set<ReviewedBackupSection>,
    includePrivate: Boolean,
    includeExtensions: Boolean,
    includeOutside: Boolean,
    includeHistory: Boolean,
    archivedRecoveryVolume: Boolean,
    loading: Boolean,
    failed: Boolean,
    accountIndependent: Boolean,
    contextChanged: Boolean,
    interrupted: Boolean,
    blockedPublication: Boolean,
    omittedPlan: ReviewedBackupPlan? = null,
    globalIncognitoActive: Boolean = false,
    hasIncognitoExtensions: Boolean = false,
    onSections: (Set<ReviewedBackupSection>, Boolean) -> Unit,
    onPrivate: (Boolean) -> Unit,
    onExtensions: (Boolean) -> Unit,
    onOutside: (Boolean) -> Unit,
    onHistory: (Boolean) -> Unit,
    onContinue: () -> Unit,
    onRetry: () -> Unit,
    onChooseAnother: (() -> Unit)?,
    onSync: (() -> Unit)?,
) {
    val context = LocalContext.current
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    val hasLibrarySelection = ReviewedBackupSection.MANGA in included || ReviewedBackupSection.ANIME in included
    LazyColumnWithAction(
        contentPadding = PaddingValues(),
        actionLabel = stringResource(AYMR.strings.import_review_selection),
        actionEnabled = included.isNotEmpty() && !loading && !blockedPublication,
        onClickAction = onContinue,
    ) {
        item {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        if (archivedRecoveryVolume) {
                            AYMR.strings.import_archived_volume_title
                        } else {
                            AYMR.strings.import_content_heading
                        },
                    ),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(stringResource(AYMR.strings.import_nothing_changed))
            }
            SyncSection(highlighted = loading || failed) {
                Text(
                    when {
                        archivedRecoveryVolume -> stringResource(AYMR.strings.import_archived_volume_title)
                        name != null -> name
                        else -> stringResource(AYMR.strings.import_file_generic)
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                size?.let {
                    Text(
                        Formatter.formatShortFileSize(context, it),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    stringResource(
                        if (accountIndependent) {
                            AYMR.strings.import_local_account_independent
                        } else {
                            AYMR.strings.import_cloud_access
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(stringResource(AYMR.strings.import_checking_file))
                }
                if (failed) {
                    Text(
                        stringResource(
                            when {
                                contextChanged -> AYMR.strings.import_context_unavailable
                                blockedPublication -> AYMR.strings.import_publication_pending
                                interrupted -> AYMR.strings.import_work_interrupted
                                else -> AYMR.strings.backup_sync_restore_error
                            },
                        ),
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (!blockedPublication) {
                        TextButton(onClick = onRetry) { Text(stringResource(MR.strings.action_retry)) }
                    }
                    if (blockedPublication) {
                        onSync?.let { action ->
                            TextButton(onClick = action) { Text(stringResource(AYMR.strings.import_view_sync)) }
                        }
                    }
                }
                if (omittedPlan != null && omittedPlan.hasOmittedProgress) {
                    IncognitoOmissionNotice(plan = omittedPlan)
                } else if (globalIncognitoActive || hasIncognitoExtensions) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Text(
                            text = stringResource(
                                if (globalIncognitoActive) {
                                    AYMR.strings.sync_incorporation_private
                                } else {
                                    AYMR.strings.sync_incorporation_source_private
                                },
                            ),
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                onChooseAnother?.let { action ->
                    TextButton(onClick = action) { Text(stringResource(AYMR.strings.import_choose_another)) }
                }
            }
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp)) {
                ImportSectionChoice(
                    stringResource(AYMR.strings.label_manga),
                    contents?.let { stringResource(AYMR.strings.import_manga_count, it.manga, it.chapters) },
                    setOf(ReviewedBackupSection.MANGA),
                    included,
                    loading,
                    onSections,
                )
                ImportSectionChoice(
                    stringResource(AYMR.strings.label_anime),
                    contents?.let { stringResource(AYMR.strings.import_anime_count, it.anime, it.episodes) },
                    setOf(ReviewedBackupSection.ANIME),
                    included,
                    loading,
                    onSections,
                )
                Text(
                    stringResource(AYMR.strings.import_title_data_hint),
                    modifier = Modifier.padding(vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (archivedRecoveryVolume) {
                    LabeledCheckbox(
                        label = stringResource(MR.strings.history),
                        checked = includeHistory,
                        enabled = !loading && hasLibrarySelection,
                        onCheckedChange = onHistory,
                    )
                    Text(
                        stringResource(AYMR.strings.import_archived_volume_history_note),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 32.dp, bottom = 8.dp),
                    )
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                ImportSectionChoice(
                    stringResource(AYMR.strings.general_categories),
                    contents?.let {
                        stringResource(
                            AYMR.strings.import_category_count,
                            it.mangaCategories + it.animeCategories,
                        )
                    },
                    setOf(ReviewedBackupSection.MANGA_CATEGORIES, ReviewedBackupSection.ANIME_CATEGORIES),
                    included,
                    loading,
                    onSections,
                )
            }
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text(
                    stringResource(AYMR.strings.import_category_membership_hint),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                LabeledCheckbox(
                    label = stringResource(MR.strings.label_extensions),
                    checked = includeExtensions,
                    enabled = !loading,
                    onCheckedChange = onExtensions,
                )
                Text(
                    stringResource(AYMR.strings.import_extensions_hint),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 32.dp, bottom = 8.dp),
                )
            }
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp)) {
                ImportSectionChoice(
                    stringResource(AYMR.strings.import_settings_components),
                    stringResource(AYMR.strings.import_settings_components_hint),
                    backupSettingsSections,
                    included,
                    loading,
                    onSections,
                )
            }
        }
        val outsideCount = contents?.outsideLibrary ?: 0
        val hoistOutsideOption = shouldHoistOutsideLibraryOption(contents)
        if (hoistOutsideOption) {
            item {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    LabeledCheckbox(
                        label = stringResource(AYMR.strings.backup_include_outside_library),
                        checked = includeOutside,
                        enabled = !loading,
                        onCheckedChange = onOutside,
                    )
                    Text(
                        stringResource(AYMR.strings.import_outside_count, outsideCount),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 32.dp, bottom = 8.dp),
                    )
                }
            }
        }
        item {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            ReviewHeader(
                title = stringResource(AYMR.strings.import_advanced_options),
                expanded = advancedExpanded,
                onClick = { advancedExpanded = !advancedExpanded },
            )
            if (advancedExpanded) {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    if (!hoistOutsideOption) {
                        LabeledCheckbox(
                            label = stringResource(AYMR.strings.backup_include_outside_library),
                            checked = includeOutside,
                            enabled = !loading,
                            onCheckedChange = onOutside,
                        )
                    }
                    LabeledCheckbox(
                        label = stringResource(MR.strings.private_settings),
                        checked = includePrivate,
                        enabled = !loading,
                        onCheckedChange = onPrivate,
                    )
                    Text(
                        stringResource(AYMR.strings.import_private_permissions_hint),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 32.dp, bottom = 16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ImportSectionChoice(
    label: String,
    subtitle: String?,
    sections: Set<ReviewedBackupSection>,
    included: Set<ReviewedBackupSection>,
    busy: Boolean,
    onSections: (Set<ReviewedBackupSection>, Boolean) -> Unit,
) {
    LabeledCheckbox(
        label = label,
        checked = sections.all { it in included },
        enabled = !busy,
        onCheckedChange = { onSections(sections, it) },
    )
    subtitle?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(start = 32.dp, bottom = 8.dp),
        )
    }
}

@Composable
internal fun IncognitoOmissionNotice(
    plan: ReviewedBackupPlan,
    modifier: Modifier = Modifier,
) {
    if (!plan.hasOmittedProgress) return
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (plan.omittedProgressTitleCount > 0) {
                val extensionList = plan.omittedExtensionNames.joinToString(", ")
                val text = when {
                    plan.globalIncognitoActive && plan.omittedExtensionNames.isNotEmpty() -> stringResource(
                        AYMR.strings.import_incognito_omitted_both,
                        plan.omittedProgressTitleCount,
                        extensionList,
                    )
                    plan.globalIncognitoActive -> stringResource(
                        AYMR.strings.import_incognito_omitted_global,
                        plan.omittedProgressTitleCount,
                    )
                    plan.omittedExtensionNames.isNotEmpty() -> stringResource(
                        AYMR.strings.import_incognito_omitted_extensions,
                        plan.omittedProgressTitleCount,
                        extensionList,
                    )
                    else -> stringResource(
                        AYMR.strings.import_incognito_omitted_global,
                        plan.omittedProgressTitleCount,
                    )
                }
                Text(text = text, style = MaterialTheme.typography.bodySmall)
            }
            if (plan.unresolvedSourceTitleCount > 0 || plan.unresolvedSourceNames.isNotEmpty()) {
                val names = plan.unresolvedSourceNames.joinToString(", ")
                val text = if (plan.unresolvedSourceTitleCount > 0) {
                    stringResource(
                        AYMR.strings.import_incognito_unresolved_sources_omitted,
                        plan.unresolvedSourceTitleCount,
                        names,
                    )
                } else {
                    stringResource(
                        AYMR.strings.import_incognito_unresolved_sources,
                        names,
                    )
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
internal fun ImportContentsSummary(contents: ReviewedBackupContents) {
    Text(stringResource(AYMR.strings.import_manga_count, contents.manga, contents.chapters))
    Text(stringResource(AYMR.strings.import_anime_count, contents.anime, contents.episodes))
    Text(stringResource(AYMR.strings.import_category_count, contents.mangaCategories + contents.animeCategories))
}

@Composable
internal fun ImportComparisonDialog(
    entry: ReviewedBackupEntry,
    comparison: ReviewedBackupComparison?,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (entry.section == ReviewedBackupSection.APP_SETTINGS ||
                    entry.section == ReviewedBackupSection.SOURCE_SETTINGS
                ) {
                    syncSettingLabel(entry.label)
                } else {
                    entry.label
                },
            )
        },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Text(stringResource(AYMR.strings.import_comparison_scope)) }
                if (comparison != null) {
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    stringResource(AYMR.strings.import_this_device),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                comparison.device?.let { ImportTitleFacts(it, entry.section) }
                                    ?: Text(stringResource(AYMR.strings.backup_sync_setting_absent))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    stringResource(AYMR.strings.import_file_generic),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                ImportTitleFacts(comparison.file, entry.section)
                            }
                        }
                    }
                    item { HorizontalDivider() }
                    item { Text(stringResource(AYMR.strings.import_comparison_other_details)) }
                } else {
                    item { Text(stringResource(AYMR.strings.import_comparison_generic)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_close)) } },
    )
}

@Composable
private fun ImportTitleFacts(facts: ReviewedBackupTitleFacts, section: ReviewedBackupSection) {
    Text(
        stringResource(
            if (section ==
                ReviewedBackupSection.MANGA
            ) {
                AYMR.strings.import_chapter_facts
            } else {
                AYMR.strings.import_episode_facts
            },
            facts.items,
            facts.completed,
        ),
    )
    Text(stringResource(AYMR.strings.import_history_facts, facts.history))
    Text(stringResource(AYMR.strings.import_tracking_facts, facts.tracking))
    Text(stringResource(AYMR.strings.import_category_count, facts.categories))
    Text(stringResource(if (facts.favorite) AYMR.strings.import_favorite_yes else AYMR.strings.import_favorite_no))
}
