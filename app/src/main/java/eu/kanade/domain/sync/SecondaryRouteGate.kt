package eu.kanade.domain.sync

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

fun showSecondaryRouteBlocked() {
    val application = Injekt.get<Application>()
    Handler(Looper.getMainLooper()).post {
        application.toast(AYMR.strings.sync_secondary_action_unavailable)
    }
}

fun showNotificationActionBlocked() {
    val application = Injekt.get<Application>()
    Handler(Looper.getMainLooper()).post {
        application.toast(AYMR.strings.sync_notification_action_unavailable)
    }
}

fun showCategoryDecisionBlocked() {
    val application = Injekt.get<Application>()
    Handler(Looper.getMainLooper()).post {
        application.toast(AYMR.strings.sync_category_decision_unavailable)
    }
}

private fun showRouteToast(context: Context, message: StringResource) {
    val target = context.applicationContext ?: context
    Handler(Looper.getMainLooper()).post {
        target.toast(message)
    }
}

fun showIncognitoBlocked() {
    showIncognitoBlocked(Injekt.get<Application>())
}

fun showIncognitoBlocked(context: Context) {
    showRouteToast(context, AYMR.strings.sync_action_blocked_incognito)
}

fun showExternalPlayerIncognitoBlocked() {
    showExternalPlayerIncognitoBlocked(Injekt.get<Application>())
}

fun showExternalPlayerIncognitoBlocked(context: Context) {
    showRouteToast(context, AYMR.strings.sync_action_blocked_external_player)
}

fun showSyncRouteBlocked() {
    showSyncRouteBlocked(Injekt.get<Application>())
}

fun showSyncRouteBlocked(context: Context) {
    showRouteToast(context, AYMR.strings.sync_action_blocked_sync_route)
}

fun showStaleViewBlocked() {
    showStaleViewBlocked(Injekt.get<Application>())
}

fun showStaleViewBlocked(context: Context) {
    showRouteToast(context, AYMR.strings.sync_action_blocked_stale)
}

/** Pending routes cannot publish private decisions or bypass an installed sync integration. */
class SecondaryRouteGate(
    private val privateNow: () -> Boolean,
    private val allowScoped: Boolean = false,
    private val onBlocked: (() -> Unit)? = null,
) {
    private val privacyGeneration = ContentPrivacyBoundary.generation
    private val initialPrivate = privateNow()
    private val generation = ContentSessions.providerGeneration
    private val provider = ContentSessions.provider
    private val watchers = mutableListOf<Job>()
    private val identities = mutableMapOf<Long, Pair<Long, String>>()

    @Volatile
    private var closed = false

    @Volatile
    private var contextInvalidated = false

    fun watch(scope: CoroutineScope, changes: Flow<Boolean>): SecondaryRouteGate = apply {
        val watcher = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            changes.collect(::observePrivacy)
        }
        synchronized(watchers) {
            if (closed) watcher.cancel() else watchers += watcher
        }
    }

    fun observePrivacy(private: Boolean) {
        if (private != initialPrivate) {
            contextInvalidated = true
            close()
        }
    }

    @Synchronized
    fun observeIdentity(id: Long, source: Long, url: String): Boolean {
        val identity = source to url
        val previous = identities.putIfAbsent(id, identity)
        if (previous != null && previous != identity) {
            contextInvalidated = true
            close()
        }
        return !closed
    }

    private fun refreshContext() {
        observePrivacy(privateNow())
        if (ContentSessions.providerGeneration != generation ||
            ContentSessions.provider !== provider ||
            ContentPrivacyBoundary.isChanging ||
            ContentPrivacyBoundary.generation != privacyGeneration
        ) {
            contextInvalidated = true
            close()
        }
    }

    private fun notifyBlocked(stale: Boolean, privateIntent: Boolean) {
        val custom = onBlocked
        if (custom != null) {
            custom()
            return
        }
        when {
            stale -> showStaleViewBlocked()
            initialPrivate || privateIntent -> showIncognitoBlocked()
            !allowScoped && provider != null -> showSyncRouteBlocked()
            else -> showSecondaryRouteBlocked()
        }
    }

    fun allow(privateIntent: Boolean = false): Boolean {
        refreshContext()
        val permitted = !closed && !initialPrivate && !privateIntent && (allowScoped || provider == null)
        if (!permitted) notifyBlocked(stale = closed, privateIntent = privateIntent)
        return permitted
    }

    /** Re-checks context for an edit already authorized by [allow] before screen disposal closed the gate. */
    fun allowCommitted(privateIntent: Boolean = false): Boolean {
        refreshContext()
        val permitted = !contextInvalidated && !initialPrivate && !privateIntent && (allowScoped || provider == null)
        if (!permitted) notifyBlocked(stale = contextInvalidated, privateIntent = privateIntent)
        return permitted
    }

    fun close() {
        closed = true
        synchronized(watchers) {
            watchers.forEach { it.cancel() }
            watchers.clear()
        }
    }
}
