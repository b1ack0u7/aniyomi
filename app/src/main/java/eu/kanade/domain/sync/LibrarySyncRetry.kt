package eu.kanade.domain.sync

import kotlin.random.Random

internal class LibrarySyncRetry(private val jitter: (Long) -> Long = { Random.nextLong(it + 1) }) {
    private var delayMillis = INITIAL_DELAY_MS
    private var backoffDeadline = 0L
    private var serverRetryDeadline = 0L

    @Synchronized
    fun remaining(now: Long): Long = (maxOf(backoffDeadline, serverRetryDeadline) - now).coerceAtLeast(0L)

    @Synchronized
    fun failed(now: Long, retryAfterSeconds: Long? = null): Long {
        val serverDelay = retryAfterSeconds?.coerceIn(0, 86_400)?.times(1_000) ?: 0L
        val clientDelay = delayMillis / 2 + jitter(delayMillis / 2)
        backoffDeadline = now + clientDelay
        if (serverDelay > 0L) {
            serverRetryDeadline = maxOf(serverRetryDeadline, now + serverDelay)
        }
        delayMillis = (delayMillis * 2).coerceAtMost(MAX_DELAY_MS)
        return maxOf(clientDelay, (serverRetryDeadline - now).coerceAtLeast(0L))
    }

    @Synchronized
    fun resetClientBackoff() {
        delayMillis = INITIAL_DELAY_MS
        backoffDeadline = 0L
    }

    @Synchronized
    fun succeeded() {
        delayMillis = INITIAL_DELAY_MS
        backoffDeadline = 0L
        serverRetryDeadline = 0L
    }

    private companion object {
        const val INITIAL_DELAY_MS = 5_000L
        const val MAX_DELAY_MS = 300_000L
    }
}
