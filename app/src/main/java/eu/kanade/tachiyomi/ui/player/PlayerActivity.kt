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
 * Code is a mix between PlayerActivity from mpvKt and the former
 * PlayerActivity from Aniyomi.
 */

package eu.kanade.tachiyomi.ui.player

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Rational
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.core.graphics.Insets
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import aniyomi.core.common.torrent.TorrentPreferences
import aniyomi.core.common.torrent.TorrentServerApi
import aniyomi.core.common.torrent.TorrentServerUtils
import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.ContentContinuation
import eu.kanade.domain.sync.PrivateProgressLaunches
import eu.kanade.presentation.theme.TachiyomiTheme
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SerializableHoster.Companion.serialize
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.torrent.service.TorrentServerService
import eu.kanade.tachiyomi.databinding.PlayerLayoutBinding
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.ui.base.delegate.scopedSecureIncognitoFlow
import eu.kanade.tachiyomi.ui.player.controls.LocalPlayerSessionPreferences
import eu.kanade.tachiyomi.ui.player.controls.PlayerControls
import eu.kanade.tachiyomi.ui.player.settings.AdvancedPlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.utils.ChapterUtils
import eu.kanade.tachiyomi.ui.player.utils.ChapterUtils.Companion.getStringRes
import eu.kanade.tachiyomi.ui.player.utils.PlaybackHealth
import eu.kanade.tachiyomi.util.system.powerManager
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchUI
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.custombuttons.model.CustomButton
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.ceil
import kotlin.math.floor

class PlayerActivity : BaseActivity() {
    private val viewModelDelegate =
        viewModels<PlayerViewModel>(factoryProducer = { PlayerViewModelProviderFactory(this) })
    private val viewModel by viewModelDelegate
    private val binding by lazy { PlayerLayoutBinding.inflate(layoutInflater) }
    private val playerObserver by lazy { PlayerObserver(this) { viewModel.permitsContentLogging } }
    val player by lazy { binding.player }
    val windowInsetsController by lazy { WindowCompat.getInsetsController(window, window.decorView) }
    val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    private var mediaSession: MediaSession? = null
    private val sessionState = PlayerSessionState()
    private var replacingProgressSession = false
    private var playerInitialized = false
    private var playerReady = false
    private var initialPrivateRequest: PrivateProgressLaunches.Request? = null
    private var nativeContext: MpvPlaybackContexts.Context? = null
    private var nativeLease: PlayerNativeLifetime.Lease? = null
    private val nativeWork = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var nativeSelection: PlayerNativeLaunchSelection.Selection? = null
    private var retainedNativePrivate: Boolean? = null
    private var nativeBootstrap: Job? = null
    private val videoLoadGate by lazy {
        PlayerVideoLoadGate(
            beginLoad = player::beginVideoLoad,
            enqueue = player::submitVideoLoad,
            canRun = { player.isSurfaceReady && !player.isExiting },
            launchValidation = { action -> lifecycleScope.launch { action() } },
        )
    }
    private val surfaceActions = PlayerSurfaceActions {
        playerReady &&
            player.isSurfaceReady &&
            !player.isExiting &&
            !replacingProgressSession &&
            !isFinishing &&
            !isDestroyed
    }
    private val playbackHealth = PlaybackHealth()
    private val gesturePreferences: GesturePreferences by lazy { viewModel.gesturePreferences }
    private val playerPreferences: PlayerPreferences by lazy { viewModel.playerPreferences }
    private val audioPreferences: AudioPreferences = Injekt.get()
    private val advancedPlayerPreferences: AdvancedPlayerPreferences = Injekt.get()
    private val networkPreferences: NetworkPreferences = Injekt.get()
    private val storageManager: StorageManager = Injekt.get()
    private val torrentServerApi: TorrentServerApi = Injekt.get()
    private val torrentServerUtils: TorrentServerUtils = Injekt.get()
    private val torrentPreferences: TorrentPreferences = Injekt.get()
    private val basePreferences: BasePreferences = Injekt.get()
    private val sourcePreferences: SourcePreferences = Injekt.get()
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get()
    private val secureSourceId = MutableStateFlow<Long?>(null)

    private fun intentSourceId(): Long? = intent
        .takeIf { it.hasExtra(EXTRA_SOURCE_ID) }
        ?.getLongExtra(EXTRA_SOURCE_ID, -1L)
        ?.takeIf { it >= 0L }

    private var audioFocusRequest: AudioFocusRequestCompat? = null
    private var restoreAudioFocus: () -> Unit = {}

    private var pipRect: Rect? = null
    private val isPipSupported
        get() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    val isPipSupportedAndEnabled
        get() = isPipSupported && playerPreferences.enablePip().get()

    private var pipReceiver: BroadcastReceiver? = null

    private val noisyReceiver = object : BroadcastReceiver() {
        var initialized = false
        override fun onReceive(context: Context?, intent: Intent?) {
            if (playerReady && intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                viewModel.pause()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    companion object {
        const val EXTRA_SOURCE_ID = "source_id"

        fun newIntent(
            context: Context,
            animeId: Long?,
            episodeId: Long?,
            hostList: List<Hoster>? = null,
            hostIndex: Int? = null,
            vidIndex: Int? = null,
            continuation: String? = null,
            sourceId: Long? = null,
        ): Intent {
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra("animeId", animeId)
                putExtra("episodeId", episodeId)
                continuation?.let { putExtra(ContentContinuation.EXTRA, it) }
                hostIndex?.let { putExtra("hostIndex", it) }
                vidIndex?.let { putExtra("vidIndex", it) }
                hostList?.let { putExtra("hostList", it.serialize()) }
                sourceId?.let { putExtra(EXTRA_SOURCE_ID, it) }
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }

        internal const val MPV_DIR = "mpv"
        private const val MPV_FONTS_DIR = "fonts"
        private const val MPV_SCRIPTS_DIR = "scripts"
        private const val MPV_SCRIPTS_OPTS_DIR = "script-opts"
        private const val MPV_SHADERS_DIR = "shaders"
        private const val NATIVE_PRIVATE_ORIGIN = "native_private_origin"
        private const val NATIVE_REPLACED_INTENT = "native_replaced_intent"
        private val nativeLifetime = PlayerNativeLifetime(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        replacingProgressSession = true
        surfaceActions.close()
        nativeBootstrap?.cancel()
        nativeContext?.close()
        if (playerInitialized) player.clearPendingVideoLoad()
        viewModelStore.clear()
        recreate()
    }

    private fun handlePlaybackIntent(intent: Intent, initial: Boolean) {
        val request = if (intent.action == PrivateProgressLaunches.ACTION) {
            initialPrivateRequest.also { initialPrivateRequest = null }
                ?: PrivateProgressLaunches.consume(Stack.ANIME)
                ?: viewModel.privateProgressLaunch?.takeIf { initial && viewModel.privateProgressIsCurrent() }
                ?: run {
                    finish()
                    return
                }
        } else {
            null
        }
        if (request != null && viewModel.privateProgressLaunch !== request) viewModel.attachPrivateProgress(request)
        val animeId = request?.titleId ?: intent.extras?.getLong("animeId") ?: -1
        val episodeId = if (request != null) {
            viewModel.privateProgressItemId ?: request.itemId
        } else {
            viewModel.continuationEpisodeId(
                intent.extras?.getLong("episodeId") ?: -1,
                intent.getStringExtra(ContentContinuation.EXTRA),
            ) ?: run {
                toast(AYMR.strings.content_session_refresh_required)
                finish()
                return
            }
        }
        val hostList = intent.extras?.getString("hostList") ?: ""
        val hostIndex = intent.extras?.getInt("hostIndex") ?: -1
        val vidIndex = intent.extras?.getInt("vidIndex") ?: -1
        if (animeId == -1L || episodeId == -1L) {
            finish()
            return
        }
        NotificationReceiver.dismissNotification(
            this,
            animeId.hashCode(),
            Notifications.ID_NEW_EPISODES,
            LibraryUpdateType.ANIME.notificationTag(animeId),
        )

        resetMediaSession()
        player.clearPendingVideoLoad()
        viewModel.cancelStallWatchdog()
        viewModel.saveCurrentEpisodeWatchingProgress()
        viewModel.preparePlaybackRequest(episodeId)

        nativeWork.launch {
            viewModel.updateIsLoadingEpisode(true)
            viewModel.updateIsLoadingHosters(true)

            val initResult = viewModel.init(
                animeId,
                episodeId,
                hostList,
                hostIndex,
                vidIndex,
                intent.getStringExtra(ContentContinuation.EXTRA),
            )
            ensureActive()
            if (isDestroyed || isFinishing || replacingProgressSession) return@launch
            if (!initResult.second.getOrDefault(false)) {
                val exception = initResult.second.exceptionOrNull() ?: IllegalStateException(
                    "Unknown error",
                )
                withUIContext {
                    setInitialEpisodeError(exception)
                }
                return@launch
            }
            viewModel.updateIsLoadingHosters(false)

            lifecycleScope.launch {
                viewModel.loadHosters(
                    source = viewModel.currentSource.value!!,
                    hosterList = initResult.first.hosterList ?: emptyList(),
                    hosterIndex = initResult.first.videoIndex.first,
                    videoIndex = initResult.first.videoIndex.second,
                )
            }
        }

        setIntent(intent)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        secureSourceId.value = intentSourceId()
        registerSecureActivity(
            activity = this,
            incognitoFlow = scopedSecureIncognitoFlow(
                sourceIdFlow = secureSourceId,
                subscribeIncognito = getIncognitoState::subscribe,
                basePreferences = basePreferences,
                incognitoExtensionsFlow = sourcePreferences.incognitoAnimeExtensions().changes(),
                alwaysIncognitoWhenUnresolved = intent.action == PrivateProgressLaunches.ACTION,
            ),
        )
        super.onCreate(savedInstanceState)

        if (intent.action == PrivateProgressLaunches.ACTION) {
            initialPrivateRequest = PrivateProgressLaunches.consume(Stack.ANIME)
            initialPrivateRequest?.session?.sourceId?.let { secureSourceId.value = it }
        }
        val restoredOrigin = PlayerNativeLaunchSelection.restoreOrigin(
            hasState = savedInstanceState?.isEmpty == false,
            privateOrigin = savedInstanceState?.takeIf { it.containsKey(NATIVE_PRIVATE_ORIGIN) }
                ?.getBoolean(NATIVE_PRIVATE_ORIGIN),
            replacedIntent = savedInstanceState?.getBoolean(NATIVE_REPLACED_INTENT) == true,
        )
        retainedNativePrivate = restoredOrigin.privateOrigin
        val launchIntent = intent
        nativeBootstrap = lifecycleScope.launch {
            val selection = try {
                val repository = Injekt.get<AnimeRepository>()
                val privacy = Injekt.get<GetAnimeIncognitoState>()
                PlayerNativeLaunchSelection.resolve(
                    temporary = launchIntent.action == PrivateProgressLaunches.ACTION,
                    titleId = launchIntent.getLongExtra("animeId", -1),
                    retainedPrivate = retainedNativePrivate,
                    readIdentity = { id ->
                        withContext(Dispatchers.IO) {
                            repository.getAnimeById(id).let {
                                PlayerNativeLaunchSelection.Identity(it.id, it.source, it.url)
                            }
                        }
                    },
                    isPrivate = privacy::await,
                    ambiguousRestoredState = restoredOrigin.ambiguous,
                )
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                null
            }
            if (isDestroyed || isFinishing || replacingProgressSession || intent !== launchIntent) return@launch
            if (selection == null || !selection.isCurrent) {
                finish()
                return@launch
            }
            val lease = nativeLifetime.acquire(timeoutMillis = 5_000)
            if (lease == null) {
                if (!isDestroyed && !isFinishing && !replacingProgressSession) {
                    toast(AYMR.strings.player_previous_playback_closing)
                    finish()
                }
                return@launch
            }
            var handedOff = false
            try {
                lifecycle.withResumed {
                    if (isDestroyed || isFinishing || replacingProgressSession || intent !== launchIntent) {
                        return@withResumed
                    }
                    if (!selection.isCurrent) {
                        finish()
                        return@withResumed
                    }
                    nativeLease = lease
                    handedOff = true
                    nativeSelection = selection
                    selection.identity?.sourceId?.let { secureSourceId.value = it }
                    initializePlayer()
                    observeNativeOrigin()
                }
            } finally {
                if (!handedOff) lease.release()
            }
        }
    }

    private fun initializePlayer() {
        val selection = nativeSelection ?: return
        if (!selection.isCurrent || !setupPlayerMPV(selection.isPrivate)) {
            finish()
            return
        }
        setContentView(binding.root)
        viewModel.attachActivity(this)
        viewModel.attachNativeOrigin(selection.isPrivate)
        if (intent.action == PrivateProgressLaunches.ACTION) {
            val request = initialPrivateRequest?.takeIf { it.isCurrent }
                ?: viewModel.privateProgressLaunch?.takeIf { viewModel.privateProgressIsCurrent() }
            if (request == null) {
                finish()
                return
            }
            if (viewModel.privateProgressLaunch !== request) viewModel.attachPrivateProgress(request)
            initialPrivateRequest = request
        }
        playerReady = true
        setupPlayerAudio()
        setupMediaSession()
        setupPlayerOrientation()
        setupPlayerLayout()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) applyStartedPlayerLayout()

        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            runOnUiThread {
                toast(throwable.message)
            }
            if (viewModel.permitsContentLogging) logcat(LogPriority.ERROR, throwable)
            finish()
        }

        viewModel.eventFlow
            .onEach { event ->
                when (event) {
                    is PlayerViewModel.Event.SavedImage -> {
                        onSaveImageResult(event.result)
                    }
                    is PlayerViewModel.Event.ShareImage -> {
                        onShareImageResult(event.uri, event.seconds)
                    }
                    is PlayerViewModel.Event.SetArtResult -> {
                        onSetAsArtResult(event.result, event.artType)
                    }
                }
            }
            .launchIn(lifecycleScope)

        val sessionPreferences = viewModel.activeSessionPreferences()
        binding.controls.setContent {
            TachiyomiTheme {
                CompositionLocalProvider(LocalPlayerSessionPreferences provides sessionPreferences) {
                    PlayerControls(
                        viewModel = viewModel,
                        onBackPress = {
                            if (playerReady &&
                                player.isSurfaceReady &&
                                !player.isExiting &&
                                isPipSupportedAndEnabled &&
                                player.paused == false &&
                                playerPreferences.pipOnExit().get()
                            ) {
                                tryEnterPictureInPicture()
                            } else {
                                finish()
                            }
                        },
                        modifier = Modifier.onGloballyPositioned {
                            pipRect = run {
                                val boundsInWindow = it.boundsInWindow()
                                Rect(
                                    boundsInWindow.left.toInt(),
                                    boundsInWindow.top.toInt(),
                                    boundsInWindow.right.toInt(),
                                    boundsInWindow.bottom.toInt(),
                                )
                            }
                        },
                    )
                }
            }
        }

        viewModel.currentAnime
            .map { it?.source }
            .filterNotNull()
            .distinctUntilChanged()
            .onEach { secureSourceId.value = it }
            .launchIn(lifecycleScope)

        viewModel.privateProgressExpired.onEach { if (it) finish() }.launchIn(lifecycleScope)
        handlePlaybackIntent(this.intent, initial = true)
    }

    override fun onDestroy() {
        surfaceActions.close()
        val nativeWorkJob = nativeWork.coroutineContext.job
        nativeWorkJob.cancel()
        nativeContext?.close()
        val lease = nativeLease
        nativeLease = null
        if (!playerInitialized) {
            lease?.release()
            super.onDestroy()
            return
        }
        playerReady = false
        if (viewModelDelegate.isInitialized()) viewModel.cancelPlaybackCallbacks()
        player.isExiting = true
        player.clearPendingVideoLoad()
        player.onSurfaceReady = null

        audioFocusRequest?.let {
            AudioManagerCompat.abandonAudioFocusRequest(audioManager, it)
        }
        audioFocusRequest = null

        mediaSession?.let {
            it.setCallback(null)
            it.isActive = false
            it.release()
            mediaSession = null
        }

        if (noisyReceiver.initialized) {
            unregisterReceiver(noisyReceiver)
            noisyReceiver.initialized = false
        }
        pipReceiver?.let { unregisterReceiver(it) }
        pipReceiver = null

        MPVLib.removeLogObserver(playerObserver)
        MPVLib.removeObserver(playerObserver)
        player.holder.removeCallback(player)
        val server = if (viewModelDelegate.isInitialized()) {
            (viewModel.currentSource.value as? AnimeHttpSource)?.server
        } else {
            null
        }
        super.onDestroy()
        // Keep the process-wide player reserved until native I/O finishes closing.
        checkNotNull(lease).destroyInBackground {
            nativeWorkJob.join()
            MPVLib.destroy()
            if (server?.isRunning() == true) server.stop()
        }
    }

    override fun onPause() {
        if (!playerReady) {
            super.onPause()
            return
        }
        viewModel.saveCurrentEpisodeWatchingProgress()

        if (isInPictureInPictureMode) {
            super.onPause()
            return
        }

        val surfaceReady = player.isSurfaceReady
        if (surfaceReady) {
            sessionState.paused = true
            sessionState.loading = false
            sessionState.positionSeconds = player.timePos?.toLong() ?: sessionState.positionSeconds
            updateMediaSessionState()
        }
        player.isExiting = true
        if (isFinishing) {
            viewModel.deletePendingEpisodes()
            if (surfaceReady) MPVLib.command(arrayOf("stop"))
        } else if (surfaceReady) {
            viewModel.pause()
        }

        super.onPause()
    }

    override fun onStop() {
        if (!playerReady) {
            super.onStop()
            return
        }
        window.attributes.screenBrightness.let {
            if (!viewModel.isIncognito && playerPreferences.rememberPlayerBrightness().get() && it != -1f) {
                playerPreferences.playerBrightnessValue().set(it)
            }
        }

        if (isInPictureInPictureMode && powerManager.isInteractive) {
            viewModel.deletePendingEpisodes()
        }

        super.onStop()
    }

    override fun onUserLeaveHint() {
        if (!playerReady || !player.isSurfaceReady || player.isExiting) {
            super.onUserLeaveHint()
            return
        }
        if (isPipSupportedAndEnabled && player.paused == false && playerPreferences.pipOnExit().get()) {
            tryEnterPictureInPicture()
        }
        super.onUserLeaveHint()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!playerReady || !player.isSurfaceReady || player.isExiting) {
            super.onBackPressed()
            return
        }
        if (isPipSupportedAndEnabled && player.paused == false && playerPreferences.pipOnExit().get()) {
            if (viewModel.sheetShown.value == Sheets.None &&
                viewModel.panelShown.value == Panels.None &&
                viewModel.dialogShown.value == Dialogs.None
            ) {
                tryEnterPictureInPicture()
            }
        } else {
            super.onBackPressed()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!playerReady) return
        applyStartedPlayerLayout()
    }

    private fun applyStartedPlayerLayout() {
        updatePipParams()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding.root.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LOW_PROFILE
        windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
        windowInsetsController.hide(WindowInsetsCompat.Type.navigationBars())
        windowInsetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (playerPreferences.playerFullscreen().get()) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
                }
            }
        }

        ViewCompat.requestApplyInsets(binding.root)

        if (playerPreferences.rememberPlayerBrightness().get()) {
            playerPreferences.playerBrightnessValue().get().let {
                if (it != -1f) viewModel.changeBrightnessTo(it)
            }
        }
    }

    private fun setupPlayerLayout() {
        player.onSurfaceReady = ::applyReadyPlayerLayout
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            // Android 15+ ignores NEVER for non-floating windows; reserve the cutout ourselves.
            val avoidCutout = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                !playerPreferences.playerFullscreen().get() &&
                !isInPictureInPictureMode
            val cutout = if (avoidCutout) insets.getInsets(WindowInsetsCompat.Type.displayCutout()) else Insets.NONE
            view.updatePadding(cutout.left, cutout.top, cutout.right, cutout.bottom)
            if (avoidCutout) {
                WindowInsetsCompat.Builder(insets)
                    .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.NONE)
                    .setDisplayCutout(null)
                    .build()
            } else {
                insets
            }
        }
        player.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                applyVideoAspect()
            }
        }
    }

    private fun applyReadyPlayerLayout() {
        if (!playerReady ||
            !player.isSurfaceReady ||
            player.isExiting ||
            replacingProgressSession ||
            isFinishing ||
            isDestroyed
        ) {
            return
        }
        surfaceActions.flush()
        applyVideoAspect()
        updatePipParams()
    }

    private fun applyVideoAspect() {
        if (player.isSurfaceReady &&
            !player.isExiting &&
            !isInPictureInPictureMode &&
            player.width > 0 &&
            player.height > 0
        ) {
            viewModel.changeVideoAspect(viewModel.videoAspect.value)
        }
    }

    private fun executeMPVCommand(commands: Array<String>) {
        if (!player.isExiting) {
            MPVLib.command(commands)
        }
    }

    private fun UniFile.writeText(text: String) {
        this.openOutputStream().use {
            it.write(text.toByteArray())
        }
    }

    private fun setupPlayerMPV(privateMode: Boolean): Boolean {
        val logLevel = if (networkPreferences.verboseLogging().get()) "info" else "warn"

        val mpvDir = UniFile.fromFile(applicationContext.filesDir)!!.createDirectory(MPV_DIR)!!

        // The ViewModel reads native properties, so select the mode before creating it.
        val temporary = privateMode
        val context = MpvPlaybackContexts.begin(temporary) {
            nativeSelection?.isCurrent == true && !replacingProgressSession
        }
        nativeContext = context
        if (!context.isCurrent) return false
        var publicConfigured = temporary
        TemporaryMpvConfiguration.configure(temporary, configurePublicFiles = {
            publicConfigured = context.customize {
                val mpvConfFile = mpvDir.createFile("mpv.conf")!!
                advancedPlayerPreferences.mpvConf().get().let { mpvConfFile.writeText(it) }
                val mpvInputFile = mpvDir.createFile("input.conf")!!
                advancedPlayerPreferences.mpvInput().get().let { mpvInputFile.writeText(it) }
                copyUserFiles(mpvDir)
            }
        }, option = { _, _ -> })
        if (!publicConfigured || !context.isCurrent) return false
        copyAssets(mpvDir)
        if (!context.isCurrent) return false

        MPVLib.setOptionString("sub-ass-force-margins", "yes")
        MPVLib.setOptionString("sub-use-margins", "yes")

        player.temporaryPrivateProgress = temporary
        if (!context.isCurrent) return false
        player.initialize(
            configDir = mpvDir.filePath!!,
            cacheDir = applicationContext.cacheDir.path,
            logLvl = logLevel,
        )
        playerInitialized = true
        if (!context.isCurrent) return false
        if (!temporary) copyFontsDirectory(mpvDir)
        MPVLib.addLogObserver(playerObserver)
        MPVLib.addObserver(playerObserver)
        return true
    }

    internal fun permitsNativeTarget(titleId: Long, sourceId: Long, url: String): Boolean =
        nativeSelection?.matches(titleId, sourceId, url) == true && !replacingProgressSession

    private fun observeNativeOrigin() {
        ContentSessions.providerChanges.onEach {
            if (nativeSelection?.isCurrent != true) {
                nativeContext?.close()
                finish()
            }
        }.launchIn(lifecycleScope)
        val initialIncognito = nativeSelection?.isPrivate ?: return
        val identity = nativeSelection?.identity
        lifecycleScope.launch {
            try {
                val sourceId = identity?.sourceId
                    ?: viewModel.privateProgressLaunch?.session?.sourceId
                    ?: initialPrivateRequest?.session?.sourceId
                    ?: intentSourceId()
                    ?: viewModel.currentAnime.map { it?.source }.filterNotNull().first()
                getIncognitoState.subscribe(sourceId)
                    .distinctUntilChanged()
                    .collect { currentIncognito ->
                        if (currentIncognito != initialIncognito) {
                            nativeContext?.close()
                            finish()
                        }
                    }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                nativeContext?.close()
                finish()
            }
        }
        if (identity == null) return
        lifecycleScope.launch {
            try {
                Injekt.get<AnimeRepository>().getAnimeByIdAsFlow(identity.titleId).collect {
                    if (!ContentPrivacyBoundary.isChanging && !permitsNativeTarget(it.id, it.source, it.url)) {
                        nativeContext?.close()
                        finish()
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                nativeContext?.close()
                finish()
            }
        }
    }

    private fun permitsCustomization(context: MpvPlaybackContexts.Context): Boolean =
        !isDestroyed && !isFinishing && !replacingProgressSession && playerInitialized && context.permitsCustomization

    private fun copyUserFiles(mpvDir: UniFile) {
        // First, delete all present scripts
        val scriptsDir = { mpvDir.createDirectory(MPV_SCRIPTS_DIR) }
        val scriptOptsDir = { mpvDir.createDirectory(MPV_SCRIPTS_OPTS_DIR) }
        val shadersDir = { mpvDir.createDirectory(MPV_SHADERS_DIR) }

        scriptsDir()?.delete()
        scriptOptsDir()?.delete()
        shadersDir()?.delete()

        // Then, copy the user files from the Aniyomi directory
        if (advancedPlayerPreferences.mpvUserFiles().get()) {
            storageManager.getScriptsDirectory()?.listFiles()?.forEach { file ->
                val outFile = scriptsDir()?.createFile(file.name)
                outFile?.let {
                    file.openInputStream().use { input ->
                        it.openOutputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
            storageManager.getScriptOptsDirectory()?.listFiles()?.forEach { file ->
                val outFile = scriptOptsDir()?.createFile(file.name)
                outFile?.let {
                    file.openInputStream().use { input ->
                        it.openOutputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
            storageManager.getShadersDirectory()?.listFiles()?.forEach { file ->
                val outFile = shadersDir()?.createFile(file.name)
                outFile?.let {
                    file.openInputStream().use { input ->
                        it.openOutputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }

        // Copy over the bridge file
        val luaFile = scriptsDir()?.createFile("aniyomi.lua")
        luaFile?.openOutputStream()?.bufferedWriter()?.use { scriptLua ->
            assets.open("aniyomi.lua").bufferedReader().use { scriptLua.write(it.readText()) }
        }
    }

    private fun copyAssets(mpvDir: UniFile) {
        val assetManager = this.assets
        val files = arrayOf("subfont.ttf", "cacert.pem")
        for (filename in files) {
            var ins: InputStream? = null
            var out: OutputStream? = null
            try {
                ins = assetManager.open(filename, AssetManager.ACCESS_STREAMING)
                val outFile = mpvDir.createFile(filename)!!
                // Note that .available() officially returns an *estimated* number of bytes available
                // this is only true for generic streams, asset streams return the full file size
                if (outFile.length() == ins.available().toLong()) {
                    logcat(LogPriority.VERBOSE) { "Skipping copy of asset file (exists same size): $filename" }
                    continue
                }
                out = outFile.openOutputStream()
                ins.copyTo(out)
                logcat(LogPriority.WARN) { "Copied asset file: $filename" }
            } catch (e: IOException) {
                logcat(LogPriority.ERROR, e) { "Failed to copy asset file: $filename" }
            } finally {
                ins?.close()
                out?.close()
            }
        }
    }

    private fun copyFontsDirectory(mpvDir: UniFile) {
        // TODO: I think this is a bad hack.
        //  We need to find a way to let MPV directly access our fonts directory.
        val context = nativeContext ?: return
        lifecycleScope.launchIO {
            if (!permitsCustomization(context)) return@launchIO
            val fontsDirectory = mpvDir.createDirectory(MPV_FONTS_DIR)!!

            storageManager.getFontsDirectory()?.listFiles()?.forEach { font ->
                if (!permitsCustomization(context)) return@launchIO
                val outFile = fontsDirectory.createFile(font.name)
                outFile?.let {
                    font.openInputStream().use { input ->
                        if (!permitsCustomization(context)) return@launchIO
                        it.openOutputStream().use { output -> input.copyTo(output) }
                    }
                }
            }

            if (!permitsCustomization(context)) return@launchIO
            context.customize {
                if (permitsCustomization(context)) {
                    MPVLib.setPropertyString("sub-fonts-dir", fontsDirectory.filePath!!)
                    MPVLib.setPropertyString("osd-fonts-dir", fontsDirectory.filePath!!)
                }
            }
        }
    }

    fun setupCustomButtons(buttons: List<CustomButton>) {
        if (viewModel.privateProgressLaunch != null) return
        val context = nativeContext ?: return
        lifecycleScope.launchIO {
            if (!permitsCustomization(context)) return@launchIO
            val scriptsDir = {
                UniFile.fromFile(applicationContext.filesDir)
                    ?.createDirectory(MPV_DIR)
                    ?.createDirectory(MPV_SCRIPTS_DIR)
            }

            val primaryButtonId = viewModel.primaryButton.value?.id ?: 0L

            val customButtonsContent = buildString {
                append(
                    """
                        local lua_modules = mp.find_config_file('scripts')
                        if lua_modules then
                            package.path = package.path .. ';' .. lua_modules .. '/?.lua;' .. lua_modules .. '/?/init.lua;' .. '${scriptsDir()!!.filePath}' .. '/?.lua'
                        end
                        local aniyomi = require 'aniyomi'
                    """.trimIndent(),
                )

                buttons.forEach { button ->
                    append(
                        """
                            ${button.getButtonOnStartup(primaryButtonId)}
                            function button${button.id}()
                                ${button.getButtonContent(primaryButtonId)}
                            end
                            mp.register_script_message('call_button_${button.id}', button${button.id})
                            function button${button.id}long()
                                ${button.getButtonLongPressContent(primaryButtonId)}
                            end
                            mp.register_script_message('call_button_${button.id}_long', button${button.id}long)
                        """.trimIndent(),
                    )
                }
            }

            if (!permitsCustomization(context)) return@launchIO
            val file = scriptsDir()?.createFile("custombuttons.lua")
            file?.openOutputStream()?.bufferedWriter()?.use {
                if (!permitsCustomization(context)) return@launchIO
                it.write(customButtonsContent)
            }

            file?.let {
                if (!permitsCustomization(context)) return@launchIO
                context.customize {
                    if (permitsCustomization(context)) MPVLib.command(arrayOf("load-script", it.filePath))
                }
            }
        }
    }

    private fun setupPlayerAudio() {
        with(audioPreferences) {
            audioChannels().get().let { MPVLib.setPropertyString(it.property, it.value) }

            val request = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN).also {
                it.setAudioAttributes(
                    AudioAttributesCompat.Builder().setUsage(AudioAttributesCompat.USAGE_MEDIA)
                        .setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC).build(),
                )
                it.setOnAudioFocusChangeListener(audioFocusChangeListener)
            }.build()
            AudioManagerCompat.requestAudioFocus(audioManager, request).let {
                if (it == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return@let
                audioFocusRequest = request
            }
        }
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener {
        if (!playerReady) return@OnAudioFocusChangeListener
        when (it) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> {
                val oldRestore = restoreAudioFocus
                val wasPlayerPaused = player.paused ?: false
                viewModel.pause()
                restoreAudioFocus = {
                    oldRestore()
                    if (!wasPlayerPaused) viewModel.unpause()
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                MPVLib.command(arrayOf("multiply", "volume", "0.5"))
                restoreAudioFocus = {
                    MPVLib.command(arrayOf("multiply", "volume", "2"))
                }
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                restoreAudioFocus()
                restoreAudioFocus = {}
            }

            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
                logcat(LogPriority.DEBUG) { "didn't get audio focus" }
            }
        }
    }

    override fun onResume() {
        if (!playerReady) {
            super.onResume()
            return
        }
        if (!player.isExiting) {
            super.onResume()
            return
        }

        player.isExiting = false
        super.onResume()

        viewModel.currentVolume.update {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).also {
                if (it < viewModel.maxVolume) {
                    surfaceActions.request(PlayerSurfaceActions.Update.VOLUME) {
                        viewModel.changeMPVVolumeTo(100)
                    }
                }
            }
        }
        applyReadyPlayerLayout()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!playerReady) return
        if (!isInPictureInPictureMode) {
            applyVideoAspect()
        } else {
            viewModel.hideControls()
        }
    }

    fun showToast(message: String) {
        runOnUiThread { toast(message) }
    }

    // A bunch of observers

    internal fun onObserverEvent(property: String, value: Long) {
        if (player.isExiting) return
        when (property) {
            "time-pos" -> {
                playbackHealth.onPosition(value)
                sessionState.positionSeconds = value
                updateMediaSessionState()
                viewModel.updatePlayBackPos(value.toFloat())
                viewModel.setChapter(value.toFloat())
            }
            "demuxer-cache-time" -> viewModel.updateReadAhead(value = value)
            "volume" -> viewModel.setMPVVolume(value.toInt())
            "volume-max" -> viewModel.volumeBoostCap = value.toInt() - 100
            // "chapter" -> viewModel.updateChapter(value)
            "duration" -> {
                viewModel.duration.update { value.toFloat() }
                sessionState.durationSeconds = value
                updateMediaSessionMetadata()
            }
            "user-data/current-anime/intro-length" -> viewModel.setAnimeSkipIntroLength(value)
        }
    }

    internal fun onObserverEvent(property: String) {
        if (player.isExiting) return
        when (property) {
            "chapter-list" -> {
                viewModel.loadChapters()
                viewModel.updateChapter(0)
            }
            "track-list" -> viewModel.loadTracks()
        }
    }

    internal fun onObserverEvent(property: String, value: Boolean) {
        if (player.isExiting) return
        when (property) {
            "pause" -> {
                sessionState.paused = value
                updateMediaSessionState()
                if (value && player.paused == true) {
                    viewModel.onPlaybackPauseChanged(true, MPVLib.getPropertyBoolean("eof-reached") == true)
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else if (!value && player.paused == false) {
                    viewModel.onPlaybackPauseChanged(false, MPVLib.getPropertyBoolean("eof-reached") == true)
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }

                runCatching {
                    updatePipParams()
                }
            }

            "paused-for-cache" -> {
                sessionState.buffering = value
                updateMediaSessionState()
                viewModel.isLoading.update { value }
            }

            "seeking" -> {
                sessionState.seeking = value
                updateMediaSessionState()
                viewModel.isLoading.update { value }
            }

            "eof-reached" -> {
                sessionState.ended = value
                updateMediaSessionState()
                endFile(value)
            }
        }
    }

    val trackId: (String) -> Int? = {
        when (it) {
            "auto" -> null
            "no" -> -1
            else -> it.toInt()
        }
    }

    internal fun onObserverEvent(property: String, value: String) {
        if (player.isExiting) return
        when (property.substringBeforeLast("/")) {
            "aid" -> trackId(value)?.let { viewModel.updateAudio(it) }
            "sid" -> trackId(value)?.let { viewModel.updateSubtitle(it, viewModel.selectedSubtitles.value.second) }
            "secondary-sid" -> trackId(value)?.let {
                viewModel.updateSubtitle(viewModel.selectedSubtitles.value.first, it)
            }
            "hwdec", "hwdec-current" -> viewModel.getDecoder()
            "user-data/aniyomi" -> viewModel.handleLuaInvocation(property, value)
        }
    }

    @SuppressLint("NewApi")
    internal fun onObserverEvent(property: String, value: Double) {
        if (player.isExiting) return
        when (property) {
            "speed" -> {
                viewModel.playbackSpeed.update { value.toFloat() }
                sessionState.speed = value.toFloat()
                updateMediaSessionState()
            }
            "video-params/aspect" -> updatePipParams()
        }
    }

    internal fun event(eventId: Int) {
        if (player.isExiting) return
        when (eventId) {
            MPVLib.mpvEventId.MPV_EVENT_START_FILE -> viewModel.onPlaybackFileStarting()
            MPVLib.mpvEventId.MPV_EVENT_FILE_LOADED -> {
                refreshLoadedMediaSession()
                viewModel.onPlaybackFileLoaded()
                nativeWork.launch { fileLoaded() }
            }
            MPVLib.mpvEventId.MPV_EVENT_SEEK -> {
                viewModel.onPlaybackSeek()
                sessionState.seeking = true
                updateMediaSessionState()
                viewModel.isLoading.update { true }
            }
            MPVLib.mpvEventId.MPV_EVENT_PLAYBACK_RESTART -> {
                viewModel.onPlaybackRestart { player.timePos }
                sessionState.seeking = false
                updateMediaSessionState()
                player.isExiting = false
            }
        }
    }

    fun updatePipParams() {
        runOnUiThread {
            if (!playerReady || !isPipSupported) return@runOnUiThread
            surfaceActions.request(PlayerSurfaceActions.Update.PIP) {
                setPictureInPictureParams(createPipParams())
            }
        }
    }

    fun tryEnterPictureInPicture(): Boolean {
        if (!playerReady ||
            !player.isSurfaceReady ||
            player.isExiting ||
            replacingProgressSession ||
            isFinishing ||
            isDestroyed ||
            !isPipSupportedAndEnabled
        ) {
            return false
        }
        return enterPictureInPictureMode(createPipParams())
    }

    fun createPipParams(): PictureInPictureParams {
        check(playerReady && player.isSurfaceReady && !player.isExiting)
        val builder = PictureInPictureParams.Builder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val anime = viewModel.currentAnime.value
            val episode = viewModel.currentEpisode.value

            if (anime != null && episode != null) {
                builder.setTitle(anime.title).setSubtitle(episode.name)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val autoEnter = shouldAutoEnterPip(
                enabled = isPipSupportedAndEnabled,
                onExit = playerPreferences.pipOnExit().get(),
                paused = player.paused,
            )
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(autoEnter)
        }
        builder.setActions(
            createPipActions(
                context = this,
                isPaused = player.paused ?: true,
                replaceWithPrevious = playerPreferences.pipReplaceWithPrevious().get(),
                playlistCount = viewModel.currentPlaylist.value.size,
                playlistPosition = viewModel.getCurrentEpisodeIndex(),
            ),
        )
        builder.setSourceRectHint(pipRect)
        pipVideoSize(player.videoH, player.getVideoOutAspect())?.let {
            builder.setAspectRatio(Rational(it.width, it.height))
        }
        return builder.build()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        if (!playerReady) return
        if (!isInPictureInPictureMode) {
            pipReceiver?.let {
                unregisterReceiver(pipReceiver)
                pipReceiver = null
            }
        } else {
            updatePipParams()
            viewModel.hideControls()
            viewModel.hideSeekBar()
            viewModel.isBrightnessSliderShown.update { false }
            viewModel.isVolumeSliderShown.update { false }
            viewModel.sheetShown.update { Sheets.None }
            pipReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (!playerReady || intent?.action != PIP_INTENTS_FILTER) return
                    when (intent.getIntExtra(PIP_INTENT_ACTION, 0)) {
                        PIP_PAUSE -> viewModel.pause()
                        PIP_PLAY -> viewModel.unpause()
                        PIP_NEXT -> viewModel.changeEpisode(false)
                        PIP_PREVIOUS -> viewModel.changeEpisode(true)
                        PIP_SKIP -> viewModel.seekBy(10)
                    }
                    updatePipParams()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(pipReceiver, IntentFilter(PIP_INTENTS_FILTER), RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(pipReceiver, IntentFilter(PIP_INTENTS_FILTER))
            }
        }

        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        ViewCompat.requestApplyInsets(binding.root)
        if (!isInPictureInPictureMode) player.post { applyVideoAspect() }
    }

    private fun setupPlayerOrientation() {
        if (player.isExiting) return
        requestedOrientation = playerPreferences.defaultPlayerOrientationType().get()
            .toActivityOrientation(player.getVideoOutAspect())
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!playerReady) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                viewModel.changeVolumeBy(1)
                viewModel.displayVolumeSlider()
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                viewModel.changeVolumeBy(-1)
                viewModel.displayVolumeSlider()
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> viewModel.handleLeftDoubleTap()
            KeyEvent.KEYCODE_DPAD_RIGHT -> viewModel.handleRightDoubleTap()
            KeyEvent.KEYCODE_SPACE -> viewModel.pauseUnpause()
            KeyEvent.KEYCODE_MEDIA_STOP -> finishAndRemoveTask()

            KeyEvent.KEYCODE_MEDIA_REWIND -> viewModel.handleLeftDoubleTap()
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> viewModel.handleRightDoubleTap()

            // other keys should be bound by the user in input.conf ig
            else -> {
                event?.let { player.onKey(it) }
                super.onKeyDown(keyCode, event)
            }
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (!playerReady) return super.onKeyUp(keyCode, event)
        if (player.onKey(event!!)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun setupMediaSession() {
        val previousAction = gesturePreferences.mediaPreviousGesture().get()
        val playAction = gesturePreferences.mediaPlayPauseGesture().get()
        val nextAction = gesturePreferences.mediaNextGesture().get()

        mediaSession = MediaSession(this, "PlayerActivity").apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() {
                        if (!playerReady) return
                        when (playAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {}
                            SingleActionGesture.PlayPause -> {
                                super.onPlay()
                                viewModel.unpause()
                                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                            SingleActionGesture.Custom -> {
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaPlay.keyCode))
                            }

                            SingleActionGesture.Switch -> {}
                        }
                    }

                    override fun onPause() {
                        if (!playerReady) return
                        when (playAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {}
                            SingleActionGesture.PlayPause -> {
                                super.onPause()
                                viewModel.pause()
                                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                            SingleActionGesture.Custom -> {
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaPlay.keyCode))
                            }

                            SingleActionGesture.Switch -> {}
                        }
                    }

                    override fun onSkipToPrevious() {
                        if (!playerReady) return
                        when (previousAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {
                                viewModel.leftSeek()
                            }
                            SingleActionGesture.PlayPause -> {
                                viewModel.pauseUnpause()
                            }
                            SingleActionGesture.Custom -> {
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaPrevious.keyCode))
                            }

                            SingleActionGesture.Switch -> viewModel.changeEpisode(true)
                        }
                    }

                    override fun onSkipToNext() {
                        if (!playerReady) return
                        when (nextAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {
                                viewModel.rightSeek()
                            }
                            SingleActionGesture.PlayPause -> {
                                viewModel.pauseUnpause()
                            }
                            SingleActionGesture.Custom -> {
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaNext.keyCode))
                            }

                            SingleActionGesture.Switch -> viewModel.changeEpisode(false)
                        }
                    }

                    override fun onStop() {
                        if (!playerReady) return
                        super.onStop()
                        isActive = false
                        viewModel.pause()
                        finish()
                    }
                },
            )
            isActive = true
        }

        updateMediaSessionState()
        val filter = IntentFilter().apply { addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY) }
        registerReceiver(noisyReceiver, filter)
        noisyReceiver.initialized = true
    }

    private fun updateMediaSessionState() {
        mediaSession?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SKIP_TO_NEXT,
                )
                .setState(
                    sessionState.state,
                    sessionState.positionMs,
                    sessionState.playbackSpeed,
                    SystemClock.elapsedRealtime(),
                )
                .build(),
        )
    }

    private fun updateMediaSessionMetadata() {
        mediaSession?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, viewModel.currentEpisode.value?.name)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, viewModel.currentAnime.value?.title)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, sessionState.durationMs)
                .build(),
        )
    }

    private fun refreshLoadedMediaSession() {
        sessionState.loading = false
        sessionState.paused = player.paused ?: true
        sessionState.positionSeconds = player.timePos?.toLong() ?: 0L
        sessionState.durationSeconds = player.duration?.toLong() ?: 0L
        updateMediaSessionMetadata()
        updateMediaSessionState()
    }

    private fun resetMediaSession() {
        sessionState.startLoading()
        mediaSession?.setMetadata(null)
        updateMediaSessionState()
    }

    // ==== END MPVKT ====

    override fun onSaveInstanceState(outState: Bundle) {
        if (playerReady && !isChangingConfigurations) {
            viewModel.onSaveInstanceStateNonConfigurationChange()
        }
        super.onSaveInstanceState(outState)
        val privateMode = nativeSelection?.isPrivate ?: retainedNativePrivate
        outState.remove(NATIVE_REPLACED_INTENT)
        if (replacingProgressSession || intent.action == PrivateProgressLaunches.ACTION || privateMode == true) {
            outState.clear()
        }
        if (replacingProgressSession) {
            outState.putBoolean(NATIVE_REPLACED_INTENT, true)
        } else if (intent.action != PrivateProgressLaunches.ACTION) {
            privateMode?.let { outState.putBoolean(NATIVE_PRIVATE_ORIGIN, it) }
        }
    }

    /**
     * Switches to the episode based on [episodeId],
     * @param episodeId id of the episode to switch the player to
     * @param autoPlay whether the episode is switching due to auto play
     */
    internal fun changeEpisode(episodeId: Long?, autoPlay: Boolean = false) {
        resetMediaSession()
        player.clearPendingVideoLoad()
        viewModel.cancelStallWatchdog()
        viewModel.sheetShown.update { _ -> Sheets.None }
        viewModel.panelShown.update { _ -> Panels.None }
        viewModel.pause()
        viewModel.isLoading.update { _ -> true }
        viewModel.resetState()

        lifecycleScope.launch {
            viewModel.updateIsLoadingEpisode(true)
            viewModel.updateIsLoadingHosters(true)
            viewModel.cancelHosterVideoLinksJob()

            val pipEpisodeToasts = playerPreferences.pipEpisodeToasts().get()
            val switchMethod = try {
                viewModel.loadEpisode(episodeId)
            } catch (e: ContentConflictException) {
                viewModel.updateIsLoadingHosters(false)
                setInitialEpisodeError(e)
                return@launch
            }

            viewModel.updateIsLoadingHosters(false)

            when (switchMethod) {
                null -> {
                    if (viewModel.currentAnime.value != null && !autoPlay) {
                        launchUI { toast(AYMR.strings.no_next_episode) }
                    }
                    viewModel.isLoading.update { _ -> false }
                    refreshLoadedMediaSession()
                }

                else -> {
                    if (switchMethod.hosterList != null) {
                        when {
                            switchMethod.hosterList.isEmpty() -> setInitialEpisodeError(
                                PlayerViewModel.ExceptionWithStringResource(
                                    "Hoster list is empty",
                                    AYMR.strings.no_hosters,
                                ),
                            )
                            else -> {
                                viewModel.loadHosters(
                                    source = switchMethod.source,
                                    hosterList = switchMethod.hosterList,
                                    hosterIndex = -1,
                                    videoIndex = -1,
                                )
                            }
                        }
                    } else {
                        logcat(LogPriority.ERROR) { "Error getting links" }
                    }

                    if (isInPictureInPictureMode && pipEpisodeToasts) {
                        launchUI { toast(switchMethod.episodeTitle) }
                    }
                }
            }
        }

        viewModel.updateHasPreviousEpisode(
            viewModel.getCurrentEpisodeIndex() != 0,
        )
        viewModel.updateHasNextEpisode(
            viewModel.getCurrentEpisodeIndex() != viewModel.currentPlaylist.value.size - 1,
        )
    }

    internal fun setVideo(load: PlayerVideoLoad) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { setVideo(load) }
            return
        }
        val context = nativeContext?.takeIf { it.isCurrent } ?: return
        if (!isCurrentVideoLoad(load, context)) return
        viewModel.cancelStallWatchdog()
        videoLoadGate.admit(
            isCurrent = { isCurrentVideoLoad(load, context) },
            validate = load.validate,
        ) { generation -> prepareVideoLoad(load, context, generation) }
    }

    private fun isCurrentVideoLoad(load: PlayerVideoLoad, context: MpvPlaybackContexts.Context): Boolean =
        playerInitialized &&
            !isDestroyed &&
            !isFinishing &&
            !replacingProgressSession &&
            nativeContext === context &&
            context.isCurrent &&
            load.episodeId == viewModel.currentEpisode.value?.id &&
            load.isCurrent()

    private fun prepareVideoLoad(load: PlayerVideoLoad, context: MpvPlaybackContexts.Context, generation: Long) {
        val video = load.video
        val resumePosition = player.timePos?.toLong() ?: sessionState.positionSeconds
        resetMediaSession()
        if (!viewModel.isLoadingEpisode.value) {
            sessionState.positionSeconds = resumePosition
            updateMediaSessionState()
        }
        setHttpOptions(video)

        if (viewModel.isLoadingEpisode.value) {
            viewModel.currentEpisode.value?.let { episode ->
                val preservePos = playerPreferences.preserveWatchingPosition().get()
                val resumePosition = load.positionMs
                    ?: if (episode.seen && !preservePos) {
                        0L
                    } else {
                        episode.last_second_seen
                    }
                MPVLib.command(arrayOf("set", "start", "${resumePosition / 1000F}"))
            }
        } else {
            player.timePos?.let {
                MPVLib.command(arrayOf("set", "start", "${player.timePos}"))
            }
        }

        playbackHealth.onLoadFile()
        // Surface startup is not a server stall; resolution/opening still uses the watchdog.
        viewModel.startStallWatchdog()
        if (torrentPreferences.torrServerEnable().get() &&
            (
                video.videoUrl.startsWith(torrentServerApi.hostUrl) ||
                    video.videoUrl.startsWith("magnet") ||
                    video.videoUrl.endsWith("torrent")
                )
        ) {
            lifecycleScope.launchIO {
                TorrentServerService.start()
                torrentLinkHandler(load, context, generation)
            }
        } else {
            loadVideoWhenSurfaceReady(load, parseVideoUrl(video.videoUrl), context, generation)
        }
    }

    private fun loadVideoWhenSurfaceReady(
        load: PlayerVideoLoad,
        url: String?,
        context: MpvPlaybackContexts.Context,
        generation: Long,
    ) {
        runOnUiThread {
            if (!isCurrentVideoLoad(load, context)) return@runOnUiThread
            if (!player.isSurfaceReady) viewModel.cancelStallWatchdog()
            videoLoadGate.submit(
                generation,
                isCurrent = { isCurrentVideoLoad(load, context) },
                validate = load.validate,
            ) {
                viewModel.startStallWatchdog()
                context.loadFile(
                    options = {
                        load.video.mpvArgs.joinToString(",") { (option, value) -> "$option=\"$value\"" }
                    },
                    load = { options -> MPVLib.command(arrayOf("loadfile", url, "replace", "0", options)) },
                )
            }
        }
    }

    /**
     * Called from the presenter if the initial load couldn't load the videos of the episode. In
     * this case the activity is closed and a toast is shown to the user.
     */
    private fun setInitialEpisodeError(error: Throwable) {
        if (isFinishing) return
        when (error) {
            is ContentConflictException -> toast(AYMR.strings.content_session_conflict_requires_resolution)
            is PlayerViewModel.ExceptionWithStringResource -> toast(error.stringResource)
            else -> toast(error.message)
        }
        if (viewModel.permitsContentLogging) logcat(LogPriority.ERROR, error)
        finish()
    }

    private suspend fun torrentLinkHandler(
        load: PlayerVideoLoad,
        context: MpvPlaybackContexts.Context,
        generation: Long,
    ) {
        val video = load.video
        val videoUrl = video.videoUrl
        val title = video.videoTitle
        var index = 0

        // check if link is from localSource
        if (videoUrl.startsWith("content://")) {
            val videoInputStream = applicationContext.contentResolver.openInputStream(videoUrl.toUri())
            val torrent = torrentServerApi.uploadTorrent(videoInputStream!!, title, false)
            val torrentUrl = torrentServerUtils.getTorrentPlayLink(torrent, 0)

            loadVideoWhenSurfaceReady(load, torrentUrl, context, generation)
            return
        }

        // check if link is from magnet, in that check if index is present
        if (videoUrl.startsWith("magnet")) {
            if (videoUrl.contains("index=")) {
                index = try {
                    videoUrl.substringAfter("index=").substringBefore("&").toInt()
                } catch (_: NumberFormatException) {
                    0
                }
            }
        }

        val currentTorrent = torrentServerApi.addTorrent(videoUrl, title, "", "", false)
        val videoTorrentUrl = torrentServerUtils.getTorrentPlayLink(currentTorrent, index)

        loadVideoWhenSurfaceReady(load, videoTorrentUrl, context, generation)
    }

    fun parseVideoUrl(videoUrl: String?): String? {
        return videoUrl?.toUri()?.resolveUri(this)
            ?: videoUrl
    }

    fun setHttpOptions(video: Video) {
        if (viewModel.isEpisodeOnline() != true) return
        val source = viewModel.currentSource.value as? AnimeHttpSource ?: return

        val headers = (video.headers ?: source.headers)
            .toMultimap()
            .mapValues { it.value.firstOrNull() ?: "" }
            .toMutableMap()

        val httpHeaderString = headers.map {
            it.key + ": " + it.value.replace(",", "\\,")
        }.joinToString(",")

        MPVLib.setOptionString("http-header-fields", httpHeaderString)

        // need to fix the cache
        // MPVLib.setOptionString("cache-on-disk", "yes")
        // val cacheDir = File(applicationContext.filesDir, "media").path
        // MPVLib.setOptionString("cache-dir", cacheDir)
    }

    /**
     * Called from the presenter when a screenshot is ready to be shared. It shows Android's
     * default sharing tool.
     */
    private fun onShareImageResult(uri: Uri, seconds: String) {
        val anime = viewModel.currentAnime.value ?: return
        val episode = viewModel.currentEpisode.value ?: return

        val intent = uri.toShareIntent(
            context = applicationContext,
            message = stringResource(AYMR.strings.share_screenshot_info, anime.title, episode.name, seconds),
        )
        startActivity(Intent.createChooser(intent, stringResource(MR.strings.action_share)))
    }

    /**
     * Called from the presenter when a screenshot is saved or fails. It shows a message
     * or logs the event depending on the [result].
     */
    private fun onSaveImageResult(result: PlayerViewModel.SaveImageResult) {
        when (result) {
            is PlayerViewModel.SaveImageResult.Success -> {
                toast(MR.strings.picture_saved)
            }
            is PlayerViewModel.SaveImageResult.Error -> {
                if (viewModel.permitsContentLogging) logcat(LogPriority.ERROR, result.error)
            }
        }
    }

    /**
     * Called from the presenter when a screenshot is set as art or fails.
     * It shows a different message depending on the [result].
     */
    private fun onSetAsArtResult(result: SetAsArt, artType: ArtType) {
        toast(
            when (result) {
                SetAsArt.Success ->
                    when (artType) {
                        ArtType.Cover -> MR.strings.cover_updated
                        ArtType.Background -> AYMR.strings.background_updated
                        ArtType.Thumbnail -> AYMR.strings.thumbnail_updated
                    }
                SetAsArt.AddToLibraryFirst -> MR.strings.notification_first_add_to_library
                SetAsArt.Error -> MR.strings.notification_cover_update_failed
            },
        )
    }

    // TODO: exception java.util.ConcurrentModificationException:
    //  UPDATE: MAY HAVE BEEN FIXED
    // at java.lang.Object java.util.ArrayList$Itr.next() (ArrayList.java:860)
    // at void eu.kanade.tachiyomi.ui.player.PlayerActivity.fileLoaded() (PlayerActivity.kt:1874)
    // at void eu.kanade.tachiyomi.ui.player.PlayerActivity.event(int) (PlayerActivity.kt:1566)
    // at void is.xyz.mpv.MPVLib.event(int) (MPVLib.java:86)
    private suspend fun fileLoaded() {
        if (player.isExiting) return
        setMpvOptions()
        setMpvMediaTitle()
        setupPlayerOrientation()
        runOnUiThread { applyVideoAspect() }
        setupChapters()
        setupTracks()

        // aniSkip stuff
        viewModel.waitingSkipIntro = playerPreferences.waitingTimeIntroSkip().get()
        if (
            viewModel.introSkipEnabled &&
            playerPreferences.aniSkipEnabled().get() &&
            !(playerPreferences.disableAniSkipOnChapters().get() && viewModel.chapters.value.isNotEmpty())
        ) {
            val duration = player.duration
            viewModel.aniSkipResponse(duration)?.let {
                if (player.isExiting) return
                viewModel.updateChapters(
                    ChapterUtils.mergeChapters(
                        currentChapters = viewModel.chapters.value,
                        stamps = it,
                        duration = duration,
                    ),
                )
                viewModel.setChapter(viewModel.pos.value)
            }
        }
    }

    private fun setMpvOptions() {
        val context = nativeContext ?: return
        context.customize {
            if (!permitsCustomization(context) || player.isExiting) return@customize
            val video = viewModel.currentVideo.value ?: return@customize

            // Only check for `MPV_ARGS_TAG` on downloaded videos.
            if (listOf("file", "content", "data").none { video.videoUrl.startsWith(it) }) return@customize

            try {
                val metadata = Json.decodeFromString<Map<String, String>>(
                    MPVLib.getPropertyString("metadata"),
                )
                val opts = metadata[Video.MPV_ARGS_TAG]
                    ?.split(";")
                    ?.map { it.split("=", limit = 2) }
                    ?: return@customize

                opts.forEach { (option, value) ->
                    MPVLib.setPropertyString(option, value)
                }
            } catch (e: Exception) {
                if (viewModel.permitsContentLogging) logcat(LogPriority.ERROR, e) { "Failed to read video metadata" }
            }
        }
    }

    private fun setupTracks() {
        if (player.isExiting) return
        viewModel.isLoadingTracks.update { _ -> true }

        val audioTracks = viewModel.currentVideo.value?.audioTracks?.takeIf { it.isNotEmpty() }
        val subtitleTracks = viewModel.currentVideo.value?.subtitleTracks?.takeIf { it.isNotEmpty() }

        // If no external audio or subtitle tracks are present, loadTracks() won't be
        // called and we need to call onFinishLoadingTracks() manually
        if (audioTracks == null && subtitleTracks == null) {
            viewModel.onFinishLoadingTracks()
            return
        }

        audioTracks?.forEach { audio ->
            executeMPVCommand(arrayOf("audio-add", audio.url, "auto", audio.lang))
        }
        subtitleTracks?.forEach { sub ->
            executeMPVCommand(arrayOf("sub-add", sub.url, "auto", sub.lang))
        }

        viewModel.isLoadingTracks.update { _ -> false }
    }

    private fun setupChapters() {
        if (player.isExiting) return

        val timestamps = viewModel.currentVideo.value?.timestamps?.takeIf { it.isNotEmpty() }
            ?.map { timestamp ->
                if (timestamp.name.isEmpty() && timestamp.type != ChapterType.Other) {
                    timestamp.copy(
                        name = timestamp.type.getStringRes()?.let(::stringResource) ?: "",
                    )
                } else {
                    timestamp
                }
            }
            ?: return

        viewModel.updateChapters(
            ChapterUtils.mergeChapters(
                currentChapters = viewModel.chapters.value,
                stamps = timestamps,
                duration = player.duration,
            ),
        )
        viewModel.setChapter(viewModel.pos.value)
    }

    private fun setMpvMediaTitle() {
        if (player.isExiting) return
        val anime = viewModel.currentAnime.value ?: return
        val episode = viewModel.currentEpisode.value ?: return

        // Write to mpv table
        MPVLib.setPropertyString("user-data/current-anime/episode-title", episode.name)

        val epNumber = episode.episode_number.let { number ->
            if (ceil(number) == floor(number)) number.toInt() else number
        }.toString().padStart(2, '0')

        val title = stringResource(
            AYMR.strings.mpv_media_title,
            anime.title,
            epNumber,
            episode.name,
        )

        MPVLib.setPropertyString("force-media-title", title)
    }

    private fun endFile(eofReached: Boolean) {
        if (!eofReached) return

        // A stream mpv failed to decode raises `eof-reached` just like a finished episode does.
        // Telling them apart matters: treating a dead stream as "watched" used to leave the player
        // stuck on an unplayable file, or skip to the next episode when autoplay was on.
        if (!playbackHealth.hasPlayedContent()) {
            if (playbackHealth.consumeFailure()) {
                viewModel.onVideoPlaybackFailed()
            }
            return
        }

        if (viewModel.autoPlayEnabled.value) {
            viewModel.changeEpisode(previous = false, autoPlay = true)
        } else {
            viewModel.pause()
        }
    }
}
