package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** Explicit private progress and marks overlay the current public rows. */
class PrivateProgressSession(
    val stack: Stack,
    val titleId: Long,
    val sourceId: Long,
    val titleUrl: String,
    private val privateNow: () -> Boolean,
    private val selectedItemValidator: suspend (Item) -> Boolean,
    private val freezeItemsAtOffer: Boolean = true,
) {
    constructor(
        stack: Stack,
        titleId: Long,
        sourceId: Long,
        titleUrl: String,
        privateNow: () -> Boolean,
    ) : this(stack, titleId, sourceId, titleUrl, privateNow, { true }, freezeItemsAtOffer = false)

    data class Item(val id: Long, val parentId: Long, val url: String)
    data class Cycle internal constructor(
        val item: Item,
        val titleGeneration: Long,
        val itemGeneration: Long,
        internal val owner: Any,
    )
    class Checkpoint internal constructor(
        val cycle: Cycle,
        internal val manualRevision: Long,
        internal val bookmarkRevision: Long,
        internal val fillerRevision: Long,
    )
    data class Progress(val position: Long, val completed: Boolean)
    data class Marks(val bookmark: Boolean? = null, val filler: Boolean? = null)
    data class BatchItemMutation(
        val itemId: Long,
        val completion: Boolean? = null,
        val bookmark: Boolean? = null,
        val filler: Boolean? = null,
    )
    data class ResetPreview internal constructor(val item: Item?, internal val revision: Long, internal val owner: Any)
    private data class Change(val position: Long? = null, val completed: Boolean? = null)

    private val provider = ContentSessions.provider
    private val owner = Any()
    private val providerGeneration = ContentSessions.providerGeneration
    private val items = mutableMapOf<Long, Item>()
    private val generations = mutableMapOf<Long, Long>()
    private val manualRevisions = mutableMapOf<Long, Long>()
    private val bookmarkRevisions = mutableMapOf<Long, Long>()
    private val fillerRevisions = mutableMapOf<Long, Long>()
    private val changes = mutableMapOf<Long, Change>()
    private val itemMarks = mutableMapOf<Long, Marks>()
    private val resetItems = mutableSetOf<Long>()
    private var titleGeneration = 0L
    private var titleReset = false
    private var revision = 0L
    private var closed = false
    private val revisions = MutableStateFlow(0L)
    val updates = revisions.asStateFlow()

    val hasChanges: Boolean
        @Synchronized get() = !closed &&
            (changes.isNotEmpty() || itemMarks.isNotEmpty() || titleReset || resetItems.isNotEmpty())

    val isClosed: Boolean
        @Synchronized get() = closed

    val isCurrent: Boolean
        @Synchronized get() {
            if (closed) return false
            if (ContentPrivacyBoundary.isChanging) return false
            val current = privateNow() &&
                ContentSessions.providerGeneration == providerGeneration &&
                ContentSessions.provider === provider
            if (!current) close()
            return !closed
        }

    @Synchronized
    internal fun snapshotItems(): Set<Item>? = if (freezeItemsAtOffer) items.values.toSet() else null

    suspend fun validateSelected(item: Item): Boolean {
        val valid = try {
            synchronized(this) { isCurrent && items[item.id] == item } &&
                selectedItemValidator(item) &&
                synchronized(this) { isCurrent && items[item.id] == item }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
        if (!valid && !ContentPrivacyBoundary.isChanging) close()
        return valid
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        items.clear()
        generations.clear()
        manualRevisions.clear()
        bookmarkRevisions.clear()
        fillerRevisions.clear()
        changes.clear()
        itemMarks.clear()
        resetItems.clear()
        PrivateProgressLaunches.forget(this)
        changed()
    }

    @Synchronized
    fun observeTitle(id: Long, source: Long, url: String): Boolean {
        if (id != titleId || source != sourceId || url != titleUrl) close()
        return isCurrent
    }

    @Synchronized
    fun observe(item: Item): Boolean {
        if (!isCurrent) return false
        if (item.parentId != titleId || items[item.id]?.let { it != item } == true) {
            close()
            return false
        }
        items[item.id] = item
        return true
    }

    @Synchronized
    fun cycle(item: Item): Cycle {
        check(observe(item)) { "Private progress identity expired" }
        return Cycle(item, titleGeneration, generations[item.id] ?: 0L, owner)
    }

    @Synchronized
    fun isCurrent(cycle: Cycle): Boolean = isCurrent &&
        cycle.owner === owner &&
        items[cycle.item.id] == cycle.item &&
        cycle.titleGeneration == titleGeneration &&
        cycle.itemGeneration == (generations[cycle.item.id] ?: 0L)

    @Synchronized
    fun preview(itemId: Long?): ResetPreview {
        check(isCurrent) { "Private progress context expired" }
        val item = itemId?.let { requireNotNull(items[it]) { "Private item was not observed" } }
        return ResetPreview(item, revision, owner)
    }

    @Synchronized
    fun reset(preview: ResetPreview) {
        check(isCurrent && preview.owner === owner && preview.revision == revision) { "Private reset preview expired" }
        val item = preview.item
        if (item == null) {
            titleGeneration++
            titleReset = true
            generations.clear()
            manualRevisions.clear()
            resetItems.clear()
            changes.clear()
        } else {
            check(items[item.id] == item) { "Private item identity changed" }
            generations[item.id] = (generations[item.id] ?: 0L) + 1
            manualRevisions.remove(item.id)
            resetItems.add(item.id)
            changes.remove(item.id)
        }
        changed()
    }

    @Synchronized
    fun checkpointToken(cycle: Cycle): Checkpoint? = if (isCurrent(cycle)) {
        Checkpoint(
            cycle,
            manualRevisions[cycle.item.id] ?: 0L,
            bookmarkRevisions[cycle.item.id] ?: 0L,
            fillerRevisions[cycle.item.id] ?: 0L,
        )
    } else {
        null
    }

    @Synchronized
    fun isCurrent(checkpoint: Checkpoint): Boolean = isCurrent(checkpoint.cycle) &&
        checkpoint.manualRevision == (manualRevisions[checkpoint.cycle.item.id] ?: 0L)

    @Synchronized
    fun applyBatch(
        mutations: List<BatchItemMutation>,
        guard: () -> Boolean = { true },
    ): Boolean {
        if (mutations.isEmpty()) return isCurrent && guard()
        if (!isCurrent || !guard()) return false
        // Validate every item before mutating any state so partial batch writes cannot occur.
        for (mutation in mutations) {
            if (mutation.itemId !in items) return false
            if (mutation.filler != null && stack != Stack.ANIME) return false
        }
        var mutated = false
        for (mutation in mutations) {
            val itemId = mutation.itemId
            mutation.completion?.let { completed ->
                manualRevisions[itemId] = (manualRevisions[itemId] ?: 0L) + 1
                val previous = changes[itemId] ?: Change()
                changes[itemId] = previous.copy(
                    completed = completed,
                    position = if (!completed) 0 else previous.position,
                )
                mutated = true
            }
            if (mutation.bookmark != null || mutation.filler != null) {
                val previous = itemMarks[itemId] ?: Marks()
                itemMarks[itemId] = Marks(
                    mutation.bookmark ?: previous.bookmark,
                    mutation.filler ?: previous.filler,
                )
                if (mutation.bookmark != null) {
                    bookmarkRevisions[itemId] = (bookmarkRevisions[itemId] ?: 0L) + 1
                }
                if (mutation.filler != null) {
                    fillerRevisions[itemId] = (fillerRevisions[itemId] ?: 0L) + 1
                }
                mutated = true
            }
        }
        if (mutated) changed()
        return true
    }

    @Synchronized
    fun completion(itemId: Long, completed: Boolean) {
        check(isCurrent && itemId in items) { "Private item was not observed" }
        manualRevisions[itemId] = (manualRevisions[itemId] ?: 0L) + 1
        applyCompletion(itemId, completed)
    }

    @Synchronized
    fun completion(cycle: Cycle, completed: Boolean): Boolean {
        val token = checkpointToken(cycle) ?: return false
        return completion(token, completed)
    }

    @Synchronized
    fun completion(checkpoint: Checkpoint, completed: Boolean): Boolean {
        if (!isCurrent(checkpoint)) return false
        applyCompletion(checkpoint.cycle.item.id, completed)
        return true
    }

    private fun applyCompletion(itemId: Long, completed: Boolean) {
        val previous = changes[itemId] ?: Change()
        changes[itemId] = previous.copy(completed = completed, position = if (!completed) 0 else previous.position)
        changed()
    }

    @Synchronized
    fun marks(itemId: Long): Marks? = if (isCurrent) itemMarks[itemId] else null

    @Synchronized
    fun mark(itemId: Long, bookmark: Boolean? = null, filler: Boolean? = null): Boolean {
        if (!isCurrent) return false
        val item = items[itemId] ?: return false
        val cycle = Cycle(item, titleGeneration, generations[itemId] ?: 0L, owner)
        val token = checkpointToken(cycle) ?: return false
        return mark(token, bookmark, filler)
    }

    @Synchronized
    fun mark(checkpoint: Checkpoint, bookmark: Boolean? = null, filler: Boolean? = null): Boolean {
        if (!isCurrent(checkpoint.cycle) || filler != null && stack != Stack.ANIME) return false
        val itemId = checkpoint.cycle.item.id
        if (bookmark != null &&
            checkpoint.bookmarkRevision != (bookmarkRevisions[itemId] ?: 0L) ||
            filler != null &&
            checkpoint.fillerRevision != (fillerRevisions[itemId] ?: 0L)
        ) {
            return false
        }
        if (bookmark == null && filler == null) return true
        val previous = itemMarks[itemId] ?: Marks()
        itemMarks[itemId] = Marks(bookmark ?: previous.bookmark, filler ?: previous.filler)
        if (bookmark != null) bookmarkRevisions[itemId] = (bookmarkRevisions[itemId] ?: 0L) + 1
        if (filler != null) fillerRevisions[itemId] = (fillerRevisions[itemId] ?: 0L) + 1
        changed()
        return true
    }

    @Synchronized
    fun checkpoint(cycle: Cycle, position: Long, completed: Boolean? = null, deliberate: Boolean = false): Boolean {
        val token = checkpointToken(cycle) ?: return false
        return checkpoint(token, position, completed, deliberate)
    }

    @Synchronized
    fun checkpoint(
        checkpoint: Checkpoint,
        position: Long,
        completed: Boolean? = null,
        deliberate: Boolean = false,
    ): Boolean {
        if (!isCurrent(checkpoint)) return false
        require(position >= 0)
        val itemId = checkpoint.cycle.item.id
        val previous = changes[itemId] ?: Change()
        if (!deliberate && previous.position?.let { position < it } == true) return true
        if (deliberate) manualRevisions[itemId] = (manualRevisions[itemId] ?: 0L) + 1
        changes[itemId] = Change(position, completed ?: previous.completed)
        changed()
        return true
    }

    @Synchronized
    fun completionOverride(item: Item): Boolean? {
        if (!observe(item)) return null
        return changes[item.id]?.completed ?: if (titleReset || item.id in resetItems) false else null
    }

    @Synchronized
    fun project(item: Item, publicPosition: Long, publicCompleted: Boolean): Progress {
        if (!observe(item)) return Progress(publicPosition, publicCompleted)
        val reset = titleReset || item.id in resetItems
        val change = changes[item.id]
        return Progress(
            change?.position ?: if (reset) 0 else publicPosition,
            change?.completed ?: if (reset) false else publicCompleted,
        )
    }

    private fun changed() {
        revision++
        revisions.value = revision
    }
}

class PrivateResetDecision(
    private val current: () -> Boolean,
    private val commit: suspend () -> Unit,
) {
    private var closed = false
    val isCurrent: Boolean
        @Synchronized get() {
            if (!closed && !current()) closed = true
            return !closed
        }

    @Synchronized
    fun close() {
        closed = true
    }
    suspend fun confirm() {
        synchronized(this) {
            check(isCurrent) { "Private reset context expired" }
            closed = true
        }
        commit()
    }
}

class PrivateProgressLaunchPendingException : IllegalStateException("Private activity launch already pending")

/** Only the empty activity action crosses Android; the request and progress never enter an Intent or SavedState. */
object PrivateProgressLaunches {
    const val ACTION = "xyz.b1ack0u7.aniyomi.PRIVATE_PROGRESS"
    class Request internal constructor(val session: PrivateProgressSession, val cycle: PrivateProgressSession.Cycle) {
        internal val owner = Any()
        private val knownItems = session.snapshotItems()

        @Volatile
        var isExpired = false
            private set

        val titleId: Long get() = session.titleId
        val itemId: Long get() = cycle.item.id
        val isCurrent: Boolean get() = !isExpired && session.isCurrent(cycle)

        suspend fun validateSelected(item: PrivateProgressSession.Item): Boolean {
            if (isExpired || !session.isCurrent) return false
            if (knownItems != null && item !in knownItems) {
                expire(this)
                return false
            }
            return session.validateSelected(item) && !isExpired && session.isCurrent
        }

        internal fun markExpired() {
            isExpired = true
        }
    }

    private sealed interface Pending {
        val owner: Any
    }

    private class Active(val request: Request) : Pending {
        override val owner: Any get() = request.owner
    }

    private class Expired(override val owner: Any) : Pending

    private val pending = ConcurrentHashMap<Stack, Pending>()

    fun offer(session: PrivateProgressSession, item: PrivateProgressSession.Item): Request {
        pending[session.stack]?.let { occupied ->
            if (occupied is Active) occupied.request.isCurrent
            throw PrivateProgressLaunchPendingException()
        }
        val request = Request(session, session.cycle(item))
        if (pending.putIfAbsent(session.stack, Active(request)) != null) throw PrivateProgressLaunchPendingException()
        if (!request.isCurrent) {
            cancel(request)
            error("Private activity launch expired")
        }
        return request
    }

    fun consume(stack: Stack): Request? = (pending.remove(stack) as? Active)?.request?.takeIf { it.isCurrent }

    fun cancel(request: Request) {
        pending.computeIfPresent(request.session.stack) { _, occupied ->
            occupied.takeUnless { it.owner === request.owner }
        }
    }

    internal fun expire(request: Request) {
        request.markExpired()
        pending.computeIfPresent(request.session.stack) { _, occupied ->
            if (occupied.owner === request.owner) Expired(request.owner) else occupied
        }
    }

    internal fun forget(session: PrivateProgressSession) {
        pending.computeIfPresent(session.stack) { _, occupied ->
            if (occupied is Active && occupied.request.session === session) Expired(occupied.owner) else occupied
        }
    }
}
