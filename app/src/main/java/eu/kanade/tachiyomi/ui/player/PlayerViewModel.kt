/*
 * Copyright 2024 Abdallah Mehiz
 * https://github.com/abdallahmehiz/mpvKt
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/**
 * Code is a mix between PlayerViewModel from mpvKt and the former
 * PlayerViewModel from Aniyomi.
 */

package eu.kanade.tachiyomi.ui.player

import android.app.Application
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.entries.anime.interactor.SetAnimeViewerFlags
import eu.kanade.domain.items.currentCompletedEpisode
import eu.kanade.domain.items.episode.model.toDbEpisode
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.sync.ContentContinuation
import eu.kanade.domain.sync.LocalContentWriteQueue
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.domain.sync.PrivateProgressSession
import eu.kanade.domain.sync.projectEpisode
import eu.kanade.domain.track.anime.interactor.TrackEpisode
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.more.settings.screen.player.custombutton.CustomButtonFetchState
import eu.kanade.presentation.more.settings.screen.player.custombutton.getButtons
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SerializableHoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.ThumbnailInfo
import eu.kanade.tachiyomi.animesource.model.TileInfo
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.database.models.anime.Episode
import eu.kanade.tachiyomi.data.database.models.anime.isRecognizedNumber
import eu.kanade.tachiyomi.data.database.models.anime.toDomainEpisode
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.anilist.Anilist
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeList
import eu.kanade.tachiyomi.ui.base.delegate.SessionOverlayPreferenceStore
import eu.kanade.tachiyomi.ui.player.controls.PlayerSessionPreferences
import eu.kanade.tachiyomi.ui.player.controls.components.IndexedSegment
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.HosterState
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.getChangedAt
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import eu.kanade.tachiyomi.ui.player.loader.HosterLoader
import eu.kanade.tachiyomi.ui.player.settings.AdvancedPlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.settings.DecoderPreferences
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import eu.kanade.tachiyomi.ui.player.utils.AniSkipApi
import eu.kanade.tachiyomi.ui.player.utils.ChapterUtils.Companion.getStringRes
import eu.kanade.tachiyomi.ui.player.utils.TrackSelect
import eu.kanade.tachiyomi.ui.reader.SaveImageNotifier
import eu.kanade.tachiyomi.util.editBackground
import eu.kanade.tachiyomi.util.editCover
import eu.kanade.tachiyomi.util.editThumbnail
import eu.kanade.tachiyomi.util.episode.filterDownloadedEpisodes
import eu.kanade.tachiyomi.util.lang.byteSize
import eu.kanade.tachiyomi.util.lang.takeBytes
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import eu.kanade.tachiyomi.util.system.toast
import `is`.xyz.mpv.MPVLib
import `is`.xyz.mpv.Utils
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.custombuttons.interactor.GetCustomButtons
import tachiyomi.domain.custombuttons.model.CustomButton
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.history.anime.interactor.GetNextEpisodes
import tachiyomi.domain.history.anime.interactor.UpsertAnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryUpdate
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.items.episode.service.getEpisodeSort
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.source.local.entries.anime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.InputStream
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

/** How long the player may wait on data before the loading overlay starts warning about it. */
private const val STALL_UI_GRACE_SECONDS = 5

class PlayerViewModelProviderFactory(
    private val activity: PlayerActivity,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
        return PlayerViewModel(activity, extras.createSavedStateHandle()) as T
    }
}

class PlayerViewModel @JvmOverloads constructor(
    @Volatile private var activity: PlayerActivity,
    private val savedState: SavedStateHandle,
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val downloadManager: AnimeDownloadManager = Injekt.get(),
    private val imageSaver: ImageSaver = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val trackPreferences: TrackPreferences = Injekt.get(),
    private val trackEpisode: TrackEpisode = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val getNextEpisodes: GetNextEpisodes = Injekt.get(),
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId = Injekt.get(),
    private val getAnimeCategories: GetAnimeCategories = Injekt.get(),
    private val getTracks: GetAnimeTracks = Injekt.get(),
    private val upsertHistory: UpsertAnimeHistory = Injekt.get(),
    private val updateEpisode: UpdateEpisode = Injekt.get(),
    private val setAnimeViewerFlags: SetAnimeViewerFlags = Injekt.get(),
    internal val playerPreferences: PlayerPreferences = Injekt.get(),
    internal val gesturePreferences: GesturePreferences = Injekt.get(),
    private val basePreferences: BasePreferences = Injekt.get(),
    private val getCustomButtons: GetCustomButtons = Injekt.get(),
    private val trackSelect: TrackSelect = Injekt.get(),
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    uiPreferences: UiPreferences = Injekt.get(),
    private val mpvPropertyString: (String) -> String? = { MPVLib.getPropertyString(it) },
    private val mpvPropertyInt: (String) -> Int = { MPVLib.getPropertyInt(it) },
    private val mpvSetPropertyDouble: (String, Double) -> Unit = { prop, value ->
        MPVLib.setPropertyDouble(prop, value)
    },
) : ViewModel() {

    private data class RecreationResume(val episodeId: Long, val positionMs: Long)
    private var recreationResume: RecreationResume? = null
    private var continuationResume: RecreationResume? = null

    internal fun continuationEpisodeId(initialId: Long, observation: String?): Long? = ContentContinuation.activeItem(
        initialId,
        observation,
        savedState[ContentContinuation.PLAYER_APPLIED],
        savedState["episode_id"],
    ) { savedState.get<String>("content_session_$it") != null }

    fun attachActivity(current: PlayerActivity) {
        if (activity === current) return
        val episode = currentEpisode.value
        val position = if (currentVideo.value != null && !isLoadingEpisode.value) {
            (pos.value * 1000).toLong().coerceAtLeast(0)
        } else {
            episode?.last_second_seen
        }
        recreationResume = episode?.id?.let { id -> position?.let { RecreationResume(id, it) } }
        preparePlaybackRequest(episode?.id)
        cancelStallWatchdog()
        activity = current
    }

    private val _currentPlaylist = MutableStateFlow<List<Episode>>(emptyList())
    val currentPlaylist = _currentPlaylist.asStateFlow()

    private val _hasPreviousEpisode = MutableStateFlow(false)
    val hasPreviousEpisode = _hasPreviousEpisode.asStateFlow()

    private val _hasNextEpisode = MutableStateFlow(false)
    val hasNextEpisode = _hasNextEpisode.asStateFlow()

    private val _currentEpisode = MutableStateFlow<Episode?>(null)
    val currentEpisode = _currentEpisode.asStateFlow()

    private val _currentAnime = MutableStateFlow<Anime?>(null)
    val currentAnime = _currentAnime.asStateFlow()

    private val _currentSource = MutableStateFlow<AnimeSource?>(null)
    val currentSource = _currentSource.asStateFlow()

    private val _isEpisodeOnline = MutableStateFlow(false)
    val isEpisodeOnline = _isEpisodeOnline.asStateFlow()

    private val _isLoadingEpisode = MutableStateFlow(false)
    val isLoadingEpisode = _isLoadingEpisode.asStateFlow()

    private val _currentDecoder = MutableStateFlow(getDecoderFromValue(mpvPropertyString("hwdec")))
    val currentDecoder = _currentDecoder.asStateFlow()

    val mediaTitle = MutableStateFlow("")
    val animeTitle = MutableStateFlow("")

    val isLoading = MutableStateFlow(true)
    val playbackSpeed = MutableStateFlow(playerPreferences.playerSpeed().get())

    private val _autoPlayEnabled = MutableStateFlow(playerPreferences.autoplayEnabled().get())
    val autoPlayEnabled = _autoPlayEnabled.asStateFlow()

    private val _videoAspect = MutableStateFlow(playerPreferences.aspectState().get())
    val videoAspect = _videoAspect.asStateFlow()

    private val _subtitleTracks = MutableStateFlow<List<VideoTrack>>(emptyList())
    val subtitleTracks = _subtitleTracks.asStateFlow()
    private val _selectedSubtitles = MutableStateFlow(Pair(-1, -1))
    val selectedSubtitles = _selectedSubtitles.asStateFlow()

    private val _audioTracks = MutableStateFlow<List<VideoTrack>>(emptyList())
    val audioTracks = _audioTracks.asStateFlow()
    private val _selectedAudio = MutableStateFlow(-1)
    val selectedAudio = _selectedAudio.asStateFlow()

    val isLoadingTracks = MutableStateFlow(true)

    private val _hosterList = MutableStateFlow<List<Hoster>>(emptyList())
    val hosterList = _hosterList.asStateFlow()
    private val _isLoadingHosters = MutableStateFlow(true)
    val isLoadingHosters = _isLoadingHosters.asStateFlow()
    private val _hosterState = MutableStateFlow<List<HosterState>>(emptyList())
    val hosterState = _hosterState.asStateFlow()
    private val _hosterExpandedList = MutableStateFlow<List<Boolean>>(emptyList())
    val hosterExpandedList = _hosterExpandedList.asStateFlow()
    private val _selectedHosterVideoIndex = MutableStateFlow(Pair(-1, -1))
    val selectedHosterVideoIndex = _selectedHosterVideoIndex.asStateFlow()
    private val _currentVideo = MutableStateFlow<Video?>(null)
    val currentVideo = _currentVideo.asStateFlow()

    private val _chapters = MutableStateFlow<List<IndexedSegment>>(emptyList())
    val chapters = _chapters.asStateFlow()
    private val _currentChapter = MutableStateFlow<IndexedSegment?>(null)
    val currentChapter = _currentChapter.asStateFlow()
    private val _skipIntroText = MutableStateFlow<String?>(null)
    val skipIntroText = _skipIntroText.asStateFlow()

    private val _pos = MutableStateFlow(0f)
    val pos = _pos.asStateFlow()

    private val _seekPosition = MutableStateFlow(0f)
    val seekPosition = _seekPosition.asStateFlow()

    private val _isSeeking = MutableStateFlow(false)
    val isSeeking = _isSeeking.asStateFlow()

    private val _thumbnailImage = MutableStateFlow<ImageBitmap?>(null)
    val thumbnailImage = _thumbnailImage.asStateFlow()

    private val thumbnailInfo = MutableStateFlow<ThumbnailInfo?>(null)
    private val thumbnailTileCache =
        object : LinkedHashMap<Int, Bitmap>(4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Bitmap>?) = size > 3
        }
    private var thumbnailFetchJob: Job? = null

    val duration = MutableStateFlow(0f)

    private val _readAhead = MutableStateFlow(0f)
    val readAhead = _readAhead.asStateFlow()

    private val _paused = MutableStateFlow(false)
    val paused = _paused.asStateFlow()

    private val playbackPauseState = PlaybackPauseState()

    private val _controlsShown = MutableStateFlow(!playerPreferences.hideControls().get())
    val controlsShown = _controlsShown.asStateFlow()
    private val _seekBarShown = MutableStateFlow(!playerPreferences.hideControls().get())
    val seekBarShown = _seekBarShown.asStateFlow()
    private val _areControlsLocked = MutableStateFlow(false)
    val areControlsLocked = _areControlsLocked.asStateFlow()

    val playerUpdate = MutableStateFlow<PlayerUpdates>(PlayerUpdates.None)
    val isBrightnessSliderShown = MutableStateFlow(false)
    val isVolumeSliderShown = MutableStateFlow(false)
    val currentBrightness = MutableStateFlow(
        runCatching {
            Settings.System.getFloat(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                .normalize(0f, 255f, 0f, 1f)
        }.getOrElse { 0f },
    )
    val currentVolume = MutableStateFlow(activity.audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
    val currentMPVVolume = MutableStateFlow(mpvPropertyInt("volume"))
    var volumeBoostCap: Int = mpvPropertyInt("volume-max")

    // Pair(startingPosition, seekAmount)
    val gestureSeekAmount = MutableStateFlow<Pair<Int, Int>?>(null)

    val sheetShown = MutableStateFlow(Sheets.None)
    val panelShown = MutableStateFlow(Panels.None)
    val dialogShown = MutableStateFlow<Dialogs>(Dialogs.None)

    private val _dismissSheet = MutableStateFlow(false)
    val dismissSheet = _dismissSheet.asStateFlow()

    private val _seekText = MutableStateFlow<String?>(null)
    val seekText = _seekText.asStateFlow()
    private val _doubleTapSeekAmount = MutableStateFlow(0)
    val doubleTapSeekAmount = _doubleTapSeekAmount.asStateFlow()
    private val _isSeekingForwards = MutableStateFlow(false)
    val isSeekingForwards = _isSeekingForwards.asStateFlow()

    private var timerJob: Job? = null
    private val _remainingTime = MutableStateFlow(0)
    val remainingTime = _remainingTime.asStateFlow()

    val cachePath: String = activity.cacheDir.path

    private val _customButtons = MutableStateFlow<CustomButtonFetchState>(CustomButtonFetchState.Loading)
    val customButtons = _customButtons.asStateFlow()

    private val _primaryButtonTitle = MutableStateFlow("")
    val primaryButtonTitle = _primaryButtonTitle.asStateFlow()

    private val _primaryButton = MutableStateFlow<CustomButton?>(null)
    val primaryButton = _primaryButton.asStateFlow()

    init {
        viewModelScope.launchIO {
            try {
                val buttons = getCustomButtons.getAll()
                buttons.firstOrNull { it.isFavorite }?.let {
                    _primaryButton.update { _ -> it }
                    // If the button text is not empty, it has been set buy a lua script in which
                    // case we don't want to override it
                    if (_primaryButtonTitle.value.isEmpty()) {
                        setPrimaryCustomButtonTitle(it)
                    }
                }
                activity.setupCustomButtons(buttons)
                _customButtons.update { _ -> CustomButtonFetchState.Success(buttons.toImmutableList()) }
            } catch (e: Exception) {
                if (permitsContentLogging) logcat(LogPriority.ERROR, e)
                _customButtons.update { _ -> CustomButtonFetchState.Error(e.message ?: "Unable to fetch buttons") }
            }
        }
    }

    /**
     * Starts a sleep timer/cancels the current timer if [seconds] is less than 1.
     */
    fun startTimer(seconds: Int) {
        timerJob?.cancel()
        _remainingTime.value = seconds
        if (seconds < 1) return
        timerJob = viewModelScope.launch {
            for (time in seconds downTo 0) {
                _remainingTime.value = time
                delay(1000)
            }
            pause()
            withUIContext { Injekt.get<Application>().toast(AYMR.strings.toast_sleep_timer_ended) }
        }
    }

    fun isEpisodeOnline(): Boolean? {
        val anime = currentAnime.value ?: return null
        val episode = currentEpisode.value ?: return null
        val source = currentSource.value ?: return null
        return source is AnimeHttpSource &&
            !EpisodeLoader.isDownload(
                episode.toDomainEpisode()!!,
                anime,
            )
    }

    fun updateIsLoadingEpisode(value: Boolean) {
        _isLoadingEpisode.update { _ -> value }
    }

    private fun updateEpisodeList(episodeList: List<Episode>) {
        _currentPlaylist.update { _ -> filterEpisodeList(episodeList) }
    }

    fun getDecoder() {
        _currentDecoder.update { getDecoderFromValue(activity.player.hwdecActive) }
    }

    fun updateDecoder(decoder: Decoder) {
        MPVLib.setPropertyString("hwdec", decoder.value)
    }

    val getTrackLanguage: (Int) -> String = {
        if (it != -1) {
            MPVLib.getPropertyString("track-list/$it/lang") ?: ""
        } else {
            activity.stringResource(MR.strings.off)
        }
    }
    val getTrackTitle: (Int) -> String = {
        if (it != -1) {
            MPVLib.getPropertyString("track-list/$it/title") ?: ""
        } else {
            activity.stringResource(MR.strings.off)
        }
    }
    val getTrackMPVId: (Int) -> Int = {
        if (it != -1) {
            MPVLib.getPropertyInt("track-list/$it/id")
        } else {
            -1
        }
    }
    val getTrackType: (Int) -> String? = {
        MPVLib.getPropertyString("track-list/$it/type")
    }

    private var trackLoadingJob: Job? = null
    fun loadTracks() {
        trackLoadingJob?.cancel()
        trackLoadingJob = viewModelScope.launch {
            val possibleTrackTypes = listOf("audio", "sub")
            val subTracks = mutableListOf<VideoTrack>()
            val audioTracks = mutableListOf(
                VideoTrack(-1, activity.stringResource(MR.strings.off), null),
            )
            try {
                val tracksCount = MPVLib.getPropertyInt("track-list/count") ?: 0
                for (i in 0..<tracksCount) {
                    val type = getTrackType(i)
                    if (!possibleTrackTypes.contains(type) || type == null) continue
                    when (type) {
                        "sub" -> subTracks.add(VideoTrack(getTrackMPVId(i), getTrackTitle(i), getTrackLanguage(i)))
                        "audio" -> audioTracks.add(VideoTrack(getTrackMPVId(i), getTrackTitle(i), getTrackLanguage(i)))
                        else -> error("Unrecognized track type")
                    }
                }
            } catch (e: NullPointerException) {
                logcat(LogPriority.ERROR) { "Couldn't load tracks, probably cause mpv was destroyed" }
                return@launch
            }
            _subtitleTracks.update { subTracks }
            _audioTracks.update { audioTracks }

            if (!isLoadingTracks.value) {
                onFinishLoadingTracks()
            }
        }
    }

    /**
     * When all subtitle/audio tracks are loaded, select the preferred one based on preferences,
     * or select the first one in the list if trackSelect fails.
     */
    fun onFinishLoadingTracks() {
        val preferredSubtitle = trackSelect.getPreferredTrackIndex(subtitleTracks.value)
        (preferredSubtitle ?: subtitleTracks.value.firstOrNull())?.let {
            activity.player.sid = it.id
            activity.player.secondarySid = -1
        }

        val preferredAudio = trackSelect.getPreferredTrackIndex(audioTracks.value, subtitle = false)
        (preferredAudio ?: audioTracks.value.getOrNull(1))?.let {
            activity.player.aid = it.id
        }

        isLoadingTracks.update { _ -> true }
        updateIsLoadingEpisode(false)
        setPausedState()
    }

    @Immutable
    data class VideoTrack(
        val id: Int,
        val name: String,
        val language: String?,
    )

    fun loadChapters() {
        val chapters = mutableListOf<IndexedSegment>()
        val count = MPVLib.getPropertyInt("chapter-list/count")!!
        for (i in 0 until count) {
            val title = MPVLib.getPropertyString("chapter-list/$i/title")
            val time = MPVLib.getPropertyInt("chapter-list/$i/time")!!
            chapters.add(
                IndexedSegment(
                    name = title,
                    start = time.toFloat(),
                    index = 0,
                ),
            )
        }
        updateChapters(chapters.sortedBy { it.start })
    }

    fun updateChapters(chapters: List<IndexedSegment>) {
        _chapters.update { _ -> chapters }
    }

    fun selectChapter(index: Int) {
        val time = chapters.value[index].start
        seekTo(time.toInt())
    }

    fun updateChapter(index: Long) {
        if (chapters.value.isEmpty() || index == -1L) return
        _currentChapter.update { chapters.value.getOrNull(index.toInt()) ?: return }
    }

    fun addAudio(uri: Uri) {
        val url = uri.toString()
        val isContentUri = url.startsWith("content://")
        val path = (if (isContentUri) uri.openContentFd(activity) else url)
            ?: return
        val name = if (isContentUri) uri.getFileName(activity) else null
        if (name == null) {
            MPVLib.command(arrayOf("audio-add", path, "cached"))
        } else {
            MPVLib.command(arrayOf("audio-add", path, "cached", name))
        }
    }

    fun selectAudio(id: Int) {
        activity.player.aid = id
    }

    fun updateAudio(id: Int) {
        _selectedAudio.update { id }
    }

    fun addSubtitle(uri: Uri) {
        val url = uri.toString()
        val isContentUri = url.startsWith("content://")
        val path = (if (isContentUri) uri.openContentFd(activity) else url)
            ?: return
        val name = if (isContentUri) uri.getFileName(activity) else null
        if (name == null) {
            MPVLib.command(arrayOf("sub-add", path, "cached"))
        } else {
            MPVLib.command(arrayOf("sub-add", path, "cached", name))
        }
    }

    fun selectSub(id: Int) {
        val selectedSubs = selectedSubtitles.value
        _selectedSubtitles.update {
            when (id) {
                selectedSubs.first -> Pair(selectedSubs.second, -1)
                selectedSubs.second -> Pair(selectedSubs.first, -1)
                else -> {
                    if (selectedSubs.first != -1) {
                        Pair(selectedSubs.first, id)
                    } else {
                        Pair(id, -1)
                    }
                }
            }
        }
        activity.player.secondarySid = _selectedSubtitles.value.second
        activity.player.sid = _selectedSubtitles.value.first
    }

    fun updateSubtitle(sid: Int, secondarySid: Int) {
        _selectedSubtitles.update { Pair(sid, secondarySid) }
    }

    fun updatePlayBackPos(pos: Float) {
        if (pendingSeek?.started != true) onSecondReached(pos.toInt(), duration.value.toInt())
        _pos.update { pos }
    }

    private var lastThumbnailFetch = 0L

    fun updateSeekPos(pos: Float) {
        _seekPosition.update { _ -> pos }

        val thumbInfo = thumbnailInfo.value ?: return
        val info = thumbInfo.tileInfo.lastOrNull { it.timeMs <= pos * 1000L }
        if (info != null) {
            val tileBitmap = thumbnailTileCache[info.imageIndex]
            if (tileBitmap != null) {
                createThumbnail(tileBitmap, info)
            } else {
                val now = System.currentTimeMillis()
                if (now - lastThumbnailFetch < 2.seconds.inWholeMilliseconds) return
                lastThumbnailFetch = now

                thumbnailFetchJob?.cancel()
                thumbnailFetchJob = viewModelScope.launchIO {
                    val source = currentSource.value as? AnimeHttpSource ?: return@launchIO

                    try {
                        val tileUrl = thumbInfo.imageTileUrls[info.imageIndex]
                        val bitmap = source.getImageTile(tileUrl)
                        if (bitmap != null) {
                            withUIContext {
                                thumbnailTileCache[info.imageIndex] = bitmap
                                createThumbnail(bitmap, info)
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        if (permitsContentLogging) logcat(LogPriority.ERROR, e) { "Failed to fetch thumbnails tiles" }
                    }
                }
            }
        }
    }

    private fun createThumbnail(tileBitmap: Bitmap, tileInfo: TileInfo) {
        val thumbnail = Bitmap.createBitmap(tileBitmap, tileInfo.x, tileInfo.y, tileInfo.width, tileInfo.height)
        _thumbnailImage.update { _ -> thumbnail.asImageBitmap() }
    }

    private var seekPreviewAttempt: Long? = null

    fun updateIsSeeking(value: Boolean) {
        if (value && !isSeeking.value) seekPreviewAttempt = activeAttempt
        _isSeeking.update { _ -> value }
        if (!value) {
            seekPreviewAttempt = null
            _thumbnailImage.update { _ -> null }
        }
    }

    fun finishSeek(precise: Boolean) {
        val target = seekPosition.value.toInt()
        val sameAttempt = seekPreviewAttempt == activeAttempt
        updateIsSeeking(false)
        if (sameAttempt && fileLoaded && !isLoadingEpisode.value) seekTo(target, precise)
    }

    fun updateReadAhead(value: Long) {
        _readAhead.update { value.toFloat() }
    }

    private fun setPausedState() {
        playbackPauseState.takeAfterLoad()?.let(::applyPausedState)
    }

    fun onPlaybackPauseChanged(paused: Boolean, eofReached: Boolean) {
        playbackPauseState.observe(paused, eofReached)
        _paused.update { paused }
        if (paused) flushWatchingProgress()
    }

    fun pauseUnpause() {
        if (paused.value) {
            unpause()
        } else {
            pause()
        }
    }

    fun pause() {
        playbackPauseState.request(true)
        applyPausedState(true)
        flushWatchingProgress()
    }

    fun unpause() {
        playbackPauseState.request(false)
        applyPausedState(false)
    }

    private fun applyPausedState(paused: Boolean) {
        activity.player.paused = paused
        _paused.update { paused }
        if (paused) {
            runCatching {
                activity.updatePipParams()
            }
        }
    }

    fun showControls() {
        if (sheetShown.value != Sheets.None ||
            panelShown.value != Panels.None ||
            dialogShown.value != Dialogs.None
        ) {
            return
        }
        if (playerPreferences.showSystemStatusBar().get()) {
            activity.windowInsetsController.show(WindowInsetsCompat.Type.statusBars())
        }
        _controlsShown.update { true }
    }

    fun hideControls() {
        activity.windowInsetsController.hide(WindowInsetsCompat.Type.statusBars())
        _controlsShown.update { false }
    }

    fun hideSeekBar() {
        _seekBarShown.update { false }
    }

    fun showSeekBar() {
        if (sheetShown.value != Sheets.None) return
        _seekBarShown.update { true }
    }

    fun lockControls() {
        _areControlsLocked.update { true }
    }

    fun unlockControls() {
        _areControlsLocked.update { false }
    }

    fun dismissSheet() {
        _dismissSheet.update { _ -> true }
    }

    private fun resetDismissSheet() {
        _dismissSheet.update { _ -> false }
    }

    fun showSheet(sheet: Sheets) {
        sheetShown.update { sheet }
        if (sheet == Sheets.None) {
            resetDismissSheet()
            showControls()
        } else {
            hideControls()
            panelShown.update { Panels.None }
            dialogShown.update { Dialogs.None }
        }
    }

    fun showPanel(panel: Panels) {
        panelShown.update { panel }
        if (panel == Panels.None) {
            showControls()
        } else {
            hideControls()
            sheetShown.update { Sheets.None }
            dialogShown.update { Dialogs.None }
        }
    }

    fun showDialog(dialog: Dialogs) {
        dialogShown.update { dialog }
        if (dialog == Dialogs.None) {
            showControls()
        } else {
            hideControls()
            sheetShown.update { Sheets.None }
            panelShown.update { Panels.None }
        }
    }

    fun seekBy(offset: Int, precise: Boolean = false) {
        if (offset != 0) markPendingSeek()
        MPVLib.command(arrayOf("seek", offset.toString(), if (precise) "relative+exact" else "relative"))
    }

    fun seekTo(position: Int, precise: Boolean = true) {
        val durationSeconds = duration.value.toInt()
        if (durationSeconds <= 0 || position !in 0..durationSeconds) return
        if (position != pos.value.toInt()) markPendingSeek()
        MPVLib.command(arrayOf("seek", position.toString(), if (precise) "absolute" else "absolute+keyframes"))
    }

    private fun markPendingSeek() {
        if (pendingSeek?.started != true) pendingSeek = PendingSeek(episodeId, pos.value.toInt())
    }

    fun changeBrightnessTo(
        brightness: Float,
    ) {
        currentBrightness.update { _ -> brightness.coerceIn(-0.75f, 1f) }
        activity.window.attributes = activity.window.attributes.apply {
            screenBrightness = brightness.coerceIn(0f, 1f)
        }
    }

    fun displayBrightnessSlider() {
        isBrightnessSliderShown.update { true }
    }

    val maxVolume = activity.audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    fun changeVolumeBy(change: Int) {
        val mpvVolume = MPVLib.getPropertyInt("volume")
        if (volumeBoostCap > 0 && currentVolume.value == maxVolume) {
            if (mpvVolume == 100 && change < 0) changeVolumeTo(currentVolume.value + change)
            val finalMPVVolume = (mpvVolume + change).coerceAtLeast(100)
            if (finalMPVVolume in 100..volumeBoostCap + 100) {
                changeMPVVolumeTo(finalMPVVolume)
                return
            }
        }
        changeVolumeTo(currentVolume.value + change)
    }

    fun changeVolumeTo(volume: Int) {
        val newVolume = volume.coerceIn(0..maxVolume)
        activity.audioManager.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            newVolume,
            0,
        )
        currentVolume.update { newVolume }
    }

    fun changeMPVVolumeTo(volume: Int) {
        MPVLib.setPropertyInt("volume", volume)
    }

    fun setMPVVolume(volume: Int) {
        if (volume != currentMPVVolume.value) displayVolumeSlider()
        currentMPVVolume.update { volume }
    }

    fun displayVolumeSlider() {
        isVolumeSliderShown.update { true }
    }

    fun setAutoPlay(value: Boolean) {
        val textRes = if (value) {
            AYMR.strings.enable_auto_play
        } else {
            AYMR.strings.disable_auto_play
        }
        _autoPlayEnabled.value = value
        playerUpdate.update { PlayerUpdates.ShowTextResource(textRes) }
        if (!incognitoMode) {
            playerPreferences.autoplayEnabled().set(value)
        }
    }

    fun changeVideoAspect(aspect: VideoAspect) {
        var ratio = -1.0
        var pan = 1.0
        when (aspect) {
            VideoAspect.Crop -> {
                pan = 1.0
            }

            VideoAspect.Fit -> {
                pan = 0.0
                mpvSetPropertyDouble("panscan", 0.0)
            }

            VideoAspect.Stretch -> {
                ratio = videoSurfaceAspect(activity.player.width, activity.player.height)
                pan = 0.0
            }
        }
        mpvSetPropertyDouble("panscan", pan)
        mpvSetPropertyDouble("video-aspect-override", ratio)
        if (_videoAspect.value != aspect) {
            _videoAspect.value = aspect
            if (!incognitoMode) {
                playerPreferences.aspectState().set(aspect)
            }
            playerUpdate.update { PlayerUpdates.AspectRatio }
        }
    }

    fun cycleScreenRotations() {
        activity.requestedOrientation = when (activity.requestedOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            -> {
                if (!incognitoMode) {
                    playerPreferences.defaultPlayerOrientationType().set(PlayerOrientation.SensorPortrait)
                }
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }

            else -> {
                if (!incognitoMode) {
                    playerPreferences.defaultPlayerOrientationType().set(PlayerOrientation.SensorLandscape)
                }
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }
    }

    fun handleLuaInvocation(property: String, value: String) {
        val data = value
            .removePrefix("\"")
            .removeSuffix("\"")
            .ifEmpty { return }

        when (property.substringAfterLast("/")) {
            "show_text" -> playerUpdate.update { PlayerUpdates.ShowText(data) }
            "toggle_ui" -> {
                when (data) {
                    "show" -> showControls()
                    "toggle" -> {
                        if (controlsShown.value) hideControls() else showControls()
                    }
                    "hide" -> {
                        sheetShown.update { Sheets.None }
                        panelShown.update { Panels.None }
                        dialogShown.update { Dialogs.None }
                        hideControls()
                    }
                }
            }
            "show_panel" -> {
                when (data) {
                    "subtitle_settings" -> showPanel(Panels.SubtitleSettings)
                    "subtitle_delay" -> showPanel(Panels.SubtitleDelay)
                    "audio_delay" -> showPanel(Panels.AudioDelay)
                    "video_filters" -> showPanel(Panels.VideoFilters)
                }
            }
            "set_button_title" -> {
                _primaryButtonTitle.update { _ -> data }
            }
            "reset_button_title" -> {
                _customButtons.value.getButtons().firstOrNull { it.isFavorite }?.let {
                    setPrimaryCustomButtonTitle(it)
                }
            }
            "switch_episode" -> {
                when (data) {
                    "n" -> changeEpisode(false)
                    "p" -> changeEpisode(true)
                }
            }
            "launch_int_picker" -> {
                val (title, nameFormat, start, stop, step, pickerProperty) = data.split("|")
                val defaultValue = MPVLib.getPropertyInt(pickerProperty)
                showDialog(
                    Dialogs.IntegerPicker(
                        defaultValue = defaultValue,
                        minValue = start.toInt(),
                        maxValue = stop.toInt(),
                        step = step.toInt(),
                        nameFormat = nameFormat,
                        title = title,
                        onChange = { MPVLib.setPropertyInt(pickerProperty, it) },
                        onDismissRequest = { showDialog(Dialogs.None) },
                    ),
                )
            }
            "pause" -> {
                when (data) {
                    "pause" -> pause()
                    "unpause" -> unpause()
                    "pauseunpause" -> pauseUnpause()
                }
            }
            "seek_to_with_text" -> {
                val (seekValue, text) = data.split("|", limit = 2)
                seekToWithText(seekValue.toInt(), text)
            }
            "seek_by_with_text" -> {
                val (seekValue, text) = data.split("|", limit = 2)
                seekByWithText(seekValue.toInt(), text)
            }
            "seek_by" -> seekByWithText(data.toInt(), null)
            "seek_to" -> seekToWithText(data.toInt(), null)
            "toggle_button" -> {
                fun showButton() {
                    if (_primaryButton.value == null) {
                        _primaryButton.update {
                            customButtons.value.getButtons().firstOrNull { it.isFavorite }
                        }
                    }
                }

                when (data) {
                    "show" -> showButton()
                    "hide" -> _primaryButton.update { null }
                    "toggle" -> if (_primaryButton.value == null) showButton() else _primaryButton.update { null }
                }
            }

            "software_keyboard" -> when (data) {
                "show" -> forceShowSoftwareKeyboard()
                "hide" -> forceHideSoftwareKeyboard()
                "toggle" -> if (inputMethodManager.isActive) {
                    forceHideSoftwareKeyboard()
                } else {
                    forceShowSoftwareKeyboard()
                }
            }
        }

        MPVLib.setPropertyString(property, "")
    }

    private operator fun <T> List<T>.component6(): T = get(5)

    private val inputMethodManager = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private fun forceShowSoftwareKeyboard() {
        inputMethodManager.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
    }

    private fun forceHideSoftwareKeyboard() {
        inputMethodManager.toggleSoftInput(InputMethodManager.SHOW_IMPLICIT, 0)
    }

    private val doubleTapToSeekDuration = gesturePreferences.skipLengthPreference().get()
    private val preciseSeek = gesturePreferences.playerSmoothSeek().get()
    private val showSeekBar = gesturePreferences.showSeekBar().get()

    private fun seekToWithText(seekValue: Int, text: String?) {
        _isSeekingForwards.value = seekValue > 0
        _doubleTapSeekAmount.value = seekValue - pos.value.toInt()
        _seekText.update { _ -> text }
        seekTo(seekValue, preciseSeek)
        if (showSeekBar) showSeekBar()
    }

    private fun seekByWithText(value: Int, text: String?) {
        _doubleTapSeekAmount.update { if (value < 0 && it < 0 || pos.value + value > duration.value) 0 else it + value }
        _seekText.update { text }
        _isSeekingForwards.value = value > 0
        seekBy(value, preciseSeek)
        if (showSeekBar) showSeekBar()
    }

    fun updateSeekAmount(amount: Int) {
        _doubleTapSeekAmount.update { _ -> amount }
    }

    fun updateSeekText(value: String?) {
        _seekText.update { _ -> value }
    }

    fun leftSeek() {
        if (pos.value > 0) {
            _doubleTapSeekAmount.value -= doubleTapToSeekDuration
        }
        _isSeekingForwards.value = false
        seekBy(-doubleTapToSeekDuration, preciseSeek)
        if (showSeekBar) showSeekBar()
    }

    fun rightSeek() {
        if (pos.value < duration.value) {
            _doubleTapSeekAmount.value += doubleTapToSeekDuration
        }
        _isSeekingForwards.value = true
        seekBy(doubleTapToSeekDuration, preciseSeek)
        if (showSeekBar) showSeekBar()
    }

    /**
     * Reset state when changing episodes
     */
    fun resetState() {
        playbackPauseState.reset()
        _hosterState.update { _ -> emptyList() }
        _hosterList.update { _ -> emptyList() }
        _hosterExpandedList.update { _ -> emptyList() }
        _selectedHosterVideoIndex.update { _ -> Pair(-1, -1) }
        thumbnailTileCache.clear()
        thumbnailFetchJob?.cancel()
        lastThumbnailFetch = 0L
    }

    fun changeEpisode(previous: Boolean, autoPlay: Boolean = false) {
        if (previous && !hasPreviousEpisode.value) {
            activity.showToast(activity.stringResource(AYMR.strings.no_prev_episode))
            return
        }

        if (!previous && !hasNextEpisode.value) {
            activity.showToast(activity.stringResource(AYMR.strings.no_next_episode))
            return
        }

        activity.changeEpisode(
            episodeId = getAdjacentEpisodeId(previous = previous),
            autoPlay = autoPlay,
        )
    }

    fun handleLeftDoubleTap() {
        when (gesturePreferences.leftDoubleTapGesture().get()) {
            SingleActionGesture.Seek -> {
                leftSeek()
            }
            SingleActionGesture.PlayPause -> {
                pauseUnpause()
            }
            SingleActionGesture.Custom -> {
                MPVLib.command(arrayOf("keypress", CustomKeyCodes.DoubleTapLeft.keyCode))
            }
            SingleActionGesture.None -> {}
            SingleActionGesture.Switch -> changeEpisode(true)
        }
    }

    fun handleCenterDoubleTap() {
        when (gesturePreferences.centerDoubleTapGesture().get()) {
            SingleActionGesture.PlayPause -> {
                pauseUnpause()
            }
            SingleActionGesture.Custom -> {
                MPVLib.command(arrayOf("keypress", CustomKeyCodes.DoubleTapCenter.keyCode))
            }
            SingleActionGesture.Seek -> {}
            SingleActionGesture.None -> {}
            SingleActionGesture.Switch -> {}
        }
    }

    fun handleRightDoubleTap() {
        when (gesturePreferences.rightDoubleTapGesture().get()) {
            SingleActionGesture.Seek -> {
                rightSeek()
            }
            SingleActionGesture.PlayPause -> {
                pauseUnpause()
            }
            SingleActionGesture.Custom -> {
                MPVLib.command(arrayOf("keypress", CustomKeyCodes.DoubleTapRight.keyCode))
            }
            SingleActionGesture.None -> {}
            SingleActionGesture.Switch -> changeEpisode(false)
        }
    }

    override fun onCleared() {
        flushWatchingProgress(close = true)
        if (currentEpisode.value != null) {
            episodeToDownload?.takeUnless { incognitoMode }?.let {
                downloadManager.addDownloadsToStartOfQueue(listOf(it))
            }
        }
        contentWrites.close {
            contentSessionStore.closeAll()
        }
        privateProgressRequest = null
        privateCycles.clear()
    }

    // ====== OLD ======

    private val eventChannel = Channel<Event>()
    val eventFlow = eventChannel.receiveAsFlow()

    @Volatile
    private var privateProgressRequest: PrivateProgressLaunches.Request? = null
    private val privateCycles = ConcurrentHashMap<Long, PrivateProgressSession.Cycle>()
    private val privateProgressWriteMutex = Mutex()
    private val privateProgressExpiredState = MutableStateFlow(false)
    val privateProgressExpired = privateProgressExpiredState.asStateFlow()
    val privateProgressLaunch: PrivateProgressLaunches.Request? get() = privateProgressRequest

    fun attachPrivateProgress(request: PrivateProgressLaunches.Request) {
        check(privateProgressRequest == null && currentAnime.value == null)
        check(request.session.stack == Stack.ANIME && request.isCurrent)
        privateProgressRequest = request
        privateOrigin = true
        savedState["content_session_private"] = true
        savedState.keys().filter {
            it in setOf("episode_id", "episode_position", "quality_index") ||
                it.startsWith("content_session_") &&
                it != "content_session_private"
        }.forEach { savedState.remove<Any>(it) }
        episodePosition = null
        viewModelScope.launchIO {
            kotlinx.coroutines.flow.merge(
                request.session.updates,
                ContentSessions.providerChanges,
                getIncognitoState.subscribe(request.session.sourceId),
            ).collect {
                if (!ContentPrivacyBoundary.isChanging && !privateProgressIsCurrent()) {
                    privateProgressExpiredState.value = true
                }
            }
        }
    }

    fun privateProgressIsCurrent(): Boolean {
        val request = privateProgressRequest ?: return true
        if (request.isExpired) return false
        if (!request.session.isCurrent) return false
        val active = currentEpisode.value?.id ?: request.itemId
        val cycle = privateCycles[active] ?: return request.isCurrent
        return request.session.isCurrent(cycle)
    }

    val privateProgressItemId: Long? get() = currentEpisode.value?.id ?: privateProgressRequest?.itemId

    private suspend fun validatePrivateEpisode(episode: Episode): Boolean {
        val row = episode.toDomainEpisode()
        return validatePrivateItem(row?.let { PrivateProgressSession.Item(it.id, it.animeId, it.url) })
    }

    private suspend fun validatePrivateItem(
        item: PrivateProgressSession.Item?,
        request: PrivateProgressLaunches.Request? = privateProgressRequest,
        stillSelected: () -> Boolean = { true },
    ): Boolean {
        if (privateProgressRequest !== request || !stillSelected()) return false
        if (request == null) return true
        val valid = item != null && request.validateSelected(item)
        val current = privateProgressRequest === request && stillSelected()
        if (!valid && current) privateProgressExpiredState.value = true
        return valid && current
    }

    private fun videoLoad(video: Video, positionMs: Long?): PlayerVideoLoad {
        val owner = activity
        val request = privateProgressRequest
        val attempt = activeAttempt
        val selection = manualSelection
        val hoster = hosterRequest
        val row = currentEpisode.value?.toDomainEpisode()
        val item = row?.let { PrivateProgressSession.Item(it.id, it.animeId, it.url) }
        fun current(): Boolean {
            val selected = currentEpisode.value?.toDomainEpisode()
            return activity === owner &&
                privateProgressRequest === request &&
                activeAttempt == attempt &&
                manualSelection == selection &&
                hosterRequest == hoster &&
                currentVideo.value == video &&
                item != null &&
                selected != null &&
                item == PrivateProgressSession.Item(selected.id, selected.animeId, selected.url)
        }
        return PlayerVideoLoad(video, positionMs, item?.id, ::current) {
            validatePrivateItem(item, request, ::current)
        }
    }

    private fun projectPrivateEpisode(episode: tachiyomi.domain.items.episode.model.Episode):
        tachiyomi.domain.items.episode.model.Episode {
        val request = privateProgressRequest ?: return episode
        check(request.session.isCurrent) { "Private progress context expired" }
        val projected = request.session.projectEpisode(episode)
        privateCycles.getOrPut(episode.id) {
            request.session.cycle(PrivateProgressSession.Item(episode.id, episode.animeId, episode.url))
        }
        return projected
    }

    private var privateOrigin: Boolean? = savedState["content_session_private"]
    private val incognitoMode: Boolean
        get() = privateOrigin ?: getIncognitoState.await(currentAnime.value?.source)
    val isIncognito: Boolean
        get() = incognitoMode

    @Volatile
    private var incognitoSessionPreferences: PlayerSessionPreferences? = null

    internal fun activeSessionPreferences(): PlayerSessionPreferences {
        if (!incognitoMode) {
            return PlayerSessionPreferences(
                player = playerPreferences,
                gesture = gesturePreferences,
                audio = Injekt.get(),
                subtitle = Injekt.get(),
                advanced = Injekt.get(),
                decoder = Injekt.get(),
            )
        }
        return incognitoSessionPreferences ?: synchronized(this) {
            incognitoSessionPreferences ?: run {
                val overlay = SessionOverlayPreferenceStore(Injekt.get())
                PlayerSessionPreferences(
                    player = PlayerPreferences(overlay),
                    gesture = GesturePreferences(overlay),
                    audio = AudioPreferences(overlay),
                    subtitle = SubtitlePreferences(overlay),
                    advanced = AdvancedPlayerPreferences(overlay),
                    decoder = DecoderPreferences(overlay),
                ).also { incognitoSessionPreferences = it }
            }
        }
    }
    internal val permitsContentLogging: Boolean
        get() = privateOrigin == false
    private val contentWrites = LocalContentWriteQueue()
    private val contentSessionStore = PlayerContentSessionStore(
        writes = contentWrites,
        openSession = { id, resumeToken ->
            ContentSessions.open(
                Stack.ANIME,
                currentAnime.value!!.id,
                id,
                incognitoMode,
                resumeToken = resumeToken,
            )
        },
        readResumeToken = { id -> savedState["content_session_$id"] },
        writeResumeToken = { id, token ->
            token?.let { savedState["content_session_$id"] = it }
        },
        clearResumeToken = { id -> savedState.remove<String>("content_session_$id") },
    )
    private val progressCheckpointer = PlayerProgressCheckpointer()
    private data class ProgressWriteKey(val episodeId: Long)
    private data class PendingSeek(val episodeId: Long, val originSeconds: Int, val started: Boolean = false)

    private var pendingSeek: PendingSeek? = null

    private suspend fun contentSession(episodeId: Long): ContentSession = contentSessionStore.getOrOpen(episodeId)

    private suspend fun openContentSession(episodeId: Long): ContentSession =
        contentSessionStore.openSerialized(episodeId)

    internal fun attachNativeOrigin(privateMode: Boolean) {
        if (privateOrigin != null && privateOrigin != privateMode) {
            progressCheckpointer.reset()
            contentSessionStore.resetImmediate()
        }
        privateOrigin = privateMode
        savedState["content_session_private"] = privateMode
    }

    private fun captureContentOrigin() {
        if (privateOrigin == null) privateOrigin = getIncognitoState.await(currentAnime.value?.source)
        savedState["content_session_private"] = privateOrigin
        if (incognitoMode) {
            savedState.remove<Long>("episode_position")
            savedState.remove<Long>("episode_id")
            episodePosition = null
            savedState.remove<Any>("quality_index")
        }
    }
    private val downloadAheadAmount = downloadPreferences.autoDownloadWhileWatching().get()

    internal val relativeTime = uiPreferences.relativeTime().get()
    internal val dateFormat = UiPreferences.dateFormat(uiPreferences.dateFormat().get())

    /**
     * The position in the current video. Used to restore from process kill.
     */
    private var episodePosition = savedState.get<Long>("episode_position")
        set(value) {
            if (!incognitoMode) {
                savedState["episode_position"] = value
            } else {
                savedState.remove<Long>("episode_position")
            }
            field = value
        }

    /**
     * The current video's quality index. Used to restore from process kill.
     */
    private var qualityIndex = savedState.get<Pair<Int, Int>>("quality_index") ?: Pair(-1, -1)
        set(value) {
            if (!incognitoMode) {
                savedState["quality_index"] = value
            } else {
                savedState.remove<Any>("quality_index")
            }
            field = value
        }

    /**
     * The episode id of the currently loaded episode. Used to restore from process kill.
     */
    private var episodeId = savedState.get<Long>("episode_id") ?: -1L
        set(value) {
            if (!incognitoMode) {
                savedState["episode_id"] = value
            } else {
                savedState.remove<Long>("episode_id")
            }
            field = value
        }

    private var episodeToDownload: AnimeDownload? = null

    private fun filterEpisodeList(episodes: List<Episode>): List<Episode> {
        val anime = currentAnime.value ?: return episodes
        val selectedEpisode = episodes.find { it.id == episodeId }
            ?: error("Requested episode of id $episodeId not found in episode list")

        val episodesForPlayer = episodes.filterNot {
            anime.unseenFilterRaw == Anime.EPISODE_SHOW_SEEN &&
                !it.seen ||
                anime.unseenFilterRaw == Anime.EPISODE_SHOW_UNSEEN &&
                it.seen ||
                anime.downloadedFilterRaw == Anime.EPISODE_SHOW_DOWNLOADED &&
                !downloadManager.isEpisodeDownloaded(
                    it.name,
                    it.scanlator,
                    anime.title,
                    anime.source,
                ) ||
                anime.downloadedFilterRaw == Anime.EPISODE_SHOW_NOT_DOWNLOADED &&
                downloadManager.isEpisodeDownloaded(
                    it.name,
                    it.scanlator,
                    anime.title,
                    anime.source,
                ) ||
                anime.bookmarkedFilterRaw == Anime.EPISODE_SHOW_BOOKMARKED &&
                !it.bookmark ||
                anime.bookmarkedFilterRaw == Anime.EPISODE_SHOW_NOT_BOOKMARKED &&
                it.bookmark ||
                anime.fillermarkedFilterRaw == Anime.EPISODE_SHOW_FILLERMARKED &&
                !it.fillermark ||
                anime.fillermarkedFilterRaw == Anime.EPISODE_SHOW_NOT_FILLERMARKED &&
                it.fillermark
        }.toMutableList()

        if (episodesForPlayer.all { it.id != episodeId }) {
            episodesForPlayer += listOf(selectedEpisode)
        }

        return episodesForPlayer
    }

    fun getCurrentEpisodeIndex(): Int {
        return currentPlaylist.value.indexOfFirst { currentEpisode.value?.id == it.id }
    }

    private fun getAdjacentEpisodeId(previous: Boolean): Long {
        val newIndex = if (previous) getCurrentEpisodeIndex() - 1 else getCurrentEpisodeIndex() + 1

        return when {
            previous && getCurrentEpisodeIndex() == 0 -> -1L
            !previous && currentPlaylist.value.lastIndex == getCurrentEpisodeIndex() -> -1L
            else -> currentPlaylist.value.getOrNull(newIndex)?.id ?: -1L
        }
    }

    fun updateHasNextEpisode(value: Boolean) {
        _hasNextEpisode.update { _ -> value }
    }

    fun updateHasPreviousEpisode(value: Boolean) {
        _hasPreviousEpisode.update { _ -> value }
    }

    fun showEpisodeListDialog() {
        if (currentAnime.value != null) {
            showDialog(Dialogs.EpisodeList)
        }
    }

    /**
     * Called when the activity is saved and not changing configurations. It updates the database
     * to persist the current progress of the active episode.
     */
    fun onSaveInstanceStateNonConfigurationChange() {
        flushWatchingProgress()
    }

    // ====== Initialize anime, episode, hoster, and video list ======

    fun updateIsLoadingHosters(value: Boolean) {
        _isLoadingHosters.update { _ -> value }
    }

    /**
     * Whether this viewModel is initialized with the correct episode.
     */
    private fun needsInit(animeId: Long, episodeId: Long): Boolean {
        return currentAnime.value?.id != animeId || currentEpisode.value?.id != episodeId
    }

    data class InitResult(
        val hosterList: List<Hoster>?,
        val videoIndex: Pair<Int, Int>,
        val position: Long?,
    )

    private var currentHosterList: List<Hoster>? = null

    class ExceptionWithStringResource(
        message: String,
        val stringResource: StringResource,
    ) : Exception(message)

    suspend fun init(
        animeId: Long,
        initialEpisodeId: Long,
        hostList: String,
        hostIndex: Int,
        vidIndex: Int,
        continuation: String? = null,
    ): Pair<InitResult, Result<Boolean>> {
        val defaultResult = InitResult(currentHosterList, qualityIndex, null)
        if (!needsInit(animeId, initialEpisodeId)) {
            val anime = currentAnime.value
            val current = anime != null && activity.permitsNativeTarget(anime.id, anime.source, anime.url)
            return Pair(defaultResult, if (current) Result.success(true) else Result.failure(IllegalStateException()))
        }

        return try {
            val anime = getAnime.await(animeId)
            if (anime != null) {
                check(activity.permitsNativeTarget(anime.id, anime.source, anime.url))
                privateProgressRequest?.let { request ->
                    check(
                        request.isCurrent &&
                            request.titleId == animeId &&
                            request.session.observeTitle(anime.id, anime.source, anime.url),
                    )
                    check(getIncognitoState.await(anime.source))
                }
                _currentAnime.update { _ -> anime }
                animeTitle.update { _ -> anime.title }
                captureContentOrigin()
                if (continuation != null) {
                    check(!incognitoMode)
                    val continuationSession = openContentSession(initialEpisodeId)
                    val current = { !incognitoMode && activity.permitsNativeTarget(anime.id, anime.source, anime.url) }
                    val position = if (savedState.get<String>(ContentContinuation.PLAYER_APPLIED) == continuation) {
                        ContentContinuation.restore(
                            continuation,
                            Stack.ANIME,
                            animeId,
                            initialEpisodeId,
                            continuationSession,
                            current,
                        )
                    } else {
                        ContentContinuation.validate(
                            continuation,
                            Stack.ANIME,
                            animeId,
                            initialEpisodeId,
                            false,
                            continuationSession,
                            current = current,
                        )
                    } as Position.Milliseconds
                    continuationResume = RecreationResume(initialEpisodeId, position.positionMs)
                    savedState[ContentContinuation.PLAYER_APPLIED] = continuation
                }
                openContentSession(initialEpisodeId)
                sourceManager.isInitialized.first { it }
                episodeId = initialEpisodeId

                checkTrackers(anime)

                updateEpisodeList(initEpisodeList(anime))

                val episode = currentPlaylist.value.first { it.id == episodeId }
                val source = sourceManager.getOrStub(anime.source)

                _currentEpisode.update { _ -> episode }
                beginRecoveryEpisode(anime.id, episode.id!!)
                _currentSource.update { _ -> source }
                episodeToDownload = cancelQueuedDownloads(episode)

                currentCoroutineContext().ensureActive()
                updateEpisode(episode)

                _hasPreviousEpisode.update { _ -> getCurrentEpisodeIndex() != 0 }
                _hasNextEpisode.update { _ -> getCurrentEpisodeIndex() != currentPlaylist.value.size - 1 }

                // Write to mpv table
                val categories = getAnimeCategories.await(anime.id).joinToString { it.name }
                currentCoroutineContext().ensureActive()
                MPVLib.setPropertyString("user-data/current-anime/anime-title", anime.title)
                MPVLib.setPropertyInt("user-data/current-anime/intro-length", getAnimeSkipIntroLength())
                MPVLib.setPropertyString("user-data/current-anime/category", categories)

                val currentEp = currentEpisode.value
                    ?: throw ExceptionWithStringResource("No episode loaded", AYMR.strings.no_episode_loaded)
                if (hostList.isNotBlank()) {
                    currentHosterList = hostList.toHosterList().ifEmpty {
                        currentHosterList = null
                        throw ExceptionWithStringResource(
                            "Hoster selected from empty list",
                            AYMR.strings.select_hoster_from_empty_list,
                        )
                    }
                    qualityIndex = Pair(hostIndex, vidIndex)
                } else {
                    EpisodeLoader.getHosters(currentEp.toDomainEpisode()!!, anime, source)
                        .takeIf { it.isNotEmpty() }
                        ?.also { currentHosterList = it }
                        ?: run {
                            currentHosterList = null
                            throw ExceptionWithStringResource("Hoster list is empty", AYMR.strings.no_hosters)
                        }
                }

                val result = InitResult(
                    hosterList = currentHosterList,
                    videoIndex = qualityIndex,
                    position = episodePosition,
                )
                Pair(result, Result.success(true))
            } else {
                // Unlikely but okay
                Pair(defaultResult, Result.success(false))
            }
        } catch (e: Throwable) {
            Pair(defaultResult, Result.failure(e))
        }
    }

    private fun updateEpisode(episode: Episode) {
        mediaTitle.update { _ -> episode.name }
        _isEpisodeOnline.update { _ -> isEpisodeOnline() == true }
        MPVLib.setPropertyDouble("user-data/current-anime/episode-number", episode.episode_number.toDouble())
    }

    private fun initEpisodeList(anime: Anime): List<Episode> {
        val episodes = runBlocking { getEpisodesByAnimeId.await(anime.id) }

        return episodes
            .sortedWith(getEpisodeSort(anime, sortDescending = false))
            .run {
                if (basePreferences.downloadedOnly().get()) {
                    filterDownloadedEpisodes(anime)
                } else {
                    this
                }
            }
            .map { projectPrivateEpisode(it).toDbEpisode() }
    }

    private var hasTrackers: Boolean = false
    private val checkTrackers: (Anime) -> Unit = { anime ->
        val tracks = runBlocking { getTracks.await(anime.id) }
        hasTrackers = tracks.isNotEmpty()
    }

    private var getHosterVideoLinksJob: Job? = null

    @Volatile private var hosterRequest = 0L

    @Volatile private var manualSelection = 0L

    fun cancelHosterVideoLinksJob() {
        hosterRequest += 1
        getHosterVideoLinksJob?.cancel()
    }

    /**
     * Set the video list for hosters.
     */
    fun loadHosters(source: AnimeSource, hosterList: List<Hoster>, hosterIndex: Int, videoIndex: Int) {
        val request = ++hosterRequest
        val selection = manualSelection
        val hasFoundPreferredVideo = AtomicBoolean(false)
        val firstSelection = AtomicBoolean(true)
        suspend fun loadInitial(video: Video, hoster: Int, index: Int): Boolean {
            if (request != hosterRequest || selection != manualSelection) return false
            return loadVideo(
                source,
                video,
                hoster,
                index,
                automatic = !firstSelection.compareAndSet(true, false),
                selectionEpoch = selection,
                request = request,
            )
        }

        _hosterList.update { _ -> hosterList }
        _hosterExpandedList.update { _ ->
            List(hosterList.size) { true }
        }

        getHosterVideoLinksJob?.cancel()
        getHosterVideoLinksJob = viewModelScope.launch {
            _hosterState.update { _ ->
                hosterList.map { hoster ->
                    if (hoster.lazy) {
                        HosterState.Idle(hoster.hosterName)
                    } else if (hoster.videoList == null) {
                        HosterState.Loading(hoster.hosterName)
                    } else {
                        val videoList = hoster.videoList!!
                        HosterState.Ready(
                            hoster.hosterName,
                            videoList,
                            List(videoList.size) { Video.State.QUEUE },
                        )
                    }
                }
            }

            try {
                coroutineScope {
                    hosterList.mapIndexed { hosterIdx, hoster ->
                        async {
                            val hosterState = withIOContext { EpisodeLoader.loadHosterVideos(source, hoster) }
                            if (request != hosterRequest) return@async

                            _hosterState.updateAt(hosterIdx, hosterState)

                            if (hosterState is HosterState.Ready) {
                                if (hosterIdx == hosterIndex) {
                                    hosterState.videoList.getOrNull(videoIndex)?.let {
                                        hasFoundPreferredVideo.set(true)
                                        val success = loadInitial(it, hosterIndex, videoIndex)
                                        if (!success) {
                                            hasFoundPreferredVideo.set(false)
                                        }
                                    }
                                }

                                val prefIndex = hosterState.videoList.indexOfFirst { it.preferred }
                                if (prefIndex != -1 && hosterIndex == -1) {
                                    if (hasFoundPreferredVideo.compareAndSet(false, true)) {
                                        if (selectedHosterVideoIndex.value == Pair(-1, -1)) {
                                            val success =
                                                loadInitial(
                                                    hosterState.videoList[prefIndex],
                                                    hosterIdx,
                                                    prefIndex,
                                                )
                                            if (!success) {
                                                hasFoundPreferredVideo.set(false)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }.awaitAll()

                    if (request != hosterRequest || selection != manualSelection) return@coroutineScope
                    if (hasFoundPreferredVideo.compareAndSet(false, true)) {
                        val (hosterIdx, videoIdx) = HosterLoader.selectBestVideo(hosterState.value)
                        if (hosterIdx == -1) {
                            withUIContext { stopAutomaticRecovery(AYMR.strings.player_stalled_no_alternative) }
                            return@coroutineScope
                        }

                        val video = (hosterState.value[hosterIdx] as HosterState.Ready).videoList[videoIdx]

                        loadInitial(video, hosterIdx, videoIdx)
                    }
                }
            } catch (e: CancellationException) {
                if (request == hosterRequest) {
                    _hosterState.update { _ -> hosterList.map { HosterState.Idle(it.hosterName) } }
                }
                throw e
            }
        }
    }

    private suspend fun loadVideo(
        source: AnimeSource?,
        video: Video,
        hosterIndex: Int,
        videoIndex: Int,
        automatic: Boolean = true,
        reason: PlaybackFailureReason = PlaybackFailureReason.Resolution,
        expectedAttempt: Long = activeAttempt,
        reservedAutomatic: Boolean = false,
        selectionEpoch: Long? = null,
        request: Long? = null,
    ): Boolean {
        val guardedEpisode = currentEpisode.value
        if (privateProgressRequest != null &&
            (guardedEpisode == null || !validatePrivateEpisode(guardedEpisode))
        ) {
            return false
        }
        val load = withUIContext {
            if (selectionEpoch != null && selectionEpoch != manualSelection) return@withUIContext null
            if (request != null && request != hosterRequest) return@withUIContext null
            if (reservedAutomatic && expectedAttempt != activeAttempt) return@withUIContext null
            val selected = _hosterState.value.getOrNull(hosterIndex) as? HosterState.Ready
                ?: return@withUIContext null
            if (videoIndex !in selected.videoList.indices) return@withUIContext null
            if (automatic && !reserveRecovery(expectedAttempt, reason, true)) return@withUIContext null
            val ready = selected.videoState[videoIndex] == Video.State.READY
            activeAttempt = recoveryPolicy.beginAttempt()
            recoveryStopped = false
            _stallInfo.value = null
            cancelStallWatchdog()
            updateIsLoadingEpisode(true)
            _selectedHosterVideoIndex.value = hosterIndex to videoIndex
            _hosterState.updateAt(hosterIndex, selected.getChangedAt(videoIndex, video, Video.State.LOAD_VIDEO))
            playbackPauseState.beginLoad()
            applyPausedState(true)
            Triple(activeAttempt, ready, manualSelection)
        } ?: return false
        val attempt = load.first

        val resolved = withIOContext {
            if (!load.second) {
                val timeout = playbackStallTimeoutMs(
                    playerPreferences.autoSwitchOnStall().get(),
                    playerPreferences.stallTimeoutSeconds().get(),
                )
                if (timeout != null) {
                    withTimeoutOrNull(timeout) {
                        HosterLoader.getResolvedVideo(source, video)
                    }
                } else {
                    HosterLoader.getResolvedVideo(source, video)
                }
            } else {
                video
            }
        }
        if (guardedEpisode != null && !validatePrivateEpisode(guardedEpisode)) return false
        if (attempt != activeAttempt || load.third != manualSelection) return false
        if (request != null && request != hosterRequest) return false

        if (resolved == null || resolved.videoUrl.isEmpty()) {
            val next = withUIContext {
                if (attempt != activeAttempt) return@withUIContext null
                val current = _hosterState.value.getOrNull(hosterIndex) as? HosterState.Ready
                    ?: return@withUIContext null
                _hosterState.updateAt(hosterIndex, current.getChangedAt(videoIndex, video, Video.State.ERROR))
                HosterLoader.selectBestVideo(_hosterState.value)
            } ?: return false
            if (next.first == -1) {
                if (_hosterState.value.any { it is HosterState.Loading }) {
                    _selectedHosterVideoIndex.value = -1 to -1
                    return false
                }
                withUIContext { reserveRecovery(attempt, PlaybackFailureReason.Resolution, false) }
                return false
            }
            val nextVideo = (_hosterState.value[next.first] as HosterState.Ready).videoList[next.second]
            return loadVideo(
                source,
                nextVideo,
                next.first,
                next.second,
                expectedAttempt = attempt,
                selectionEpoch = load.third,
                request = request,
            )
        }

        return withUIContext {
            if (attempt != activeAttempt || load.third != manualSelection) return@withUIContext false
            if (request != null && request != hosterRequest) return@withUIContext false
            if (!privateProgressIsCurrent()) {
                privateProgressExpiredState.value = true
                return@withUIContext false
            }
            val current = _hosterState.value.getOrNull(hosterIndex) as? HosterState.Ready
                ?: return@withUIContext false
            _hosterState.updateAt(hosterIndex, current.getChangedAt(videoIndex, resolved, Video.State.READY))
            _currentVideo.value = resolved
            qualityIndex = hosterIndex to videoIndex
            viewModelScope.launchIO { loadThumbnails(resolved, source) }
            val resume = recreationResume?.takeIf { it.episodeId == currentEpisode.value?.id }
                ?: continuationResume?.takeIf { it.episodeId == currentEpisode.value?.id }
            recreationResume = null
            continuationResume = null
            activity.setVideo(videoLoad(resolved, resume?.positionMs))
            true
        }
    }

    /**
     * What the loading overlay should say while playback is stuck.
     *
     * [nextVideoLabel] is null when there is nothing left to fall back to, in which case the
     * countdown is informational only and no switch will happen.
     */
    @Immutable
    data class StallInfo(
        val secondsUntilSwitch: Int,
        val nextVideoLabel: String?,
        val bufferedSeconds: Int? = null,
        val targetSeconds: Int? = null,
        val message: StringResource? = null,
    )

    private val _stallInfo = MutableStateFlow<StallInfo?>(null)
    val stallInfo = _stallInfo.asStateFlow()

    private var stallWatchdogJob: Job? = null

    /** Human-readable name of a video, used in the loading overlay. */
    private fun videoLabel(hosterIndex: Int, video: Video): String {
        val hosterName = _hosterList.value.getOrNull(hosterIndex)?.hosterName
        return if (hosterName.isNullOrEmpty() || hosterName == Hoster.NO_HOSTER_LIST) {
            video.videoTitle
        } else {
            "$hosterName · ${video.videoTitle}"
        }
    }

    /** Label of the video currently handed to mpv, or null if there is none yet. */
    val currentVideoLabel: String?
        get() {
            val (hosterIndex, videoIndex) = _selectedHosterVideoIndex.value
            if (hosterIndex == -1 || videoIndex == -1) return null
            val hoster = _hosterState.value.getOrNull(hosterIndex) as? HosterState.Ready ?: return null
            return hoster.videoList.getOrNull(videoIndex)?.let { videoLabel(hosterIndex, it) }
        }

    /**
     * The candidate [onVideoPlaybackFailed] would switch to, without changing any state. Used to
     * name the next server in the overlay before the switch actually happens.
     */
    private fun peekNextVideo(): Pair<Int, Int>? {
        val (hosterIndex, videoIndex) = _selectedHosterVideoIndex.value
        if (hosterIndex == -1 || videoIndex == -1) return null
        val current = _hosterState.value.getOrNull(hosterIndex) as? HosterState.Ready ?: return null
        val currentVideo = current.videoList.getOrNull(videoIndex) ?: return null

        // Same selection the failure path will run, on a copy where the current video is dead.
        val simulated = _hosterState.value.toMutableList().apply {
            this[hosterIndex] = current.getChangedAt(videoIndex, currentVideo, Video.State.ERROR)
        }
        val (nextHosterIdx, nextVideoIdx) = HosterLoader.selectBestVideo(simulated)
        return if (nextHosterIdx == -1) null else nextHosterIdx to nextVideoIdx
    }

    private val recoveryPolicy = PlaybackRecoveryPolicy()

    @Volatile private var activeAttempt = 0L
    private var recoveryStopped = false
    private val waitState = PlaybackWaitState()
    private var fileLoaded = false
    private var readingCurrentFile = false

    private fun beginRecoveryEpisode(animeId: Long, episodeId: Long) {
        if (recoveryPolicy.beginEpisode(animeId, episodeId)) {
            activeAttempt = 0L
            manualSelection += 1
            recoveryStopped = false
            _stallInfo.value = null
        }
    }

    private fun reserveRecovery(attempt: Long, reason: PlaybackFailureReason, hasCandidate: Boolean): Boolean {
        return when (
            recoveryPolicy.reserve(
                attempt,
                reason,
                playerPreferences.maxAutomaticSwitches().get().coerceIn(0, 10),
                hasCandidate,
            )
        ) {
            RecoveryDecision.Allowed -> true
            RecoveryDecision.Duplicate, RecoveryDecision.Stale -> false
            RecoveryDecision.Exhausted, RecoveryDecision.NoCandidate -> {
                stopAutomaticRecovery(
                    if (hasCandidate) {
                        AYMR.strings.player_switch_budget_exhausted
                    } else {
                        AYMR.strings.player_stalled_no_alternative
                    },
                )
                false
            }
        }
    }

    private fun stopAutomaticRecovery(message: StringResource) {
        recoveryStopped = true
        cancelStallWatchdog()
        updateIsLoadingEpisode(false)
        isLoading.value = false
        _stallInfo.value = StallInfo(0, null, message = message)
    }

    fun preparePlaybackRequest(episodeId: Long?) {
        updateIsSeeking(false)
        pendingSeek = null
        recoveryStopped = true
        manualSelection += 1
        cancelHosterVideoLinksJob()
        if (recreationResume?.takeIf { it.episodeId == episodeId } != null) {
            playbackPauseState.beginLoad()
        } else {
            recreationResume = null
            playbackPauseState.reset()
        }
    }

    fun onPlaybackFileStarting() {
        updateIsSeeking(false)
        pendingSeek = null
        fileLoaded = false
        readingCurrentFile = true
        waitState.reset(SystemClock.elapsedRealtime())
    }

    fun onPlaybackFileLoaded() {
        fileLoaded = true
    }

    fun onPlaybackSeek() {
        pendingSeek = pendingSeek?.takeIf { it.episodeId == episodeId }?.copy(started = true)
        waitState.reset(SystemClock.elapsedRealtime())
    }

    fun onPlaybackRestart(position: () -> Int?) {
        val seek = pendingSeek?.takeIf { it.started && it.episodeId == episodeId } ?: return
        pendingSeek = null
        val arrived = position() ?: return
        onSecondReached(arrived, duration.value.toInt(), deliberate = arrived != seek.originSeconds)
        _pos.value = arrived.toFloat()
    }

    fun startStallWatchdog() {
        if (stallWatchdogJob?.isActive == true || recoveryStopped) return
        val attempt = activeAttempt
        fileLoaded = false
        readingCurrentFile = false
        waitState.reset(SystemClock.elapsedRealtime())
        stallWatchdogJob = viewModelScope.launch {
            while (isActive && attempt == activeAttempt && !recoveryStopped) {
                val opening = !fileLoaded
                val buffering = readingCurrentFile && MPVLib.getPropertyBoolean("paused-for-cache") == true
                val seeking = readingCurrentFile && MPVLib.getPropertyBoolean("seeking") == true
                val seconds = if (readingCurrentFile) MPVLib.getPropertyDouble("demuxer-cache-duration") else null
                val sample = PlaybackWaitSample(
                    opening = opening,
                    buffering = buffering,
                    seeking = seeking,
                    paused = playbackPauseState.requestedPause,
                    positionSeconds = activity.player.timePos?.toDouble(),
                    cacheSeconds = seconds,
                    cacheBytes = if (readingCurrentFile) {
                        MPVLib.getPropertyInt("demuxer-cache-state/fw-bytes")?.toLong()
                    } else {
                        null
                    },
                )
                val automaticTimeout = playbackStallTimeoutMs(
                    playerPreferences.autoSwitchOnStall().get(),
                    playerPreferences.stallTimeoutSeconds().get(),
                )
                val timeoutMs = automaticTimeout ?: 20000L
                val decision = waitState.update(
                    SystemClock.elapsedRealtime(),
                    sample,
                    timeoutMs,
                    MPVLib.getPropertyDouble("options/cache-pause-wait") ?: 1.0,
                )
                val enabled = automaticTimeout != null
                val next = if (enabled &&
                    decision.phase != PlaybackWaitPhase.Playing &&
                    decision.phase != PlaybackWaitPhase.Paused
                ) {
                    peekNextVideo()
                } else {
                    null
                }
                val remainingSwitches = recoveryPolicy.remaining(
                    playerPreferences.maxAutomaticSwitches().get().coerceIn(0, 10),
                )
                val nextLabel = next?.let { (h, v) ->
                    val video = (_hosterState.value.getOrNull(h) as? HosterState.Ready)?.videoList?.getOrNull(v)
                    video?.let { videoLabel(h, it) }
                }
                _stallInfo.value = when {
                    decision.phase == PlaybackWaitPhase.Filling -> StallInfo(
                        0,
                        null,
                        bufferedSeconds = seconds?.takeIf { it.isFinite() && it >= 0 }?.toInt(),
                        targetSeconds = (MPVLib.getPropertyDouble("options/cache-pause-wait") ?: 1.0).toInt(),
                    )
                    enabled && decision.continuousStallMs >= minOf(timeoutMs / 2, STALL_UI_GRACE_SECONDS * 1000L) ->
                        if (remainingSwitches == 0) {
                            StallInfo(0, null, message = AYMR.strings.player_switch_budget_exhausted)
                        } else {
                            StallInfo((decision.remainingMs / 1000).toInt() + 1, nextLabel)
                        }
                    else -> null
                }
                if (enabled && decision.failed) {
                    stallWatchdogJob = null
                    onVideoPlaybackFailed(
                        if (opening) PlaybackFailureReason.Opening else PlaybackFailureReason.Stall,
                        attempt,
                    )
                    return@launch
                }
                delay(1.seconds)
            }
        }
    }

    fun cancelStallWatchdog() {
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
        _stallInfo.update { it?.takeIf { info -> info.message != null } }
    }

    fun cancelPlaybackCallbacks() {
        trackLoadingJob?.cancel()
        cancelStallWatchdog()
        cancelHosterVideoLinksJob()
    }

    internal fun onVideoPlaybackFailed(
        reason: PlaybackFailureReason = PlaybackFailureReason.NoContent,
        expectedAttempt: Long = activeAttempt,
    ) {
        if (expectedAttempt != activeAttempt || recoveryStopped) return
        val next = peekNextVideo()
        val (h, v) = _selectedHosterVideoIndex.value
        val selected = _hosterState.value.getOrNull(h) as? HosterState.Ready ?: return
        val failed = selected.videoList.getOrNull(v) ?: return
        if (!reserveRecovery(expectedAttempt, reason, next != null)) return
        _hosterState.updateAt(h, selected.getChangedAt(v, failed, Video.State.ERROR))
        _currentVideo.value = null
        _selectedHosterVideoIndex.value = next ?: return
        cancelStallWatchdog()
        val selection = manualSelection
        viewModelScope.launch {
            if (expectedAttempt != activeAttempt) return@launch
            val (nextH, nextV) = next ?: return@launch
            val video = (_hosterState.value.getOrNull(nextH) as? HosterState.Ready)
                ?.videoList?.getOrNull(nextV) ?: return@launch
            loadVideo(
                currentSource.value,
                video,
                nextH,
                nextV,
                automatic = false,
                expectedAttempt = expectedAttempt,
                reservedAutomatic = true,
                selectionEpoch = selection,
            )
        }
    }

    fun onVideoClicked(hosterIndex: Int, videoIndex: Int) {
        val hosterState = _hosterState.value.getOrNull(hosterIndex) as? HosterState.Ready
        val video = hosterState?.videoList
            ?.getOrNull(videoIndex)
            ?: return // Shouldn't happen, but just in case™

        val videoState = hosterState.videoState
            .getOrNull(videoIndex)
            ?: return

        if (videoState == Video.State.ERROR) {
            return
        }

        val selection = ++manualSelection
        viewModelScope.launch {
            val success = loadVideo(
                currentSource.value,
                video,
                hosterIndex,
                videoIndex,
                automatic = false,
                selectionEpoch = selection,
            )
            if (selection != manualSelection) return@launch
            if (success) {
                if (sheetShown.value == Sheets.QualityTracks) {
                    dismissSheet()
                }
            } else {
                updateIsLoadingEpisode(false)
            }
        }
    }

    fun onHosterClicked(index: Int) {
        val request = hosterRequest
        when (hosterState.value.getOrNull(index)) {
            is HosterState.Ready -> {
                _hosterExpandedList.updateAt(index, !_hosterExpandedList.value[index])
            }
            is HosterState.Idle -> {
                val hoster = hosterList.value.getOrNull(index) ?: return
                val source = currentSource.value ?: return
                _hosterState.updateAt(index, HosterState.Loading(hoster.hosterName))

                viewModelScope.launch {
                    val hosterState = withIOContext { EpisodeLoader.loadHosterVideos(source, hoster, force = true) }
                    if (request == hosterRequest) _hosterState.updateAt(index, hosterState)
                }
            }
            is HosterState.Loading, is HosterState.Error, null -> {}
        }
    }

    suspend fun loadThumbnails(video: Video, source: AnimeSource?) {
        if (source is AnimeHttpSource) {
            try {
                val thumbInfo = source.getVideoThumbnails(video)
                if (thumbInfo != null) {
                    thumbnailInfo.update { _ ->
                        ThumbnailInfo(
                            tileInfo = thumbInfo.tileInfo.sortedBy { it.timeMs },
                            imageTileUrls = thumbInfo.imageTileUrls,
                        )
                    }

                    // Preload first 2 tilemaps
                    thumbInfo.imageTileUrls.take(2).forEachIndexed { index, tileUrl ->
                        val bitmap = source.getImageTile(tileUrl)
                        if (bitmap != null) {
                            thumbnailTileCache[index] = bitmap
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (permitsContentLogging) logcat(LogPriority.ERROR, e) { "Failed to fetch thumbnails" }
            }
        }
    }

    private fun <T> MutableStateFlow<List<T>>.updateAt(index: Int, newValue: T) {
        this.update { values ->
            values.toMutableList().apply {
                this[index] = newValue
            }
        }
    }

    data class EpisodeLoadResult(
        val hosterList: List<Hoster>?,
        val episodeTitle: String,
        val source: AnimeSource,
    )

    suspend fun loadEpisode(episodeId: Long?): EpisodeLoadResult? {
        val anime = currentAnime.value ?: return null
        val source = sourceManager.getOrStub(anime.source)

        val chosenEpisode = currentPlaylist.value.firstOrNull { ep -> ep.id == episodeId } ?: return null
        if (!validatePrivateEpisode(chosenEpisode)) return null
        flushWatchingProgress()
        privateProgressRequest?.let { request ->
            check(
                request.session.isCurrent && privateCycles[chosenEpisode.id!!]?.let(request.session::isCurrent) == true,
            )
            val projected = projectPrivateEpisode(requireNotNull(chosenEpisode.toDomainEpisode()))
            chosenEpisode.last_second_seen = projected.lastSecondSeen
            chosenEpisode.seen = projected.seen
        }

        openContentSession(chosenEpisode.id!!)
        _currentEpisode.update { _ -> chosenEpisode }
        val currentIndex = currentPlaylist.value.indexOf(chosenEpisode)
        contentSessionStore.evictOutside(
            buildSet {
                chosenEpisode.id?.let(::add)
                currentPlaylist.value.getOrNull(currentIndex - 1)?.id?.let(::add)
                currentPlaylist.value.getOrNull(currentIndex + 1)?.id?.let(::add)
            },
        )
        beginRecoveryEpisode(anime.id, chosenEpisode.id!!)
        episodeToDownload = cancelQueuedDownloads(chosenEpisode)
        updateEpisode(chosenEpisode)

        return withIOContext {
            try {
                val currentEpisode =
                    currentEpisode.value
                        ?: throw ExceptionWithStringResource("No episode loaded", AYMR.strings.no_episode_loaded)
                currentHosterList = EpisodeLoader.getHosters(
                    currentEpisode.toDomainEpisode()!!,
                    anime,
                    source,
                )

                this@PlayerViewModel.episodeId = currentEpisode.id!!
            } catch (e: Exception) {
                if (permitsContentLogging) logcat(LogPriority.ERROR, e) { e.message ?: "Error getting links" }
            }

            if (!validatePrivateEpisode(chosenEpisode)) return@withIOContext null
            EpisodeLoadResult(
                hosterList = currentHosterList,
                episodeTitle = anime.title + " - " + chosenEpisode.name,
                source = source,
            )
        }
    }

    /**
     * Called every time a second is reached in the player. Used to mark the flag of episode being
     * seen, update tracking services, enqueue downloaded episode deletion and download next episode.
     */
    private fun onSecondReached(position: Int, duration: Int, deliberate: Boolean = false) {
        if (isLoadingEpisode.value) return
        val currentEp = currentEpisode.value ?: return
        val currentEpId = currentEp.id ?: return
        if (episodeId == -1L) return
        if (duration == 0) return

        val previousSeconds = currentEp.last_second_seen
        val previousTotalSeconds = currentEp.total_seconds
        val seconds = position * 1000L
        val totalSeconds = duration * 1000L
        // Save last second seen and mark as seen if needed
        currentEp.last_second_seen = seconds
        currentEp.total_seconds = totalSeconds

        episodePosition = seconds

        val progress = playerPreferences.progressPreference().get()
        val completed = !currentEp.seen && seconds >= totalSeconds * progress
        if (completed) currentEp.seen = true
        val historyObservation = contentSessionStore.cached(currentEpId)?.historyObservation() ?: -1
        progressCheckpointer.onProgress(
            episode = currentEp,
            episodeId = currentEpId,
            positionMs = seconds.coerceAtLeast(0),
            durationMs = totalSeconds,
            seen = currentEp.seen,
            completed = completed,
            positionChanged = seconds != previousSeconds,
            durationChanged = totalSeconds != previousTotalSeconds,
            deliberate = deliberate,
            historyObservation = historyObservation,
        ).forEach { checkpoint ->
            saveWatchingProgress(checkpoint)
        }

        val inDownloadRange = seconds.toDouble() / totalSeconds > 0.35
        if (inDownloadRange) {
            downloadNextEpisodes()
        }
    }

    private suspend fun updateEpisodeProgressOnComplete(currentEp: Episode, permitsEffects: () -> Boolean) {
        if (incognitoMode || !permitsEffects()) return
        currentEp.seen = true
        updateTrackEpisodeSeen(currentEp, permitsEffects)
        deleteEpisodeIfNeeded(currentEp, permitsEffects)

        val markDuplicateAsSeen = libraryPreferences.markDuplicateSeenEpisodeAsSeen().get()
            .contains(LibraryPreferences.MARK_DUPLICATE_EPISODE_SEEN_EXISTING)
        if (!markDuplicateAsSeen) return

        val duplicateUnseenEpisodes = currentPlaylist.value
            .mapNotNull { episode ->
                if (
                    !episode.seen &&
                    episode.isRecognizedNumber &&
                    episode.episode_number == currentEp.episode_number
                ) {
                    EpisodeUpdate(id = episode.id!!, seen = true)
                } else {
                    null
                }
            }
        duplicateUnseenEpisodes.forEach { update ->
            val session = contentSession(update.id)
            if (!permitsEffects()) return
            if (!session.completion(true, manual = false)) updateEpisode.await(update)
        }
    }

    private fun downloadNextEpisodes() {
        if (incognitoMode) return
        if (downloadAheadAmount == 0) return
        val anime = currentAnime.value ?: return

        // Only download ahead if current + next episode is already downloaded too to avoid jank
        if (getCurrentEpisodeIndex() == currentPlaylist.value.lastIndex) return
        val currentEpisode = currentEpisode.value ?: return

        val nextEpisode = currentPlaylist.value[getCurrentEpisodeIndex() + 1]
        val episodesAreDownloaded =
            EpisodeLoader.isDownload(currentEpisode.toDomainEpisode()!!, anime) &&
                EpisodeLoader.isDownload(nextEpisode.toDomainEpisode()!!, anime)

        viewModelScope.launchIO {
            if (!episodesAreDownloaded) {
                return@launchIO
            }
            val episodesToDownload = getNextEpisodes.await(anime.id, nextEpisode.id!!)
                .take(downloadAheadAmount)
            downloadManager.downloadEpisodes(anime, episodesToDownload)
        }
    }

    /**
     * Cancels the queued download of the episode being watched, if any, and returns it so
     * [onCleared] can requeue it once the player closes. Avoids downloading an episode while it's
     * being streamed.
     */
    private fun cancelQueuedDownloads(episode: Episode): AnimeDownload? {
        if (incognitoMode) return null
        return downloadManager.getQueuedDownloadOrNull(episode.id ?: return null)?.also {
            downloadManager.cancelQueuedDownloads(listOf(it))
        }
    }

    /**
     * Determines if deleting option is enabled and nth to last episode actually exists.
     * If both conditions are satisfied enqueues episode for delete
     * @param chosenEpisode current episode, which is going to be marked as seen.
     */
    private suspend fun deleteEpisodeIfNeeded(chosenEpisode: Episode, permitsEffects: () -> Boolean) {
        if (incognitoMode || !permitsEffects()) return
        // Determine which episode should be deleted and enqueue
        val currentEpisodePosition = currentPlaylist.value.indexOf(chosenEpisode)
        val removeAfterSeenSlots = downloadPreferences.removeAfterReadSlots().get()
        val episodeToDelete = currentPlaylist.value.getOrNull(
            currentEpisodePosition - removeAfterSeenSlots,
        )
        // If episode is completely seen no need to download it
        episodeToDownload = null

        // Check if deleting option is enabled and episode exists
        if (removeAfterSeenSlots != -1 && episodeToDelete != null) {
            enqueueDeleteSeenEpisodes(episodeToDelete, permitsEffects)
        }
    }

    fun saveCurrentEpisodeWatchingProgress() {
        flushWatchingProgress()
    }

    private fun flushWatchingProgress(close: Boolean = false) {
        progressCheckpointer.flush()?.let { checkpoint ->
            saveWatchingProgress(checkpoint, close = close)
        }
    }

    /**
     * Persists a captured progress checkpoint on the ordered write queue.
     */
    private fun saveWatchingProgress(
        checkpoint: PlayerProgressCheckpointer.Checkpoint,
        close: Boolean = false,
    ) {
        val itemId = checkpoint.episodeId
        val coalesceKey = if (!checkpoint.deliberate && !checkpoint.completed && checkpoint.historyActivity) {
            ProgressWriteKey(itemId)
        } else {
            null
        }
        privateProgressRequest?.let { request ->
            val cycle = privateCycles[itemId] ?: return
            val token = request.session.checkpointToken(cycle)
            contentSessionStore.launchWrite(episodeId = itemId, coalesceKey = coalesceKey) {
                privateProgressWriteMutex.withLock {
                    val valid = request.validateSelected(cycle.item) && request.session.isCurrent(cycle)
                    if (valid && token != null) {
                        request.session.checkpoint(
                            token,
                            checkpoint.positionMs,
                            checkpoint.seen,
                            deliberate = checkpoint.deliberate,
                        )
                    } else if (!close) {
                        privateProgressExpiredState.value = true
                    }
                }
            }
            return
        }
        if (contentSessionStore.cached(itemId) == null) return
        val position = Position.Milliseconds(
            checkpoint.positionMs,
            checkpoint.durationMs.takeIf { it > 0 },
        )
        contentSessionStore.launchWrite(episodeId = itemId, coalesceKey = coalesceKey) {
            val session = contentSessionStore.cached(itemId) ?: contentSession(itemId)
            val handled = session.checkpoint(
                position,
                checkpoint.seen.takeIf { it },
                checkpoint.occurredAtUtcMs,
                deliberate = checkpoint.deliberate,
                historyActivity = checkpoint.historyActivity,
                historyObservation = checkpoint.historyObservation,
            )
            if (handled) {
                contentSessionStore.propagateContinuationBasis(session)
            } else {
                try {
                    saveEpisodeProgress(
                        episodeId = itemId,
                        seen = checkpoint.seen,
                        lastSecondSeen = checkpoint.positionMs,
                        totalSeconds = checkpoint.durationMs,
                    )
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    if (checkpoint.completed) checkpoint.episode.seen = false
                    logcat(LogPriority.ERROR, e)
                    return@launchWrite
                }
                saveEpisodeHistory(itemId, checkpoint.occurredAtUtcMs)
            }
            contentSessionStore.save(itemId, session)
            if (checkpoint.completed && session.permitsEffects(Field.COMPLETION, true)) {
                updateEpisodeProgressOnComplete(checkpoint.episode) { session.permitsEffects(Field.COMPLETION, true) }
            }
        }
    }

    /**
     * Saves episode progress (last second seen and whether it's seen).
     * Public legacy fallback when there is no controlled sync scope.
     */
    private suspend fun saveEpisodeProgress(
        episodeId: Long,
        seen: Boolean,
        lastSecondSeen: Long,
        totalSeconds: Long,
    ) {
        if (!incognitoMode) {
            Injekt.get<EpisodeRepository>().updateEpisode(
                EpisodeUpdate(
                    id = episodeId,
                    seen = true.takeIf { seen },
                    lastSecondSeen = lastSecondSeen,
                    totalSeconds = totalSeconds,
                ),
            )
        }
    }

    /**
     * Saves episode last seen history if incognito mode isn't on.
     */
    private suspend fun saveEpisodeHistory(episodeId: Long, occurredAtUtcMs: Long) {
        if (!incognitoMode) {
            val seenAt = Date(occurredAtUtcMs)
            upsertHistory.await(
                AnimeHistoryUpdate(episodeId, seenAt),
            )
        }
    }

    /**
     * Bookmarks the currently active episode.
     */
    fun bookmarkEpisode(episodeId: Long?, bookmarked: Boolean) {
        val target = episodeId ?: return
        val request = privateProgressRequest
        val token = request?.let { privateCycles[target]?.let(it.session::checkpointToken) }
        if (request != null && token == null) return
        contentSessionStore.launchWrite(episodeId = target) {
            if (request != null && !privateProgressIsCurrent()) return@launchWrite
            currentPlaylist.value.firstOrNull { it.id == target }?.bookmark = bookmarked
            if (request != null) {
                val captured = requireNotNull(token)
                if (!request.validateSelected(captured.cycle.item)) {
                    if (privateProgressRequest === request) privateProgressExpiredState.value = true
                } else if (!request.session.mark(captured, bookmark = bookmarked)) {
                    request.session.marks(target)?.bookmark?.let { current ->
                        if (privateProgressRequest === request) {
                            currentPlaylist.value.firstOrNull { it.id == target }?.bookmark = current
                        }
                    }
                }
                return@launchWrite
            }
            if (!contentSession(target).bookmark(bookmarked)) {
                updateEpisode.await(EpisodeUpdate(id = target, bookmark = bookmarked))
            }
        }
    }

    /**
     * Fillermarks the currently active episode.
     */
    fun fillermarkEpisode(episodeId: Long?, fillermarked: Boolean) {
        val target = episodeId ?: return
        val request = privateProgressRequest
        val token = request?.let { privateCycles[target]?.let(it.session::checkpointToken) }
        if (request != null && token == null) return
        contentSessionStore.launchWrite(episodeId = target) {
            if (request != null && !privateProgressIsCurrent()) return@launchWrite
            currentPlaylist.value.firstOrNull { it.id == target }?.fillermark = fillermarked
            if (request != null) {
                val captured = requireNotNull(token)
                if (!request.validateSelected(captured.cycle.item)) {
                    if (privateProgressRequest === request) privateProgressExpiredState.value = true
                } else if (!request.session.mark(captured, filler = fillermarked)) {
                    request.session.marks(target)?.filler?.let { current ->
                        if (privateProgressRequest === request) {
                            currentPlaylist.value.firstOrNull { it.id == target }?.fillermark = current
                        }
                    }
                }
                return@launchWrite
            }
            if (!contentSession(target).filler(fillermarked)) {
                updateEpisode.await(EpisodeUpdate(id = target, fillermark = fillermarked))
            }
        }
    }

    fun takeScreenshot(cachePath: String, showSubtitles: Boolean): InputStream? {
        val filename = cachePath + "/${System.currentTimeMillis()}_mpv_screenshot_tmp.png"
        val subtitleFlag = if (showSubtitles) "subtitles" else "video"

        MPVLib.command(arrayOf("screenshot-to-file", filename, subtitleFlag))
        val tempFile = File(filename).takeIf { it.exists() } ?: return null
        val newFile = File("$cachePath/mpv_screenshot.png")

        newFile.delete()
        tempFile.renameTo(newFile)
        return newFile.takeIf { it.exists() }?.inputStream()
    }

    /**
     * Saves the screenshot on the pictures directory and notifies the UI of the result.
     * There's also a notification to allow sharing the image somewhere else or deleting it.
     */
    fun saveImage(imageStream: () -> InputStream, timePos: Int?) {
        val anime = currentAnime.value ?: return

        val context = Injekt.get<Application>()
        val notifier = SaveImageNotifier(context)
        notifier.onClear()

        val seconds = timePos?.let { Utils.prettyTime(it) } ?: return
        val filename = generateFilename(anime, seconds) ?: return

        // Pictures directory.
        val relativePath = DiskUtil.buildValidFilename(anime.title)

        // Copy file in background.
        viewModelScope.launchNonCancellable {
            try {
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = imageStream,
                        name = filename,
                        location = Location.Pictures(relativePath),
                    ),
                )
                notifier.onComplete(uri)
                eventChannel.send(Event.SavedImage(SaveImageResult.Success(uri)))
            } catch (e: Throwable) {
                notifier.onError(e.message)
                eventChannel.send(Event.SavedImage(SaveImageResult.Error(e)))
            }
        }
    }

    /**
     * Shares the screenshot and notifies the UI with the path of the file to share.
     * The image must be first copied to the internal partition because there are many possible
     * formats it can come from, like a zipped chapter, in which case it's not possible to directly
     * get a path to the file and it has to be decompressed somewhere first. Only the last shared
     * image will be kept so it won't be taking lots of internal disk space.
     */
    fun shareImage(imageStream: () -> InputStream, timePos: Int?) {
        val anime = currentAnime.value ?: return

        val context = Injekt.get<Application>()
        val destDir = context.cacheImageDir

        val seconds = timePos?.let { Utils.prettyTime(it) } ?: return
        val filename = generateFilename(anime, seconds) ?: return

        try {
            viewModelScope.launchIO {
                destDir.deleteRecursively()
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = imageStream,
                        name = filename,
                        location = Location.Cache,
                    ),
                )
                eventChannel.send(Event.ShareImage(uri, seconds))
            }
        } catch (e: Throwable) {
            if (permitsContentLogging) logcat(LogPriority.ERROR, e)
        }
    }

    /**
     * Sets the screenshot as art and notifies the UI of the result.
     */
    fun setAsArt(artType: ArtType, imageStream: () -> InputStream) {
        val anime = currentAnime.value ?: return
        val episode = currentEpisode.value ?: return

        viewModelScope.launchNonCancellable {
            val result = try {
                when (artType) {
                    ArtType.Cover -> anime.editCover(Injekt.get(), imageStream())
                    ArtType.Background -> anime.editBackground(Injekt.get(), imageStream())
                    ArtType.Thumbnail -> episode.editThumbnail(anime, Injekt.get(), imageStream())
                }

                if (anime.isLocal() || anime.favorite) {
                    SetAsArt.Success
                } else {
                    SetAsArt.AddToLibraryFirst
                }
            } catch (e: Exception) {
                SetAsArt.Error
            }
            eventChannel.send(Event.SetArtResult(result, artType))
        }
    }

    /**
     * Results of the save image feature.
     */
    sealed class SaveImageResult {
        class Success(val uri: Uri) : SaveImageResult()
        class Error(val error: Throwable) : SaveImageResult()
    }

    private fun updateTrackEpisodeSeen(episode: Episode, permitsEffects: () -> Boolean) {
        if (incognitoMode || !hasTrackers || !permitsEffects()) return
        if (!trackPreferences.autoUpdateTrack().get()) return

        val anime = currentAnime.value ?: return
        val context = Injekt.get<Application>()

        val episodeNumber = episode.episode_number.toDouble()
        if (!permitsEffects()) return
        viewModelScope.launchNonCancellable {
            trackEpisode.await(context, anime.id, episodeNumber)
        }
    }

    /**
     * Enqueues this [episode] to be deleted when [deletePendingEpisodes] is called. The download
     * manager handles persisting it across process deaths.
     */
    private suspend fun enqueueDeleteSeenEpisodes(episode: Episode, permitsEffects: () -> Boolean) {
        if (incognitoMode) return
        if (!episode.seen) return
        val anime = currentAnime.value ?: return
        val completedEpisode = episode.toDomainEpisode() ?: return
        val current = currentCompletedEpisode(completedEpisode, permitsEffects) {
            Injekt.get<EpisodeRepository>().getEpisodeById(it)
        } ?: return
        viewModelScope.launchNonCancellable {
            downloadManager.enqueueEpisodesToDelete(listOf(current), anime)
        }
    }

    /**
     * Deletes all the pending episodes. This operation will run in a background thread and errors
     * are ignored.
     */
    fun deletePendingEpisodes() {
        if (incognitoMode) return
        viewModelScope.launchNonCancellable {
            downloadManager.deletePendingEpisodes()
        }
    }

    /**
     * Returns the skipIntroLength used by this anime or the default one.
     */
    fun getAnimeSkipIntroLength(): Int {
        val default = gesturePreferences.defaultIntroLength().get()
        val anime = currentAnime.value ?: return default
        val skipIntroLength = anime.skipIntroLength
        val skipIntroDisable = anime.skipIntroDisable
        return when {
            skipIntroDisable -> 0
            skipIntroLength <= 0 -> default
            else -> anime.skipIntroLength
        }
    }

    /**
     * Updates the skipIntroLength for the open anime.
     */
    fun setAnimeSkipIntroLength(skipIntroLength: Long) {
        val anime = currentAnime.value ?: return
        if (!anime.favorite) return
        // Skip unnecessary database operation
        if (skipIntroLength == getAnimeSkipIntroLength().toLong()) return
        if (incognitoMode) {
            val disableFlag = if (skipIntroLength == 0L) Anime.ANIME_INTRO_DISABLE_MASK else 0L
            val updatedFlags = (
                anime.viewerFlags and Anime.ANIME_INTRO_MASK.inv() or
                    (skipIntroLength and Anime.ANIME_INTRO_MASK)
                ) and Anime.ANIME_INTRO_DISABLE_MASK.inv() or disableFlag
            _currentAnime.update { current ->
                current?.takeIf { it.id == anime.id }?.copy(viewerFlags = updatedFlags) ?: current
            }
            return
        }
        viewModelScope.launchIO {
            setAnimeViewerFlags.awaitSetSkipIntroLength(anime.id, skipIntroLength)
            _currentAnime.update { _ -> getAnime.await(anime.id) }
        }
    }

    internal fun seedSessionForTest(
        anime: Anime,
        episode: Episode? = null,
        incognito: Boolean,
    ) {
        privateOrigin = incognito
        _currentAnime.value = anime
        _currentEpisode.value = episode
    }

    /**
     * Generate a filename for the given [anime] and [timePos]
     */
    private fun generateFilename(
        anime: Anime,
        timePos: String,
    ): String? {
        val episode = currentEpisode.value ?: return null
        val filenameSuffix = " - $timePos"
        return DiskUtil.buildValidFilename(
            "${anime.title} - ${episode.name}".takeBytes(
                DiskUtil.MAX_FILE_NAME_BYTES - filenameSuffix.byteSize(),
            ),
        ) + filenameSuffix
    }

    /**
     * Returns the response of the AniSkipApi for this episode.
     * just works if tracking is enabled.
     */
    suspend fun aniSkipResponse(playerDuration: Int?): List<TimeStamp>? {
        if (incognitoMode) return null
        val animeId = currentAnime.value?.id ?: return null
        val trackerManager = Injekt.get<TrackerManager>()
        var malId: Long?
        val episodeNumber = currentEpisode.value?.episode_number?.toInt() ?: return null
        if (getTracks.await(animeId).isEmpty()) {
            if (permitsContentLogging) logcat { "AniSkip: No tracks found for anime $animeId" }
            return null
        }

        getTracks.await(animeId).map { track ->
            val tracker = trackerManager.get(track.trackerId)
            malId = when (tracker) {
                is MyAnimeList -> track.remoteId
                is Anilist -> AniSkipApi().getMalIdFromAL(track.remoteId)
                else -> null
            }
            val duration = playerDuration ?: return null
            return malId?.let {
                AniSkipApi().getResult(it.toInt(), episodeNumber, duration.toLong())
            }
        }
        return null
    }

    val introSkipEnabled = playerPreferences.enableSkipIntro().get()
    private val autoSkip = playerPreferences.autoSkipIntro().get()
    private val netflixStyle = playerPreferences.enableNetflixStyleIntroSkip().get()

    private val defaultWaitingTime = playerPreferences.waitingTimeIntroSkip().get()
    var waitingSkipIntro = defaultWaitingTime

    fun setChapter(position: Float) {
        getCurrentChapter(position)?.let { (chapterIndex, chapter) ->
            if (currentChapter.value != chapter) {
                _currentChapter.update { _ -> chapter }
            }

            if (!introSkipEnabled) {
                return
            }

            if (chapter.chapterType == ChapterType.Other) {
                _skipIntroText.update { _ -> null }
                waitingSkipIntro = defaultWaitingTime
            } else {
                val nextChapterPos = chapters.value.getOrNull(chapterIndex + 1)?.start ?: pos.value

                if (netflixStyle) {
                    // show a toast with the seconds before the skip
                    if (waitingSkipIntro == defaultWaitingTime) {
                        activity.showToast(
                            "Skip Intro: ${activity.stringResource(
                                AYMR.strings.player_aniskip_dontskip_toast,
                                chapter.name,
                                waitingSkipIntro,
                            )}",
                        )
                    }
                    showSkipIntroButton(chapter, nextChapterPos, waitingSkipIntro)
                    waitingSkipIntro--
                } else if (autoSkip) {
                    seekToWithText(
                        seekValue = nextChapterPos.toInt(),
                        text = activity.stringResource(AYMR.strings.player_intro_skipped, chapter.name),
                    )
                } else {
                    updateSkipIntroButton(chapter.chapterType)
                }
            }
        }
    }

    private fun updateSkipIntroButton(chapterType: ChapterType) {
        val skipButtonString = chapterType.getStringRes()

        _skipIntroText.update { _ ->
            skipButtonString?.let {
                activity.stringResource(
                    AYMR.strings.player_skip_action,
                    activity.stringResource(skipButtonString),
                )
            }
        }
    }

    private fun showSkipIntroButton(chapter: IndexedSegment, nextChapterPos: Float, waitingTime: Int) {
        if (waitingTime > -1) {
            if (waitingTime > 0) {
                _skipIntroText.update { _ -> activity.stringResource(AYMR.strings.player_aniskip_dontskip) }
            } else {
                seekToWithText(
                    seekValue = nextChapterPos.toInt(),
                    text = activity.stringResource(AYMR.strings.player_aniskip_skip, chapter.name),
                )
            }
        } else {
            // when waitingTime is -1, it means that the user cancelled the skip
            updateSkipIntroButton(chapter.chapterType)
        }
    }

    fun onSkipIntro() {
        getCurrentChapter()?.let { (chapterIndex, chapter) ->
            // this stops the counter
            if (waitingSkipIntro > 0 && netflixStyle) {
                waitingSkipIntro = -1
                return
            }

            val nextChapterPos = chapters.value.getOrNull(chapterIndex + 1)?.start ?: pos.value

            seekToWithText(
                seekValue = nextChapterPos.toInt(),
                text = activity.stringResource(AYMR.strings.player_aniskip_skip, chapter.name),
            )
        }
    }

    private fun getCurrentChapter(position: Float? = null): IndexedValue<IndexedSegment>? {
        return chapters.value.withIndex()
            .filter { it.value.start <= (position ?: pos.value) }
            .maxByOrNull { it.value.start }
    }

    fun setPrimaryCustomButtonTitle(button: CustomButton) {
        _primaryButtonTitle.update { _ -> button.name }
    }

    sealed class Event {
        data class SetArtResult(val result: SetAsArt, val artType: ArtType) : Event()
        data class SavedImage(val result: SaveImageResult) : Event()
        data class ShareImage(val uri: Uri, val seconds: String) : Event()
    }
}

fun CustomButton.execute() {
    MPVLib.command(arrayOf("script-message", "call_button_$id"))
}

fun CustomButton.executeLongPress() {
    MPVLib.command(arrayOf("script-message", "call_button_${id}_long"))
}

fun Float.normalize(inMin: Float, inMax: Float, outMin: Float, outMax: Float): Float {
    return (this - inMin) * (outMax - outMin) / (inMax - inMin) + outMin
}

internal class PlayerContentSessionStore(
    private val writes: LocalContentWriteQueue,
    private val openSession: suspend (episodeId: Long, resumeToken: String?) -> ContentSession,
    private val readResumeToken: (Long) -> String?,
    private val writeResumeToken: (Long, String?) -> Unit,
    private val clearResumeToken: (Long) -> Unit = { writeResumeToken(it, null) },
) {
    private val sessions = ConcurrentHashMap<Long, ContentSession>()
    private val inFlightWrites = ConcurrentHashMap<Long, Int>()
    private val mutex = Mutex()
    private var latestContinuationBasis: Set<String>? = null

    @Volatile
    private var protectedEpisodeIds: Set<Long>? = null

    fun cached(episodeId: Long): ContentSession? = sessions[episodeId]

    fun launchWrite(
        episodeId: Long,
        coalesceKey: Any? = null,
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        markWriteStarted(episodeId)
        var registered = false
        return try {
            val job = writes.launch(coalesceKey = coalesceKey, block = block)
            job.invokeOnCompletion { markWriteFinished(episodeId) }
            registered = true
            job
        } finally {
            if (!registered) markWriteFinished(episodeId)
        }
    }

    fun evictOutside(keepIds: Set<Long>): Job {
        val protected = keepIds.toSet()
        protectedEpisodeIds = protected
        return writes.launch {
            evictIdleLocked(protected)
        }
    }

    private fun markWriteStarted(episodeId: Long) {
        inFlightWrites.merge(episodeId, 1, Int::plus)
    }

    private fun markWriteFinished(episodeId: Long) {
        val remaining = inFlightWrites.compute(episodeId) { _, count ->
            val next = (count ?: 0) - 1
            if (next > 0) next else null
        }
        if (remaining == null) {
            val keepIds = protectedEpisodeIds
            if (keepIds != null && episodeId !in keepIds && sessions.containsKey(episodeId)) {
                evictOutside(keepIds)
            }
        }
    }

    private fun hasInFlightWrite(episodeId: Long): Boolean = (inFlightWrites[episodeId] ?: 0) > 0

    private suspend fun evictIdleLocked(fallbackKeepIds: Set<Long>) = mutex.withLock {
        val keepIds = protectedEpisodeIds ?: fallbackKeepIds
        for ((id, session) in sessions.entries.toList()) {
            if (id in keepIds || session.isPrivate || hasInFlightWrite(id)) continue
            if (sessions.remove(id, session)) {
                session.close()
                clearResumeToken(id)
            }
        }
    }

    suspend fun getOrOpen(episodeId: Long): ContentSession = mutex.withLock {
        val existing = sessions[episodeId]
        if (existing != null) {
            latestContinuationBasis?.let(existing::adoptContinuationBasis)
            return@withLock existing
        }
        val resumeToken = readResumeToken(episodeId)
        openSession(episodeId, resumeToken).also { session ->
            if (resumeToken != null) {
                latestContinuationBasis?.let(session::adoptContinuationBasis)
            } else if (latestContinuationBasis == null) {
                session.currentContinuationBasis().takeIf { it.isNotEmpty() }?.let {
                    latestContinuationBasis = it
                }
            }
            save(episodeId, session)
            sessions[episodeId] = session
        }
    }

    suspend fun openSerialized(episodeId: Long): ContentSession {
        val result = CompletableDeferred<ContentSession>()
        val job = launchWrite(episodeId) {
            try {
                result.complete(getOrOpen(episodeId))
            } catch (e: Throwable) {
                result.completeExceptionally(e)
                if (e is CancellationException) throw e
            }
        }
        job.invokeOnCompletion { cause ->
            if (!result.isCompleted) {
                result.completeExceptionally(cause ?: CancellationException("Content write queue closed"))
            }
        }
        return result.await()
    }

    suspend fun propagateContinuationBasis(source: ContentSession) {
        val latest = source.currentContinuationBasis()
        if (latest.isEmpty()) return
        mutex.withLock {
            latestContinuationBasis = latest
            sessions.forEach { (id, sibling) ->
                if (sibling !== source) {
                    sibling.adoptContinuationBasis(latest)
                    save(id, sibling)
                }
            }
        }
    }

    fun save(episodeId: Long, session: ContentSession) {
        if (!session.isPrivate) {
            writeResumeToken(episodeId, session.resumeToken())
        }
    }

    fun resetImmediate() {
        protectedEpisodeIds = null
        sessions.values.forEach { it.close() }
        sessions.clear()
        latestContinuationBasis = null
    }

    suspend fun closeAll() {
        mutex.withLock {
            protectedEpisodeIds = null
            sessions.values.forEach { it.close() }
            sessions.clear()
            latestContinuationBasis = null
        }
    }
}
