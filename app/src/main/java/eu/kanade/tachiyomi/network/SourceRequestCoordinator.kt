package eu.kanade.tachiyomi.network

import android.content.SharedPreferences
import androidx.core.content.edit
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.core.common.util.lang.causeChain
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.download.service.MangaDownloadPolicy
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

class SourceRequestCoordinator(
    private val mangaStore: SharedPreferences,
    private val animeStore: SharedPreferences,
    private val preferences: DownloadPreferences,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val locks = ConcurrentHashMap<Pair<LibraryUpdateType, Long>, Mutex>()
    private val nextRequests = ConcurrentHashMap<Pair<LibraryUpdateType, Long>, Long>()

    fun forbidden(type: LibraryUpdateType, source: Long): Boolean = store(type).getBoolean("forbidden_$source", false)

    fun challenge(type: LibraryUpdateType, source: Long): Boolean = store(type).getBoolean("challenge_$source", false)

    fun blocked(type: LibraryUpdateType, source: Long): Boolean =
        forbidden(type, source) || challenge(type, source)

    fun deadline(type: LibraryUpdateType, source: Long): Long = store(type).getLong("until_$source", 0L)

    fun readerTransientFailures(source: Long): Int = mangaStore.getInt("reader_failures_$source", 0)

    fun mangaRestriction(source: Long): SourceAccessRestriction? = synchronized(mangaStore) {
        val currentTime = now()
        val forbidden = forbidden(LibraryUpdateType.MANGA, source)
        val challenge = challenge(LibraryUpdateType.MANGA, source)
        val rateLimitUntil = mangaStore.getLong("rate_limit_until_$source", 0L)
        val rateLimited = rateLimitUntil > 0L
        val retryAt = retryDeadline(LibraryUpdateType.MANGA, source)
        val readerCooldown = readerEscalatedCooldownDeadline(LibraryUpdateType.MANGA, source, currentTime)
        when {
            forbidden && rateLimited -> SourceAccessRestriction.ForbiddenAndRateLimited(retryAt)
            forbidden -> SourceAccessRestriction.Forbidden(retryAt.takeIf { it > 0L })
            challenge -> SourceAccessRestriction.CloudflareChallenge(rateLimitUntil.takeIf { it > currentTime })
            rateLimited -> SourceAccessRestriction.RateLimited(retryAt)
            readerCooldown > currentTime -> SourceAccessRestriction.TemporaryCooldown(readerCooldown)
            else -> null
        }
    }

    private fun readerEscalatedCooldownDeadline(type: LibraryUpdateType, source: Long, currentTime: Long): Long {
        val store = store(type)
        if (store.getInt("reader_failures_$source", 0) < READER_ESCALATION_STREAK) return 0L
        val deadline = store.getLong("reader_error_until_$source", 0L)
        return if (deadline > currentTime) deadline else 0L
    }

    private fun retryDeadline(type: LibraryUpdateType, source: Long): Long {
        val store = store(type)
        val rateLimitUntil = store.getLong("rate_limit_until_$source", 0L)
        return maxOf(
            store.sourceErrorDeadline(source),
            rateLimitUntil,
            if (rateLimitUntil > 0L) deadline(type, source) else 0L,
        )
    }

    fun observeMangaRestriction(source: Long) = callbackFlow<SourceAccessRestriction?> {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key.endsWith("_$source")) trySend(mangaRestriction(source))
        }
        mangaStore.registerOnSharedPreferenceChangeListener(listener)
        trySend(mangaRestriction(source))
        awaitClose { mangaStore.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().distinctUntilChanged()

    fun resumeChallenges(type: LibraryUpdateType) {
        val store = store(type)
        synchronized(store) {
            store.edit {
                store.all.keys.filter { it.startsWith("challenge_") }.forEach { remove(it) }
            }
        }
    }

    fun resumeChallenge(type: LibraryUpdateType, source: Long): Boolean {
        val store = store(type)
        return synchronized(store) {
            val hadChallenge = challenge(type, source)
            if (hadChallenge) {
                store.edit { remove("challenge_$source") }
            }
            hadChallenge
        }
    }

    fun resumeForbidden(type: LibraryUpdateType, source: Long): Boolean {
        val store = store(type)
        return synchronized(store) {
            if (retryDeadline(type, source) > now()) return@synchronized false
            if (forbidden(type, source)) store.edit { remove("forbidden_$source") }
            true
        }
    }

    suspend fun <T> withReaderRequest(source: Long, block: suspend () -> T): T {
        checkReady(LibraryUpdateType.MANGA, source, reader = true)
        return execute(LibraryUpdateType.MANGA, source, reader = true, block = block)
    }

    suspend fun <T> withRequest(type: LibraryUpdateType, source: Long, block: suspend () -> T): T {
        val key = type to source
        return locks.getOrPut(key) { Mutex() }.withLock {
            checkReady(type, source)
            val delayMillis = ((nextRequests[key] ?: 0L) - now()).coerceAtLeast(0L)
            if (delayMillis > 0L) delay(delayMillis)
            checkReady(type, source)
            val recovering = store(type).getInt("failures_$source", 0) > 0 ||
                store(type).getInt("request_failures_$source", 0) > 0
            val requestDelay = if (
                type == LibraryUpdateType.MANGA && !preferences.smartMangaDownloads().get() && !recovering
            ) {
                0L
            } else {
                policy(type).requestDelayMillis(recovering)
            }
            nextRequests[key] = deadlineAfter(now(), requestDelay)
            execute(type, source, reader = false, block = block)
        }
    }

    private suspend fun <T> execute(
        type: LibraryUpdateType,
        source: Long,
        reader: Boolean,
        block: suspend () -> T,
    ): T = try {
        block().also { recordSuccess(type, source) }
    } catch (e: CancellationException) {
        if (e is TimeoutCancellationException) {
            val timeout = SocketTimeoutException(e.message ?: "Request timed out").apply { initCause(e) }
            recordFailure(type, source, timeout, reader)
        }
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        recordFailure(type, source, e, reader)
        throw e
    }

    private fun checkReady(type: LibraryUpdateType, source: Long, reader: Boolean = false) {
        val store = store(type)
        val currentTime = now()
        val rateLimitUntil = store.getLong("rate_limit_until_$source", 0L)
        if (forbidden(type, source)) {
            throw SourceRequestPausedException(
                retryAt = retryDeadline(type, source).takeIf { it > 0L },
                forbidden = true,
                rateLimited = rateLimitUntil > 0L,
            )
        }
        if (challenge(type, source)) {
            throw SourceRequestPausedException(
                retryAt = rateLimitUntil.takeIf { it > currentTime },
                rateLimited = rateLimitUntil > currentTime,
                challenge = true,
            )
        }
        if (reader) {
            if (rateLimitUntil > currentTime) {
                throw SourceRequestPausedException(
                    retryAt = rateLimitUntil,
                    rateLimited = true,
                )
            }
            val readerCooldown = store.getLong("reader_error_until_$source", 0L)
            if (readerCooldown > currentTime) {
                val escalated = store.getInt("reader_failures_$source", 0) >= READER_ESCALATION_STREAK
                throw SourceRequestPausedException(
                    retryAt = readerCooldown,
                    rateLimited = false,
                    temporaryCooldown = escalated,
                )
            }
            val legacyDeadline = store.legacySourceErrorDeadline(source)
            if (legacyDeadline > currentTime) {
                throw SourceRequestPausedException(
                    retryAt = legacyDeadline,
                    rateLimited = false,
                )
            }
            return
        }
        val deadline = deadline(type, source)
        if (deadline > currentTime) {
            throw SourceRequestPausedException(
                retryAt = deadline,
                rateLimited = rateLimitUntil > 0L,
            )
        }
    }

    private fun recordFailure(type: LibraryUpdateType, source: Long, error: Throwable, reader: Boolean) {
        val causes = error.causeChain()
        if (causes.any { it is CancellationException && it !is TimeoutCancellationException }) return
        val store = store(type)
        synchronized(store) {
            val http = causes.filterIsInstance<HttpException>().firstOrNull()
            if (causes.any { it is CloudflareChallengeException }) {
                store.edit { putBoolean("challenge_$source", true) }
            } else if (type == LibraryUpdateType.MANGA && http?.code == 403) {
                store.edit { putBoolean("forbidden_$source", true) }
            } else if (isRetryable(error)) {
                val now = now()
                if (reader && http?.code != 429) {
                    val readerFailures = (store.getInt("reader_failures_$source", 0) + 1).coerceAtMost(30)
                    val wait = readerTransientDelayMillis(readerFailures)
                    store.edit {
                        putInt("reader_failures_$source", readerFailures)
                        putLong(
                            "reader_error_until_$source",
                            maxOf(store.getLong("reader_error_until_$source", 0L), deadlineAfter(now, wait)),
                        )
                        if (store.getLong("rate_limit_until_$source", 0L) <= now) {
                            remove("rate_limit_until_$source")
                        }
                    }
                    return@synchronized
                }
                val failures = maxOf(
                    store.getInt("request_failures_$source", 0),
                    store.getInt("failures_$source", 0),
                ).coerceIn(0, 29) + 1
                val wait = maxOf(
                    policy(type).retryDelayMillis(failures),
                    MangaDownloadPolicy.parseRetryAfter(http?.retryAfter, now) ?: 0L,
                )
                store.edit {
                    putLong("until_$source", maxOf(deadline(type, source), deadlineAfter(now, wait)))
                    putLong("error_until_$source", maxOf(store.sourceErrorDeadline(source), deadlineAfter(now, wait)))
                    if (http?.code == 429) {
                        putLong(
                            "rate_limit_until_$source",
                            maxOf(store.getLong("rate_limit_until_$source", 0L), deadlineAfter(now, wait)),
                        )
                    } else if (store.getLong("rate_limit_until_$source", 0L) <= now) {
                        remove("rate_limit_until_$source")
                    }
                    putInt("request_failures_$source", failures)
                    putInt("request_successes_$source", 0)
                }
            }
        }
    }

    private fun recordSuccess(type: LibraryUpdateType, source: Long) {
        val store = store(type)
        synchronized(store) {
            val currentTime = now()
            if (blocked(type, source)) return
            val rateLimitUntil = store.getLong("rate_limit_until_$source", 0L)
            if (rateLimitUntil > currentTime) return
            val readerFailures = store.getInt("reader_failures_$source", 0)
            val readerErrorUntil = store.getLong("reader_error_until_$source", 0L)
            if (readerErrorUntil <= currentTime && (readerFailures > 0 || readerErrorUntil > 0L)) {
                store.edit {
                    remove("reader_failures_$source")
                    remove("reader_error_until_$source")
                }
            }
            if (rateLimitUntil > 0L) {
                store.edit { remove("rate_limit_until_$source") }
            }
            if (store.sourceErrorDeadline(source) > currentTime) return
            if (store.getInt("request_failures_$source", 0) == 0) return
            val successes = store.getInt("request_successes_$source", 0) + 1
            store.edit {
                putInt("request_successes_$source", successes.coerceAtMost(3))
                if (successes >= 3) putInt("request_failures_$source", 0)
            }
        }
    }

    private fun store(type: LibraryUpdateType) = when (type) {
        LibraryUpdateType.MANGA -> mangaStore
        LibraryUpdateType.ANIME -> animeStore
    }

    private fun policy(type: LibraryUpdateType): MangaDownloadPolicy = when (type) {
        LibraryUpdateType.ANIME -> MangaDownloadPolicy()
        LibraryUpdateType.MANGA -> MangaDownloadPolicy(
            preferences.smartMangaRequestIntervalMs().get(),
            preferences.smartMangaChapterDelaySeconds().get(),
            preferences.smartMangaBatchSize().get(),
            preferences.smartMangaBatchDelaySeconds().get(),
            preferences.smartMangaRetryInitialSeconds().get(),
            preferences.smartMangaRetryMaxSeconds().get(),
        )
    }

    companion object {
        private const val READER_ESCALATION_STREAK = 3

        fun isRetryable(error: Throwable): Boolean {
            val causes = error.causeChain()
            val nonRetryable = causes.any {
                (it is CancellationException && it !is TimeoutCancellationException) ||
                    it is CloudflareChallengeException
            }
            if (nonRetryable) return false
            val http = causes.filterIsInstance<HttpException>().firstOrNull()
            if (http != null) return http.code == 429 || http.code in 500..599
            return causes.any {
                it is TimeoutCancellationException ||
                    it is UnknownHostException ||
                    it is ConnectException ||
                    it is SocketException ||
                    it is InterruptedIOException
            }
        }

        private fun readerTransientDelayMillis(failures: Int): Long = when {
            failures <= 1 -> 2_000L
            failures == 2 -> 5_000L
            failures == 3 -> 15_000L
            failures == 4 -> 30_000L
            else -> 60_000L
        }

        private fun deadlineAfter(now: Long, delayMillis: Long): Long =
            if (now > Long.MAX_VALUE - delayMillis) Long.MAX_VALUE else now + delayMillis
    }
}

internal fun SharedPreferences.sourceErrorDeadline(source: Long): Long {
    val legacyFailure = getInt("failures_$source", 0) > 0 || getInt("request_failures_$source", 0) > 0
    return getLong("error_until_$source", if (legacyFailure) getLong("until_$source", 0L) else 0L)
}

internal fun SharedPreferences.legacySourceErrorDeadline(source: Long): Long {
    if (getLong("error_until_$source", -1L) != -1L) return 0L
    val legacyFailure = getInt("failures_$source", 0) > 0 || getInt("request_failures_$source", 0) > 0
    return if (legacyFailure) getLong("until_$source", 0L) else 0L
}

class SourceRequestPausedException(
    val retryAt: Long? = null,
    val forbidden: Boolean = false,
    val rateLimited: Boolean = false,
    val challenge: Boolean = false,
    val temporaryCooldown: Boolean = false,
) : Exception(
    when {
        forbidden -> "Source paused after HTTP 403. Resume this source manually when ready to retry."
        challenge || retryAt == null ->
            "Source paused: resolve the Cloudflare challenge in WebView and retry manually"
        else -> "Source paused until $retryAt"
    },
)
