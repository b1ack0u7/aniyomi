package eu.kanade.presentation.entries.anime

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import aniyomi.domain.anime.SeasonDisplayMode
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.ui.entries.anime.SeasonDefaultsWorkflow
import tachiyomi.core.common.preference.TriState
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.season.interactor.SeasonPresentation
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun SeasonDefaultsDialog(
    draft: SeasonDefaultsWorkflow.Draft,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onPreview: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AYMR.strings.season_defaults_title)) },
        text = {
            LazyColumn(
                modifier = Modifier.heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item { Text(stringResource(AYMR.strings.season_defaults_separate)) }
                item {
                    TextButton(onClick = onPreview) {
                        Text(stringResource(AYMR.strings.season_defaults_review_existing))
                    }
                }
                if (draft.matchesCurrentDefaults) {
                    item {
                        Text(
                            text = stringResource(AYMR.strings.season_defaults_already_saved),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                item { SeasonPresentationSummary(draft.presentation) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
        confirmButton = { TextButton(onClick = onSave) { Text(stringResource(MR.strings.action_save)) } },
    )
}

@Composable
internal fun SeasonDefaultsPreviewDialog(
    preview: SeasonDefaultsWorkflow.Preview,
    onDismiss: () -> Unit,
    onApply: (Set<Long>) -> Unit,
) {
    var selected by remember(preview) { mutableStateOf(emptySet<Long>()) }
    val all = remember(preview) { preview.destinations.map { it.id }.toSet() }
    val duplicates = remember(preview) { preview.destinations.groupingBy { it.title to it.source }.eachCount() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AYMR.strings.season_defaults_apply_title)) },
        text = {
            LazyColumn(
                modifier = Modifier.heightIn(max = 440.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item { Text(stringResource(AYMR.strings.season_defaults_apply_notice)) }
                if (preview.excludedCount > 0) {
                    item { Text(stringResource(AYMR.strings.season_defaults_excluded, preview.excludedCount)) }
                }
                if (all.isEmpty()) {
                    item { Text(stringResource(AYMR.strings.season_defaults_none)) }
                } else {
                    item {
                        TextButton(enabled = selected != all, onClick = { selected = all }) {
                            Text(stringResource(MR.strings.action_select_all))
                        }
                    }
                }
                items(preview.destinations, key = { it.id }) { destination ->
                    val title = if (duplicates.getValue(destination.title to destination.source) > 1) {
                        stringResource(
                            AYMR.strings.season_defaults_duplicate_title,
                            destination.title,
                            destination.source,
                            destination.id.toString(),
                        )
                    } else {
                        stringResource(AYMR.strings.season_defaults_value, destination.title, destination.source)
                    }
                    LabeledCheckbox(
                        label = if (destination.matches(preview.draft.presentation)) {
                            stringResource(AYMR.strings.season_defaults_matched_title, title)
                        } else {
                            title
                        },
                        checked = destination.id in selected,
                        onCheckedChange = {
                            selected = if (it) selected + destination.id else selected - destination.id
                        },
                    )
                }
                item { SeasonPresentationSummary(preview.draft.presentation) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
        confirmButton = {
            TextButton(enabled = selected.isNotEmpty(), onClick = { onApply(selected) }) {
                Text(stringResource(MR.strings.action_apply))
            }
        },
    )
}

@Composable
private fun SeasonPresentationSummary(value: SeasonPresentation) {
    val anime = remember(value) { Anime.create().copy(seasonFlags = value.bits) }
    val sort = seasonSortModes.firstOrNull { it.second == anime.seasonSorting }?.first
    val grid = seasonGridModes.first { it.second == anime.seasonDisplayGridMode }.first
    val gridSize = if (anime.seasonDisplayGridMode == SeasonDisplayMode.List) {
        AYMR.strings.pref_library_rows
    } else {
        MR.strings.pref_library_columns
    }
    val name = if (anime.seasonDisplayMode == Anime.SEASON_DISPLAY_MODE_SOURCE) {
        MR.strings.show_title
    } else {
        AYMR.strings.show_season_number
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SeasonSummaryCard(title = MR.strings.action_filter) {
            if (value.mask and Anime.SEASON_DOWNLOADED_MASK != 0L) {
                val downloaded = when (anime.seasonDownloadedFilterRaw) {
                    Anime.SEASON_SHOW_DOWNLOADED -> TriState.ENABLED_IS
                    Anime.SEASON_SHOW_NOT_DOWNLOADED -> TriState.ENABLED_NOT
                    else -> TriState.DISABLED
                }
                SeasonFilterSummary(MR.strings.label_downloaded, downloaded)
            } else {
                Text(
                    text = stringResource(AYMR.strings.season_defaults_downloaded_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            SeasonFilterSummary(AYMR.strings.action_filter_unseen, anime.seasonUnseenFilter)
            SeasonFilterSummary(MR.strings.label_started, anime.seasonStartedFilter)
            SeasonFilterSummary(MR.strings.completed, anime.seasonCompletedFilter)
            SeasonFilterSummary(MR.strings.action_filter_bookmarked, anime.seasonBookmarkedFilter)
            SeasonFilterSummary(AYMR.strings.action_filter_fillermarked, anime.seasonFillermarkedFilter)
        }

        if (sort != null) {
            SeasonSummaryCard(title = MR.strings.action_sort) {
                SeasonFieldSummary(
                    sort,
                    stringResource(
                        if (anime.seasonSortDescending()) {
                            AYMR.strings.season_defaults_descending
                        } else {
                            AYMR.strings.season_defaults_ascending
                        },
                    ),
                )
            }
        }

        SeasonSummaryCard(title = MR.strings.action_display) {
            SeasonFieldSummary(MR.strings.action_display_mode, stringResource(grid))
            SeasonFieldSummary(
                gridSize,
                anime.seasonDisplayGridSize.takeIf { it > 0 }?.toString() ?: stringResource(MR.strings.label_auto),
            )
            SeasonFieldSummary(AYMR.strings.action_display_grid_mode, stringResource(name))
            HorizontalDivider()
            Text(
                text = stringResource(MR.strings.overlay_header),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            SeasonOverlaySummary(AYMR.strings.action_display_download_badge_anime, anime.seasonDownloadedOverlay)
            SeasonOverlaySummary(AYMR.strings.action_display_unseen_badge, anime.seasonUnseenOverlay)
            SeasonOverlaySummary(MR.strings.action_display_local_badge, anime.seasonLocalOverlay)
            SeasonOverlaySummary(MR.strings.action_display_language_badge, anime.seasonLangOverlay)
            SeasonOverlaySummary(
                AYMR.strings.action_display_show_continue_watching_button,
                anime.seasonContinueOverlay,
            )
        }
    }
}

@Composable
private fun SeasonSummaryCard(
    title: StringResource,
    content: @Composable ColumnScope.() -> Unit,
) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            HorizontalDivider()
            content()
        }
    }
}

@Composable
private fun SeasonFilterSummary(label: StringResource, value: TriState) {
    val status = when (value) {
        TriState.DISABLED -> AYMR.strings.season_defaults_filter_all
        TriState.ENABLED_IS -> AYMR.strings.season_defaults_filter_positive
        TriState.ENABLED_NOT -> AYMR.strings.season_defaults_filter_negative
    }
    SeasonFieldSummary(label, stringResource(status))
}

@Composable
private fun SeasonOverlaySummary(label: StringResource, checked: Boolean) {
    SeasonFieldSummary(
        label,
        stringResource(if (checked) AYMR.strings.season_defaults_enabled else MR.strings.disabled),
    )
}

@Composable
private fun SeasonFieldSummary(label: StringResource, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(end = 12.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
        )
    }
}
