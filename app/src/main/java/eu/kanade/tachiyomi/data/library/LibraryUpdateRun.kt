package eu.kanade.tachiyomi.data.library

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal class LibraryUpdateRun(
    private val startDownloads: () -> Unit,
    private val onSuccess: () -> Unit,
    private val canDownload: () -> Boolean = { true },
) {
    private val hasDownloads = AtomicBoolean(false)

    suspend fun queueDownloads(enqueue: suspend (() -> Boolean) -> Boolean) {
        val caller = currentCoroutineContext()
        if (!caller.isActive || !canDownload()) return
        withContext(NonCancellable) {
            if (enqueue { caller.isActive && canDownload() }) hasDownloads.set(true)
        }
    }

    suspend fun execute(block: suspend LibraryUpdateRun.() -> LibraryUpdateSummary): LibraryUpdateSummary {
        return try {
            block().also {
                currentCoroutineContext().ensureActive()
                if (it.failed == 0 && !it.categoryExpired && !it.referenceReviewRequired) onSuccess()
            }
        } finally {
            // Cancellation must not strand downloads already saved by a completed source.
            if (hasDownloads.get() && canDownload()) startDownloads()
        }
    }
}
