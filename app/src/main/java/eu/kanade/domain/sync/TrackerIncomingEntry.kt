package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import kotlinx.coroutines.CancellationException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TrackerIncomingEntry private constructor(
    val stack: Stack,
    val identity: SecondaryContentIdentity,
    private val privateNow: () -> Boolean,
    private val target: ContentSyncTarget?,
    private val providerGeneration: Long,
    private val privacyGeneration: Long,
    private val parent: TrackerIncomingEntry? = null,
    private val leaseToken: String? = null,
) {
    private val scope = target?.repository?.scope

    @Volatile
    private var closed = false
    val isCurrent: Boolean get() = !closed &&
        (parent == null || parent.isCurrent) &&
        (leaseToken == null || entries[leaseToken] === this) &&
        !privateNow() &&
        providerGeneration == ContentSessions.providerGeneration &&
        privacyGeneration == ContentPrivacyBoundary.generation &&
        !ContentPrivacyBoundary.isChanging &&
        (target == null || target.repository.scope == scope)

    suspend fun validate() {
        check(isCurrent) { "Tracker entry expired" }
        require(SecondaryContentRows.current(stack, listOf(identity))) { "Tracker entry lifetime changed" }
        require(ContentSessions.provider?.target(stack, identity.editionId, -1L) == target) {
            "Tracker entry binding changed"
        }
        check(isCurrent) { "Tracker entry expired" }
    }

    fun close() {
        closed = true
        entries.entries.removeIf { it.value === this || it.value.parent === this }
    }

    fun token(): String {
        check(isCurrent)
        val token = UUID.randomUUID().toString()
        entries[token] = TrackerIncomingEntry(
            stack,
            identity,
            privateNow,
            target,
            providerGeneration,
            privacyGeneration,
            parent = this,
            leaseToken = token,
        )
        return token
    }

    companion object {
        private val entries = ConcurrentHashMap<String, TrackerIncomingEntry>()
        fun resolve(token: String): TrackerIncomingEntry? = entries[token]?.takeIf { it.isCurrent }
        fun release(token: String) {
            entries.remove(token)
        }

        suspend fun observe(
            previous: TrackerIncomingEntry?,
            stack: Stack,
            parentId: Long,
            sourceId: Long,
            url: String,
            privateNow: () -> Boolean,
        ): TrackerIncomingEntry {
            if (previous != null &&
                previous.stack == stack &&
                previous.identity.editionId == parentId &&
                previous.identity.sourceId == sourceId &&
                previous.identity.url == url &&
                previous.isCurrent
            ) {
                try {
                    previous.validate()
                    check(!privateNow())
                    return previous
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                }
            }
            previous?.close()
            return capture(stack, parentId, sourceId, url, privateNow)
        }

        suspend fun capture(
            stack: Stack,
            parentId: Long,
            sourceId: Long,
            url: String,
            privateNow: () -> Boolean,
        ): TrackerIncomingEntry {
            val provider = ContentSessions.providerGeneration
            val privacy = ContentPrivacyBoundary.generation
            check(!privateNow())
            val identity = SecondaryContentRows.identity(stack, parentId, sourceId, url)
            val target = ContentSessions.provider?.target(stack, parentId, -1L)
            return TrackerIncomingEntry(stack, identity, privateNow, target, provider, privacy).also { it.validate() }
        }
    }
}
