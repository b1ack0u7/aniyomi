package eu.kanade.presentation.more.settings.screen.data

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.settingsLibrariesReady
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsConflict
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsResolution
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import eu.kanade.tachiyomi.ui.sync.ManageLibrarySyncScreen
import eu.kanade.tachiyomi.ui.sync.SyncSection
import eu.kanade.tachiyomi.ui.sync.navigateSync
import kotlinx.coroutines.launch
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LazyColumnWithAction
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

private val SETTINGS_CHOICES_SAVER = Saver<Map<String, ReviewedBackupChoice>, ArrayList<String>>(
    save = { map ->
        ArrayList(map.entries.map { (k, v) -> "$k\u0000${v.name}" })
    },
    restore = { list ->
        list.mapNotNull { entry ->
            val sep = entry.indexOf('\u0000')
            if (sep <= 0) {
                null
            } else {
                val token = entry.substring(0, sep)
                val choice = runCatching { ReviewedBackupChoice.valueOf(entry.substring(sep + 1)) }.getOrNull()
                choice?.let { token to it }
            }
        }.toMap()
    },
)

internal class CloudSettingsReviewScreen : Screen() {
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val runtime = LibrarySyncPlatform.runtime()
        val state = runtime?.state?.collectAsStateWithLifecycle()?.value
        val service = runtime?.cloudBackup()
        val scope = rememberCoroutineScope()
        val available = runtime != null &&
            state != null &&
            runtime.settingsSyncAllowed() &&
            state.settingsLibrariesReady &&
            service != null
        val conflicts = state?.settingsSync?.conflicts.takeIf { available }.orEmpty()
        var choices by rememberSaveable(stateSaver = SETTINGS_CHOICES_SAVER) {
            mutableStateOf(emptyMap())
        }
        var combineIncognitoTokens by remember(service) { mutableStateOf<Set<String>>(emptySet()) }
        var applying by remember(service) { mutableStateOf(false) }
        var applyProgress by remember(service) { mutableStateOf<Pair<Int, Int>?>(null) }
        var confirmation by remember(service) { mutableStateOf<List<CloudSettingsResolution>?>(null) }
        val checking = state?.settingsSyncChecking == true || state?.settingsSync?.retryPending == true
        val remaining = conflicts.count { it.token !in choices }
        val editable = available && !checking && !applying && state?.settingsSync?.failed != true
        val canApply = editable && conflicts.isNotEmpty() && remaining == 0
        val invalidContext = state?.profileReadFailed == true ||
            state?.differentProfileOwner == true ||
            state?.switchingProfile == true
        LaunchedEffect(conflicts, available, checking, invalidContext) {
            if (invalidContext) {
                choices = emptyMap()
                combineIncognitoTokens = emptySet()
                confirmation = null
                applyProgress = null
            } else if (available && !checking) {
                val tokens = conflicts.mapTo(mutableSetOf()) { it.token }
                choices = choices.filterKeys { it in tokens }
                combineIncognitoTokens = combineIncognitoTokens.filterTo(mutableSetOf()) { it in tokens }
            }
        }
        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(AYMR.strings.sync_manage_settings),
                    navigateUp = navigator::pop,
                    scrollBehavior = it,
                )
            },
        ) { padding ->
            val listContent: LazyListScope.() -> Unit = {
                item(key = "settings-header") {
                    SyncSection(
                        highlighted = !available ||
                            checking ||
                            applying ||
                            state?.settingsSync?.failed == true ||
                            conflicts.isNotEmpty(),
                    ) {
                        val label = when {
                            !available -> AYMR.strings.sync_settings_waiting_libraries
                            checking || applying -> AYMR.strings.sync_manage_settings_checking
                            state?.settingsSync?.failed == true -> AYMR.strings.sync_manage_settings_failed
                            conflicts.isNotEmpty() -> AYMR.strings.sync_redesign_settings_differences
                            state?.settingsSync?.checked == true -> AYMR.strings.sync_manage_current
                            else -> AYMR.strings.sync_manage_settings_checking
                        }
                        Text(stringResource(label), style = MaterialTheme.typography.titleMedium)
                        if (conflicts.isNotEmpty()) {
                            Text(stringResource(AYMR.strings.sync_settings_choice_scope))
                        } else if (available && !checking && !applying && state?.settingsSync?.failed != true) {
                            Text(
                                stringResource(AYMR.strings.sync_conflicts_settings_caught_up),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (checking || applying) {
                            val progress = applyProgress
                            if (applying && progress != null && progress.second > 0) {
                                val (currentStep, totalSteps) = progress
                                Text(
                                    text = "$currentStep / $totalSteps",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                LinearProgressIndicator(
                                    progress = { (currentStep.toFloat() / totalSteps.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        } else if (available && state?.settingsSync?.failed == true) {
                            TextButton(onClick = { runtime?.requestSync(userInitiated = true) }) {
                                Text(stringResource(MR.strings.action_retry))
                            }
                        } else if (!available) {
                            TextButton(onClick = { navigator.navigateSync(ManageLibrarySyncScreen()) }) {
                                Text(stringResource(AYMR.strings.sync_manage_libraries))
                            }
                        } else if (editable && conflicts.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        choices = batchSettingsChoices(conflicts, ReviewedBackupChoice.KEEP_DEVICE)
                                        combineIncognitoTokens = emptySet()
                                    },
                                ) {
                                    Text(stringResource(AYMR.strings.sync_settings_keep_all_device))
                                }
                                OutlinedButton(
                                    onClick = {
                                        choices = batchSettingsChoices(conflicts, ReviewedBackupChoice.USE_BACKUP)
                                        combineIncognitoTokens = emptySet()
                                    },
                                ) {
                                    Text(stringResource(AYMR.strings.sync_settings_use_all_cloud))
                                }
                            }
                        }
                    }
                }
                if (remaining > 0) {
                    item(key = "settings-remaining") {
                        Text(
                            pluralStringResource(AYMR.plurals.sync_manage_settings_differences, remaining, remaining),
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
                items(conflicts, key = { it.token }) { conflict ->
                    val chosen = choices[conflict.token]
                    val combinedSelected = conflict.token in combineIncognitoTokens
                    val canCombineIncognito = canSafelyCombineIncognitoConflict(conflict)
                    val deviceValue = syncSettingValue(conflict, conflict.device)
                    val cloudValue = syncSettingValue(conflict, conflict.cloud)
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = syncSettingLabel(conflict),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = stringResource(
                                        AYMR.strings.backup_sync_setting_device_value,
                                        deviceValue,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = stringResource(
                                        AYMR.strings.backup_sync_setting_cloud_value,
                                        cloudValue,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (canCombineIncognito) {
                                    Text(
                                        text = stringResource(AYMR.strings.sync_settings_combine_incognito_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                FilterChip(
                                    selected = chosen == ReviewedBackupChoice.KEEP_DEVICE && !combinedSelected,
                                    enabled = editable,
                                    onClick = {
                                        choices = choices + (conflict.token to ReviewedBackupChoice.KEEP_DEVICE)
                                        combineIncognitoTokens = combineIncognitoTokens - conflict.token
                                    },
                                    label = {
                                        Text(stringResource(AYMR.strings.sync_redesign_backup_on_device))
                                    },
                                )
                                FilterChip(
                                    selected = chosen == ReviewedBackupChoice.USE_BACKUP && !combinedSelected,
                                    enabled = editable,
                                    onClick = {
                                        choices = choices + (conflict.token to ReviewedBackupChoice.USE_BACKUP)
                                        combineIncognitoTokens = combineIncognitoTokens - conflict.token
                                    },
                                    label = {
                                        Text(stringResource(AYMR.strings.sync_redesign_backup_in_cloud))
                                    },
                                )
                                if (canCombineIncognito) {
                                    FilterChip(
                                        selected = combinedSelected,
                                        enabled = editable,
                                        onClick = {
                                            choices = choices + (conflict.token to ReviewedBackupChoice.KEEP_DEVICE)
                                            combineIncognitoTokens = combineIncognitoTokens + conflict.token
                                        },
                                        label = {
                                            Text(stringResource(AYMR.strings.sync_settings_combine_both))
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (conflicts.isEmpty()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = padding,
                    content = listContent,
                )
            } else {
                LazyColumnWithAction(
                    contentPadding = padding,
                    actionLabel = stringResource(AYMR.strings.sync_settings_review_confirmation),
                    actionEnabled = canApply,
                    onClickAction = {
                        if (canApply) {
                            confirmation = conflicts.map {
                                CloudSettingsResolution(it.token, choices.getValue(it.token))
                            }
                        }
                    },
                    content = listContent,
                )
            }
        }
        confirmation?.let { resolutions ->
            val unavailability = confirmationDialogUnavailability(
                available = available,
                checking = checking,
                applying = applying,
                failed = state?.settingsSync?.failed == true,
                conflicts = conflicts,
                choices = choices,
                resolutions = resolutions,
            )
            val current = unavailability == null
            val summary = remember(resolutions) { summarizeSettingsResolutions(resolutions) }
            val conflictsByToken = remember(conflicts) { conflicts.associateBy { it.token } }
            AlertDialog(
                onDismissRequest = { confirmation = null },
                modifier = responsiveDialogModifier(),
                properties = ResponsiveDialogProperties,
                title = { Text(stringResource(AYMR.strings.sync_settings_review_confirmation)) },
                text = {
                    if (unavailability != null) {
                        Text(stringResource(unavailability.toStringResource()))
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = responsiveDialogBodyMaxHeight(360.dp))
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    AYMR.strings.sync_settings_confirm_summary,
                                    summary.deviceCount,
                                    summary.cloudCount,
                                ),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                text = stringResource(AYMR.strings.sync_settings_choice_scope),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                resolutions.forEach { resolution ->
                                    val conflict = conflictsByToken[resolution.token] ?: return@forEach
                                    val targetLabel = stringResource(
                                        when {
                                            resolution.token in combineIncognitoTokens ->
                                                AYMR.strings.sync_settings_combine_both
                                            resolution.choice == ReviewedBackupChoice.KEEP_DEVICE ->
                                                AYMR.strings.sync_redesign_backup_on_device
                                            else ->
                                                AYMR.strings.sync_redesign_backup_in_cloud
                                        },
                                    )
                                    Text(
                                        text = "• ${syncSettingLabel(conflict)} — $targetLabel",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = current,
                        onClick = {
                            val combinedToApply = combineIncognitoTokens.toSet()
                            val conflictsSnapshot = conflictsByToken
                            confirmation = null
                            applying = true
                            applyProgress = 0 to resolutions.size
                            scope.launch {
                                var needsUnionPublish = false
                                try {
                                    for ((index, resolution) in resolutions.withIndex()) {
                                        if (runtime == null ||
                                            !runtime.settingsSyncAllowed() ||
                                            !runtime.state.value.settingsLibrariesReady ||
                                            runtime.state.value.settingsSync.failed ||
                                            runtime.state.value.settingsSync.retryPending ||
                                            runtime.cloudBackup() !== service
                                        ) {
                                            break
                                        }
                                        applyProgress = (index + 1) to resolutions.size
                                        if (runtime.state.value.settingsSync.conflicts.any {
                                                it.token == resolution.token
                                            }
                                        ) {
                                            val conflict = conflictsSnapshot[resolution.token]
                                            val combineUnion = conflict != null &&
                                                resolution.token in combinedToApply &&
                                                canSafelyCombineIncognitoConflict(conflict)
                                            runtime.resolveSettings(resolution)
                                            if (conflict != null &&
                                                combineUnion &&
                                                runtime.state.value.settingsSync.conflicts.none {
                                                    it.token == resolution.token
                                                }
                                            ) {
                                                applyCombinedIncognitoExtensions(conflict)
                                                needsUnionPublish = true
                                            }
                                        }
                                    }
                                    if (needsUnionPublish) {
                                        runtime?.requestSync(userInitiated = true)
                                    }
                                } finally {
                                    applying = false
                                    applyProgress = null
                                }
                            }
                        },
                    ) { Text(stringResource(AYMR.strings.sync_manage_apply_settings)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmation = null }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
    }
}

@Composable
internal fun syncSettingLabel(conflict: CloudSettingsConflict): String =
    if (conflict.isExtensionStore) conflict.label else syncSettingLabel(conflict.label)

@Composable
internal fun syncSettingValue(conflict: CloudSettingsConflict, value: String?): String = when {
    !conflict.isExtensionStore -> syncSettingValue(conflict.label, value)
    value == null -> stringResource(AYMR.strings.backup_sync_setting_absent)
    else -> value
}

internal fun resolveConflictLabelForDisplay(
    conflict: CloudSettingsConflict,
    settingLabelFallback: (String) -> String = ::readableSettingKey,
): String = if (conflict.isExtensionStore) conflict.label else settingLabelFallback(conflict.label)

internal fun resolveConflictValueForDisplay(
    conflict: CloudSettingsConflict,
    value: String?,
    absentLabel: String,
    settingValueFallback: (String, String) -> String = { _, raw -> raw },
): String = when {
    value == null -> absentLabel
    conflict.isExtensionStore -> value
    else -> settingValueFallback(conflict.label, value)
}

internal fun canSafelyCombineIncognitoConflict(conflict: CloudSettingsConflict): Boolean {
    if (conflict.isExtensionStore || !isIncognitoExtensionsSettingKey(conflict.label)) return false
    val deviceRaw = conflict.device ?: return false
    val cloudRaw = conflict.cloud ?: return false
    val deviceSet = parseIncognitoExtensionPackages(deviceRaw).toSet()
    val cloudSet = parseIncognitoExtensionPackages(cloudRaw).toSet()
    val union = deviceSet + cloudSet
    return union.size > deviceSet.size && union.size > cloudSet.size
}

internal fun combineIncognitoExtensionPackages(
    localPackages: Set<String>,
    conflict: CloudSettingsConflict,
): Set<String> {
    val cloudPackages = parseIncognitoExtensionPackages(conflict.cloud).toSet()
    return localPackages + cloudPackages
}

private fun applyCombinedIncognitoExtensions(conflict: CloudSettingsConflict) {
    val sourcePreferences = Injekt.get<SourcePreferences>()
    val pref = if (conflict.label == INCOGNITO_ANIME_EXTENSIONS_SETTING_KEY) {
        sourcePreferences.incognitoAnimeExtensions()
    } else {
        sourcePreferences.incognitoMangaExtensions()
    }
    val current = pref.get()
    val merged = combineIncognitoExtensionPackages(current, conflict)
    if (merged != current) {
        pref.set(merged)
    }
}

internal data class CloudSettingsConfirmSummary(
    val deviceCount: Int,
    val cloudCount: Int,
)

internal fun summarizeSettingsResolutions(
    resolutions: List<CloudSettingsResolution>,
): CloudSettingsConfirmSummary = CloudSettingsConfirmSummary(
    deviceCount = resolutions.count { it.choice == ReviewedBackupChoice.KEEP_DEVICE },
    cloudCount = resolutions.count { it.choice == ReviewedBackupChoice.USE_BACKUP },
)

internal fun batchSettingsChoices(
    conflicts: List<CloudSettingsConflict>,
    choice: ReviewedBackupChoice,
): Map<String, ReviewedBackupChoice> = conflicts.associate { it.token to choice }

internal enum class CloudSettingsDialogUnavailability {
    CHECKING,
    WAITING_LIBRARIES,
    FAILED,
    DATA_CHANGED,
}

internal fun CloudSettingsDialogUnavailability.toStringResource(): StringResource = when (this) {
    CloudSettingsDialogUnavailability.CHECKING -> AYMR.strings.sync_manage_settings_checking
    CloudSettingsDialogUnavailability.WAITING_LIBRARIES -> AYMR.strings.sync_settings_waiting_libraries
    CloudSettingsDialogUnavailability.FAILED -> AYMR.strings.sync_manage_settings_failed
    CloudSettingsDialogUnavailability.DATA_CHANGED -> AYMR.strings.backup_sync_review_changed
}

internal fun cloudSettingsDialogUnavailability(
    available: Boolean,
    checking: Boolean,
    applying: Boolean,
    failed: Boolean,
    stillMatches: Boolean,
): CloudSettingsDialogUnavailability? = when {
    checking || applying -> CloudSettingsDialogUnavailability.CHECKING
    !available -> CloudSettingsDialogUnavailability.WAITING_LIBRARIES
    failed -> CloudSettingsDialogUnavailability.FAILED
    !stillMatches -> CloudSettingsDialogUnavailability.DATA_CHANGED
    else -> null
}

internal fun confirmationDialogUnavailability(
    available: Boolean,
    checking: Boolean,
    applying: Boolean,
    failed: Boolean,
    conflicts: List<CloudSettingsConflict>,
    choices: Map<String, ReviewedBackupChoice>,
    resolutions: List<CloudSettingsResolution>,
): CloudSettingsDialogUnavailability? = cloudSettingsDialogUnavailability(
    available = available,
    checking = checking,
    applying = applying,
    failed = failed,
    stillMatches = conflicts.isNotEmpty() &&
        conflicts.all { it.token in choices } &&
        resolutions == conflicts.map { CloudSettingsResolution(it.token, choices.getValue(it.token)) },
)
