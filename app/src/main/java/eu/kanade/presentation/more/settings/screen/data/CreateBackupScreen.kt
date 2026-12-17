package eu.kanade.presentation.more.settings.screen.data

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.domain.sync.LibrarySyncStatus
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.presentation.more.settings.widget.InfoWidget
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.backup.create.BackupCreateJob
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupDestination
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.sync.v3.LatteDailyBackupWorker
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.flow.update
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.LazyColumnWithAction
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

class CreateBackupScreen : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val model = rememberScreenModel { CreateBackupScreenModel() }
        val state by model.state.collectAsState()
        val runtime = LibrarySyncPlatform.runtime()
        val runtimeState = runtime?.state?.collectAsStateWithLifecycle()?.value
        val cloud = LibrarySyncPlatform.cloudBackup()
        val cloudBlocked = cloudBackupCreationBlock(runtimeState, cloud != null)
        var destination by rememberSaveable { mutableStateOf(BackupDestination.DEVICE) }

        val chooseBackupDir = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument(BACKUP_MIME_TYPE),
        ) {
            if (it != null) {
                try {
                    context.contentResolver.takePersistableUriPermission(
                        it,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                    model.createBackup(context, it)
                    navigator.pop()
                } catch (_: SecurityException) {
                    context.toast(MR.strings.file_picker_uri_permission_unsupported)
                }
            }
        }

        val effectiveOptions = state.options.effectiveOptions(destination)

        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(MR.strings.pref_create_backup),
                    navigateUp = navigator::pop,
                    scrollBehavior = it,
                )
            },
        ) { contentPadding ->
            LazyColumnWithAction(
                contentPadding = contentPadding,
                actionLabel = stringResource(MR.strings.action_create),
                actionEnabled = state.options.canCreate(destination) &&
                    (destination == BackupDestination.DEVICE || (cloud != null && cloudBlocked == null)),
                onClickAction = {
                    when (destination) {
                        BackupDestination.DEVICE -> {
                            if (BackupCreateJob.isManualJobRunning(context)) {
                                context.toast(MR.strings.backup_in_progress)
                            } else {
                                try {
                                    chooseBackupDir.launch(BackupCreator.getFilename())
                                } catch (_: ActivityNotFoundException) {
                                    context.toast(MR.strings.file_picker_error)
                                }
                            }
                        }
                        BackupDestination.CLOUD -> {
                            if (cloud == null || cloudBlocked != null) {
                                cloudBlocked?.let { context.toast(it) }
                            } else if (LatteDailyBackupWorker.isManualJobRunning(context)) {
                                context.toast(MR.strings.backup_in_progress)
                            } else {
                                LatteDailyBackupWorker.startManual(context, effectiveOptions)
                                context.toast(AYMR.strings.backup_cloud_queued)
                                navigator.pop()
                            }
                        }
                    }
                },
            ) {
                item {
                    Column {
                        PreferenceGroupHeader(stringResource(AYMR.strings.backup_sync_save_destination))
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = destination == BackupDestination.DEVICE,
                                onClick = { destination = BackupDestination.DEVICE },
                                label = { Text(stringResource(AYMR.strings.backup_destination_device)) },
                            )
                            FilterChip(
                                selected = destination == BackupDestination.CLOUD,
                                onClick = { destination = BackupDestination.CLOUD },
                                label = { Text(stringResource(AYMR.strings.backup_destination_cloud)) },
                            )
                        }
                        if (destination == BackupDestination.CLOUD) {
                            cloudBlocked?.let { InfoWidget(stringResource(it)) }
                        }
                        InfoWidget(stringResource(AYMR.strings.sync_redesign_backup_create_explained))
                    }
                }
                if (DeviceUtil.isMiui && DeviceUtil.isMiuiOptimizationDisabled()) {
                    item {
                        WarningBanner(MR.strings.restore_miui_warning)
                    }
                }
                item {
                    Column {
                        PreferenceGroupHeader(stringResource(MR.strings.label_library))
                        Options(BackupOptions.libraryOptions, state, model)
                        if (state.options.libraryEntries && state.options.history && !state.options.chapters) {
                            Text(
                                text = stringResource(AYMR.strings.backup_history_identity_description),
                                modifier = Modifier.padding(start = 48.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                item {
                    Column {
                        PreferenceGroupHeader(stringResource(MR.strings.label_settings))
                        SettingsOptions(state.options, destination, model)
                    }
                }

                item {
                    Column {
                        PreferenceGroupHeader(stringResource(MR.strings.label_extensions))
                        Options(BackupOptions.extensionOptions, state, model)
                    }
                }
            }
        }
    }

    @Composable
    private fun SettingsOptions(
        options: BackupOptions,
        destination: BackupDestination,
        model: CreateBackupScreenModel,
    ) {
        settingsOptionPresentations(options, destination).forEach { presentation ->
            LabeledCheckbox(
                modifier = Modifier.padding(
                    start = if (presentation.subordinated) 32.dp else 16.dp,
                    end = 16.dp,
                ),
                label = stringResource(presentation.label),
                checked = presentation.checked,
                onCheckedChange = {
                    model.toggle(presentation.setter, it)
                },
                enabled = presentation.enabled,
            )
            presentation.explanation?.let { explanationRes ->
                Text(
                    text = stringResource(explanationRes),
                    modifier = Modifier.padding(start = 48.dp, end = 16.dp, bottom = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    @Composable
    private fun Options(
        options: ImmutableList<BackupOptions.Entry>,
        state: CreateBackupScreenModel.State,
        model: CreateBackupScreenModel,
    ) {
        options.forEach { option ->
            LabeledCheckbox(
                modifier = Modifier.padding(horizontal = 16.dp),
                label = stringResource(option.label),
                checked = option.getter(state.options),
                onCheckedChange = {
                    model.toggle(option.setter, it)
                },
                enabled = option.enabled(state.options),
            )
        }
    }
}

internal data class BackupOptionPresentation(
    val key: String,
    val label: StringResource,
    val checked: Boolean,
    val enabled: Boolean,
    val subordinated: Boolean = false,
    val explanation: StringResource? = null,
    val setter: (BackupOptions, Boolean) -> BackupOptions,
)

internal fun settingsOptionPresentations(
    options: BackupOptions,
    destination: BackupDestination,
): List<BackupOptionPresentation> {
    val effective = options.effectiveOptions(destination)
    val base = listOf(
        BackupOptionPresentation(
            key = "appSettings",
            label = MR.strings.app_settings,
            checked = effective.appSettings,
            enabled = true,
            setter = { current, enabled -> current.copy(appSettings = enabled) },
        ),
        BackupOptionPresentation(
            key = "extensionRepoSettings",
            label = MR.strings.extensionRepo_settings,
            checked = effective.extensionRepoSettings,
            enabled = true,
            setter = { current, enabled -> current.copy(extensionRepoSettings = enabled) },
        ),
        BackupOptionPresentation(
            key = "customButton",
            label = AYMR.strings.custom_button_settings,
            checked = effective.customButton,
            enabled = true,
            setter = { current, enabled -> current.copy(customButton = enabled) },
        ),
    )
    return when (destination) {
        BackupDestination.DEVICE -> base + listOf(
            BackupOptionPresentation(
                key = "sourceSettings",
                label = MR.strings.source_settings,
                checked = effective.sourceSettings,
                enabled = true,
                setter = { current, enabled -> current.copy(sourceSettings = enabled) },
            ),
            BackupOptionPresentation(
                key = "privateSettings",
                label = MR.strings.private_settings,
                checked = effective.privateSettings,
                enabled = options.appSettings || options.sourceSettings,
                setter = { current, enabled -> current.copy(privateSettings = enabled) },
            ),
        )
        BackupDestination.CLOUD -> base + listOf(
            BackupOptionPresentation(
                key = "privateSettings",
                label = AYMR.strings.cloud_private_settings,
                checked = effective.privateSettings,
                enabled = true,
                setter = { current, enabled -> current.copy(privateSettings = enabled) },
            ),
            BackupOptionPresentation(
                key = "sourceSettings",
                label = MR.strings.source_settings,
                checked = effective.sourceSettings,
                enabled = options.privateSettings,
                subordinated = true,
                explanation = AYMR.strings.backup_cloud_source_settings_requires_private
                    .takeUnless { options.privateSettings },
                setter = { current, enabled -> current.copy(sourceSettings = enabled) },
            ),
        )
    }
}

private class CreateBackupScreenModel : StateScreenModel<CreateBackupScreenModel.State>(State()) {

    fun toggle(setter: (BackupOptions, Boolean) -> BackupOptions, enabled: Boolean) {
        mutableState.update {
            it.copy(
                options = setter(it.options, enabled),
            )
        }
    }

    fun createBackup(context: Context, uri: Uri) {
        BackupCreateJob.startNow(context, uri, state.value.options)
    }

    @Immutable
    data class State(
        val options: BackupOptions = BackupOptions(),
    )
}

internal fun cloudBackupCreationBlock(state: LibrarySyncState?, serviceAvailable: Boolean): StringResource? {
    cloudBackupReadBlock(state, serviceAvailable)?.let { return it }
    if (state == null) return AYMR.strings.sync_redesign_backup_cloud_access
    return when {
        !state.enabled -> AYMR.strings.sync_redesign_backup_enable_before_create
        !state.ready ||
            !Stack.entries.all { stack ->
                state.stacks[stack] == LibrarySyncStatus.CURRENT &&
                    state.progress[stack]?.health == LibrarySyncHealth.CURRENT
            } -> AYMR.strings.sync_redesign_backup_wait_before_create
        else -> null
    }
}
