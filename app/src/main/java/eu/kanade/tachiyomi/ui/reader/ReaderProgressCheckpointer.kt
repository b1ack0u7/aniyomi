package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import kotlin.math.abs

/**
 * Throttles per-page reading checkpoints while immediately flushing first real progress,
 * deliberate seeks, chapter completion, periodic time/page thresholds, and explicit boundaries.
 */
internal class ReaderProgressCheckpointer(
    private val periodicIntervalMs: Long = DEFAULT_PERIODIC_INTERVAL_MS,
    private val periodicPageInterval: Int = DEFAULT_PERIODIC_PAGE_INTERVAL,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Checkpoint(
        val readerChapter: ReaderChapter,
        val chapterId: Long,
        val pageIndex: Int,
        val completed: Boolean,
        val historyActivity: Boolean,
        val deliberate: Boolean,
        val occurredAtUtcMs: Long,
        val historyObservation: Long,
    )

    private var activeChapterId: Long? = null
    private var lastPersistedElapsedMs: Long? = null
    private var lastPersistedPageIndex: Int? = null
    private var lastPersistedCompleted: Boolean = false
    private var pending: Checkpoint? = null

    @Synchronized
    fun onProgress(
        readerChapter: ReaderChapter,
        chapterId: Long,
        pageIndex: Int,
        completed: Boolean,
        deliberate: Boolean,
        historyActivity: Boolean,
        historyObservation: Long,
    ): List<Checkpoint> {
        val occurredAtUtcMs = wallClock()
        val nowElapsedMs = monotonicClock()
        val emitted = mutableListOf<Checkpoint>()
        if (activeChapterId != chapterId) {
            pending?.let {
                emitted += it
                pending = null
            }
            activeChapterId = chapterId
            lastPersistedElapsedMs = null
            lastPersistedPageIndex = null
            lastPersistedCompleted = false
        }

        val completionChanged = completed && !lastPersistedCompleted
        val positionChanged = lastPersistedPageIndex != pageIndex
        if (!deliberate && !completionChanged && (!historyActivity || !positionChanged)) {
            return emitted
        }

        val previousPending = pending
        val mergedHistoryActivity = historyActivity || previousPending?.historyActivity == true
        // Keep the last real activity tick's barrier observation so a no-activity tick cannot adopt a newer barrier.
        val mergedObservation = if (historyActivity || previousPending == null) {
            historyObservation
        } else {
            previousPending.historyObservation
        }
        val mergedOccurredAt = if (historyActivity || previousPending == null) {
            occurredAtUtcMs
        } else {
            previousPending.occurredAtUtcMs
        }
        val candidate = Checkpoint(
            readerChapter = readerChapter,
            chapterId = chapterId,
            pageIndex = pageIndex,
            completed = completed,
            historyActivity = mergedHistoryActivity,
            deliberate = deliberate,
            occurredAtUtcMs = mergedOccurredAt,
            historyObservation = mergedObservation,
        )

        val pageDelta = lastPersistedPageIndex?.let { abs(pageIndex - it) } ?: 0
        val periodicTimeDue = lastPersistedElapsedMs?.let { nowElapsedMs - it >= periodicIntervalMs } == true
        val periodicPagesDue = periodicPageInterval > 0 && pageDelta >= periodicPageInterval
        val periodicDue = (periodicTimeDue || periodicPagesDue) && positionChanged
        val firstRealProgress = lastPersistedElapsedMs == null && mergedHistoryActivity
        if (deliberate || completed || firstRealProgress || periodicDue) {
            pending = null
            lastPersistedElapsedMs = nowElapsedMs
            lastPersistedPageIndex = pageIndex
            lastPersistedCompleted = lastPersistedCompleted || completed
            emitted += candidate
        } else {
            pending = candidate
        }
        return emitted
    }

    @Synchronized
    fun flush(chapterId: Long? = null): Checkpoint? {
        val current = pending ?: return null
        if (chapterId != null && current.chapterId != chapterId) return null
        pending = null
        lastPersistedElapsedMs = monotonicClock()
        lastPersistedPageIndex = current.pageIndex
        lastPersistedCompleted = lastPersistedCompleted || current.completed
        return current
    }

    @Synchronized
    fun reset() {
        activeChapterId = null
        lastPersistedElapsedMs = null
        lastPersistedPageIndex = null
        lastPersistedCompleted = false
        pending = null
    }

    companion object {
        const val DEFAULT_PERIODIC_INTERVAL_MS: Long = 15_000L
        const val DEFAULT_PERIODIC_PAGE_INTERVAL: Int = 5
    }
}
