package eu.kanade.presentation.track

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.TrackerIncomingAccounts
import eu.kanade.domain.sync.TrackerIncomingInbox
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal data class TrackerIncomingChoiceItem(
    val id: Long,
    val label: String,
    val change: String,
)

@Composable
fun TrackerIncomingReview(
    stack: Stack,
    parentId: Long,
    onRetry: (() -> Unit)? = null,
) {
    val plans by TrackerIncomingInbox.plans.collectAsState()
    val privacy by ContentPrivacyBoundary.changes.collectAsState()
    val provider by ContentSessions.providerChanges.collectAsState()
    val accounts by TrackerIncomingAccounts.changes.collectAsState()
    val plan = remember(plans, privacy, provider, accounts, stack, parentId) {
        plans.firstOrNull { it.local.stack == stack && it.local.parent.editionId == parentId && it.isCurrent }
    } ?: return
    val serviceName = remember(plan) {
        Injekt.get<TrackerManager>().get(plan.local.trackerId)?.name ?: plan.local.trackerId.toString()
    }
    val differences = remember(plan) { plan.differences }
    var selected by remember(plan) { mutableStateOf(emptySet<Long>()) }
    var failure by remember(plan) { mutableStateOf(false) }
    var working by remember(plan) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val stale = failure || !plan.isCurrent
    val items = differences.map { child ->
        TrackerIncomingChoiceItem(
            id = child.identity.itemId,
            label = "${child.name} (${child.number})",
            change = trackerIncomingChange(stack, child.completed, child.number <= plan.remote.progress),
        )
    }
    TrackerIncomingReviewDialog(
        stack = stack,
        serviceName = serviceName,
        localTitle = plan.local.title,
        remoteTitle = plan.remote.title.ifBlank { serviceName },
        progress = plan.remote.progress.toString(),
        items = items,
        selectedIds = selected,
        stale = stale,
        working = working,
        onToggleItem = { id, checked ->
            if (!working) {
                selected = if (checked) selected + id else selected - id
            }
        },
        onSelectAll = {
            if (!working) {
                selected = differences.map { it.identity.itemId }.toSet()
            }
        },
        onClearAll = {
            if (!working) {
                selected = emptySet()
            }
        },
        onRetry = onRetry?.let { retry ->
            {
                TrackerIncomingInbox.dismiss(plan)
                retry()
            }
        },
        onDismiss = { TrackerIncomingInbox.dismiss(plan) },
        onConfirm = {
            working = true
            scope.launch {
                try {
                    TrackerIncomingInbox.confirm(plan, selected)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = true
                } finally {
                    working = false
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrackerIncomingReviewDialog(
    stack: Stack,
    serviceName: String,
    localTitle: String,
    remoteTitle: String,
    progress: String,
    items: List<TrackerIncomingChoiceItem>,
    selectedIds: Set<Long>,
    stale: Boolean,
    working: Boolean,
    onToggleItem: (Long, Boolean) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
    onRetry: (() -> Unit)?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val hasSelection = selectedIds.isNotEmpty()
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = { Text(stringResource(AYMR.strings.sync_tracker_incoming_review_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = responsiveDialogBodyMaxHeight(460.dp)),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (stale) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ) {
                        Text(
                            text = stringResource(AYMR.strings.sync_tracker_incoming_stale),
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                TrackerIncomingIdentity(
                    label = stringResource(AYMR.strings.sync_tracker_incoming_library),
                    name = localTitle,
                )
                TrackerIncomingIdentity(
                    label = stringResource(AYMR.strings.sync_tracker_incoming_service, serviceName),
                    name = remoteTitle,
                )
                Text(
                    text = stringResource(AYMR.strings.sync_tracker_incoming_received, progress),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (items.isNotEmpty()) {
                    HorizontalDivider()
                    TrackerIncomingChoicesHeading(stack)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TextButton(
                            enabled = !working && !stale && selectedIds.size < items.size,
                            onClick = onSelectAll,
                        ) {
                            Text(stringResource(AYMR.strings.sync_tracker_incoming_select_all))
                        }
                        TextButton(
                            enabled = !working && !stale && hasSelection,
                            onClick = onClearAll,
                        ) {
                            Text(stringResource(AYMR.strings.sync_tracker_incoming_clear_all))
                        }
                    }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(items, key = { it.id }) { item ->
                            TrackerIncomingChoice(
                                label = item.label,
                                change = item.change,
                                checked = item.id in selectedIds,
                                enabled = !working && !stale,
                                onCheckedChange = { checked -> onToggleItem(item.id, checked) },
                            )
                        }
                    }
                }
                if (!stale) {
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val outcome = if (hasSelection) {
                            AYMR.strings.sync_tracker_incoming_selected_progress
                        } else {
                            AYMR.strings.sync_tracker_incoming_no_progress
                        }
                        Text(
                            text = stringResource(outcome),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(AYMR.strings.sync_tracker_incoming_local_only),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (stale && onRetry != null) {
                TextButton(enabled = !working, onClick = onRetry) {
                    Text(stringResource(AYMR.strings.sync_tracker_incoming_retry))
                }
            } else {
                TextButton(enabled = !working && !stale, onClick = onConfirm) {
                    val action = if (hasSelection) {
                        AYMR.strings.sync_tracker_incoming_save_apply
                    } else {
                        AYMR.strings.sync_tracker_incoming_save
                    }
                    Text(stringResource(action))
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !working, onClick = onDismiss) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrackerSheetStatusBanner(
    syncBlocked: Boolean,
    incognitoBlocked: Boolean,
    pausedTrackerNames: List<String>,
) {
    if (!syncBlocked && !incognitoBlocked && pausedTrackerNames.isEmpty()) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 16.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (incognitoBlocked || syncBlocked) {
            val bannerText = if (incognitoBlocked) {
                AYMR.strings.sync_tracker_blocked_incognito_banner
            } else {
                AYMR.strings.sync_tracker_blocked_sync_banner
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                    )
                    Text(
                        text = stringResource(bannerText),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        if (pausedTrackerNames.isNotEmpty()) {
            val badgeLabel = stringResource(AYMR.strings.sync_tracker_blocked_policy_badge)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                pausedTrackerNames.forEach { trackerName ->
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ) {
                        Text(
                            text = "$trackerName · $badgeLabel",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackerIncomingIdentity(label: String, name: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = name,
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

@Composable
internal fun TrackerIncomingChoicesHeading(stack: Stack) {
    val instruction = if (stack == Stack.MANGA) {
        AYMR.strings.sync_tracker_incoming_choose_manga
    } else {
        AYMR.strings.sync_tracker_incoming_choose_anime
    }
    Text(stringResource(instruction), style = MaterialTheme.typography.titleSmall)
}

@Composable
internal fun trackerIncomingChange(stack: Stack, before: Boolean, after: Boolean): String {
    val incomplete = if (stack == Stack.MANGA) {
        stringResource(MR.strings.unread)
    } else {
        stringResource(AYMR.strings.unseen)
    }
    val complete = stringResource(MR.strings.completed)
    val from = if (before) complete else incomplete
    val to = if (after) complete else incomplete
    return "$from → $to"
}

@Composable
internal fun TrackerIncomingChoice(
    label: String,
    change: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = { if (enabled) onCheckedChange(it) },
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label)
            Text(
                text = change,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
