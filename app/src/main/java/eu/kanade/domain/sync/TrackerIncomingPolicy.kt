package eu.kanade.domain.sync

import android.app.Application
import android.os.Handler
import android.os.Looper
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class TrackerIncomingAccountContextException : IllegalStateException(
    "Incoming tracking is unavailable for this service until its account context is supported.",
)

object TrackerIncomingPolicy {
    private val gatedServices = setOf(1L, 2L, 3L, 4L, 5L, 101L)
    fun permits(serviceId: Long): Boolean = serviceId !in gatedServices
    fun requireAllowed(serviceId: Long) {
        if (!permits(serviceId)) throw TrackerIncomingAccountContextException()
    }
}

fun showTrackerIncomingAccountContextBlocked() {
    val application = Injekt.get<Application>()
    Handler(Looper.getMainLooper()).post {
        application.toast(AYMR.strings.sync_tracker_incoming_account_context)
    }
}

fun <T : Any> trackerIncomingResultContains(result: Result<List<T>>?, item: T): Boolean =
    result?.getOrNull()?.any { it === item } == true

fun trackerIncomingSearchFailure(error: Throwable?): Throwable =
    if (error is TrackerIncomingAccountContextException) {
        error
    } else {
        IllegalStateException("Tracker search is unavailable. Search again.")
    }

fun <T : Any> trackerIncomingSelectionCurrent(
    result: Result<List<T>>?,
    item: T,
    callbackOwner: Any?,
    resultOwner: Any?,
    activeOwner: Any,
): Boolean = callbackOwner != null &&
    callbackOwner === resultOwner &&
    callbackOwner === activeOwner &&
    trackerIncomingResultContains(result, item)
