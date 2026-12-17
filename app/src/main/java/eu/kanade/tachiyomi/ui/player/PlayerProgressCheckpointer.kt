package eu.kanade.tachiyomi.ui.player

import eu.kanade.tachiyomi.data.database.models.anime.Episode

/**
 * Throttles continuous 1Hz playback checkpoints while immediately flushing deliberate seeks,
 * completion crossings, first real progress, and explicit pause/switch/close boundaries.
 */
internal class PlayerProgressCheckpointer(
    private val periodicIntervalMs: Long = DEFAULT_PERIODIC_INTERVAL_MS,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Checkpoint(
        val episode: Episode,
        val episodeId: Long,
        val positionMs: Long,
        val durationMs: Long,
        val seen: Boolean,
        val completed: Boolean,
        val historyActivity: Boolean,
        val deliberate: Boolean,
        val occurredAtUtcMs: Long,
        val historyObservation: Long,
    )

    private var activeEpisodeId: Long? = null
    private var lastPersistedElapsedMs: Long? = null
    private var lastPersistedPositionMs: Long? = null
    private var lastPersistedDurationMs: Long? = null
    private var pending: Checkpoint? = null

    @Synchronized
    fun onProgress(
        episode: Episode,
        episodeId: Long,
        positionMs: Long,
        durationMs: Long,
        seen: Boolean,
        completed: Boolean,
        positionChanged: Boolean,
        durationChanged: Boolean,
        deliberate: Boolean,
        historyObservation: Long,
    ): List<Checkpoint> {
        val occurredAtUtcMs = wallClock()
        val nowElapsedMs = monotonicClock()
        val emitted = mutableListOf<Checkpoint>()
        if (activeEpisodeId != episodeId) {
            pending?.let {
                emitted += it
                pending = null
            }
            activeEpisodeId = episodeId
            lastPersistedElapsedMs = null
            lastPersistedPositionMs = null
            lastPersistedDurationMs = null
        }

        val historyActivity = positionChanged || deliberate
        if (!deliberate && !completed && !historyActivity && !durationChanged) {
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
            episode = episode,
            episodeId = episodeId,
            positionMs = positionMs,
            durationMs = durationMs,
            seen = seen,
            completed = completed,
            historyActivity = mergedHistoryActivity,
            deliberate = deliberate,
            occurredAtUtcMs = mergedOccurredAt,
            historyObservation = mergedObservation,
        )

        val periodicDue = lastPersistedElapsedMs?.let { nowElapsedMs - it >= periodicIntervalMs } == true &&
            (positionMs != lastPersistedPositionMs || durationMs != lastPersistedDurationMs)
        val firstRealProgress = lastPersistedElapsedMs == null && mergedHistoryActivity
        if (deliberate || completed || firstRealProgress || periodicDue) {
            pending = null
            lastPersistedElapsedMs = nowElapsedMs
            lastPersistedPositionMs = positionMs
            lastPersistedDurationMs = durationMs
            emitted += candidate
        } else {
            pending = candidate
        }
        return emitted
    }

    @Synchronized
    fun flush(episodeId: Long? = null): Checkpoint? {
        val current = pending ?: return null
        if (episodeId != null && current.episodeId != episodeId) return null
        pending = null
        lastPersistedElapsedMs = monotonicClock()
        lastPersistedPositionMs = current.positionMs
        lastPersistedDurationMs = current.durationMs
        return current
    }

    @Synchronized
    fun reset() {
        activeEpisodeId = null
        lastPersistedElapsedMs = null
        lastPersistedPositionMs = null
        lastPersistedDurationMs = null
        pending = null
    }

    companion object {
        const val DEFAULT_PERIODIC_INTERVAL_MS: Long = 30_000L
    }
}
