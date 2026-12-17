package eu.kanade.presentation.entries.anime

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import eu.kanade.tachiyomi.ui.entries.anime.SeasonOrganizationDecision
import eu.kanade.tachiyomi.ui.entries.anime.SeasonOrganizationRow
import eu.kanade.tachiyomi.ui.entries.anime.hasSeasonParent
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun SeasonOrganizationDialog(
    decision: SeasonOrganizationDecision,
    onDismissRequest: () -> Unit,
    onConfirm: (List<SeasonOrganizationRow>) -> Unit,
) {
    key(decision) {
        SeasonOrganizationDialog(
            initialRows = decision.rows,
            parent = decision.parent,
            parentTitle = decision.parentTitle,
            onDismissRequest = onDismissRequest,
            onConfirm = onConfirm,
            requiresRelationshipForOrder = { child ->
                decision.session.hasScope && !decision.session.hasSeasonParent(child)
            },
        )
    }
}

@Composable
internal fun SeasonOrganizationDialog(
    initialRows: List<SeasonOrganizationRow>,
    parent: SecondaryContentIdentity,
    parentTitle: String,
    onDismissRequest: () -> Unit,
    onConfirm: (List<SeasonOrganizationRow>) -> Unit,
    requiresRelationshipForOrder: (SecondaryContentIdentity) -> Boolean = { false },
) {
    var rows by remember(initialRows) { mutableStateOf(initialRows) }
    val originalRows = remember(initialRows) { initialRows.associateBy { it.identity } }
    val parentChoices = remember(initialRows, parent, parentTitle) {
        listOf(parent to parentTitle) + initialRows.map { it.identity to it.title }
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(AYMR.strings.sync_season_organization)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(stringResource(AYMR.strings.sync_season_organization_notice))
                rows.forEachIndexed { index, row ->
                    val original = originalRows[row.identity]
                    key(row.identity) {
                        SeasonOrganizationEditor(
                            row = row,
                            position = index,
                            parentChoices = parentChoices.filter { it.first != row.identity },
                            onChange = { updated ->
                                val edited = original != null &&
                                    (updated.parent != original.parent || updated.number != original.number)
                                rows = rows.toMutableList().apply {
                                    set(index, updated.copy(applyRelationship = edited))
                                }
                            },
                            canMoveUp = index > 0,
                            canMoveDown = index < rows.lastIndex,
                            onMove = { position ->
                                rows = rows.toMutableList().apply { add(position, removeAt(index)) }
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val reorderedIds = computeChangedOrder(initialRows, rows, parent)
                    val submitted = rows.map { row ->
                        val original = originalRows[row.identity]
                        val edited = original != null &&
                            (row.parent != original.parent || row.number != original.number)
                        val neededForOrder = reorderedIds != null &&
                            row.parent == parent &&
                            row.identity in reorderedIds &&
                            requiresRelationshipForOrder(row.identity)
                        row.copy(applyRelationship = edited || neededForOrder)
                    }
                    onConfirm(submitted)
                },
            ) {
                Text(stringResource(AYMR.strings.sync_season_save_organization))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

private fun computeChangedOrder(
    initialRows: List<SeasonOrganizationRow>,
    rows: List<SeasonOrganizationRow>,
    parent: SecondaryContentIdentity,
): Set<SecondaryContentIdentity>? {
    val order = rows.filter { it.parent == parent }.map { it.identity }
    val remaining = order.toSet()
    val retainedInitialOrder = initialRows.map { it.identity }.filter { it in remaining }
    return remaining.takeIf { order != retainedInitialOrder }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SeasonOrganizationEditor(
    row: SeasonOrganizationRow,
    position: Int,
    parentChoices: List<Pair<SecondaryContentIdentity, String>>,
    onChange: (SeasonOrganizationRow) -> Unit,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMove: (Int) -> Unit,
) {
    var selectingParent by remember { mutableStateOf(false) }
    val noParent = stringResource(AYMR.strings.sync_season_no_parent)
    val selectedParent = parentChoices.firstOrNull { it.first == row.parent }?.second ?: noParent
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(row.title, style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(AYMR.strings.sync_season_order_section),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(stringResource(AYMR.strings.sync_season_order_position, position + 1))
                }
                OutlinedIconButton(enabled = canMoveUp, onClick = { onMove(position - 1) }) {
                    Icon(Icons.Outlined.ArrowUpward, stringResource(AYMR.strings.sync_season_move_up))
                }
                OutlinedIconButton(enabled = canMoveDown, onClick = { onMove(position + 1) }) {
                    Icon(Icons.Outlined.ArrowDownward, stringResource(AYMR.strings.sync_season_move_down))
                }
            }
            HorizontalDivider()
            Text(
                stringResource(AYMR.strings.sync_season_relationship_section),
                style = MaterialTheme.typography.titleSmall,
            )
            ExposedDropdownMenuBox(expanded = selectingParent, onExpandedChange = { selectingParent = it }) {
                OutlinedTextField(
                    value = selectedParent,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(AYMR.strings.sync_season_parent_label)) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = selectingParent) },
                    modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
                )
                ExposedDropdownMenu(expanded = selectingParent, onDismissRequest = { selectingParent = false }) {
                    (listOf(null to noParent) + parentChoices).forEach { (parent, title) ->
                        DropdownMenuItem(text = { Text(title) }, onClick = {
                            onChange(row.copy(parent = parent))
                            selectingParent = false
                        })
                    }
                }
            }
            OutlinedTextField(
                value = row.number.orEmpty(),
                onValueChange = { onChange(row.copy(number = it.ifEmpty { null })) },
                label = { Text(stringResource(AYMR.strings.sync_season_descriptive_number)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }
    }
}
