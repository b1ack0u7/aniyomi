package eu.kanade.tachiyomi.ui.base.delegate

import android.app.Activity
import android.content.Intent
import android.os.Build
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.ui.security.UnlockActivity
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil
import eu.kanade.tachiyomi.util.system.AuthenticatorUtil.isAuthenticationSupported
import eu.kanade.tachiyomi.util.view.setSecureScreen
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy

interface SecureActivityDelegate {
    fun registerSecureActivity(
        activity: AppCompatActivity,
        alwaysSecure: Boolean = false,
        incognitoFlow: Flow<Boolean>? = null,
    )

    companion object {
        /**
         * Set to true if we need the first activity to authenticate.
         *
         * Always require unlock if app is killed.
         */
        var requireUnlock = true

        fun onApplicationStopped() {
            val preferences = Injekt.get<SecurityPreferences>()
            if (!preferences.useAuthenticator().get()) return

            if (!AuthenticatorUtil.isAuthenticating) {
                // Return if app is closed in locked state
                if (requireUnlock) return
                // Save app close time if lock is delayed
                if (preferences.lockAppAfter().get() > 0) {
                    preferences.lastAppClosed().set(System.currentTimeMillis())
                }
            }
        }

        /**
         * Checks if unlock is needed when app comes foreground.
         */
        fun onApplicationStart() {
            val preferences = Injekt.get<SecurityPreferences>()
            if (!preferences.useAuthenticator().get()) return

            val lastClosedPref = preferences.lastAppClosed()

            // `requireUnlock` can be true on process start or if app was closed in locked state
            if (!AuthenticatorUtil.isAuthenticating && !requireUnlock) {
                requireUnlock = when (val lockDelay = preferences.lockAppAfter().get()) {
                    -1 -> false // Never
                    0 -> true // Always
                    else -> lastClosedPref.get() + lockDelay * 60_000 <= System.currentTimeMillis()
                }
            }

            lastClosedPref.delete()
        }

        fun unlock() {
            requireUnlock = false
        }
    }
}

class SecureActivityDelegateImpl : SecureActivityDelegate, DefaultLifecycleObserver {

    private lateinit var activity: AppCompatActivity
    private var alwaysSecure = false
    private var incognitoFlow: Flow<Boolean>? = null

    private val preferences: BasePreferences by injectLazy()
    private val sourcePreferences: SourcePreferences by injectLazy()
    private val securityPreferences: SecurityPreferences by injectLazy()

    override fun registerSecureActivity(
        activity: AppCompatActivity,
        alwaysSecure: Boolean,
        incognitoFlow: Flow<Boolean>?,
    ) {
        this.activity = activity
        this.alwaysSecure = alwaysSecure
        this.incognitoFlow = incognitoFlow
        activity.lifecycle.addObserver(this)
    }

    override fun onCreate(owner: LifecycleOwner) {
        setSecureScreen()
    }

    override fun onResume(owner: LifecycleOwner) {
        setAppLock()
    }

    private fun setSecureScreen() {
        val secureScreenFlow = securityPreferences.secureScreen().changes()
        val incognitoModeFlow = incognitoFlow ?: defaultSecureIncognitoFlow(preferences, sourcePreferences)
        combine(secureScreenFlow, incognitoModeFlow) { secureScreen, incognitoMode ->
            resolveSecureScreen(alwaysSecure, secureScreen, incognitoMode)
        }
            .distinctUntilChanged()
            .onEach(activity.window::setSecureScreen)
            .launchIn(activity.lifecycleScope)
    }

    private fun setAppLock() {
        if (!securityPreferences.useAuthenticator().get()) return
        if (activity.isAuthenticationSupported()) {
            if (!SecureActivityDelegate.requireUnlock) return
            activity.startActivity(Intent(activity, UnlockActivity::class.java))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
            } else {
                @Suppress("DEPRECATION")
                activity.overridePendingTransition(0, 0)
            }
        } else {
            securityPreferences.useAuthenticator().set(false)
        }
    }
}

internal fun resolveSecureScreen(
    alwaysSecure: Boolean,
    secureScreen: SecurityPreferences.SecureScreenMode,
    incognitoMode: Boolean,
): Boolean {
    return alwaysSecure ||
        secureScreen == SecurityPreferences.SecureScreenMode.ALWAYS ||
        secureScreen == SecurityPreferences.SecureScreenMode.INCOGNITO &&
        incognitoMode
}

internal fun defaultSecureIncognitoFlow(
    basePreferences: BasePreferences,
    sourcePreferences: SourcePreferences,
): Flow<Boolean> {
    return combine(
        basePreferences.incognitoMode().changes(),
        sourcePreferences.incognitoMangaExtensions().changes(),
        sourcePreferences.incognitoAnimeExtensions().changes(),
    ) { globalIncognito, incognitoManga, incognitoAnime ->
        globalIncognito || incognitoManga.isNotEmpty() || incognitoAnime.isNotEmpty()
    }.distinctUntilChanged()
}

internal fun scopedSecureIncognitoFlow(
    sourceIdFlow: Flow<Long?>,
    subscribeIncognito: (Long) -> Flow<Boolean>,
    basePreferences: BasePreferences,
    incognitoExtensionsFlow: Flow<Set<String>>,
    alwaysIncognitoWhenUnresolved: Boolean = false,
): Flow<Boolean> {
    return sourceIdFlow.flatMapLatest { sourceId ->
        if (sourceId != null) {
            subscribeIncognito(sourceId)
        } else if (alwaysIncognitoWhenUnresolved) {
            flowOf(true)
        } else {
            // Fail-closed until sourceId resolves if any incognito extension exists.
            combine(
                basePreferences.incognitoMode().changes(),
                incognitoExtensionsFlow,
            ) { globalIncognito, incognitoExtensions ->
                globalIncognito || incognitoExtensions.isNotEmpty()
            }
        }
    }.distinctUntilChanged()
}
