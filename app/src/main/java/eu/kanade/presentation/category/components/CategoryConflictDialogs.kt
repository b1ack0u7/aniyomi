package eu.kanade.presentation.category.components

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.CATEGORY_CONFLICT_FIELDS
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationConflictPreview
import aniyomi.domain.sync.causal.Value
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import eu.kanade.presentation.entries.components.classifyOperationProvenance
import eu.kanade.presentation.entries.components.conflictProvenanceLabel
import eu.kanade.presentation.entries.components.matchesOriginPreference
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun CategoryConflictSelectionDialog(
    fields: List<Pair<FieldRef, String>>,
    onDismiss: () -> Unit,
    onPreview: (FieldRef) -> Unit,
) {
    val fieldsKey = fields.joinToString("|") { "${it.first}:${it.second}" }
    var selectedIndex by rememberSaveable(fieldsKey) { mutableStateOf<Int?>(null) }
    val selected = selectedIndex?.let { fields.getOrNull(it)?.first }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = { Text(stringResource(MR.strings.sync_category_conflicts)) },
        text = {
            CategoryDecisionContent {
                val message = if (fields.isEmpty()) {
                    MR.strings.sync_category_conflict_none
                } else {
                    MR.strings.sync_category_conflict_select
                }
                if (fields.isNotEmpty()) {
                    Text(
                        text = if (fields.size == 1) {
                            stringResource(AYMR.strings.sync_category_conflicts_remaining_one)
                        } else {
                            stringResource(AYMR.strings.sync_category_conflicts_remaining_other, fields.size)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(stringResource(message))
                if (fields.isNotEmpty()) {
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        fields.forEachIndexed { index, (field, name) ->
                            val label = when {
                                name.isEmpty() && field.kind != Field.CATEGORY_ORDER ->
                                    stringResource(MR.strings.sync_category_conflict_unavailable)
                                field.kind == Field.CATEGORY_NAME -> stringResource(
                                    MR.strings.sync_category_conflict_name,
                                    name,
                                )
                                field.kind == Field.CATEGORY_DELETED -> stringResource(
                                    MR.strings.sync_category_conflict_presence,
                                    name,
                                )
                                field.kind == Field.MEMBERSHIP -> name.ifBlank {
                                    stringResource(AYMR.strings.sync_category_membership_title)
                                }
                                else -> stringResource(MR.strings.sync_category_conflict_order)
                            }
                            ConflictRow(label, selectedIndex == index) { selectedIndex = index }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected != null, onClick = { selected?.let(onPreview) }) {
                Text(stringResource(AYMR.strings.sync_content_next))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

@Composable
fun CategoryConflictPreviewDialog(
    preview: OrganizationConflictPreview,
    localReferences: List<String> = emptyList(),
    label: String,
    names: Map<Long, String>,
    resolvedCount: Int = 0,
    remainingCount: Int = 0,
    busy: Boolean = false,
    onResolveAllByOrigin: ((preferLocal: Boolean) -> Unit)? = null,
    onDismiss: () -> Unit,
    onConfirm: (Value) -> Unit,
) {
    var selectedIndex by rememberSaveable("${preview.field}:${preview.conflictId}") { mutableStateOf<Int?>(null) }
    val displayedCategories = displayedConflictCategories(preview)
    val titleCount = displayedCategories.sumOf { it.members.size }
    val registerCandidates = preview.state.organization.registers[preview.field]?.candidates.orEmpty()
    val membershipTitle = preview.membershipTitle?.takeIf(String::isNotBlank)
        ?: preview.field.editionId?.let { editionId ->
            val canonical = preview.state.editionAliases[editionId] ?: editionId
            preview.state.editions[canonical]?.firstOrNull()?.value?.name?.takeIf(String::isNotBlank)
        }
    val membershipCategoryName = label.takeIf(String::isNotBlank)
        ?: preview.field.categoryId?.let { categoryId ->
            val canonical = preview.state.organization.aliases[categoryId] ?: categoryId
            (
                preview.state.organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = canonical)]?.value
                    as? Value.TextValue
                )?.value?.takeIf(String::isNotBlank)
        }
        ?: stringResource(AYMR.strings.sync_content_membership)
    val alternatives = preview.candidates.map { value ->
        val matchingCandidate = registerCandidates.firstOrNull { it.value == value }
        val provenance = if (matchingCandidate != null && preview.operationOrigins.isNotEmpty()) {
            val kind = classifyOperationProvenance(
                provenanceIds = matchingCandidate.provenance,
                operationOrigins = preview.operationOrigins,
                localDeviceId = preview.scope.deviceId,
            )
            conflictProvenanceLabel(kind, matchingCandidate.provenance.size)
        } else {
            null
        }
        val text = when (value) {
            is Value.TextValue -> value.value
            is Value.BooleanValue -> when (preview.field.kind) {
                Field.MEMBERSHIP -> if (membershipTitle != null) {
                    stringResource(
                        if (value.value) {
                            AYMR.strings.sync_category_membership_keep
                        } else {
                            AYMR.strings.sync_category_membership_remove
                        },
                        membershipTitle,
                        membershipCategoryName,
                    )
                } else {
                    stringResource(
                        if (value.value) {
                            AYMR.strings.sync_value_in_category
                        } else {
                            AYMR.strings.sync_value_not_in_category
                        },
                    )
                }
                else -> if (value.value) {
                    if (label.isNotEmpty()) {
                        stringResource(AYMR.strings.sync_category_delete_with_count, label, titleCount)
                    } else {
                        stringResource(MR.strings.sync_category_delete)
                    }
                } else {
                    if (label.isNotEmpty()) {
                        stringResource(AYMR.strings.sync_category_keep_with_count, label, titleCount)
                    } else {
                        stringResource(MR.strings.sync_category_keep)
                    }
                }
            }
            is Value.IdsValue -> if (value.ids.isEmpty()) {
                stringResource(MR.strings.sync_category_order_empty)
            } else {
                value.ids.map { id ->
                    val canonical = preview.state.organization.aliases[id] ?: id
                    preview.bindings[canonical]?.let(names::get)
                }.takeIf { it.all { name -> name != null } }?.joinToString(" → ")
            }
            else -> null
        }
        val consequence = when (value) {
            is Value.TextValue -> stringResource(AYMR.strings.sync_category_consequence_name, value.value)
            is Value.BooleanValue -> when (preview.field.kind) {
                Field.MEMBERSHIP -> stringResource(
                    if (value.value) {
                        AYMR.strings.sync_consequence_membership_true
                    } else {
                        AYMR.strings.sync_consequence_membership_false
                    },
                    membershipCategoryName,
                )
                else -> stringResource(
                    if (value.value) {
                        AYMR.strings.sync_category_consequence_delete
                    } else {
                        AYMR.strings.sync_category_consequence_keep
                    },
                )
            }
            is Value.IdsValue -> stringResource(AYMR.strings.sync_category_consequence_order)
            else -> null
        }
        CategoryConflictAlternative(value, text, provenance, consequence)
    }
    val hasSubject = preview.field.kind == Field.CATEGORY_ORDER ||
        preview.field.kind == Field.MEMBERSHIP ||
        label.isNotEmpty()
    val available = hasSubject &&
        alternatives.all { it.text != null } &&
        alternatives.map { it.text }.distinct().size == alternatives.size
    val selected = selectedIndex?.let { alternatives.getOrNull(it)?.value }
    val localResolvableCount = if (remainingCount > 1 && onResolveAllByOrigin != null) {
        countResolvableCategoryConflictsByOrigin(preview, preferLocal = true, localReferences = localReferences)
    } else {
        0
    }
    val remoteResolvableCount = if (remainingCount > 1 && onResolveAllByOrigin != null) {
        countResolvableCategoryConflictsByOrigin(preview, preferLocal = false, localReferences = localReferences)
    } else {
        0
    }
    val showBulkActions = remainingCount > 1 &&
        onResolveAllByOrigin != null &&
        (localResolvableCount > 0 || remoteResolvableCount > 0)
    val conflictKey = "${preview.field}:${preview.conflictId}"
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = {
            Text(
                when (preview.field.kind) {
                    Field.CATEGORY_NAME -> stringResource(AYMR.strings.sync_category_rename_title)
                    Field.CATEGORY_DELETED -> stringResource(MR.strings.sync_category_conflict_presence, label)
                    Field.MEMBERSHIP -> stringResource(AYMR.strings.sync_category_membership_title)
                    else -> stringResource(MR.strings.sync_category_conflict_order)
                },
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = responsiveDialogBodyMaxHeight(520.dp)),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val scrollState = key(conflictKey) { rememberScrollState() }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (preview.field.kind == Field.CATEGORY_NAME && label.isNotEmpty()) {
                        Text(
                            text = stringResource(AYMR.strings.sync_category_original_name, label),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (preview.field.kind == Field.MEMBERSHIP && membershipTitle != null) {
                        Text(
                            text = stringResource(
                                AYMR.strings.sync_conflicts_membership_summary,
                                membershipTitle,
                                membershipCategoryName,
                            ),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (resolvedCount > 0 && remainingCount > 0) {
                        Text(
                            text = stringResource(
                                AYMR.strings.sync_content_step_progress,
                                resolvedCount,
                                remainingCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val message = if (available) {
                        AYMR.strings.sync_category_conflict_notice_clean
                    } else {
                        null
                    }
                    Text(
                        if (message != null) {
                            stringResource(message)
                        } else {
                            stringResource(MR.strings.sync_category_conflict_unavailable)
                        },
                    )
                    if (preview.field.kind == Field.CATEGORY_DELETED) {
                        Text(stringResource(MR.strings.sync_category_delete_notice))
                    }
                    if (alternatives.any { it.text != null }) {
                        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            alternatives.forEachIndexed { index, alternative ->
                                if (alternative.text != null) {
                                    ConflictRow(
                                        label = alternative.text,
                                        provenance = alternative.provenance,
                                        consequence = alternative.consequence,
                                        selected = selectedIndex == index,
                                        enabled = available && !busy,
                                    ) { selectedIndex = index }
                                }
                            }
                        }
                    }
                    if (preview.field.kind == Field.CATEGORY_DELETED) {
                        CategoryLocalReferenceEffects(localReferences)
                        if (displayedCategories.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                displayedCategories.forEach { category ->
                                    CategoryPreviewDetails(category = category, label = category.name)
                                }
                            }
                        }
                    }
                }
                if (showBulkActions) {
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(AYMR.strings.sync_content_bulk_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { onResolveAllByOrigin?.invoke(true) },
                                enabled = !busy && localResolvableCount > 0,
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
                            OutlinedButton(
                                onClick = { onResolveAllByOrigin?.invoke(false) },
                                enabled = !busy && remoteResolvableCount > 0,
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
        },
        confirmButton = {
            TextButton(enabled = available && !busy && selected != null, onClick = { selected?.let(onConfirm) }) {
                Text(stringResource(AYMR.strings.sync_content_apply_choice))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

internal fun countResolvableCategoryConflictsByOrigin(
    preview: OrganizationConflictPreview,
    preferLocal: Boolean,
    localReferences: List<String> = emptyList(),
): Int {
    if (preview.operationOrigins.isEmpty()) return 0
    val localDeviceId = preview.scope.deviceId
    var count = 0
    for ((field, register) in preview.state.organization.registers) {
        if (field.kind !in CATEGORY_CONFLICT_FIELDS || register.conflictId == null) continue
        val matching = register.candidates.filter { candidate ->
            classifyOperationProvenance(
                provenanceIds = candidate.provenance,
                operationOrigins = preview.operationOrigins,
                localDeviceId = localDeviceId,
            ).matchesOriginPreference(preferLocal)
        }
        val chosen = matching.singleOrNull()?.value ?: continue
        val blockedDelete = field == preview.field &&
            field.kind == Field.CATEGORY_DELETED &&
            chosen == Value.BooleanValue(true) &&
            localReferences.isNotEmpty()
        if (!blockedDelete) {
            count++
        }
    }
    return count
}

internal fun displayedConflictCategories(preview: OrganizationConflictPreview): List<AssociationCategory> =
    if (preview.field.kind == Field.CATEGORY_DELETED) {
        val canonical = preview.field.categoryId?.let { preview.state.organization.aliases[it] ?: it }
        val targetLocalId = canonical?.let(preview.bindings::get)
        preview.categories.filter { it.localId == targetLocalId }
    } else {
        preview.categories
    }

private data class CategoryConflictAlternative(
    val value: Value,
    val text: String?,
    val provenance: String?,
    val consequence: String?,
)

@Composable
private fun ConflictRow(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    provenance: String? = null,
    consequence: String? = null,
    onClick: () -> Unit,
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
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
                .heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                modifier = Modifier.padding(top = 2.dp),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
                )
                if (provenance != null) {
                    Text(
                        text = provenance,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.38f),
                    )
                }
                if (consequence != null) {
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
