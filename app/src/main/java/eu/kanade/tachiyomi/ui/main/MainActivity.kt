package eu.kanade.tachiyomi.ui.main

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.app.SearchManager
import android.app.assist.AssistContent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.core.animation.doOnEnd
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.util.Consumer
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.interpolator.view.animation.LinearOutSlowInInterpolator
import androidx.lifecycle.lifecycleScope
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.NavigatorDisposeBehavior
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.presentation.components.AppStateBanners
import eu.kanade.presentation.components.DownloadedOnlyBannerBackgroundColor
import eu.kanade.presentation.components.IncognitoModeBannerBackgroundColor
import eu.kanade.presentation.components.IndexingBannerBackgroundColor
import eu.kanade.presentation.more.DatabaseInitializationScreen
import eu.kanade.presentation.more.settings.screen.browse.AnimeExtensionStoresScreen
import eu.kanade.presentation.more.settings.screen.browse.MangaExtensionStoresScreen
import eu.kanade.presentation.more.settings.screen.data.BACKUP_MIME_TYPE
import eu.kanade.presentation.more.settings.screen.data.reviewBackupFile
import eu.kanade.presentation.util.AssistContentScreen
import eu.kanade.presentation.util.DefaultNavigatorScreenTransition
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.core.common.Constants
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupRestoreJob
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadQueueMigration
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadCache
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.updater.AppUpdateChecker
import eu.kanade.tachiyomi.data.updater.RELEASE_URL
import eu.kanade.tachiyomi.extension.anime.api.AnimeExtensionApi
import eu.kanade.tachiyomi.extension.manga.api.MangaExtensionApi
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.ui.browse.anime.source.browse.BrowseAnimeSourceScreen
import eu.kanade.tachiyomi.ui.browse.anime.source.globalsearch.GlobalAnimeSearchScreen
import eu.kanade.tachiyomi.ui.browse.manga.source.browse.BrowseMangaSourceScreen
import eu.kanade.tachiyomi.ui.browse.manga.source.globalsearch.GlobalMangaSearchScreen
import eu.kanade.tachiyomi.ui.category.CategoryReferenceReviewScreen
import eu.kanade.tachiyomi.ui.deeplink.DeepLinkScreenType
import eu.kanade.tachiyomi.ui.deeplink.anime.DeepLinkAnimeScreen
import eu.kanade.tachiyomi.ui.deeplink.manga.DeepLinkMangaScreen
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen
import eu.kanade.tachiyomi.ui.entries.manga.MangaScreen
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.more.NewUpdateScreen
import eu.kanade.tachiyomi.ui.more.OnboardingScreen
import eu.kanade.tachiyomi.ui.player.ExternalIntents
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.util.system.dpToPx
import eu.kanade.tachiyomi.util.system.isNavigationBarNeedsScrim
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.updaterEnabled
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.database.DatabaseInitializer
import mihon.core.migration.Migrator
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.release.interactor.GetApplicationRelease
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy

class MainActivity : BaseActivity() {

    private val libraryPreferences: LibraryPreferences by injectLazy()
    private val preferences: BasePreferences by injectLazy()

    private val animeDownloadCache: AnimeDownloadCache by injectLazy()
    private val downloadCache: MangaDownloadCache by injectLazy()
    private val chapterCache: ChapterCache by injectLazy()

    private val getAnimeIncognitoState: GetAnimeIncognitoState by injectLazy()
    private val getMangaIncognitoState: GetMangaIncognitoState by injectLazy()
    private val getAnime: GetAnime by injectLazy()
    private val getManga: GetManga by injectLazy()

    // To be checked by splash screen. If true then splash screen will be removed.
    var ready = false

    private var navigator: Navigator? = null
    private val databaseInitializer: DatabaseInitializer by injectLazy()
    private val externalPlayerResults by viewModels<ExternalPlayerResultViewModel>()
    private var externalResultLauncher: ActivityResultLauncher<Intent>? = null
    private var didMigration by mutableStateOf<Boolean?>(null)

    init {
        registerSecureActivity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val isLaunch = savedInstanceState == null

        // Prevent splash screen showing up on configuration changes
        val splashScreen = if (isLaunch) installSplashScreen() else null

        super.onCreate(savedInstanceState)
        registerExternalPlayerResult()

        // Do not let the launcher create a new activity http://stackoverflow.com/questions/16283079
        if (!isTaskRoot) {
            finish()
            return
        }

        if (isLaunch) {
            preferences.incognitoMode().set(false)
        }

        lifecycleScope.launch {
            didMigration = Migrator.awaitAndRelease()
        }

        setComposeContent {
            val initialization by databaseInitializer.state.collectAsState()
            if (!initialization.isReady || didMigration == null) {
                DatabaseInitializationScreen(
                    state = initialization,
                    onRetry = { lifecycleScope.launch { databaseInitializer.open() } },
                )
                LaunchedEffect(Unit) { ready = true }
                return@setComposeContent
            }

            val context = LocalContext.current

            var incognito by remember { mutableStateOf(getMangaIncognitoState.await(null)) }
            var incognitoAnime by remember { mutableStateOf(getAnimeIncognitoState.await(null)) }
            val downloadOnly by preferences.downloadedOnly().collectAsState()
            val indexing by downloadCache.isInitializing.collectAsState()
            val indexingAnime by animeDownloadCache.isInitializing.collectAsState()

            val isSystemInDarkTheme = isSystemInDarkTheme()
            val statusBarBackgroundColor = when {
                indexing || indexingAnime -> IndexingBannerBackgroundColor
                downloadOnly -> DownloadedOnlyBannerBackgroundColor
                incognito || incognitoAnime -> IncognitoModeBannerBackgroundColor
                else -> MaterialTheme.colorScheme.surface
            }
            LaunchedEffect(isSystemInDarkTheme, statusBarBackgroundColor) {
                // Draw edge-to-edge and set system bars color to transparent
                val lightStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
                val darkStyle = SystemBarStyle.dark(Color.TRANSPARENT)
                enableEdgeToEdge(
                    statusBarStyle = if (statusBarBackgroundColor.luminance() > 0.5) lightStyle else darkStyle,
                    navigationBarStyle = if (isSystemInDarkTheme) darkStyle else lightStyle,
                )
            }

            Navigator(
                screen = HomeScreen,
                disposeBehavior = NavigatorDisposeBehavior(
                    disposeNestedNavigators = false,
                    disposeSteps = true,
                ),
            ) { navigator ->

                LaunchedEffect(navigator) {
                    this@MainActivity.navigator = navigator

                    if (isLaunch) {
                        // Set start screen
                        handleIntentAction(intent, navigator)
                    }
                }
                LaunchedEffect(navigator.lastItem) {
                    val sourceId = when (val screen = navigator.lastItem) {
                        is BrowseMangaSourceScreen -> screen.sourceId
                        is MangaScreen -> withIOContext { getManga.await(screen.mangaId)?.source }
                        else -> null
                    }
                    getMangaIncognitoState.subscribe(sourceId)
                        .collectLatest { incognito = it }
                }

                LaunchedEffect(navigator.lastItem) {
                    val sourceId = when (val screen = navigator.lastItem) {
                        is BrowseAnimeSourceScreen -> screen.sourceId
                        is AnimeScreen -> withIOContext { getAnime.await(screen.animeId)?.source }
                        else -> null
                    }
                    getAnimeIncognitoState.subscribe(sourceId)
                        .collectLatest { incognitoAnime = it }
                }

                val scaffoldInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal)
                Scaffold(
                    topBar = {
                        AppStateBanners(
                            downloadedOnlyMode = downloadOnly,
                            incognitoMode = incognito || incognitoAnime,
                            indexing = indexing || indexingAnime,
                            modifier = Modifier.windowInsetsPadding(scaffoldInsets),
                        )
                    },
                    contentWindowInsets = scaffoldInsets,
                ) { contentPadding ->
                    // Consume insets already used by app state banners
                    Box {
                        // Shows current screen
                        DefaultNavigatorScreenTransition(
                            navigator = navigator,
                            modifier = Modifier
                                .padding(contentPadding)
                                .consumeWindowInsets(contentPadding),
                        )
                        // Draw navigation bar scrim when needed
                        if (remember { isNavigationBarNeedsScrim() }) {
                            Spacer(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .windowInsetsBottomHeight(WindowInsets.navigationBars)
                                    .alpha(0.8f)
                                    .background(MaterialTheme.colorScheme.surfaceContainer),
                            )
                        }
                    }
                }

                // Pop transient source-related screens when global incognito turns off,
                // keeping favorited titles and still-incognito extension screens open.
                LaunchedEffect(Unit) {
                    preferences.incognitoMode().changes()
                        .drop(1)
                        .filter { !it }
                        .onEach {
                            val shouldPop = when (val currentScreen = navigator.lastItem) {
                                is BrowseMangaSourceScreen -> !getMangaIncognitoState.await(currentScreen.sourceId)
                                is BrowseAnimeSourceScreen -> !getAnimeIncognitoState.await(currentScreen.sourceId)
                                is MangaScreen -> if (currentScreen.fromSource) {
                                    val manga = withIOContext { getManga.await(currentScreen.mangaId) }
                                    manga == null || (!manga.favorite && !getMangaIncognitoState.await(manga.source))
                                } else {
                                    false
                                }
                                is AnimeScreen -> if (currentScreen.fromSource) {
                                    val anime = withIOContext { getAnime.await(currentScreen.animeId) }
                                    anime == null || (!anime.favorite && !getAnimeIncognitoState.await(anime.source))
                                } else {
                                    false
                                }
                                else -> false
                            }
                            if (shouldPop) {
                                navigator.popUntilRoot()
                            }
                        }
                        .launchIn(this)
                }

                HandleOnNewIntent(context = context, navigator = navigator)

                CheckForUpdates()
                ShowOnboarding()
            }

            var showChangelog by remember { mutableStateOf(didMigration == true && !BuildConfig.DEBUG) }
            if (showChangelog) {
                AlertDialog(
                    onDismissRequest = { showChangelog = false },
                    title = {
                        Text(
                            text = stringResource(MR.strings.updated_version, BuildConfig.VERSION_NAME),
                        )
                    },
                    dismissButton = {
                        TextButton(onClick = { openInBrowser(RELEASE_URL) }) {
                            Text(text = stringResource(MR.strings.whats_new))
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showChangelog = false }) {
                            Text(text = stringResource(MR.strings.action_ok))
                        }
                    },
                )
            }
        }

        val startTime = System.currentTimeMillis()
        splashScreen?.setKeepOnScreenCondition {
            val elapsed = System.currentTimeMillis() - startTime
            elapsed <= SPLASH_MIN_DURATION || !ready && elapsed <= SPLASH_MAX_DURATION
        }
        setSplashScreenExitAnimation(splashScreen)

        if (isLaunch && libraryPreferences.autoClearItemCache().get()) {
            lifecycleScope.launchIO {
                chapterCache.clear()
            }
        }

        externalPlayerResults.startWithSession(
            awaitReady = databaseInitializer::awaitReady,
            initialize = { animeId, episodeId, legacyIds ->
                val target = if (legacyIds) DownloadQueueMigration().anime(animeId, episodeId) else null
                if (target != null && (target.parentId == null || target.itemId == null)) {
                    false
                } else {
                    Injekt.get<AnimeSourceManager>().isInitialized.first { it }
                    ExternalIntents.externalIntents.initAnime(
                        target?.parentId ?: animeId,
                        target?.itemId ?: episodeId,
                        privateSession = false,
                        allowProvider = ExternalIntents.externalIntents.pendingResumeToken != null,
                    )
                }
            },
            consume = { ExternalIntents.externalIntents.onActivityResult(it) },
            prepare = { token, occurredAt, playbackBasis ->
                ExternalIntents.externalIntents.pendingResumeToken = token
                ExternalIntents.externalIntents.resultOccurredAtUtcMs = occurredAt
                ExternalIntents.externalIntents.pendingPlaybackBasis = playbackBasis
            },
        )
    }

    private fun registerExternalPlayerResult() {
        externalPlayerBegin = externalPlayerResults::beginLaunch
        externalPlayerCancel = externalPlayerResults::cancelLaunch
        externalPlayerLaunch = externalPlayerResults::registerLaunch
        externalResultLauncher = activityResultRegistry.register(
            EXTERNAL_PLAYER_RESULT_KEY,
            ActivityResultContracts.StartActivityForResult(),
        ) { result: ActivityResult ->
            if (result.resultCode == Activity.RESULT_OK) {
                externalPlayerResults.enqueueLaunched(result.data)
            } else {
                externalPlayerResults.cancelLaunch()
            }
        }
        externalPlayerResult = externalResultLauncher
    }

    override fun onDestroy() {
        val launcher = externalResultLauncher
        if (externalPlayerResult === launcher) {
            externalPlayerResult = null
            externalPlayerBegin = null
            externalPlayerCancel = null
            externalPlayerLaunch = null
        }
        launcher?.unregister()
        externalResultLauncher = null
        super.onDestroy()
    }

    override fun onProvideAssistContent(outContent: AssistContent) {
        super.onProvideAssistContent(outContent)
        when (val screen = navigator?.lastItem) {
            is AssistContentScreen -> {
                screen.onProvideAssistUrl()?.let { outContent.webUri = it.toUri() }
            }
        }
    }

    @Composable
    private fun HandleOnNewIntent(context: Context, navigator: Navigator) {
        LaunchedEffect(Unit) {
            callbackFlow {
                val componentActivity = context as ComponentActivity
                val consumer = Consumer<Intent> { trySend(it) }
                componentActivity.addOnNewIntentListener(consumer)
                awaitClose { componentActivity.removeOnNewIntentListener(consumer) }
            }
                .collectLatest { handleIntentAction(it, navigator) }
        }
    }

    @Composable
    private fun CheckForUpdates() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow

        // App updates
        LaunchedEffect(Unit) {
            if (updaterEnabled) {
                try {
                    val result = AppUpdateChecker().checkForUpdate(context)
                    if (result is GetApplicationRelease.Result.NewUpdate) {
                        val updateScreen = NewUpdateScreen(
                            versionName = result.release.version,
                            changelogInfo = result.release.info,
                            releaseLink = result.release.releaseLink,
                            downloadLink = result.release.downloadLink,
                        )
                        navigator.push(updateScreen)
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e)
                }
            }
        }

        // Extensions updates
        LaunchedEffect(Unit) {
            try {
                AnimeExtensionApi().checkForUpdates(context)
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
            }
            try {
                MangaExtensionApi().checkForUpdates(context)
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    @Composable
    private fun ShowOnboarding() {
        val navigator = LocalNavigator.currentOrThrow

        LaunchedEffect(Unit) {
            if (!preferences.shownOnboardingFlow().get() && navigator.lastItem !is OnboardingScreen) {
                navigator.push(OnboardingScreen())
            }
        }
    }

    /**
     * Sets custom splash screen exit animation on devices prior to Android 12.
     *
     * When custom animation is used, status and navigation bar color will be set to transparent and will be restored
     * after the animation is finished.
     */
    @Suppress("Deprecation")
    private fun setSplashScreenExitAnimation(splashScreen: SplashScreen?) {
        val root = findViewById<View>(android.R.id.content)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && splashScreen != null) {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT

            splashScreen.setOnExitAnimationListener { splashProvider ->
                // For some reason the SplashScreen applies (incorrect) Y translation to the iconView
                splashProvider.iconView.translationY = 0F

                val activityAnim = ValueAnimator.ofFloat(1F, 0F).apply {
                    interpolator = LinearOutSlowInInterpolator()
                    duration = SPLASH_EXIT_ANIM_DURATION
                    addUpdateListener { va ->
                        val value = va.animatedValue as Float
                        root.translationY = value * 16.dpToPx
                    }
                }

                val splashAnim = ValueAnimator.ofFloat(1F, 0F).apply {
                    interpolator = FastOutSlowInInterpolator()
                    duration = SPLASH_EXIT_ANIM_DURATION
                    addUpdateListener { va ->
                        val value = va.animatedValue as Float
                        splashProvider.view.alpha = value
                    }
                    doOnEnd {
                        splashProvider.remove()
                    }
                }

                activityAnim.start()
                splashAnim.start()
            }
        }
    }

    private fun handleIntentAction(intent: Intent, navigator: Navigator): Boolean {
        val notificationId = intent.getIntExtra("notificationId", -1)
        if (notificationId > -1) {
            NotificationReceiver.dismissNotification(
                applicationContext,
                notificationId,
                intent.getIntExtra("groupId", 0),
                intent.getStringExtra(NotificationReceiver.EXTRA_NOTIFICATION_TAG),
            )
        }

        val tabToOpen = when (intent.action) {
            Constants.SHORTCUT_ANIMELIB -> {
                navigator.popUntilRoot()
                HomeScreen.Tab.AnimeLib()
            }
            Constants.SHORTCUT_LIBRARY -> {
                navigator.popUntilRoot()
                HomeScreen.Tab.Library()
            }
            Constants.SHORTCUT_MANGA -> {
                val idToOpen = intent.extras?.getLong(Constants.MANGA_EXTRA) ?: return false
                navigator.popUntilRoot()
                HomeScreen.Tab.Library(idToOpen)
            }
            Constants.SHORTCUT_ANIME -> {
                val idToOpen = intent.extras?.getLong(Constants.ANIME_EXTRA) ?: return false
                navigator.popUntilRoot()
                HomeScreen.Tab.AnimeLib(idToOpen)
            }
            Constants.SHORTCUT_UPDATES -> HomeScreen.Tab.Updates
            Constants.SHORTCUT_HISTORY -> HomeScreen.Tab.History
            Constants.SHORTCUT_SOURCES -> HomeScreen.Tab.Browse(false)
            Constants.SHORTCUT_ANIMEEXTENSIONS -> HomeScreen.Tab.Browse(true, true)
            Constants.SHORTCUT_EXTENSIONS -> HomeScreen.Tab.Browse(true)
            Constants.SHORTCUT_DOWNLOADS -> {
                navigator.popUntilRoot()
                HomeScreen.Tab.More(toDownloads = true)
            }
            Constants.SHORTCUT_ANIME_DOWNLOADS -> {
                navigator.popUntilRoot()
                HomeScreen.Tab.More(toDownloads = true)
            }
            SHORTCUT_CATEGORY_REFERENCE_REVIEW -> {
                val stack = intent.getStringExtra(EXTRA_CATEGORY_REFERENCE_STACK)
                    ?.let { name -> Stack.entries.firstOrNull { it.name == name } }
                if (stack != null) {
                    navigator.popUntilRoot()
                    navigator.push(CategoryReferenceReviewScreen(stack))
                }
                null
            }
            Intent.ACTION_SEARCH, Intent.ACTION_SEND, "com.google.android.gms.actions.SEARCH_ACTION" -> {
                // If the intent match the "standard" Android search intent
                // or the Google-specific search intent (triggered by saying or typing "search *query* on *Tachiyomi*" in Google Search/Google Assistant)

                // Get the search query provided in extras, and if not null, perform a global search with it.
                val query = intent.getStringExtra(SearchManager.QUERY)
                    ?: intent.getStringExtra(Intent.EXTRA_TEXT)

                if (!query.isNullOrEmpty()) {
                    navigator.popUntilRoot()

                    val screenType = intent.getStringExtra(INTENT_SEARCH_TYPE).orEmpty()
                        .ifBlank { "ANIME" }
                        .let(DeepLinkScreenType::valueOf)

                    when (screenType) {
                        DeepLinkScreenType.MANGA -> {
                            navigator.push(GlobalMangaSearchScreen(query))
                            navigator.push(DeepLinkMangaScreen(query))
                        }
                        DeepLinkScreenType.ANIME -> {
                            navigator.push(GlobalAnimeSearchScreen(query))
                            navigator.push(DeepLinkAnimeScreen(query))
                        }
                    }
                }
                null
            }
            INTENT_SEARCH -> { // Used by extensions (url intent handlers)
                val query = intent.getStringExtra(INTENT_SEARCH_QUERY)
                if (!query.isNullOrEmpty()) {
                    val filter = intent.getStringExtra(INTENT_SEARCH_FILTER)
                    navigator.popUntilRoot()
                    navigator.push(GlobalMangaSearchScreen(query, filter))
                }
                null
            }
            INTENT_ANIMESEARCH -> { // Same as above
                val query = intent.getStringExtra(INTENT_SEARCH_QUERY)
                if (!query.isNullOrEmpty()) {
                    val filter = intent.getStringExtra(INTENT_SEARCH_FILTER)
                    navigator.popUntilRoot()
                    navigator.push(GlobalAnimeSearchScreen(query, filter))
                }
                null
            }
            Intent.ACTION_VIEW -> {
                val data = intent.data
                if (data != null &&
                    (data.scheme == ContentResolver.SCHEME_CONTENT || data.scheme == ContentResolver.SCHEME_FILE) &&
                    (intent.type == BACKUP_MIME_TYPE || data.path?.endsWith(".tachibk", ignoreCase = true) == true)
                ) {
                    if (ReviewedBackupRestoreJob.isAnyRestoreRunning(this)) {
                        toast(MR.strings.restore_in_progress)
                    } else {
                        navigator.popUntilRoot()
                        navigator.reviewBackupFile(data)
                    }
                } else if (
                    intent.scheme == "aniyomi" &&
                    (intent.data?.host == "add-repo" || intent.data?.host == "extension-store")
                ) {
                    intent.data?.getQueryParameter("url")?.let { storeUrl ->
                        navigator.popUntilRoot()
                        navigator.push(AnimeExtensionStoresScreen(storeUrl))
                    }
                } else if (
                    (intent.scheme == "tachiyomi" && intent.data?.host == "add-repo") ||
                    (intent.scheme == "mihon" && intent.data?.host == "extension-store")
                ) {
                    intent.data?.getQueryParameter("url")?.let { storeUrl ->
                        navigator.popUntilRoot()
                        navigator.push(MangaExtensionStoresScreen(storeUrl))
                    }
                }
                null
            }
            else -> return false
        }

        if (tabToOpen != null) {
            lifecycleScope.launch { HomeScreen.openTab(tabToOpen) }
        }

        ready = true
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(SAVED_STATE_EXTERNAL_IDS_CURRENT, true)

        if (ExternalIntents.externalIntents.privateSession) return
        ExternalIntents.externalIntents.animeId?.let {
            outState.putLong(SAVED_STATE_ANIME_KEY, it)
        }
        ExternalIntents.externalIntents.episodeId?.let {
            outState.putLong(SAVED_STATE_EPISODE_KEY, it)
        }
    }

    companion object {
        const val INTENT_SEARCH = "eu.kanade.tachiyomi.SEARCH"
        const val INTENT_ANIMESEARCH = "eu.kanade.tachiyomi.ANIMESEARCH"
        const val INTENT_SEARCH_QUERY = "query"
        const val INTENT_SEARCH_FILTER = "filter"
        const val INTENT_SEARCH_TYPE = "type"
        const val SHORTCUT_CATEGORY_REFERENCE_REVIEW = "eu.kanade.tachiyomi.SHOW_CATEGORY_REFERENCE_REVIEW"
        const val EXTRA_CATEGORY_REFERENCE_STACK = "stack"

        const val SAVED_STATE_ANIME_KEY = "saved_state_anime_key"
        const val SAVED_STATE_EPISODE_KEY = "saved_state_episode_key"
        private const val SAVED_STATE_EXTERNAL_IDS_CURRENT = "saved_state_external_ids_current"

        // Reserve the previous generated key and keep its callback active while stopped.
        private const val EXTERNAL_PLAYER_RESULT_KEY = "activity_rq#0"

        private var externalPlayerBegin: (() -> Boolean)? = null
        private var externalPlayerCancel: (() -> Unit)? = null
        private var externalPlayerLaunch: ((Long, Long, Boolean, String?, String?) -> Boolean)? = null
        private var externalPlayerResult: ActivityResultLauncher<Intent>? = null

        suspend fun startPlayerActivity(
            context: Context,
            animeId: Long,
            episodeId: Long,
            extPlayer: Boolean,
            video: Video? = null,
            hosterIndex: Int = -1,
            videoIndex: Int = -1,
            hosterList: List<Hoster>? = null,
            continuation: String? = null,
            isCurrent: () -> Boolean = { true },
            sourceId: Long? = null,
        ) {
            if (!isCurrent()) return
            if (extPlayer) {
                if (!withUIContext { externalPlayerBegin?.invoke() == true }) return
                var launched = false
                try {
                    val intent = ExternalIntents.newIntent(context, animeId, episodeId, video, continuation) ?: return
                    withUIContext {
                        if (!isCurrent()) return@withUIContext
                        val launcher = externalPlayerResult ?: return@withUIContext
                        if (continuation != null) {
                            val position = ExternalIntents.externalIntents.validateContinuation(
                                continuation,
                                animeId,
                                episodeId,
                                isCurrent,
                            )
                            intent.putExtra("position", position.positionMs.toInt())
                        }
                        val registered = externalPlayerLaunch?.invoke(
                            animeId,
                            episodeId,
                            ExternalIntents.externalIntents.privateSession,
                            ExternalIntents.externalIntents.resumeToken(),
                            ExternalIntents.externalIntents.playbackBasis(),
                        ) == true
                        if (!registered) return@withUIContext
                        launcher.launch(intent)
                        launched = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!ExternalIntents.externalIntents.privateSession) logcat(LogPriority.ERROR, e)
                    withUIContext { Injekt.get<Application>().toast(e.message) }
                } finally {
                    if (!launched) {
                        withContext(NonCancellable) {
                            withUIContext { externalPlayerCancel?.invoke() }
                        }
                    }
                }
            } else {
                if (!isCurrent()) return
                withUIContext {
                    context.startActivity(
                        PlayerActivity.newIntent(
                            context,
                            animeId,
                            episodeId,
                            hosterList,
                            hosterIndex,
                            videoIndex,
                            continuation,
                            sourceId = sourceId,
                        ),
                    )
                }
            }
        }
    }
}

// Splash screen
private const val SPLASH_MIN_DURATION = 500 // ms
private const val SPLASH_MAX_DURATION = 5000 // ms
private const val SPLASH_EXIT_ANIM_DURATION = 400L // ms
