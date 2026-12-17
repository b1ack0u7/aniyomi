package eu.kanade.presentation.category.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.AssociationMember
import aniyomi.domain.sync.causal.CategoryAssociationPreview
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import tachiyomi.domain.category.model.Category
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun CategoryAssociationSelectionDialog(
    categories: List<Category>,
    onDismiss: () -> Unit,
    onPreview: (Set<Long>) -> Unit,
) {
    var selected by remember { mutableStateOf(emptySet<Long>()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = { Text(stringResource(MR.strings.sync_associate_categories)) },
        text = {
            CategoryDecisionContent {
                Text(stringResource(MR.strings.sync_associate_select))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    categories.forEach { category ->
                        val checked = category.id in selected
                        CategoryDecisionRow(
                            label = category.name,
                            selected = checked,
                            interaction = Modifier.toggleable(value = checked, role = Role.Checkbox) { isChecked ->
                                selected = if (isChecked) selected + category.id else selected - category.id
                            },
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected.size >= 2, onClick = { onPreview(selected) }) {
                Text(stringResource(MR.strings.sync_associate_preview))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

@Composable
fun CategoryAssociationPreviewDialog(
    preview: CategoryAssociationPreview,
    localReferences: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val retained = preview.categories.single { it.localId == preview.retainedLocalId }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = { Text(stringResource(MR.strings.sync_associate_preview)) },
        text = {
            CategoryDecisionContent {
                Text(stringResource(MR.strings.sync_associate_consequences))
                CategoryLocalReferenceEffects(localReferences)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(MR.strings.sync_associate_retained, retained.name),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    preview.categories.forEach { category ->
                        CategoryPreviewDetails(
                            category = category,
                            label = stringResource(MR.strings.sync_associate_row, category.name, category.order),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(MR.strings.sync_associate_categories)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

@Composable
internal fun CategoryDecisionContent(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = responsiveDialogBodyMaxHeight(420.dp))
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        content()
    }
}

@Composable
internal fun CategoryDecisionRow(
    label: String,
    selected: Boolean,
    interaction: Modifier,
    indicator: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
    ) {
        Row(
            modifier = Modifier
                .then(interaction)
                .heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            indicator()
            Text(label)
        }
    }
}

private const val COLLAPSED_MEMBER_LIMIT = 5

@Composable
internal fun CategoryPreviewDetails(category: AssociationCategory, label: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            if (category.hidden) Text(stringResource(MR.strings.sync_associate_hidden))
            CollapsibleCategoryMembers(category.members)
        }
    }
}

@Composable
internal fun CollapsibleCategoryMembers(members: Collection<AssociationMember>) {
    val sorted = remember(members) { members.sortedBy { it.title } }
    if (sorted.isEmpty()) {
        Text(stringResource(MR.strings.sync_associate_empty))
        return
    }
    var expanded by remember(sorted) { mutableStateOf(false) }
    val hiddenCount = (sorted.size - COLLAPSED_MEMBER_LIMIT).coerceAtLeast(0)
    val visible = if (expanded || hiddenCount == 0) sorted else sorted.take(COLLAPSED_MEMBER_LIMIT)
    visible.forEach { Text(it.title) }
    if (hiddenCount > 0) {
        TextButton(onClick = { expanded = !expanded }) {
            Text(
                if (expanded) {
                    stringResource(AYMR.strings.sync_category_members_less)
                } else {
                    stringResource(AYMR.strings.sync_category_members_more, hiddenCount)
                },
            )
        }
    }
}
