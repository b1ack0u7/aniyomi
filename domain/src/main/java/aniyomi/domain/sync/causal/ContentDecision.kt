package aniyomi.domain.sync.causal

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ContentDecisionItem(val key: ItemKey, val localId: Long, val name: String)

/** A public preview and its causal context, captured in the owning database transaction. */
data class ContentDecisionSnapshot(
    val scope: SyncScope,
    val edition: EditionKey,
    val editionLocalId: Long,
    val item: ItemKey?,
    val itemLocalId: Long?,
    val state: SyncState,
    val context: Map<String, Long>,
    val continuationItems: Map<String, List<ContentDecisionItem>> = emptyMap(),
    val operationOrigins: Map<String, ConflictOperationOrigin> = emptyMap(),
)

/** One dialog owns one preview. Closing or changing privacy/provider permanently expires it. */
class ContentDecision private constructor(
    private val stack: Stack,
    private val editionLocalId: Long,
    private val itemLocalId: Long?,
    private val provider: ContentSyncProvider,
    private val target: ContentSyncTarget,
    private val providerGeneration: Long,
    private val privacyGeneration: Long,
    private val externalCurrent: () -> Boolean,
    val preview: ContentDecisionSnapshot,
) {
    private val mutex = Mutex()

    @Volatile
    private var closed = false
    private fun current() = !closed &&
        externalCurrent() &&
        ContentSessions.provider === provider &&
        ContentSessions.providerGeneration == providerGeneration &&
        ContentPrivacyBoundary.generation == privacyGeneration &&
        !ContentPrivacyBoundary.isChanging &&
        target.repository.scope == preview.scope

    val isCurrent: Boolean
        get() = current().also { if (!it) close() }

    fun close() {
        closed = true
    }

    private suspend fun requireCurrentTarget() {
        check(current()) { "Content decision context expired" }
        val actual = requireNotNull(provider.target(stack, editionLocalId, itemLocalId ?: -1L))
        check(
            current() &&
                actual.repository === target.repository &&
                actual.edition == target.edition &&
                actual.item == target.item,
        ) { "Content decision target changed" }
    }

    suspend fun resolve(field: FieldRef, choice: Value): SyncState = mutex.withLock {
        requireCurrentTarget()
        val register = requireNotNull(preview.state.registers[field])
        val conflict = requireNotNull(register.conflictId)
        require(register.candidates.any { it.value == choice })
        commit(ResolveConflict(field, conflict, choice), register.provenance)
    }

    suspend fun resolveBatch(resolutions: List<Pair<FieldRef, Value>>): SyncState = mutex.withLock {
        requireCurrentTarget()
        require(resolutions.isNotEmpty()) { "Content decision batch is empty" }
        val seenFields = HashSet<FieldRef>(resolutions.size)
        val commands = resolutions.map { (field, choice) ->
            require(seenFields.add(field)) { "Duplicate field in content decision batch" }
            val register = requireNotNull(preview.state.registers[field])
            val conflict = requireNotNull(register.conflictId)
            require(register.candidates.any { it.value == choice })
            SyncCommand(
                ResolveConflict(field, conflict, choice),
                register.provenance,
                java.util.UUID.randomUUID().toString(),
            )
        }
        commitBatch(commands)
    }

    suspend fun reset(): SyncState = mutex.withLock {
        requireCurrentTarget()
        val editionId = preview.state.editionAliases[target.edition.id] ?: target.edition.id
        val itemId = target.item?.id?.let { preview.state.itemAliases[it] ?: it }
        val title = requireNotNull(preview.state.editionCycles[editionId])
        val cycle = if (itemId == null) CycleRef(title, "title") else requireNotNull(preview.state.itemCycles[itemId])
        commit(ResetProgress(editionId, itemId, cycle), emptySet())
    }

    private suspend fun commit(payload: Payload, basis: Set<String>): SyncState {
        try {
            target.repository.authorContentDecision(
                preview,
                SyncCommand(payload, basis, java.util.UUID.randomUUID().toString()),
                ::current,
            )
            check(current()) { "Content decision context expired" }
            val result = target.repository.state()
            check(current()) { "Content decision context expired" }
            return result
        } finally {
            close()
        }
    }

    private suspend fun commitBatch(commands: List<SyncCommand>): SyncState {
        try {
            target.repository.authorContentDecisionBatch(
                preview,
                commands,
                ::current,
            )
            check(current()) { "Content decision context expired" }
            val result = target.repository.state()
            check(current()) { "Content decision context expired" }
            return result
        } finally {
            close()
        }
    }

    companion object {
        suspend fun open(
            stack: Stack,
            editionLocalId: Long,
            itemLocalId: Long?,
            private: Boolean,
            isCurrent: () -> Boolean = { true },
        ): ContentDecision {
            require(!private) { "Private activity cannot make a public sync decision" }
            val providerGeneration = ContentSessions.providerGeneration
            val privacyGeneration = ContentPrivacyBoundary.generation
            val provider = requireNotNull(ContentSessions.provider) { "Sync scope is unavailable" }
            fun current() = isCurrent() &&
                ContentSessions.provider === provider &&
                ContentSessions.providerGeneration == providerGeneration &&
                ContentPrivacyBoundary.generation == privacyGeneration &&
                !ContentPrivacyBoundary.isChanging
            check(current()) { "Content decision context expired" }
            val target = requireNotNull(provider.target(stack, editionLocalId, itemLocalId ?: -1L))
            check(current()) { "Content decision context expired" }
            require(target.edition.stack == stack && (target.item == null) == (itemLocalId == null))
            val snapshot = target.repository.captureContentDecision(
                target.edition,
                editionLocalId,
                target.item,
                itemLocalId,
                ::current,
            )
            check(current()) { "Content decision context expired" }
            return ContentDecision(
                stack = stack,
                editionLocalId = editionLocalId,
                itemLocalId = itemLocalId,
                provider = provider,
                target = target,
                providerGeneration = providerGeneration,
                privacyGeneration = privacyGeneration,
                externalCurrent = isCurrent,
                preview = snapshot,
            )
        }
    }
}
