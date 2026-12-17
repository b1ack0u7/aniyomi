package eu.kanade.presentation.more.settings.screen.data

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.LibrarySyncState
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.widget.InfoWidget
import eu.kanade.presentation.more.settings.widget.ListPreferenceWidget
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import eu.kanade.presentation.more.settings.widget.SwitchPreferenceWidget
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupOverview
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupService
import eu.kanade.tachiyomi.data.backup.cloud.download
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupJournal
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPublicationJob
import eu.kanade.tachiyomi.sync.v3.LatteDailyBackupWorker
import eu.kanade.tachiyomi.ui.sync.ManageLibrarySyncScreen
import eu.kanade.tachiyomi.ui.sync.SyncSection
import eu.kanade.tachiyomi.ui.sync.navigateSync
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal class CloudBackupScreen : Screen() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val runtimeState = LibrarySyncPlatform.runtime()?.state?.collectAsStateWithLifecycle()?.value
        val service = availableCloudBackup().takeUnless { runtimeState?.switchingProfile == true }
        val model = rememberScreenModel { CloudBackupScreenModel(service = ::availableCloudBackup) }
        val state by model.state.collectAsState()
        var downloadCopy by rememberSaveable { mutableStateOf<String?>(null) }
        var chooseDownload by rememberSaveable { mutableStateOf(false) }
        var downloadPrivate by rememberSaveable { mutableStateOf(false) }
        var downloadExtensions by rememberSaveable { mutableStateOf(false) }
        var revoke by rememberSaveable { mutableStateOf<Boolean?>(null) }
        var restoreReview by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(service) {
            downloadCopy = null
            chooseDownload = false
            revoke = null
            model.connectionChanged()
        }
        LaunchedEffect(service) {
            restoreReview = false
            ReviewedBackupPublicationJob.journalChanges.collect {
                restoreReview = withContext(Dispatchers.IO) {
                    service != null &&
                        ReviewedBackupJournal.pending(context).any { (_, publication) ->
                            publication.requiresReview.isNotEmpty() && service.ownsRestore(publication)
                        }
                }
            }
        }

        val createDocument = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument(BACKUP_MIME_TYPE),
        ) {
            val id = downloadCopy
            downloadCopy = null
            if (it != null && id != null) {
                model.download(context.applicationContext, it, id, downloadPrivate, downloadExtensions)
            }
        }

        if (chooseDownload) {
            AlertDialog(
                onDismissRequest = { chooseDownload = false },
                title = { Text(stringResource(AYMR.strings.backup_sync_download_file)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (state.overview?.privateSettings == true) {
                            LabeledCheckbox(
                                label = stringResource(AYMR.strings.cloud_private_settings),
                                checked = downloadPrivate,
                                onCheckedChange = { downloadPrivate = it },
                            )
                            Text(
                                text = stringResource(AYMR.strings.backup_sync_download_private_summary),
                                modifier = Modifier.padding(start = 32.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (state.overview?.extensions == true) {
                            LabeledCheckbox(
                                label = stringResource(MR.strings.label_extensions),
                                checked = downloadExtensions,
                                onCheckedChange = { downloadExtensions = it },
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        chooseDownload = false
                        try {
                            createDocument.launch(BackupCreator.getFilename())
                        } catch (_: ActivityNotFoundException) {
                            downloadCopy = null
                            context.toast(MR.strings.file_picker_error)
                        }
                    }) { Text(stringResource(AYMR.strings.backup_sync_download_file)) }
                },
                dismissButton = {
                    TextButton(onClick = {
                        chooseDownload = false
                        downloadCopy = null
                    }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
        revoke?.let { privateSettings ->
            AlertDialog(
                onDismissRequest = { revoke = null },
                title = { Text(stringResource(AYMR.strings.backup_sync_revoke)) },
                text = {
                    Text(
                        stringResource(
                            if (privateSettings) {
                                AYMR.strings.backup_sync_revoke_private_summary
                            } else {
                                AYMR.strings.backup_sync_revoke_summary
                            },
                        ),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        revoke = null
                        model.revoke(privateSettings)
                    }) { Text(stringResource(AYMR.strings.backup_sync_revoke)) }
                },
                dismissButton = {
                    TextButton(onClick = { revoke = null }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }

        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(AYMR.strings.backup_sync_from_cloud),
                    navigateUp = navigator::pop,
                    scrollBehavior = it,
                )
            },
        ) { padding ->
            LazyColumn(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val blocked = cloudBackupReadBlock(runtimeState, service != null)
                if (blocked != null) {
                    item {
                        SyncSection {
                            Text(stringResource(blocked))
                            TextButton(onClick = { navigator.navigateSync(ManageLibrarySyncScreen()) }) {
                                Text(stringResource(AYMR.strings.sync_redesign_backup_review_connection))
                            }
                        }
                    }
                } else {
                    if (restoreReview) {
                        item {
                            SyncSection(
                                titleRes = AYMR.strings.backup_sync_result_cloud_pending,
                                highlighted = true,
                            ) {
                                Text(stringResource(AYMR.strings.backup_sync_publication_review_instructions))
                                Button(
                                    onClick = { navigator.navigateSync(CloudBackupRestoreReviewScreen()) },
                                ) {
                                    Text(stringResource(AYMR.strings.backup_sync_result_review_cloud))
                                }
                            }
                        }
                    }
                    if (state.working && state.overview == null) {
                        item {
                            SyncSection {
                                Text(stringResource(MR.strings.loading))
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        }
                    }
                    if (state.failure) {
                        item {
                            SyncSection {
                                Text(stringResource(AYMR.strings.backup_sync_cloud_error))
                                TextButton(onClick = model::refresh) { Text(stringResource(MR.strings.action_retry)) }
                            }
                        }
                    }
                    if (state.downloaded) {
                        item {
                            InfoWidget(stringResource(AYMR.strings.backup_sync_download_saved))
                        }
                    }
                    val remote = state.overview.takeIf { model.observes(service) }
                    if (remote != null) {
                        item {
                            PreferenceGroupHeader(stringResource(AYMR.strings.backup_cloud_current_library))
                            TextPreferenceWidget(
                                title = stringResource(AYMR.strings.backup_cloud_review_current),
                                subtitle = stringResource(AYMR.strings.backup_cloud_current_summary),
                                onPreferenceClick = { navigator.navigateSync(RestoreBackupScreen(uri = null)) },
                            )
                        }
                        item {
                            PreferenceGroupHeader(stringResource(AYMR.strings.backup_cloud_saved_copies))
                            Text(
                                text = stringResource(AYMR.strings.backup_cloud_saved_summary),
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (remote.copies.isEmpty()) {
                            item {
                                InfoWidget(stringResource(AYMR.strings.backup_cloud_saved_empty))
                            }
                        }
                        items(remote.copies, key = { it.id }) { copy ->
                            val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
                                .format(copy.createdAt.atZone(ZoneId.systemDefault()))
                            OutlinedCard(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp),
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Text(
                                        text = date,
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Button(
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                navigator.navigateSync(
                                                    RestoreBackupScreen(uri = null, cloudCopyId = copy.id),
                                                )
                                            },
                                        ) {
                                            Text(
                                                text = stringResource(MR.strings.pref_restore_backup),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        OutlinedButton(
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                downloadPrivate = false
                                                downloadExtensions = false
                                                downloadCopy = copy.id
                                                chooseDownload = true
                                            },
                                        ) {
                                            Text(
                                                text = stringResource(AYMR.strings.backup_sync_download_file),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (remote.privateSettings || remote.extensions) {
                            item {
                                PreferenceGroupHeader(stringResource(AYMR.strings.backup_cloud_data_controls))
                            }
                        }
                        item {
                            Column {
                                if (remote.privateSettings) {
                                    TextPreferenceWidget(
                                        title = stringResource(AYMR.strings.backup_sync_revoke_private),
                                        onPreferenceClick = { revoke = true },
                                    )
                                }
                                if (remote.extensions) {
                                    TextPreferenceWidget(
                                        title = stringResource(AYMR.strings.backup_sync_revoke_apks),
                                        onPreferenceClick = { revoke = false },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LazyItemScope.CloudBackupScheduleSection(owner: cafe.adriel.voyager.core.screen.Screen) {
    val navigator = LocalNavigator.currentOrThrow
    val runtimeState = LibrarySyncPlatform.runtime()?.state?.collectAsStateWithLifecycle()?.value
    val service = availableCloudBackup()
    val context = LocalContext.current
    val preferences = Injekt.get<BackupPreferences>()
    val interval by preferences.cloudBackupInterval().collectAsState()
    val last by preferences.lastCloudBackupTimestamp().collectAsState()
    val work by remember(context) { LatteDailyBackupWorker.observe(context) }.collectAsState(initial = emptyList())
    val busy = work.any { !it.state.isFinished }
    val model = owner.rememberScreenModel { CloudBackupScreenModel(service = ::availableCloudBackup) }
    val state by model.state.collectAsState()
    LaunchedEffect(service) {
        model.connectionChanged()
    }
    val blocked = cloudBackupReadBlock(runtimeState, service != null)
    val overview = state.overview.takeIf { model.observes(service) }
    Column {
        when {
            blocked != null -> {
                TextPreferenceWidget(
                    title = stringResource(AYMR.strings.sync_redesign_backup_review_connection),
                    subtitle = stringResource(blocked),
                    onPreferenceClick = { navigator.navigateSync(ManageLibrarySyncScreen()) },
                )
            }
            state.working && state.overview == null -> LinearProgressIndicator(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            overview != null -> {
                SwitchPreferenceWidget(
                    title = stringResource(AYMR.strings.backup_schedule_enable),
                    checked = overview.daily,
                    onCheckedChanged = { if (!state.working) model.daily(it) },
                )
                run {
                    val entries = linkedMapOf(
                        6 to stringResource(MR.strings.update_6hour),
                        12 to stringResource(MR.strings.update_12hour),
                        24 to stringResource(MR.strings.update_24hour),
                        48 to stringResource(MR.strings.update_48hour),
                        168 to stringResource(MR.strings.update_weekly),
                    )
                    val selected = interval.takeIf(entries::containsKey) ?: 24
                    ListPreferenceWidget(
                        value = selected,
                        title = stringResource(MR.strings.pref_backup_interval),
                        subtitle = entries[selected],
                        icon = null,
                        entries = entries,
                        enabled = overview.daily && !state.working,
                        onValueChange = {
                            preferences.cloudBackupInterval().set(it)
                            LatteDailyBackupWorker.schedule(context, enabled = true)
                        },
                    )
                }
                if (state.failure) {
                    InfoWidget(stringResource(AYMR.strings.backup_sync_cloud_error))
                    TextButton(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        onClick = model::refresh,
                    ) { Text(stringResource(MR.strings.action_retry)) }
                }
                val creationBlock = cloudBackupCreationBlock(runtimeState, service != null)
                Button(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    enabled = !busy && !state.working && creationBlock == null,
                    onClick = { LatteDailyBackupWorker.startNow(context) },
                ) { Text(stringResource(AYMR.strings.backup_schedule_create_now)) }
                if (creationBlock != null) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        onClick = { navigator.navigateSync(ManageLibrarySyncScreen()) },
                    ) { Text(stringResource(AYMR.strings.sync_redesign_backup_review_connection)) }
                }
                BackupScheduleStatus(work, last)
                creationBlock?.let { InfoWidget(stringResource(it)) }
                InfoWidget(
                    stringResource(
                        if (overview.privateSettings) {
                            AYMR.strings.backup_cloud_private_settings_status_on
                        } else {
                            AYMR.strings.backup_cloud_private_settings_status_off
                        },
                    ),
                )
                InfoWidget(
                    stringResource(
                        if (overview.extensions) {
                            AYMR.strings.backup_cloud_extensions_status_on
                        } else {
                            AYMR.strings.backup_cloud_extensions_status_off
                        },
                    ),
                )
                InfoWidget(stringResource(AYMR.strings.backup_cloud_schedule_info))
                InfoWidget(stringResource(AYMR.strings.backup_schedule_clock_cloud))
            }
            else -> TextButton(
                modifier = Modifier.padding(horizontal = 16.dp),
                onClick = model::refresh,
            ) { Text(stringResource(MR.strings.action_retry)) }
        }
    }
}

internal fun cloudBackupReadBlock(state: LibrarySyncState?, serviceAvailable: Boolean): StringResource? = when {
    state?.switchingProfile == true || state?.differentProfileOwner == true || state?.profileReadFailed == true ->
        AYMR.strings.sync_redesign_backup_profile_wait
    !serviceAvailable || state?.authenticated != true -> AYMR.strings.sync_redesign_backup_cloud_access
    else -> null
}

private fun availableCloudBackup(): CloudBackupService? {
    val state = LibrarySyncPlatform.runtime()?.state?.value
    if (cloudBackupReadBlock(state, serviceAvailable = true) != null) return null
    return LibrarySyncPlatform.cloudBackup()
}

internal class CloudBackupOverviewCache(
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var owner: CloudBackupService? = null
    private var overview: CloudBackupOverview? = null
    private var updatedAt = 0L

    fun read(service: CloudBackupService?): CloudBackupOverview? =
        overview.takeIf { service != null && service === owner }

    fun fresh(service: CloudBackupService?): Boolean = read(service) != null && now() - updatedAt < 60_000

    fun save(service: CloudBackupService, value: CloudBackupOverview) {
        owner = service
        overview = value
        updatedAt = now()
    }

    fun clear() {
        owner = null
        overview = null
    }
}

private val cloudBackupOverviewCache = CloudBackupOverviewCache()

internal fun invalidateCloudBackupOverview() = cloudBackupOverviewCache.clear()

internal class CloudBackupScreenModel(
    private val cache: CloudBackupOverviewCache = cloudBackupOverviewCache,
    private val service: () -> CloudBackupService?,
) : StateScreenModel<CloudBackupScreenModel.State>(State(overview = cache.read(service()))) {
    private var observedService: CloudBackupService? = service()
    private var requestRevision = 0L
    private var work: Job? = null

    init {
        refreshIfStale()
    }

    fun refresh() = run(requiresObservation = false) {}

    private fun refreshIfStale() {
        val current = service()
        if (cache.fresh(current)) {
            if (!state.value.working) {
                mutableState.update { it.copy(overview = cache.read(current), failure = false) }
            }
        } else {
            refresh()
        }
    }

    fun connectionChanged() {
        val current = service()
        if (current !== observedService) {
            requestRevision++
            work?.cancel()
            cache.clear()
            observedService = current
            mutableState.value = State()
        }
        if (current != null) refreshIfStale()
    }

    fun observes(current: CloudBackupService?): Boolean = current != null && current === observedService

    fun daily(enabled: Boolean) = run { setDaily(enabled) }

    fun revoke(privateSettings: Boolean) = run {
        if (privateSettings) revokePrivateSettings() else revokeExtensions()
    }

    fun download(context: Context, uri: Uri, copyId: String, privateSettings: Boolean, extensions: Boolean) = run(
        downloaded = true,
    ) {
        download(context, copyId, uri, privateSettings, extensions)
    }

    private fun run(
        downloaded: Boolean = false,
        requiresObservation: Boolean = true,
        action: suspend CloudBackupService.() -> Unit,
    ) {
        if (state.value.working) return
        val selected = service()
        if (requiresObservation && (selected !== observedService || state.value.overview == null)) {
            connectionChanged()
            return
        }
        val revision = ++requestRevision
        mutableState.update { it.copy(working = true, failure = false, downloaded = false) }
        work = screenModelScope.launch {
            try {
                val remote = checkNotNull(selected)
                check(service() === remote && requestRevision == revision)
                remote.action()
                val overview = remote.list()
                check(service() === remote && requestRevision == revision)
                observedService = remote
                cache.save(remote, overview)
                mutableState.value = State(overview = overview, downloaded = downloaded)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (requestRevision == revision) {
                    cache.clear()
                    mutableState.update {
                        it.copy(
                            working = false,
                            failure = true,
                            overview = it.overview.takeIf { selected === service() },
                        )
                    }
                }
            }
        }
    }

    data class State(
        val working: Boolean = false,
        val failure: Boolean = false,
        val downloaded: Boolean = false,
        val overview: CloudBackupOverview? = null,
    )
}
