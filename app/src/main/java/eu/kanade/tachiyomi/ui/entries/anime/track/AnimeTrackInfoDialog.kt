package eu.kanade.tachiyomi.ui.entries.anime.track

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.domain.sync.TrackerIncomingAccountContextException
import eu.kanade.domain.sync.TrackerIncomingInbox
import eu.kanade.domain.sync.TrackerIncomingPolicy
import eu.kanade.domain.sync.incoming
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.domain.sync.showTrackerIncomingAccountContextBlocked
import eu.kanade.domain.track.anime.interactor.AddAnimeTracks
import eu.kanade.domain.track.anime.interactor.RefreshAnimeTracks
import eu.kanade.domain.track.anime.model.toDbTrack
import eu.kanade.domain.track.anime.model.toDomainTrack
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.track.TrackDateSelector
import eu.kanade.presentation.track.TrackItemSelector
import eu.kanade.presentation.track.TrackScoreSelector
import eu.kanade.presentation.track.TrackStatusSelector
import eu.kanade.presentation.track.TrackerIncomingReview
import eu.kanade.presentation.track.TrackerSheetStatusBanner
import eu.kanade.presentation.track.anime.AnimeTrackInfoDialogHome
import eu.kanade.presentation.track.anime.AnimeTrackerSearch
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.DeletableAnimeTracker
import eu.kanade.tachiyomi.data.track.EnhancedAnimeTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.AnimeTrackSearch
import eu.kanade.tachiyomi.util.lang.convertEpochMillisZone
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.track.anime.interactor.DeleteAnimeTrack
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.model.AnimeTrack
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.material.AlertDialogContent
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import tachiyomi.domain.track.anime.model.AnimeTrack as DbAnimeTrack

data class AnimeTrackInfoDialogHomeScreen(
    private val entryToken: String,
    private val animeId: Long,
    private val animeTitle: String,
    private val sourceId: Long,
) : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val screenModel = rememberScreenModel { Model(animeId, sourceId, entryToken) }

        val dateFormat = remember {
            UiPreferences.dateFormat(
                Injekt.get<UiPreferences>().dateFormat().get(),
            )
        }
        val state by screenModel.state.collectAsState()
        val pausedTrackerNames = remember(state.trackItems) {
            state.trackItems
                .filter { !TrackerIncomingPolicy.permits(it.tracker.id) }
                .map { it.tracker.name }
                .distinct()
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            TrackerSheetStatusBanner(
                syncBlocked = state.syncBlocked,
                incognitoBlocked = state.incognitoBlocked,
                pausedTrackerNames = pausedTrackerNames,
            )
            AnimeTrackInfoDialogHome(
                trackItems = state.trackItems,
                dateFormat = dateFormat,
                onStatusClick = {
                    navigator.push(
                        TrackStatusSelectorScreen(
                            track = it.track!!,
                            serviceId = it.tracker.id,
                        ),
                    )
                },
                onEpisodeClick = {
                    navigator.push(
                        TrackEpisodeSelectorScreen(
                            track = it.track!!,
                            serviceId = it.tracker.id,
                        ),
                    )
                },
                onScoreClick = {
                    navigator.push(
                        TrackScoreSelectorScreen(
                            track = it.track!!,
                            serviceId = it.tracker.id,
                        ),
                    )
                },
                onStartDateEdit = {
                    navigator.push(
                        TrackDateSelectorScreen(
                            track = it.track!!,
                            serviceId = it.tracker.id,
                            start = true,
                        ),
                    )
                },
                onEndDateEdit = {
                    navigator.push(
                        TrackDateSelectorScreen(
                            track = it.track!!,
                            serviceId = it.tracker.id,
                            start = false,
                        ),
                    )
                },
                onNewSearch = {
                    if (it.tracker is EnhancedAnimeTracker) {
                        screenModel.registerEnhancedTracking(it)
                    } else {
                        navigator.push(
                            TrackServiceSearchScreen(
                                entryToken = entryToken,
                                animeId = animeId,
                                initialQuery = it.track?.title ?: animeTitle,
                                currentUrl = it.track?.remoteUrl,
                                serviceId = it.tracker.id,
                            ),
                        )
                    }
                },
                onOpenInBrowser = { openTrackerInBrowser(context, it) },
                onRemoved = {
                    navigator.push(
                        TrackerAnimeRemoveScreen(
                            animeId = animeId,
                            track = it.track!!,
                            serviceId = it.tracker.id,
                        ),
                    )
                },
                onCopyLink = { context.copyTrackerLink(it) },
                onTogglePrivate = screenModel::togglePrivate,
            )
        }
        TrackerIncomingReview(
            stack = Stack.ANIME,
            parentId = animeId,
            onRetry = screenModel::retryRefreshTrackers,
        )
    }

    /**
     * Opens registered tracker url in browser
     */
    private fun openTrackerInBrowser(context: Context, trackItem: AnimeTrackItem) {
        val url = trackItem.track?.remoteUrl ?: return
        if (url.isNotBlank()) {
            context.openInBrowser(url)
        }
    }

    private fun Context.copyTrackerLink(trackItem: AnimeTrackItem) {
        val url = trackItem.track?.remoteUrl ?: return
        if (url.isNotBlank()) {
            copyToClipboard(url, url)
        }
    }

    private class Model(
        private val animeId: Long,
        private val sourceId: Long,
        private val entryToken: String,
        private val getTracks: GetAnimeTracks = Injekt.get(),
        private val incognito: GetAnimeIncognitoState = Injekt.get(),
        private val sourcePreferences: SourcePreferences = Injekt.get(),
    ) : StateScreenModel<Model.State>(
        State(
            syncBlocked = ContentSessions.provider != null,
            incognitoBlocked = incognito.await(null) ||
                sourcePreferences.incognitoAnimeExtensions().get().isNotEmpty(),
        ),
    ) {

        private val entry = eu.kanade.domain.sync.TrackerIncomingEntry.resolve(entryToken)
        private val itemObservations = java.util.Collections.synchronizedMap(
            java.util.IdentityHashMap<AnimeTrackItem, aniyomi.domain.sync.causal.TrackerIncomingObservation>(),
        )
        private val mutationGate = trackerDialogGate(screenModelScope)

        override fun onDispose() {
            eu.kanade.domain.sync.TrackerIncomingEntry.release(entryToken)
            synchronized(itemObservations) {
                itemObservations.values.forEach(TrackerIncomingInbox::discard)
                itemObservations.clear()
            }
            mutationGate.close()
            super.onDispose()
        }

        init {
            screenModelScope.launch {
                if (!state.value.incognitoBlocked) {
                    refreshTrackers()
                }
            }

            screenModelScope.launch {
                ContentSessions.providerChanges.collectLatest {
                    mutableState.update { it.copy(syncBlocked = ContentSessions.provider != null) }
                }
            }

            screenModelScope.launch {
                combine(
                    incognito.subscribe(null),
                    sourcePreferences.incognitoAnimeExtensions().changes(),
                ) { global, sources -> global || sources.isNotEmpty() }
                    .distinctUntilChanged()
                    .collectLatest { blocked ->
                        mutableState.update { it.copy(incognitoBlocked = blocked) }
                    }
            }

            screenModelScope.launch {
                getTracks.subscribe(animeId)
                    .catch { logcat(LogPriority.ERROR, it) }
                    .distinctUntilChanged()
                    .map { it.mapToTrackItem() }
                    .collectLatest { trackItems ->
                        mutableState.update {
                            it.copy(
                                trackItems = trackItems,
                            )
                        }
                    }
            }
        }

        fun registerEnhancedTracking(item: AnimeTrackItem) {
            if (!eu.kanade.domain.sync.TrackerIncomingPolicy.permits(item.tracker.id)) {
                eu.kanade.domain.sync.showTrackerIncomingAccountContextBlocked()
                return
            }
            val observed = itemObservations.remove(item) ?: return
            screenModelScope.launch {
                try {
                    TrackerIncomingInbox.claim(observed)
                    val anime = Injekt.get<GetAnime>().await(animeId) ?: return@launch
                    TrackerIncomingInbox.validate(observed)
                    Injekt.get<AddAnimeTracks>().matchObserved(
                        anime,
                        item.tracker as EnhancedAnimeTracker,
                        observed,
                    )
                } catch (e: Exception) {
                    val routeCurrent = observed.isCurrent
                    observed.close()
                    handleTrackerRegistrationError(e, routeCurrent)
                }
            }
        }

        fun retryRefreshTrackers() {
            screenModelScope.launch {
                refreshTrackers()
            }
        }

        private suspend fun refreshTrackers() {
            val refreshTracks = Injekt.get<RefreshAnimeTracks>()
            val context = Injekt.get<Application>()

            val observedEntry = entry ?: return
            refreshTracks.await(animeId, observedEntry)
                .filter { it.first != null }
                .forEach { (track, e) ->
                    logcat(LogPriority.ERROR, e) {
                        "Failed to refresh track data animeId=$animeId for service ${track!!.name}"
                    }
                    if (e is TrackerIncomingAccountContextException) return@forEach
                    withUIContext {
                        context.toast(
                            context.stringResource(
                                MR.strings.track_error,
                                track!!.name,
                                e.message ?: "",
                            ),
                        )
                    }
                }
        }

        fun togglePrivate(item: AnimeTrackItem) {
            if (!mutationGate.allow()) return
            val tracker = item.tracker as? AnimeTracker ?: return
            val dbTrack = item.track?.toDbTrack() ?: return
            val nextPrivate = !item.track.private
            screenModelScope.launchNonCancellable {
                if (!mutationGate.allowCommitted()) return@launchNonCancellable
                tracker.setRemotePrivate(dbTrack, nextPrivate)
            }
        }

        private suspend fun List<AnimeTrack>.mapToTrackItem(): List<AnimeTrackItem> {
            val loggedInTrackers = Injekt.get<TrackerManager>().loggedInTrackers().filter {
                it is AnimeTracker
            }
            val source = Injekt.get<AnimeSourceManager>().getOrStub(sourceId)
            return loggedInTrackers
                // Map to TrackItem
                .map { service -> AnimeTrackItem(find { it.trackerId == service.id }, service) }
                // Show only if the service supports this anime's source
                .filter { (it.tracker as? EnhancedAnimeTracker)?.accept(source) ?: true }
                .also { items ->
                    synchronized(itemObservations) {
                        itemObservations.values.forEach(TrackerIncomingInbox::discard)
                        itemObservations.clear()
                    }
                    val observedEntry = entry ?: return@also
                    for (item in items) {
                        runCatching {
                            val observed = TrackerIncomingInbox.observe(
                                Stack.ANIME,
                                animeId,
                                item.tracker,
                                observedEntry,
                                activateOwner = false,
                            )
                            if (observed.local.track != item.track?.incoming()) {
                                TrackerIncomingInbox.discard(observed)
                                error("Rendered tracker association changed")
                            }
                            itemObservations[item] = observed
                        }
                    }
                }
        }

        @Immutable
        data class State(
            val trackItems: List<AnimeTrackItem> = emptyList(),
            val syncBlocked: Boolean = false,
            val incognitoBlocked: Boolean = false,
        )
    }
}

private data class TrackStatusSelectorScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = Injekt.get<TrackerManager>().get(serviceId)!!,
            )
        }
        val state by screenModel.state.collectAsState()
        TrackStatusSelector(
            selection = state.selection,
            onSelectionChange = screenModel::setSelection,
            selections = remember { screenModel.getSelections() },
            onConfirm = {
                screenModel.setStatus()
                navigator.pop()
            },
            onDismissRequest = navigator::pop,
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
    ) : StateScreenModel<Model.State>(State(track.status)) {

        private val mutationGate = trackerDialogGate(screenModelScope)

        override fun onDispose() {
            mutationGate.close()
            super.onDispose()
        }

        fun getSelections(): Map<Long, StringResource?> {
            return tracker.animeService.getStatusListAnime().associateWith {
                (tracker as? AnimeTracker)?.getStatusForAnime(it)
            }
        }

        fun setSelection(selection: Long) {
            mutableState.update { it.copy(selection = selection) }
        }

        fun setStatus() {
            if (!mutationGate.allow()) return
            val selection = state.value.selection
            val dbTrack = track.toDbTrack()
            screenModelScope.launchNonCancellable {
                if (!mutationGate.allowCommitted()) return@launchNonCancellable
                tracker.animeService.setRemoteAnimeStatus(dbTrack, selection)
            }
        }

        @Immutable
        data class State(
            val selection: Long,
        )
    }
}

private data class TrackEpisodeSelectorScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = Injekt.get<TrackerManager>().get(serviceId)!!,
            )
        }
        val state by screenModel.state.collectAsState()

        TrackItemSelector(
            selection = state.selection,
            onSelectionChange = screenModel::setSelection,
            range = remember { screenModel.getRange() },
            onConfirm = {
                screenModel.setEpisode()
                navigator.pop()
            },
            onDismissRequest = navigator::pop,
            isManga = false,
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
    ) : StateScreenModel<Model.State>(State(track.lastEpisodeSeen.toInt())) {

        private val mutationGate = trackerDialogGate(screenModelScope)

        override fun onDispose() {
            mutationGate.close()
            super.onDispose()
        }

        fun getRange(): Iterable<Int> {
            val endRange = if (track.totalEpisodes > 0) {
                track.totalEpisodes
            } else {
                10000
            }
            return 0..endRange.toInt()
        }

        fun setSelection(selection: Int) {
            mutableState.update { it.copy(selection = selection) }
        }

        fun setEpisode() {
            if (!mutationGate.allow()) return
            val selection = state.value.selection
            val dbTrack = track.toDbTrack()
            screenModelScope.launchNonCancellable {
                if (!mutationGate.allowCommitted()) return@launchNonCancellable
                tracker.animeService.setRemoteLastEpisodeSeen(dbTrack, selection)
            }
        }

        @Immutable
        data class State(
            val selection: Int,
        )
    }
}

private data class TrackScoreSelectorScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = Injekt.get<TrackerManager>().get(serviceId)!!,
            )
        }
        val state by screenModel.state.collectAsState()

        TrackScoreSelector(
            selection = state.selection,
            onSelectionChange = screenModel::setSelection,
            selections = remember { screenModel.getSelections() },
            onConfirm = {
                screenModel.setScore()
                navigator.pop()
            },
            onDismissRequest = navigator::pop,
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
    ) : StateScreenModel<Model.State>(State(tracker.animeService.displayScore(track))) {

        private val mutationGate = trackerDialogGate(screenModelScope)

        override fun onDispose() {
            mutationGate.close()
            super.onDispose()
        }

        fun getSelections(): ImmutableList<String> {
            return tracker.animeService.getScoreList()
        }

        fun setSelection(selection: String) {
            mutableState.update { it.copy(selection = selection) }
        }

        fun setScore() {
            if (!mutationGate.allow()) return
            val selection = state.value.selection
            val dbTrack = track.toDbTrack()
            screenModelScope.launchNonCancellable {
                if (!mutationGate.allowCommitted()) return@launchNonCancellable
                tracker.animeService.setRemoteScore(dbTrack, selection)
            }
        }

        @Immutable
        data class State(
            val selection: String,
        )
    }
}

private data class TrackDateSelectorScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
    private val start: Boolean,
) : Screen() {

    @Transient
    private val selectableDates = object : SelectableDates {
        override fun isSelectableDate(utcTimeMillis: Long): Boolean {
            val dateToCheck = Instant.ofEpochMilli(utcTimeMillis)
                .atZone(ZoneOffset.systemDefault())
                .toLocalDate()

            if (dateToCheck > LocalDate.now()) {
                // Disallow future dates
                return false
            }

            return if (start && track.finishDate > 0) {
                // Disallow start date to be set later than finish date
                val dateFinished = Instant.ofEpochMilli(track.finishDate)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                dateToCheck <= dateFinished
            } else if (!start && track.startDate > 0) {
                // Disallow end date to be set earlier than start date
                val dateStarted = Instant.ofEpochMilli(track.startDate)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                dateToCheck >= dateStarted
            } else {
                // Nothing set before
                true
            }
        }

        override fun isSelectableYear(year: Int): Boolean {
            if (year > LocalDate.now().year) {
                // Disallow future dates
                return false
            }

            return if (start && track.finishDate > 0) {
                // Disallow start date to be set later than finish date
                val dateFinished = Instant.ofEpochMilli(track.finishDate)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .year
                year <= dateFinished
            } else if (!start && track.startDate > 0) {
                // Disallow end date to be set earlier than start date
                val dateStarted = Instant.ofEpochMilli(track.startDate)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .year
                year >= dateStarted
            } else {
                // Nothing set before
                true
            }
        }
    }

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = Injekt.get<TrackerManager>().get(serviceId)!!,
                start = start,
            )
        }

        val canRemove = if (start) {
            track.startDate > 0
        } else {
            track.finishDate > 0
        }
        TrackDateSelector(
            title = if (start) {
                stringResource(MR.strings.track_started_reading_date)
            } else {
                stringResource(MR.strings.track_finished_reading_date)
            },
            initialSelectedDateMillis = screenModel.initialSelection,
            selectableDates = selectableDates,
            onConfirm = {
                screenModel.setDate(it)
                navigator.pop()
            },
            onRemove = { screenModel.confirmRemoveDate(navigator) }.takeIf { canRemove },
            onDismissRequest = navigator::pop,
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
        private val start: Boolean,
    ) : ScreenModel {

        private val mutationGate = trackerDialogGate(screenModelScope)

        override fun onDispose() {
            mutationGate.close()
            super.onDispose()
        }

        // In UTC
        val initialSelection: Long
            get() {
                val millis =
                    (if (start) track.startDate else track.finishDate)
                        .takeIf { it != 0L }
                        ?: Instant.now().toEpochMilli()
                return millis.convertEpochMillisZone(ZoneOffset.systemDefault(), ZoneOffset.UTC)
            }

        // In UTC
        fun setDate(millis: Long) {
            if (!mutationGate.allow()) return
            // Convert to local time
            val localMillis =
                millis.convertEpochMillisZone(ZoneOffset.UTC, ZoneOffset.systemDefault())
            val dbTrack = track.toDbTrack()
            val isStart = start
            screenModelScope.launchNonCancellable {
                if (!mutationGate.allowCommitted()) return@launchNonCancellable
                if (isStart) {
                    tracker.animeService.setRemoteStartDate(dbTrack, localMillis)
                } else {
                    tracker.animeService.setRemoteFinishDate(dbTrack, localMillis)
                }
            }
        }

        fun confirmRemoveDate(navigator: Navigator) {
            navigator.push(TrackDateRemoverScreen(track, tracker.id, start))
        }
    }
}

private data class TrackDateRemoverScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
    private val start: Boolean,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = Injekt.get<TrackerManager>().get(serviceId)!!,
                start = start,
            )
        }
        AlertDialogContent(
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            icon = {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                )
            },
            title = {
                Text(
                    text = stringResource(MR.strings.track_remove_date_conf_title),
                    textAlign = TextAlign.Center,
                )
            },
            text = {
                val serviceName = screenModel.getName()
                Text(
                    text = if (start) {
                        stringResource(MR.strings.track_remove_start_date_conf_text, serviceName)
                    } else {
                        stringResource(MR.strings.track_remove_finish_date_conf_text, serviceName)
                    },
                )
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(
                        MaterialTheme.padding.small,
                        Alignment.End,
                    ),
                ) {
                    TextButton(onClick = navigator::pop) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                    FilledTonalButton(
                        onClick = {
                            screenModel.removeDate()
                            navigator.popUntil { it is AnimeTrackInfoDialogHomeScreen }
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Text(text = stringResource(MR.strings.action_remove))
                    }
                }
            },
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
        private val start: Boolean,
    ) : ScreenModel {

        private val mutationGate = trackerDialogGate(screenModelScope)

        override fun onDispose() {
            mutationGate.close()
            super.onDispose()
        }

        fun getName() = tracker.name

        fun removeDate() {
            if (!mutationGate.allow()) return
            val dbTrack = track.toDbTrack()
            val isStart = start
            screenModelScope.launchNonCancellable {
                if (!mutationGate.allowCommitted()) return@launchNonCancellable
                if (isStart) {
                    tracker.animeService.setRemoteStartDate(dbTrack, 0)
                } else {
                    tracker.animeService.setRemoteFinishDate(dbTrack, 0)
                }
            }
        }
    }
}

data class TrackServiceSearchScreen(
    private val entryToken: String,
    private val animeId: Long,
    private val initialQuery: String,
    private val currentUrl: String?,
    private val serviceId: Long,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel {
            Model(
                animeId = animeId,
                entryToken = entryToken,
                currentUrl = currentUrl,
                initialQuery = initialQuery,
                tracker = Injekt.get<TrackerManager>().get(serviceId)!!,
            )
        }

        val state by screenModel.state.collectAsState()
        val resultOwner = state.resultOwner

        val textFieldState = rememberTextFieldState(initialQuery)
        AnimeTrackerSearch(
            state = textFieldState,
            onDispatchQuery = {
                if (navigator.lastItem === this@TrackServiceSearchScreen) {
                    screenModel.trackingSearch(textFieldState.text.toString())
                }
            },
            queryResult = state.queryResult,
            selected = state.selected,
            onSelectedChange = {
                if (navigator.lastItem === this@TrackServiceSearchScreen) screenModel.updateSelection(it, resultOwner)
            },
            onConfirmSelection = f@{ private: Boolean ->
                if (navigator.lastItem !== this@TrackServiceSearchScreen) return@f
                val selected = state.selected ?: return@f
                if (!screenModel.acceptsSelection(selected, resultOwner)) return@f
                if (screenModel.registerTracking(selected, resultOwner, private) &&
                    navigator.lastItem === this@TrackServiceSearchScreen
                ) {
                    navigator.pop()
                }
            },
            onDismissRequest = {
                if (navigator.lastItem === this@TrackServiceSearchScreen) navigator.pop()
            },
            supportsPrivateTracking = screenModel.supportsPrivateTracking,
        )
    }

    private class Model(
        private val animeId: Long,
        private val entryToken: String,
        private val currentUrl: String? = null,
        initialQuery: String,
        private val tracker: Tracker,
    ) : StateScreenModel<Model.State>(State()) {

        private val entry = eu.kanade.domain.sync.TrackerIncomingEntry.resolve(entryToken)
        private var observation: aniyomi.domain.sync.causal.TrackerIncomingObservation? = null
        private var searchOwner = Any()
        private var disposed = false

        override fun onDispose() {
            disposed = true
            observation?.let(TrackerIncomingInbox::discard)
            observation = null
            super.onDispose()
        }

        val supportsPrivateTracking = tracker.supportsPrivateTracking

        init {
            // Run search on first launch
            if (initialQuery.isNotBlank()) {
                trackingSearch(initialQuery)
            }
        }

        fun trackingSearch(query: String) {
            observation?.let(TrackerIncomingInbox::discard)
            observation = null
            val owner = Any().also { searchOwner = it }
            screenModelScope.launch {
                mutableState.update { it.copy(queryResult = null, selected = null, resultOwner = null) }
                val result = withIOContext {
                    runCatching {
                        val observedEntry = entry ?: error("Tracker entry expired")
                        val observed = TrackerIncomingInbox.observe(Stack.ANIME, animeId, tracker, observedEntry)
                        if (disposed || searchOwner !== owner) {
                            observed.close()
                            error("Tracker search expired")
                        }
                        observation = observed
                        TrackerIncomingInbox.validate(observed)
                        tracker.animeService.searchAnime(query).also { TrackerIncomingInbox.validate(observed) }
                    }
                }
                if (disposed || searchOwner !== owner) return@launch
                val published: Result<List<AnimeTrackSearch>> =
                    if (result.isFailure || observation?.isCurrent != true) {
                        observation?.let(TrackerIncomingInbox::discard)
                        observation = null
                        Result.failure(eu.kanade.domain.sync.trackerIncomingSearchFailure(result.exceptionOrNull()))
                    } else {
                        result
                    }
                mutableState.update { oldState ->
                    if (disposed || searchOwner !== owner) {
                        oldState
                    } else {
                        oldState.copy(
                            queryResult = published,
                            selected = published.getOrNull()?.find { it.tracking_url == currentUrl },
                            resultOwner = owner,
                        )
                    }
                }
            }
        }

        fun acceptsSelection(item: AnimeTrackSearch, callbackOwner: Any?): Boolean {
            val current = state.value
            return !disposed &&
                current.selected === item &&
                eu.kanade.domain.sync.trackerIncomingSelectionCurrent(
                    current.queryResult,
                    item,
                    callbackOwner,
                    current.resultOwner,
                    searchOwner,
                )
        }

        fun registerTracking(item: AnimeTrackSearch, callbackOwner: Any?, private: Boolean): Boolean {
            val observed = observation?.takeIf { it.isCurrent } ?: return false
            if (!acceptsSelection(item, callbackOwner)) return false
            val command = item.toDomainTrack(idRequired = false)?.toDbTrack()?.apply {
                anime_id = observed.local.parent.editionId
                this.private = private
            } ?: return false
            observation = null
            screenModelScope.launchNonCancellable {
                try {
                    Injekt.get<AddAnimeTracks>().bindObserved(tracker.animeService, command, animeId, observed)
                } catch (e: Exception) {
                    val routeCurrent = observed.isCurrent
                    observed.close()
                    handleTrackerRegistrationError(e, routeCurrent)
                }
            }
            return true
        }

        fun updateSelection(selected: AnimeTrackSearch, callbackOwner: Any?) {
            mutableState.update { current ->
                if (!disposed &&
                    eu.kanade.domain.sync.trackerIncomingSelectionCurrent(
                        current.queryResult,
                        selected,
                        callbackOwner,
                        current.resultOwner,
                        searchOwner,
                    )
                ) {
                    current.copy(selected = selected)
                } else {
                    current
                }
            }
        }

        @Immutable
        data class State(
            val queryResult: Result<List<AnimeTrackSearch>>? = null,
            val selected: AnimeTrackSearch? = null,
            val resultOwner: Any? = null,
        )
    }
}

private data class TrackerAnimeRemoveScreen(
    private val animeId: Long,
    private val track: AnimeTrack,
    private val serviceId: Long,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel {
            Model(
                animeId = animeId,
                track = track,
                tracker = Injekt.get<TrackerManager>().get(serviceId)!!,
            )
        }
        val serviceName = screenModel.getName()
        var removeRemoteTrack by remember { mutableStateOf(false) }
        AlertDialogContent(
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            icon = {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                )
            },
            title = {
                Text(
                    text = stringResource(MR.strings.track_delete_title, serviceName),
                    textAlign = TextAlign.Center,
                )
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    Text(
                        text = stringResource(MR.strings.track_delete_text, serviceName),
                    )
                    if (screenModel.isDeletable()) {
                        LabeledCheckbox(
                            label = stringResource(MR.strings.track_delete_remote_text, serviceName),
                            checked = removeRemoteTrack,
                            onCheckedChange = { removeRemoteTrack = it },
                        )
                    }
                }
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(
                        MaterialTheme.padding.small,
                        Alignment.End,
                    ),
                ) {
                    TextButton(onClick = navigator::pop) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                    FilledTonalButton(
                        onClick = {
                            screenModel.unregisterTracking(serviceId, removeRemoteTrack)
                            navigator.pop()
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Text(text = stringResource(MR.strings.action_ok))
                    }
                }
            },
        )
    }

    private class Model(
        private val animeId: Long,
        private val track: AnimeTrack,
        private val tracker: Tracker,
        private val deleteTrack: DeleteAnimeTrack = Injekt.get(),
    ) : ScreenModel {

        private val mutationGate = trackerDialogGate(screenModelScope)

        override fun onDispose() {
            mutationGate.close()
            super.onDispose()
        }

        fun getName() = tracker.name

        fun isDeletable() = tracker is DeletableAnimeTracker

        fun unregisterTracking(serviceId: Long, removeRemote: Boolean) {
            if (!mutationGate.allow()) return
            val targetAnimeId = animeId
            val targetTrack = track
            screenModelScope.launchNonCancellable {
                if (!mutationGate.allowCommitted()) return@launchNonCancellable
                deleteTrack.await(targetAnimeId, serviceId)
                if (removeRemote && tracker is DeletableAnimeTracker) {
                    try {
                        tracker.delete(targetTrack)
                    } catch (e: Exception) {
                        logcat(LogPriority.ERROR, e) { "Failed to delete anime entry from service" }
                    }
                }
            }
        }
    }
}

internal suspend fun handleTrackerRegistrationError(error: Exception, routeCurrent: Boolean) {
    when {
        error is CancellationException -> throw error
        error is TrackerIncomingAccountContextException -> showTrackerIncomingAccountContextBlocked()
        error is ContentConflictException -> withUIContext {
            Injekt.get<Application>().toast(AYMR.strings.content_session_conflict_requires_resolution)
        }
        !routeCurrent -> showStaleViewBlocked()
        error is IOException || error is SerializationException -> withUIContext {
            Injekt.get<Application>().toast(AYMR.strings.sync_action_blocked_network)
        }
        error is IllegalStateException || error is IllegalArgumentException -> showStaleViewBlocked()
        else -> withUIContext {
            Injekt.get<Application>().toast(MR.strings.internal_error)
        }
    }
}

private fun trackerDialogGate(scope: CoroutineScope): SecondaryRouteGate {
    val incognito: GetAnimeIncognitoState = Injekt.get()
    val sourcePreferences: SourcePreferences = Injekt.get()
    return SecondaryRouteGate(
        privateNow = { incognito.await(null) || sourcePreferences.incognitoAnimeExtensions().get().isNotEmpty() },
    ).watch(
        scope,
        combine(
            incognito.subscribe(null),
            sourcePreferences.incognitoAnimeExtensions().changes(),
        ) { global, sources -> global || sources.isNotEmpty() },
    )
}
