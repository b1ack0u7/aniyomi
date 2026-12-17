package eu.kanade.tachiyomi.ui.webview

import android.app.Activity
import android.app.assist.AssistContent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.core.net.toUri
import eu.kanade.presentation.webview.WebViewScreenContent
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.SourceRequestCoordinator
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.ui.reader.loader.SourcePageLoadCoordinator
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toWebViewHeaders
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.view.setComposeContent
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.injectLazy

class WebViewActivity : BaseActivity() {

    private val sourceManager: MangaSourceManager by injectLazy()
    private val animeSourceManager: AnimeSourceManager by injectLazy()
    private val network: NetworkHelper by injectLazy()
    private val sourceRequests: SourceRequestCoordinator by injectLazy()

    private var assistUrl: String? = null
    private var sourceId: Long? = null
    private var isAnime: Boolean = false
    private var challengeResumed: Boolean = false

    init {
        registerSecureActivity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                Activity.OVERRIDE_TRANSITION_OPEN,
                R.anim.shared_axis_x_push_enter,
                R.anim.shared_axis_x_push_exit,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.shared_axis_x_push_enter, R.anim.shared_axis_x_push_exit)
        }
        super.onCreate(savedInstanceState)

        if (!WebViewUtil.supportsWebView(this)) {
            toast(MR.strings.information_webview_required, Toast.LENGTH_LONG)
            finish()
            return
        }

        val url = intent.extras?.getString(URL_KEY) ?: return
        assistUrl = url
        val sourceId = extractSourceId(intent)
        val isAnime = intent.getBooleanExtra(ANIME_KEY, false)
        this.sourceId = sourceId
        this.isAnime = isAnime
        var headers = emptyMap<String, String>()
        var headersHost: String? = null
        try {
            if (isAnime) {
                (sourceId?.let(animeSourceManager::get) as? AnimeHttpSource)?.let { source ->
                    headers = source.headers.toWebViewHeaders()
                    headersHost = source.baseUrl.toHttpUrlOrNull()?.host
                }
            } else {
                (sourceId?.let(sourceManager::get) as? HttpSource)?.let { source ->
                    headers = source.headers.toWebViewHeaders()
                    headersHost = source.baseUrl.toHttpUrlOrNull()?.host
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to build headers" }
        }

        setComposeContent {
            WebViewScreenContent(
                onNavigateUp = { finish() },
                initialTitle = intent.extras?.getString(TITLE_KEY),
                url = url,
                headers = headers,
                headersHost = headersHost,
                onUrlChange = { assistUrl = it },
                onShare = this::shareWebpage,
                onOpenInBrowser = this::openInBrowser,
                onClearCookies = this::clearCookies,
            )
        }
    }

    override fun onProvideAssistContent(outContent: AssistContent) {
        super.onProvideAssistContent(outContent)
        assistUrl?.let { outContent.webUri = it.toUri() }
    }

    override fun finish() {
        resumeSourceChallenge()
        super.finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                Activity.OVERRIDE_TRANSITION_CLOSE,
                R.anim.shared_axis_x_pop_enter,
                R.anim.shared_axis_x_pop_exit,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.shared_axis_x_pop_enter, R.anim.shared_axis_x_pop_exit)
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            resumeSourceChallenge()
        }
        super.onDestroy()
    }

    private fun resumeSourceChallenge() {
        if (challengeResumed) return
        challengeResumed = true
        val id = sourceId ?: return
        val type = if (isAnime) LibraryUpdateType.ANIME else LibraryUpdateType.MANGA
        if (sourceRequests.resumeChallenge(type, id) && !isAnime) {
            SourcePageLoadCoordinator.instance.enterRecoveryProbe(id)
        }
    }

    private fun shareWebpage(url: String) {
        try {
            startActivity(url.toUri().toShareIntent(this, type = "text/plain"))
        } catch (e: Exception) {
            toast(e.message)
        }
    }

    private fun openInBrowser(url: String) {
        openInBrowser(url, forceDefaultBrowser = true)
    }

    private fun clearCookies(url: String) {
        val cleared = network.cookieJar.remove(url.toHttpUrl())
        logcat { "Cleared $cleared cookies for: $url" }
    }

    companion object {
        private const val URL_KEY = "url_key"
        private const val SOURCE_KEY = "source_key"
        private const val TITLE_KEY = "title_key"
        private const val ANIME_KEY = "anime_key"

        internal fun extractSourceId(intent: Intent): Long? =
            if (intent.hasExtra(SOURCE_KEY)) intent.getLongExtra(SOURCE_KEY, -1L).takeIf { it != -1L } else null

        fun newIntent(
            context: Context,
            url: String,
            sourceId: Long? = null,
            title: String? = null,
            isAnime: Boolean = false,
        ): Intent {
            return Intent(context, WebViewActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(URL_KEY, url)
                if (sourceId != null) {
                    putExtra(SOURCE_KEY, sourceId)
                }
                putExtra(TITLE_KEY, title)
                putExtra(ANIME_KEY, isAnime)
            }
        }
    }
}
