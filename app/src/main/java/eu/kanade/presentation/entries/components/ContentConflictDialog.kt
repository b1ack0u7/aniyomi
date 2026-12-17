package eu.kanade.presentation.entries.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.DialogChoiceRow
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

internal data class ContentConflictChoiceDetail(
    val valueLabel: String,
    val provenanceLabel: String? = null,
    val consequence: String? = null,
    val enabled: Boolean = true,
)

internal data class ContentConflictSection(
    val label: String,
    val notices: List<String>,
    val choices: List<String>,
    val selectedIndex: Int?,
    val enabled: Boolean,
    val choiceDetails: List<ContentConflictChoiceDetail> = emptyList(),
)

@Composable
internal fun ContentConflictDialog(
    editionTitle: String,
    itemName: String?,
    notice: String,
    sections: List<ContentConflictSection>,
    canConfirm: Boolean,
    onChoose: (section: Int, choice: Int) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    stepHeader: String? = null,
    progressLabel: String? = null,
    confirmLabel: String? = null,
    skipLabel: String? = null,
    onSkip: (() -> Unit)? = null,
    conflictKey: String = "",
    bulkHint: String? = null,
    onKeepThisDeviceAll: (() -> Unit)? = null,
    onUseOtherDeviceAll: (() -> Unit)? = null,
    bulkEnabled: Boolean = true,
    switchItemLabel: String? = null,
    onSwitchItem: (() -> Unit)? = null,
    isBusy: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = { Text(stringResource(AYMR.strings.sync_content_resolve)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = responsiveDialogBodyMaxHeight(520.dp)),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                editionTitle,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            itemName?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (switchItemLabel != null && onSwitchItem != null) {
                            TextButton(
                                enabled = !isBusy,
                                onClick = onSwitchItem,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(switchItemLabel)
                            }
                        }
                    }
                    stepHeader?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    progressLabel?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (isBusy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val scrollState = key(conflictKey) { rememberScrollState() }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState)
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(notice, style = MaterialTheme.typography.bodyMedium)
                    sections.forEachIndexed { sectionIndex, section ->
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (stepHeader == null) {
                                Text(
                                    section.label,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            section.notices.forEach {
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ) {
                                    Text(
                                        it,
                                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            if (section.choiceDetails.size == section.choices.size &&
                                section.choiceDetails.isNotEmpty()
                            ) {
                                section.choiceDetails.forEachIndexed { choiceIndex, detail ->
                                    DetailedConflictChoiceRow(
                                        detail = detail,
                                        selected = section.selectedIndex == choiceIndex,
                                        enabled = section.enabled && detail.enabled,
                                        onClick = { onChoose(sectionIndex, choiceIndex) },
                                    )
                                }
                            } else {
                                section.choices.forEachIndexed { choiceIndex, label ->
                                    DialogChoiceRow(
                                        label = label,
                                        selected = section.selectedIndex == choiceIndex,
                                        enabled = section.enabled,
                                        onClick = { onChoose(sectionIndex, choiceIndex) },
                                    )
                                }
                            }
                        }
                    }
                }
                if (onKeepThisDeviceAll != null || onUseOtherDeviceAll != null) {
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        bulkHint?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            onKeepThisDeviceAll?.let { action ->
                                OutlinedButton(
                                    onClick = action,
                                    enabled = bulkEnabled,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        text = stringResource(AYMR.strings.sync_content_bulk_keep_device),
                                        modifier = Modifier.fillMaxWidth(),
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            onUseOtherDeviceAll?.let { action ->
                                OutlinedButton(
                                    onClick = action,
                                    enabled = bulkEnabled,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        text = stringResource(AYMR.strings.sync_content_bulk_use_remote),
                                        modifier = Modifier.fillMaxWidth(),
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (skipLabel != null && onSkip != null) {
                    TextButton(onClick = onSkip) {
                        Text(skipLabel)
                    }
                }
                TextButton(enabled = canConfirm, onClick = onConfirm) {
                    Text(confirmLabel ?: stringResource(AYMR.strings.sync_content_choose))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

@Composable
private fun DetailedConflictChoiceRow(
    detail: ContentConflictChoiceDetail,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
                .heightIn(min = 56.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                modifier = Modifier.padding(top = 2.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = detail.valueLabel,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
                )
                detail.provenanceLabel?.let { provenance ->
                    Text(
                        text = provenance,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.38f),
                    )
                }
                detail.consequence?.let { consequence ->
                    Text(
                        text = consequence,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
                    )
                }
            }
        }
    }
}
