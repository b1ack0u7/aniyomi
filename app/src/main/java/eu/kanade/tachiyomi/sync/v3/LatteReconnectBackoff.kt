package eu.kanade.tachiyomi.sync.v3

import eu.kanade.domain.sync.LibrarySyncRetry

internal class LatteReconnectBackoff(jitter: (Long) -> Long = { kotlin.random.Random.nextLong(it + 1) }) {
    private val retry = LibrarySyncRetry(jitter)
    private var serverDeadline = 0L

    fun canAttempt(now: Long, eligible: Boolean, recoverable: Boolean): Boolean {
        if (!recoverable) {
            retry.succeeded()
            serverDeadline = 0L
            return false
        }
        if (!eligible) {
            return false
        }
        return now >= serverDeadline && retry.remaining(now) == 0L
    }

    fun onNetworkOnline() {
        retry.resetClientBackoff()
    }

    fun remaining(now: Long): Long = maxOf(retry.remaining(now), (serverDeadline - now).coerceAtLeast(0L))

    fun attempted(now: Long, retryAfterSeconds: Long? = null) {
        val serverDelay = retryAfterSeconds?.coerceIn(0, 86_400)?.times(1_000) ?: 0L
        if (serverDelay > 0L) {
            serverDeadline = maxOf(serverDeadline, now + serverDelay)
        }
        retry.failed(now, retryAfterSeconds)
    }
}
