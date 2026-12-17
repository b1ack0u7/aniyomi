package eu.kanade.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDiscrepancy
import aniyomi.domain.sync.causal.SyncDiscrepancySource
import aniyomi.domain.sync.causal.SyncDisplayValue
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.Locale

internal data class SyncDiscrepancyGroup(
    val key: String,
    val title: String,
    val items: List<SyncDiscrepancy>,
)

internal fun syncDiscrepancyGroupKey(discrepancy: SyncDiscrepancy): String = when {
    discrepancy.editionStableId != null -> "edition:${discrepancy.editionStableId}"
    discrepancy.categoryStableId != null -> "category:${discrepancy.categoryStableId}"
    else -> "subject:${discrepancy.subjectName}"
}

internal fun groupSyncDiscrepancies(discrepancies: List<SyncDiscrepancy>): List<SyncDiscrepancyGroup> {
    if (discrepancies.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<String, MutableList<SyncDiscrepancy>>()
    for (discrepancy in discrepancies) {
        grouped.getOrPut(syncDiscrepancyGroupKey(discrepancy)) { mutableListOf() }.add(discrepancy)
    }
    return grouped.entries.map { (key, list) ->
        SyncDiscrepancyGroup(
            key = key,
            title = list.first().subjectName,
            items = list,
        )
    }
}

internal fun formatPositionMilliseconds(positionMs: Long, showSubSecond: Boolean = false): String {
    val clamped = positionMs.coerceAtLeast(0L)
    val totalSeconds = clamped / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    val base = if (hours > 0L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
    if (!showSubSecond) return base
    val millis = clamped % 1000L
    val fraction = String.format(Locale.ROOT, "%03d", millis).trimEnd('0').ifEmpty { "0" }
    return "$base.$fraction"
}

@Composable
internal fun formatSyncFieldLabel(
    field: Field?,
    source: SyncDiscrepancySource? = null,
    stack: Stack? = null,
): String = when (field) {
    Field.FAVORITE -> stringResource(AYMR.strings.sync_content_favorite)
    Field.COMPLETION -> stringResource(
        when (stack) {
            Stack.MANGA -> AYMR.strings.sync_content_read_status
            Stack.ANIME -> AYMR.strings.sync_content_watched_status
            null -> AYMR.strings.sync_content_completion
        },
    )
    Field.BOOKMARK -> stringResource(AYMR.strings.sync_content_bookmark)
    Field.FILLER -> stringResource(AYMR.strings.sync_content_filler)
    Field.POSITION -> stringResource(AYMR.strings.sync_content_position)
    Field.CONTINUE -> stringResource(AYMR.strings.sync_content_continue)
    Field.CATEGORY_NAME -> stringResource(AYMR.strings.sync_discrepancy_field_category_name)
    Field.CATEGORY_DELETED -> stringResource(AYMR.strings.sync_discrepancy_field_category_deleted)
    Field.CATEGORY_ORDER -> stringResource(AYMR.strings.sync_discrepancy_field_category_order)
    Field.SEASON_PARENT -> stringResource(AYMR.strings.sync_season_parent_label)
    Field.SEASON_ORDER -> stringResource(AYMR.strings.sync_season_order_section)
    Field.MEMBERSHIP -> stringResource(AYMR.strings.sync_discrepancy_field_membership)
    null -> when (source) {
        SyncDiscrepancySource.CATEGORY_ASSOCIATION ->
            stringResource(AYMR.strings.sync_discrepancy_field_category_association)
        else -> stringResource(AYMR.strings.sync_conflicts_title)
    }
}

@Composable
internal fun formatSyncDiscrepancySource(source: SyncDiscrepancySource): String = stringResource(
    when (source) {
        SyncDiscrepancySource.LOCAL_CURRENT -> AYMR.strings.sync_discrepancy_source_local
        SyncDiscrepancySource.RETAINED_PENDING -> AYMR.strings.sync_discrepancy_source_retained
        SyncDiscrepancySource.BACKUP_CONTRIBUTION -> AYMR.strings.sync_discrepancy_source_backup
        SyncDiscrepancySource.CATEGORY_ASSOCIATION -> AYMR.strings.sync_discrepancy_source_category
    },
)

@Composable
internal fun formatSyncDisplayValue(
    value: SyncDisplayValue,
    field: Field?,
    stack: Stack? = null,
): String = when (value) {
    is SyncDisplayValue.BooleanVal -> when (field) {
        Field.COMPLETION -> stringResource(
            when (stack) {
                Stack.MANGA -> if (value.value) AYMR.strings.sync_value_read else AYMR.strings.sync_value_unread
                Stack.ANIME -> if (value.value) AYMR.strings.sync_value_watched else AYMR.strings.sync_value_unwatched
                null -> if (value.value) AYMR.strings.sync_value_completed else AYMR.strings.sync_value_not_completed
            },
        )
        Field.BOOKMARK -> stringResource(
            if (value.value) AYMR.strings.sync_value_bookmarked else AYMR.strings.sync_value_not_bookmarked,
        )
        Field.FILLER -> stringResource(
            if (value.value) AYMR.strings.sync_value_filler else AYMR.strings.sync_value_canon,
        )
        Field.FAVORITE -> stringResource(
            if (value.value) AYMR.strings.sync_value_in_library else AYMR.strings.sync_value_not_in_library,
        )
        Field.CATEGORY_DELETED -> stringResource(
            if (value.value) AYMR.strings.sync_value_deleted else AYMR.strings.sync_value_kept,
        )
        Field.MEMBERSHIP -> stringResource(
            if (value.value) AYMR.strings.sync_value_in_category else AYMR.strings.sync_value_not_in_category,
        )
        else -> stringResource(if (value.value) AYMR.strings.sync_content_yes else AYMR.strings.sync_content_no)
    }
    is SyncDisplayValue.TextVal -> value.value.ifBlank {
        stringResource(AYMR.strings.backup_sync_setting_absent)
    }
    is SyncDisplayValue.PositionVal -> when (val position = value.position) {
        is Position.Pages -> stringResource(AYMR.strings.sync_content_page, position.pageIndex + 1)
        is Position.Milliseconds -> formatPositionMilliseconds(position.positionMs)
    }
    is SyncDisplayValue.ContinueVal -> when {
        value.itemStableId == null -> stringResource(AYMR.strings.sync_content_continue_none)
        !value.itemName.isNullOrBlank() -> value.itemName!!
        else -> stringResource(AYMR.strings.sync_content_item_unavailable)
    }
    is SyncDisplayValue.IdsVal -> {
        val display = (value.names.ifEmpty { value.ids }).filter { it.isNotBlank() }
        if (display.isEmpty()) {
            stringResource(AYMR.strings.sync_value_empty_order)
        } else if (field == Field.CATEGORY_ORDER || field == Field.SEASON_ORDER) {
            display.joinToString(" → ")
        } else {
            display.joinToString(", ")
        }
    }
    is SyncDisplayValue.SeasonParentVal -> {
        val base = if (value.parentStableId == null) {
            stringResource(AYMR.strings.sync_season_no_parent)
        } else {
            value.parentName?.takeIf { it.isNotBlank() }
                ?: stringResource(AYMR.strings.sync_content_item_unavailable)
        }
        val num = value.number?.takeIf { it.isNotBlank() }
        if (num != null) stringResource(AYMR.strings.sync_season_number_value, base, num) else base
    }
    is SyncDisplayValue.CategoryVal -> value.name.ifBlank {
        stringResource(AYMR.strings.sync_content_item_unavailable)
    }
}

@Composable
internal fun formatSyncDiscrepancyHeading(
    discrepancy: SyncDiscrepancy,
    stack: Stack? = null,
): String {
    val fieldLabel = formatSyncFieldLabel(discrepancy.field, discrepancy.source, stack)
    val item = discrepancy.itemName?.takeIf { it.isNotBlank() }
    return if (item != null) {
        stringResource(AYMR.strings.sync_discrepancy_item_field, item, fieldLabel)
    } else {
        fieldLabel
    }
}

@Composable
internal fun SyncDiscrepancyOutcomeBanner(
    discrepancyCount: Int,
    modifier: Modifier = Modifier,
    isBackupImport: Boolean = true,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (discrepancyCount > 0) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
    ) {
        Text(
            text = if (discrepancyCount > 0) {
                stringResource(
                    if (isBackupImport) {
                        AYMR.strings.sync_discrepancy_outcome_banner
                    } else {
                        AYMR.strings.sync_discrepancy_outcome_incorporation
                    },
                    discrepancyCount,
                )
            } else {
                stringResource(AYMR.strings.sync_discrepancy_outcome_clean)
            },
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
internal fun ExpandableDiscrepancyGroupCard(
    group: SyncDiscrepancyGroup,
    isBackupImport: Boolean,
    modifier: Modifier = Modifier,
    stack: Stack? = null,
) {
    var expanded by rememberSaveable(group.key) { mutableStateOf(false) }
    var visibleDetails by rememberSaveable(group.key) { mutableStateOf(25) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (group.items.size == 1) {
                        stringResource(AYMR.strings.sync_discrepancy_group_summary_one, group.title)
                    } else {
                        stringResource(AYMR.strings.sync_discrepancy_group_summary_other, group.title, group.items.size)
                    },
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { expanded = !expanded }) {
                    Text(
                        stringResource(
                            if (expanded) {
                                AYMR.strings.sync_discrepancy_hide_details
                            } else {
                                AYMR.strings.sync_discrepancy_show_details
                            },
                        ),
                    )
                }
            }
            if (expanded) {
                val shown = group.items.take(visibleDetails)
                shown.forEach { discrepancy ->
                    SyncDiscrepancyDetailRow(
                        discrepancy = discrepancy,
                        isBackupImport = isBackupImport,
                        stack = stack,
                    )
                }
                if (group.items.size > visibleDetails) {
                    TextButton(onClick = { visibleDetails += 25 }) {
                        Text(stringResource(AYMR.strings.sync_overhaul_show_more))
                    }
                }
            }
        }
    }
}

@Composable
internal fun SyncDiscrepancyDetailRow(
    discrepancy: SyncDiscrepancy,
    isBackupImport: Boolean,
    modifier: Modifier = Modifier,
    stack: Stack? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = "${formatSyncDiscrepancyHeading(discrepancy, stack)} · " +
                formatSyncDiscrepancySource(discrepancy.source),
            style = MaterialTheme.typography.labelLarge,
        )
        val localFormatted = formatSyncDisplayValue(discrepancy.localValue, discrepancy.field, stack)
        val sharedList = discrepancy.sharedValues.map {
            formatSyncDisplayValue(it, discrepancy.field, stack)
        }.distinct()
        val sharedFormatted = if (sharedList.isEmpty()) {
            stringResource(AYMR.strings.sync_discrepancy_none_shared)
        } else {
            sharedList.joinToString("; ")
        }
        Text(
            text = stringResource(
                if (isBackupImport) {
                    AYMR.strings.sync_backup_import_contribution
                } else {
                    AYMR.strings.sync_incorporation_local_value
                },
                localFormatted,
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text = stringResource(
                if (isBackupImport) {
                    AYMR.strings.sync_backup_import_observed
                } else {
                    AYMR.strings.sync_incorporation_shared_value
                },
                sharedFormatted,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
