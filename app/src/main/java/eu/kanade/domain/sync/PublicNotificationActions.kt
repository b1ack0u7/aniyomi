package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentBatch
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Only public origins are retained; process death invalidates outstanding mutation buttons. */
class PublicNotificationActions(private val capacity: Int = 256) {
    init {
        require(capacity > 0)
    }

    data class Origin(
        val stack: Stack,
        val parentId: Long,
        val source: Long,
        val url: String,
        val gate: SecondaryRouteGate,
        val itemUrls: Set<String>,
        val action: String,
        val context: SecondaryContentContext? = null,
        val selection: SecondaryContentContext.Selection? = null,
        val lifetime: CoroutineScope? = null,
        val groupId: Int = 0,
        private val decisionCurrent: () -> Boolean = { true },
    ) {
        private val mutex = Mutex()
        private var committed = false

        val isCurrent: Boolean get() = gate.allow() && decisionCurrent()

        suspend fun validate(): Boolean = isCurrent &&
            (
                context == null ||
                    selection?.let {
                        context.validate(it) && NotificationContentRows.eligible(stack, it.identities)
                    } == true
                ) &&
            isCurrent

        suspend fun complete(identities: List<SecondaryContentIdentity>): SecondaryContentBatch? {
            val observed = selection ?: return null
            if (!validate() || identities.any { it !in observed.identities }) return null
            return context?.prepare(
                observed,
                identities.map {
                    SecondaryContentMutation(it, completion = true, observedNotificationSelection = observed.identities)
                },
                decisionCurrent = { isCurrent },
            )
        }

        fun close() {
            gate.close()
            context?.close()
            lifetime?.cancel()
        }

        suspend fun commit(write: suspend () -> Unit, effects: suspend () -> Unit): Boolean = mutex.withLock {
            if (committed || !isCurrent) return@withLock false
            write()
            committed = true
            if (isCurrent) effects()
            true
        }
    }

    private val origins = linkedMapOf<String, Origin>()
    private val requests = mutableMapOf<Triple<Stack, Long, String>, Any>()
    class NotificationOwner internal constructor(
        internal val stack: Stack,
        internal val parentId: Long,
        internal val catalogItems: List<SecondaryContentIdentity>?,
    )
    private val notifications = linkedMapOf<Pair<Stack, Long>, NotificationOwner>()

    @Synchronized
    fun beginNotification(
        stack: Stack,
        parentId: Long,
        catalogItems: List<SecondaryContentIdentity>? = null,
    ): NotificationOwner {
        val key = stack to parentId
        requests.keys.filter { it.first == stack && it.second == parentId }.forEach(requests::remove)
        origins.filterValues { it.stack == stack && it.parentId == parentId }.keys.toList()
            .forEach { close(origins.remove(it)!!) }
        val owner = NotificationOwner(stack, parentId, catalogItems?.toList())
        notifications.remove(key)
        notifications[key] = owner
        while (notifications.size > capacity) {
            val expired = notifications.entries.first().value
            notifications.remove(notifications.keys.first())
            origins.filterValues { it.stack == expired.stack && it.parentId == expired.parentId }.keys.toList()
                .forEach { close(origins.remove(it)!!) }
        }
        return owner
    }

    @Synchronized
    fun current(owner: NotificationOwner): Boolean = notifications[owner.stack to owner.parentId] === owner

    suspend fun captureContent(
        stack: Stack,
        parentId: Long,
        source: Long,
        url: String,
        privateNow: () -> Boolean,
        changes: Flow<Boolean>,
        scope: CoroutineScope,
        identities: List<SecondaryContentIdentity>,
        action: String,
        legacyWriter: (() -> SecondaryContentWriter)? = null,
        captureCurrent: () -> Boolean = { true },
    ): String? = captureObserved(
        stack, parentId, source, url, privateNow, changes, scope, identities, action, legacyWriter,
        captureCurrent, navigation = false, groupId = 0,
    )

    suspend fun captureNavigation(
        stack: Stack,
        parentId: Long,
        source: Long,
        url: String,
        privateNow: () -> Boolean,
        changes: Flow<Boolean>,
        scope: CoroutineScope,
        identity: SecondaryContentIdentity,
        action: String,
        groupId: Int = 0,
        captureCurrent: () -> Boolean = { true },
    ): String? = captureObserved(
        stack, parentId, source, url, privateNow, changes, scope, listOf(identity), action, null,
        captureCurrent, navigation = true, groupId = groupId,
    )

    private suspend fun captureObserved(
        stack: Stack,
        parentId: Long,
        source: Long,
        url: String,
        privateNow: () -> Boolean,
        changes: Flow<Boolean>,
        scope: CoroutineScope,
        identities: List<SecondaryContentIdentity>,
        action: String,
        legacyWriter: (() -> SecondaryContentWriter)? = null,
        captureCurrent: () -> Boolean,
        navigation: Boolean,
        groupId: Int,
    ): String? {
        val key = Triple(stack, parentId, action)
        val request = Any()
        synchronized(this) {
            if (!captureCurrent()) return null
            requests[key] = request
            origins.filterValues { Triple(it.stack, it.parentId, it.action) == key }.keys.toList()
                .forEach { close(origins.remove(it)!!) }
        }
        if (privateNow() || identities.isEmpty()) {
            synchronized(this) { if (requests[key] === request) requests.remove(key) }
            return null
        }
        val lifetime = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        val context = if (legacyWriter == null) {
            SecondaryContentContext(stack, lifetime, { privateNow() }, { changes }, onBlocked = {})
        } else {
            SecondaryContentContext(
                stack,
                lifetime,
                { privateNow() },
                { changes },
                onBlocked = {},
                legacyWriter = legacyWriter,
            )
        }
        var retained = false
        try {
            require(
                identities.all {
                    it.editionId == parentId &&
                        it.sourceId == source &&
                        it.url == url &&
                        it.editionGeneration != null &&
                        it.editionBindings != null &&
                        (
                            navigation &&
                                identities.size == 1 &&
                                it.itemId == -1L &&
                                it.itemUrl == null &&
                                it.itemGeneration == null &&
                                it.itemBindings == null ||
                                it.itemId != -1L &&
                                it.itemUrl != null &&
                                it.itemGeneration != null &&
                                it.itemBindings != null
                            )
                },
            )
            require(identities.map { it.itemId }.distinct().size == identities.size)
            require(identities.map { it.itemUrl }.distinct().size == identities.size)
            if (!context.observe(identities)) return null
            val selection = context.capture(identities, reportBlocked = false) ?: return null
            if (selection.isPrivate ||
                !context.validate(selection) ||
                !NotificationContentRows.eligible(stack, selection.identities)
            ) {
                return null
            }
            val gate = SecondaryRouteGate(privateNow, allowScoped = true, onBlocked = {}).watch(lifetime, changes)
            if (!gate.allow()) {
                gate.close()
                return null
            }
            return synchronized(this) {
                if (requests[key] !== request || !captureCurrent()) return@synchronized null
                while (origins.size >= capacity) close(origins.remove(origins.keys.first())!!)
                UUID.randomUUID().toString().also {
                    origins[it] = Origin(
                        stack, parentId, source, url, gate,
                        identities.mapNotNull { identity -> identity.itemUrl }.toSet(), action,
                        context, selection, lifetime, groupId, captureCurrent,
                    )
                    retained = true
                }
            }
        } finally {
            synchronized(this) { if (requests[key] === request) requests.remove(key) }
            if (!retained) {
                context.close()
                lifetime.cancel()
            }
        }
    }

    private fun close(origin: Origin) {
        origin.close()
    }

    @Synchronized
    fun currentTokens(stack: Stack, parentId: Long, owner: NotificationOwner? = null): Array<String> {
        if (owner != null && !current(owner)) return emptyArray()
        return origins.entries.filter { it.value.stack == stack && it.value.parentId == parentId }
            .map { it.key }.toTypedArray()
    }

    @Synchronized
    fun cancel(token: String?) {
        origins.remove(token)?.let(::close)
    }

    @Synchronized
    fun capture(
        stack: Stack,
        parentId: Long,
        source: Long,
        url: String,
        privateNow: () -> Boolean,
        changes: Flow<Boolean>,
        scope: CoroutineScope,
        itemUrls: Set<String> = emptySet(),
        action: String = "",
    ): String? {
        if (privateNow() || ContentSessions.provider != null) return null
        val gate = SecondaryRouteGate(privateNow = privateNow, onBlocked = {}).watch(scope, changes)
        if (!gate.allow()) {
            gate.close()
            return null
        }
        while (origins.size >= capacity) {
            val first = origins.entries.first()
            close(first.value)
            origins.remove(first.key)
        }
        return UUID.randomUUID().toString().also {
            origins[it] =
                Origin(stack, parentId, source, url, gate, itemUrls.toSet(), action)
        }
    }

    @Synchronized
    fun takeNavigation(token: String?, action: String): Origin? {
        val origin = origins.remove(token) ?: return null
        if (origin.action != action || origin.context == null || origin.selection == null || !origin.gate.allow()) {
            origin.close()
            return null
        }
        return origin
    }

    @Synchronized
    fun take(
        token: String?,
        stack: Stack,
        parentId: Long,
        itemUrls: Set<String> = emptySet(),
        action: String = "",
    ): Origin? {
        val origin = origins.remove(token) ?: return null
        if (origin.stack != stack ||
            origin.parentId != parentId ||
            origin.itemUrls != itemUrls ||
            origin.action != action ||
            !origin.gate.allow()
        ) {
            close(origin)
            return null
        }
        return origin
    }
}

object NotificationMutationOrigins {
    val actions = PublicNotificationActions()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
}
