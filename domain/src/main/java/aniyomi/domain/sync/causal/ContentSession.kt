package aniyomi.domain.sync.causal

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Catalog-only children carry an observation; their declaration is committed with their first mutation. */
data class ContentSyncTarget(
    val repository: SyncPersistence,
    val edition: EditionKey,
    val item: ItemKey? = null,
    val catalogObservation: SecondaryContentIdentity? = null,
)

data class CatalogContentTarget(
    val edition: EditionKey,
    val item: ItemKey,
    val observation: SecondaryContentIdentity,
)

data class ContentSessionCapture(
    val scope: SyncScope,
    val edition: EditionKey?,
    val items: Map<Long, ItemKey?>,
    val state: SyncState?,
    val categoryBindings: Map<String, Long?>? = null,
    val fullCollection: Boolean = false,
    val catalogObservations: Map<Long, SecondaryContentIdentity> = emptyMap(),
    val historyBarrierGeneration: Long = -1L,
)

data class ContentSessionBatchTarget(val repository: SyncPersistence, val capture: ContentSessionCapture)

interface ContentCaptureReadiness {
    suspend fun awaitCaptureReady()
}

/** Target, scope, owner or storage changes must reassign ContentSessions.provider, even for the same instance. */
fun interface ContentSyncProvider {
    suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget?

    suspend fun targets(
        stack: Stack,
        identities: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean,
    ): List<ContentSyncTarget?> = identities.map { identity ->
        check(isCurrent()) { "Content target observation expired" }
        target(stack, identity.editionId, identity.itemId).also {
            check(isCurrent()) { "Content target observation expired" }
        }
    }

    suspend fun capture(
        stack: Stack,
        editionId: Long,
        itemIds: List<Long>,
        isCurrent: () -> Boolean,
    ): ContentSessionBatchTarget? = null

    suspend fun captureSecondary(
        stack: Stack,
        repository: SyncPersistence,
        editions: Set<EditionKey>,
        isCurrent: () -> Boolean,
    ): SecondaryContentSnapshots? = null

    fun continuationChanges(stack: Stack): Flow<ContentContinuationRevision> = emptyFlow()

    suspend fun captureContinuation(
        stack: Stack,
        editionId: Long,
        isCurrent: () -> Boolean,
    ): ContentContinuationSnapshot? = null

    suspend fun organizationTarget(stack: Stack): SyncPersistence? = null

    /** Stable authority/owner/storage namespace; changes must be visible synchronously to transaction guards. */
    fun historyIntentOwner(stack: Stack): String? = null

    fun permitsLegacyHistory(stack: Stack): Boolean = false

    suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long): Boolean = false
}

class ContentConflictException : IllegalStateException("Content requires an explicit conflict decision")

object ContentSessions {
    private val providerRevisions = MutableStateFlow(0L)
    val providerChanges = providerRevisions.asStateFlow()

    // Reassignment publishes every context transition, including scope/owner/storage ABA within one provider.
    @Volatile
    var provider: ContentSyncProvider? = null
        @Synchronized set(value) {
            field = value
            providerGeneration++
            CatalogSessionRetention.clear()
            providerRevisions.value = providerGeneration
        }

    @Volatile
    var providerGeneration: Long = 0
        private set

    suspend fun openBatch(
        stack: Stack,
        editionId: Long,
        itemIds: List<Long>,
        private: Boolean,
        includeSeasonCollection: Boolean = false,
    ): Map<Long, ContentSession?> {
        val ids = itemIds.distinct()
        if (ids.isEmpty()) return emptyMap()
        if (private) return ids.associateWith { ContentSession(true, null, null) }
        (provider as? ContentCaptureReadiness)?.awaitCaptureReady()
        val generation = providerGeneration
        val privacy = ContentPrivacyBoundary.generation
        val selected = provider
        val owner = selected?.historyIntentOwner(stack)
        fun current() = generation == providerGeneration &&
            selected === provider &&
            owner == selected?.historyIntentOwner(stack) &&
            privacy == ContentPrivacyBoundary.generation &&
            !ContentPrivacyBoundary.isChanging
        check(current())
        val captured = selected?.capture(stack, editionId, ids, ::current)
        if (captured == null) {
            val sessions = linkedMapOf<Long, ContentSession?>()
            try {
                ids.forEach { id ->
                    check(current())
                    sessions[id] = try {
                        open(stack, editionId, id, false, retainCatalog = false)
                    } catch (_: ContentConflictException) {
                        null
                    }
                }
                check(current())
                return sessions
            } catch (error: Throwable) {
                sessions.values.forEach { it?.close() }
                throw error
            }
        }
        check(current() && captured.repository.scope == captured.capture.scope)
        val edition = captured.capture.edition
        if (edition == null) return ids.associateWith { null }
        val snapshot = requireNotNull(captured.capture.state)
        require(edition.stack == stack)
        if ((requireNotNull(snapshot).editionAliases[edition.id] ?: edition.id) in
            requireNotNull(snapshot).blockedEditions
        ) {
            return ids.associateWith { null }
        }
        val basisIndex = ContentOpeningBasis(snapshot)
        val sessions = ids.associateWith { id ->
            val item = if (id == -1L) null else captured.capture.items[id] ?: return@associateWith null
            require(item == null || item.editionId == edition.id)
            val target = ContentSyncTarget(captured.repository, edition, item, captured.capture.catalogObservations[id])
            ContentSession(
                false, target, snapshot,
                openingHistoryOwner = owner,
                openingProviderGeneration = generation,
                openingPrivacyGeneration = privacy,
                openingStack = stack,
                membershipOpening = if (id == -1L) {
                    captured.capture.categoryBindings?.let {
                        MembershipOpening.capture(editionId, edition, snapshot, it)
                    }
                } else {
                    null
                },
                seasonOpening = if (id == -1L &&
                    stack == Stack.ANIME &&
                    includeSeasonCollection &&
                    captured.capture.fullCollection
                ) {
                    captured.capture.categoryBindings?.let { SeasonCollectionOpening(snapshot, it) }
                } else {
                    null
                },
                openingBasis = basisIndex.forTarget(target),
                openingBarriers = basisIndex.barriers(target),
                openingBarriersGeneration = captured.capture.historyBarrierGeneration,
                openingMembershipSelectionHeads = basisIndex.membershipSelectionHeads(target),
            )
        }
        if (!current() || captured.repository.scope != captured.capture.scope) {
            sessions.values.forEach { it?.close() }
            error("Content session context changed while opening")
        }
        return sessions
    }

    private const val MAX_BATCH_COMMANDS = 256

    suspend fun commitCompletionBatch(
        sessions: List<ContentSession>,
        value: Boolean,
        manual: Boolean = true,
        resetPosition: Boolean = false,
    ): List<Boolean> {
        if (sessions.isEmpty()) return emptyList()
        return withSessionLocks(sessions) {
            val results = BooleanArray(sessions.size) { true }
            val synced = mutableListOf<Pair<Int, ContentSession>>()
            for ((index, session) in sessions.withIndex()) {
                if (session.isPrivate || !session.mutationContextCurrent()) {
                    results[index] = true
                } else if (!session.hasScope) {
                    session.recordLegacyEffect(Field.COMPLETION, value)
                    results[index] = false
                } else {
                    synced += index to session
                }
            }
            if (synced.isEmpty()) return@withSessionLocks results.toList()
            if (resetPosition) {
                val first = synced.first().second
                val firstKey = first.batchGroupKey()
                val firstContinuation = first.batchContinuationField()
                for ((_, session) in synced) {
                    if (session.batchGroupKey() != firstKey ||
                        session.batchContinuationField() != firstContinuation ||
                        !session.isCurrentContext
                    ) {
                        throw ContentConflictException()
                    }
                }
            }
            val groups = linkedMapOf<ContentSessionBatchGroup, MutableList<ContentSession>>()
            for ((_, session) in synced) {
                groups.getOrPut(session.batchGroupKey()) { mutableListOf() }.add(session)
            }
            val commandsPerSession = if (resetPosition) 2 else 1
            val chunkSize = (MAX_BATCH_COMMANDS / commandsPerSession).coerceAtLeast(1)
            for ((group, groupSessions) in groups) {
                var lastContinuationId: String? = null
                val zero = if (group.edition.stack == Stack.MANGA) {
                    Position.Pages(0)
                } else {
                    Position.Milliseconds(0)
                }
                val committedGroupSessions = mutableListOf<ContentSession>()
                for (chunk in groupSessions.chunked(chunkSize)) {
                    val active = mutableListOf<ContentSession>()
                    for (session in chunk) {
                        if (!session.mutationContextCurrent()) {
                            if (resetPosition && lastContinuationId != null) throw ContentConflictException()
                            continue
                        }
                        active += session
                    }
                    if (active.isEmpty()) continue
                    val commands = mutableListOf<SyncCommand>()
                    val observations = linkedSetOf<SecondaryContentIdentity>()
                    val localBasis = IdentityHashMap<ContentSession, MutableMap<FieldRef, Set<String>>>()
                    val seqCounters = IdentityHashMap<ContentSession, Long>()
                    val planned = mutableListOf<PlannedCompletionWrite>()
                    var chunkContinuationBasis: Set<String>? = lastContinuationId?.let(::setOf)
                    for (session in active) {
                        val seq = seqCounters.getOrPut(session) { session.currentMutationSequence() }
                        seqCounters[session] = seq + 1
                        val perSessionBasis = localBasis.getOrPut(session) { mutableMapOf() }
                        val activeCycle = session.requireCycle()
                        val completionField = FieldRef(
                            Field.COMPLETION,
                            session.batchEditionId(),
                            session.batchItemId(),
                            cycle = activeCycle,
                        )
                        val completionId = session.batchCommandId(seq, "completion")
                        val completionBasis = perSessionBasis[completionField] ?: session.fieldBasis(completionField)
                        commands += SyncCommand(
                            SetCompletion(session.batchEditionId(), session.batchItemId(), activeCycle, value, manual),
                            completionBasis,
                            completionId,
                        )
                        perSessionBasis[completionField] = setOf(completionId)
                        val progressId = if (resetPosition) {
                            val id = session.batchCommandId(seq, "progress")
                            val posField = session.batchPositionField()
                            val contField = session.batchContinuationField()
                            val contBasis = (chunkContinuationBasis ?: session.fieldBasis(contField)) +
                                listOfNotNull(lastContinuationId)
                            val posBasis = perSessionBasis[posField] ?: session.fieldBasis(posField)
                            commands += SyncCommand(
                                Reposition(
                                    session.batchEditionId(),
                                    session.batchItemId(),
                                    activeCycle,
                                    zero,
                                    id,
                                    contBasis,
                                ),
                                posBasis,
                                id,
                            )
                            perSessionBasis[posField] = setOf(id)
                            lastContinuationId = id
                            chunkContinuationBasis = setOf(id)
                            id
                        } else {
                            null
                        }
                        session.batchCatalogObservation()?.let(observations::add)
                        planned += PlannedCompletionWrite(session, completionField, completionId, progressId)
                    }
                    if (observations.isEmpty()) {
                        group.repository.authorBatch(commands)
                    } else {
                        group.repository.authorCatalogContentBatch(observations.toList(), commands)
                    }
                    val projected = group.repository.reviewedBackupStates(setOf(group.edition))
                        .getValue(group.edition.id)
                    val chunkFinalCont = lastContinuationId
                    for (write in planned) {
                        val effectFields = mutableMapOf(write.completionField to setOf(write.completionId))
                        if (write.progressId != null && chunkFinalCont != null) {
                            effectFields[write.session.batchPositionField()] = setOf(write.progressId)
                            effectFields[write.session.batchContinuationField()] = setOf(chunkFinalCont)
                        }
                        write.session.finishCompletionWrite(
                            projected = projected,
                            effectFields = effectFields,
                            completionField = write.completionField,
                            completionId = write.completionId,
                            progressId = write.progressId,
                            finalContinuationId = chunkFinalCont,
                            zero = zero,
                        )
                        committedGroupSessions += write.session
                    }
                }
                if (resetPosition && lastContinuationId != null) {
                    val finalContBasis = setOf(lastContinuationId)
                    committedGroupSessions.forEach { it.updateContinuationBasis(finalContBasis) }
                }
            }
            results.toList()
        }
    }

    suspend fun commitMarkBatch(
        sessions: List<ContentSession>,
        bookmark: Boolean? = null,
        filler: Boolean? = null,
    ): List<Boolean> {
        if (sessions.isEmpty()) return emptyList()
        return withSessionLocks(sessions) {
            val results = BooleanArray(sessions.size) { true }
            if (bookmark == null && filler == null) return@withSessionLocks results.toList()
            val synced = mutableListOf<ContentSession>()
            for ((index, session) in sessions.withIndex()) {
                if (session.isPrivate || !session.mutationContextCurrent()) {
                    results[index] = true
                } else if (!session.hasScope) {
                    bookmark?.let { session.recordLegacyEffect(Field.BOOKMARK, it) }
                    filler?.let { session.recordLegacyEffect(Field.FILLER, it) }
                    results[index] = false
                } else {
                    synced += session
                }
            }
            if (synced.isEmpty()) return@withSessionLocks results.toList()
            val groups = linkedMapOf<ContentSessionBatchGroup, MutableList<ContentSession>>()
            for (session in synced) {
                groups.getOrPut(session.batchGroupKey()) { mutableListOf() }.add(session)
            }
            val commandsPerSession = (if (bookmark != null) 1 else 0) + (if (filler != null) 1 else 0)
            val chunkSize = (MAX_BATCH_COMMANDS / commandsPerSession).coerceAtLeast(1)
            for ((group, groupSessions) in groups) {
                for (chunk in groupSessions.chunked(chunkSize)) {
                    val active = chunk.filter { it.mutationContextCurrent() }
                    if (active.isEmpty()) continue
                    val commands = mutableListOf<SyncCommand>()
                    val observations = linkedSetOf<SecondaryContentIdentity>()
                    val localBasis = IdentityHashMap<ContentSession, MutableMap<FieldRef, Set<String>>>()
                    val seqCounters = IdentityHashMap<ContentSession, Long>()
                    val planned = mutableListOf<PlannedMarkWrite>()
                    for (session in active) {
                        val seq = seqCounters.getOrPut(session) { session.currentMutationSequence() }
                        seqCounters[session] = seq + 1
                        val perSessionBasis = localBasis.getOrPut(session) { mutableMapOf() }
                        val fields = linkedMapOf<FieldRef, Set<String>>()
                        bookmark?.let { value ->
                            val field = FieldRef(Field.BOOKMARK, session.batchEditionId(), session.batchItemId())
                            val slot = if (filler != null) "bookmark" else "manual"
                            val id = session.batchCommandId(seq, slot)
                            val basis = perSessionBasis[field] ?: session.fieldBasis(field)
                            commands += SyncCommand(
                                SetBookmark(session.batchEditionId(), session.batchItemId(), value),
                                basis,
                                id,
                            )
                            perSessionBasis[field] = setOf(id)
                            fields[field] = setOf(id)
                        }
                        filler?.let { value ->
                            val field = FieldRef(Field.FILLER, session.batchEditionId(), session.batchItemId())
                            val slot = if (bookmark != null) "filler" else "manual"
                            val id = session.batchCommandId(seq, slot)
                            val basis = perSessionBasis[field] ?: session.fieldBasis(field)
                            commands += SyncCommand(
                                SetFiller(session.batchEditionId(), session.batchItemId(), value),
                                basis,
                                id,
                            )
                            perSessionBasis[field] = setOf(id)
                            fields[field] = setOf(id)
                        }
                        session.batchCatalogObservation()?.let(observations::add)
                        planned += PlannedMarkWrite(session, fields)
                    }
                    if (observations.isEmpty()) {
                        group.repository.authorBatch(commands)
                    } else {
                        group.repository.authorCatalogContentBatch(observations.toList(), commands)
                    }
                    val projected = group.repository.reviewedBackupStates(setOf(group.edition))
                        .getValue(group.edition.id)
                    for (write in planned) {
                        write.session.finishMarkWrite(projected, write.fields)
                    }
                }
            }
            results.toList()
        }
    }

    private suspend fun <T> withSessionLocks(sessions: List<ContentSession>, block: suspend () -> T): T {
        val seen = IdentityHashMap<ContentSession, Boolean>(sessions.size * 2)
        val unique = sessions.filter { seen.put(it, true) == null }
            .sortedWith(
                compareBy<ContentSession>(
                    { it.batchEditionId() },
                    { it.batchItemId() },
                    { System.identityHashCode(it) },
                ),
            )
        val acquired = ArrayList<ContentSession>(unique.size)
        try {
            for (session in unique) {
                session.lockMutex()
                acquired += session
            }
            return block()
        } finally {
            for (index in acquired.lastIndex downTo 0) {
                acquired[index].unlockMutex()
            }
        }
    }

    suspend fun openEdition(stack: Stack, editionId: Long, private: Boolean): ContentSession =
        open(stack, editionId, -1L, private)

    suspend fun open(
        stack: Stack,
        editionId: Long,
        itemId: Long,
        private: Boolean,
        resumeToken: String? = null,
        replayPending: Boolean = false,
        allowProvider: Boolean = true,
        retainCatalog: Boolean = true,
    ): ContentSession {
        if (!private) (provider as? ContentCaptureReadiness)?.awaitCaptureReady()
        val providerGeneration = this.providerGeneration
        val release = if (retainCatalog) {
            CatalogSessionRetention.retain(stack, editionId, itemId, providerGeneration)
        } else {
            null
        }
        try {
            val privacyGeneration = ContentPrivacyBoundary.generation
            val capturedProvider = provider
            if (private) return ContentSession(true, null, null, releaseCatalog = release)
            val capturedOwner = capturedProvider?.historyIntentOwner(stack)
            if (!allowProvider) {
                require(resumeToken == null && !replayPending) { "Legacy session cannot adopt a sync token" }
                if (capturedProvider?.organizationTarget(stack) != null) throw ContentConflictException()
                check(
                    providerGeneration == this.providerGeneration &&
                        capturedProvider === provider &&
                        capturedProvider?.historyIntentOwner(stack) == capturedOwner &&
                        privacyGeneration == ContentPrivacyBoundary.generation &&
                        !ContentPrivacyBoundary.isChanging,
                )
                return ContentSession(
                    false,
                    null,
                    null,
                    openingHistoryOwner = capturedOwner,
                    openingProviderGeneration = providerGeneration,
                    openingPrivacyGeneration = privacyGeneration,
                    openingStack = stack,
                    releaseCatalog = release,
                )
            }
            val target = capturedProvider?.target(stack, editionId, itemId)
            if (target == null &&
                capturedProvider?.organizationTarget(stack) != null &&
                !capturedProvider.permitsLocalContent(stack, editionId, itemId)
            ) {
                throw ContentConflictException()
            }
            if (target != null) {
                require(
                    target.edition.stack == stack &&
                        (target.item == null || target.item.editionId == target.edition.id),
                )
            }
            val restored = resumeToken?.let { Json.decodeFromString<ContentSessionToken>(it) }
            if (restored != null) {
                require(
                    target != null &&
                        restored.edition == target.edition &&
                        restored.item == target.item &&
                        restored.scope == target.repository.scope &&
                        restored.historyOwner == capturedOwner,
                ) {
                    "Session target changed"
                }
            }
            val indexedRepo = target?.repository as? IndexedReviewedStatePersistence
            val openingBarrierGeneration = if (restored == null && indexedRepo != null) {
                indexedRepo.historyBarrierGeneration
            } else {
                -1L
            }
            val snapshot = if (restored == null) {
                target?.let { it.repository.reviewedBackupStates(setOf(it.edition)).getValue(it.edition.id) }
            } else {
                null
            }
            val confirmedBarrierGeneration = if (openingBarrierGeneration >= 0L &&
                indexedRepo != null &&
                openingBarrierGeneration == indexedRepo.historyBarrierGeneration
            ) {
                openingBarrierGeneration
            } else {
                -1L
            }
            if (target != null &&
                restored == null &&
                (requireNotNull(snapshot).editionAliases[target.edition.id] ?: target.edition.id) in
                requireNotNull(snapshot).blockedEditions
            ) {
                throw ContentConflictException()
            }
            check(
                providerGeneration == this.providerGeneration &&
                    capturedProvider === provider &&
                    capturedProvider?.historyIntentOwner(stack) == capturedOwner &&
                    privacyGeneration == ContentPrivacyBoundary.generation &&
                    !ContentPrivacyBoundary.isChanging,
            ) { "Content session context changed while opening" }
            val session = ContentSession(
                false,
                target,
                snapshot,
                restored,
                capturedOwner,
                providerGeneration,
                privacyGeneration,
                openingStack = stack,
                openingBarriersGeneration = confirmedBarrierGeneration,
                releaseCatalog = release,
            )
            if (restored != null && !replayPending) {
                session.recoverCommitted(requireNotNull(target).repository.sessionOperations(restored.commandPrefix))
            }
            check(session.isCurrentContext) { "Content session owner changed while opening" }
            return session
        } catch (error: Throwable) {
            release?.invoke()
            throw error
        }
    }
}

internal class ContentSessionBatchGroup(
    val repository: SyncPersistence,
    val scope: SyncScope,
    val edition: EditionKey,
) {
    override fun equals(other: Any?): Boolean = other is ContentSessionBatchGroup &&
        repository === other.repository &&
        scope == other.scope &&
        edition == other.edition

    override fun hashCode(): Int {
        var result = System.identityHashCode(repository)
        result = 31 * result + scope.hashCode()
        result = 31 * result + edition.hashCode()
        return result
    }
}

private data class PlannedCompletionWrite(
    val session: ContentSession,
    val completionField: FieldRef,
    val completionId: String,
    val progressId: String?,
)

private data class PlannedMarkWrite(
    val session: ContentSession,
    val fields: Map<FieldRef, Set<String>>,
)

private suspend fun ContentSyncTarget.authorContentBatch(
    commands: List<SyncCommand>,
    metadata: LocalContentMetadata? = null,
): List<StoredOperation> = if (catalogObservation == null) {
    repository.authorBatch(commands, metadata)
} else {
    repository.authorCatalogContentBatch(listOf(catalogObservation), commands, metadata)
}

@Serializable
internal data class ContentSessionBasis(val field: FieldRef, val operationIds: Set<String>)

@Serializable
internal data class ContentSessionToken(
    val scope: SyncScope,
    val edition: EditionKey,
    val item: ItemKey?,
    val cycle: CycleRef?,
    val basis: List<ContentSessionBasis>,
    val branch: String,
    val lastPosition: Position?,
    val activityId: String,
    val checkpoint: Long,
    val activityStart: String?,
    val barriers: Set<String>,
    val mutationSequence: Long,
    val commandPrefix: String = activityId,
    val historyOwner: String? = null,
    val membershipSelectionHeads: Set<String> = emptySet(),
)

data class ObservedContentValues(
    val completion: Boolean?,
    val bookmark: Boolean?,
    val filler: Boolean?,
    val position: Position?,
)

/** Session decisions never observe later background revisions implicitly. Private state stays in the caller's memory. */
class ContentSession internal constructor(
    val isPrivate: Boolean,
    private val target: ContentSyncTarget?,
    snapshot: SyncState?,
    restored: ContentSessionToken? = null,
    private val openingHistoryOwner: String? = null,
    private val openingProviderGeneration: Long = ContentSessions.providerGeneration,
    private val openingPrivacyGeneration: Long = ContentPrivacyBoundary.generation,
    private val openingStack: Stack? = target?.edition?.stack,
    openingBasis: Map<FieldRef, Set<String>>? = null,
    openingBarriers: Set<String>? = null,
    openingBarriersGeneration: Long = -1L,
    openingMembershipSelectionHeads: Set<String>? = null,
    private val membershipOpening: MembershipOpening? = null,
    private var seasonOpening: SeasonCollectionOpening? = null,
    private var releaseCatalog: (() -> Unit)? = null,
) {
    private val mutex = Mutex()
    private val openingScope = target?.repository?.scope
    private val restoredContinuation = restored != null
    private val hasCurrentOwner: Boolean
        get() = openingStack == null ||
            ContentSessions.provider?.historyIntentOwner(openingStack) == openingHistoryOwner
    private val effectBasis = mutableMapOf<FieldRef, Set<String>>()

    @Volatile
    private var acceptedEffectFields = emptySet<Field>()

    @Volatile
    private var acceptedAllEffects = false

    @Volatile
    private var acceptedBooleanEffects = emptyMap<Field, Boolean>()

    @Volatile
    private var legacyBooleanEffects = emptyMap<Field, Boolean>()
    val permitsLegacyWrites: Boolean
        get() = permitsEffects &&
            !hasScope &&
            openingProviderGeneration == ContentSessions.providerGeneration &&
            openingPrivacyGeneration == ContentPrivacyBoundary.generation &&
            !ContentPrivacyBoundary.isChanging

    @Volatile
    private var closed = false
    val isCurrentContext: Boolean
        get() = !closed &&
            openingProviderGeneration == ContentSessions.providerGeneration &&
            openingPrivacyGeneration == ContentPrivacyBoundary.generation &&
            !ContentPrivacyBoundary.isChanging &&
            hasCurrentOwner &&
            (target == null || target.repository.scope == openingScope)

    fun matchesObservedItem(stack: Stack, sourceId: Long, editionUrl: String, itemUrl: String): Boolean {
        if (!isCurrentContext) return false
        val destination = target ?: return true
        return destination.edition.stack == stack &&
            destination.edition.sourceId == sourceId &&
            destination.edition.url == editionUrl &&
            destination.item?.url == itemUrl
    }

    fun matchesMembershipTarget(observed: ContentSyncTarget?): Boolean {
        if (!isCurrentContext) return false
        if (isPrivate) return true
        val destination = target ?: return observed == null
        val actual = observed ?: return false
        return actual.repository === destination.repository &&
            actual.edition == destination.edition &&
            actual.item == null &&
            destination.item == null &&
            actual.repository.scope == openingScope
    }

    internal fun membershipOpening(localEditionId: Long, observed: ContentSyncTarget?): MembershipOpening? {
        check(matchesMembershipTarget(observed)) { "Parent content scope changed" }
        require(membershipOpening == null || membershipOpening.localEditionId == localEditionId) {
            "Parent content identity changed"
        }
        return membershipOpening
    }

    @Synchronized
    fun discardSeasonOpening() {
        seasonOpening = null
    }

    @Synchronized
    internal fun takeSeasonOpening(repository: SyncPersistence?): SeasonCollectionOpening? {
        check(isCurrentContext && !isPrivate && target?.item == null && target?.repository === repository) {
            "Season collection context changed"
        }
        return seasonOpening.also { seasonOpening = null }
    }

    @Volatile
    private var ownFavoriteProjection: AuthoredFavoriteBasis? = null

    internal fun authoredFavoriteBasis(): AuthoredFavoriteBasis? = ownFavoriteProjection.takeIf { isCurrentContext }

    suspend fun adoptFavoriteDecision(decision: CategoryMembershipDecision): Boolean = mutex.withLock {
        if (!isCurrentContext) return@withLock false
        val proof = decision.authoredFavoriteBasis()
        if (proof == null) return@withLock !hasScope && !decision.hasScope
        val destination = target ?: return@withLock false
        if (proof.repository !== destination.repository ||
            proof.scope != openingScope ||
            proof.edition != destination.edition
        ) {
            return@withLock false
        }
        val field = FieldRef(Field.FAVORITE, destination.edition.id)
        basis[field] = basis[field].orEmpty() + proof.operationIds
        val previous = ownFavoriteProjection
        ownFavoriteProjection = proof.copy(
            operationIds = previous?.operationIds.orEmpty() + proof.operationIds,
            sequence = maxOf(previous?.sequence ?: -1, proof.sequence),
        )
        true
    }

    private val effectsContextCurrent: Boolean
        get() = !isPrivate &&
            !closed &&
            openingProviderGeneration == ContentSessions.providerGeneration &&
            openingPrivacyGeneration == ContentPrivacyBoundary.generation &&
            !ContentPrivacyBoundary.isChanging &&
            hasCurrentOwner &&
            (target == null || target.repository.scope == openingScope)
    val permitsEffects: Boolean get() = effectsContextCurrent && (target == null || acceptedAllEffects)

    fun permitsEffects(field: Field): Boolean {
        return effectsContextCurrent && (target == null || field in acceptedEffectFields)
    }

    fun permitsEffects(field: Field, value: Boolean): Boolean {
        if (!permitsEffects(field)) return false
        return if (target == null) {
            legacyBooleanEffects[field]?.let { it == value } != false
        } else {
            acceptedBooleanEffects[field] == value
        }
    }

    internal fun mutationContextCurrent(): Boolean {
        if (!effectsContextCurrent || openingProviderGeneration != ContentSessions.providerGeneration) close()
        return !closed
    }

    internal suspend fun lockMutex() = mutex.lock()
    internal fun unlockMutex() = mutex.unlock()
    internal fun recordLegacyEffect(field: Field, value: Boolean) {
        legacyBooleanEffects = legacyBooleanEffects + (field to value)
    }
    internal fun batchGroupKey(): ContentSessionBatchGroup {
        val destination = requireNotNull(target)
        return ContentSessionBatchGroup(destination.repository, requireNotNull(openingScope), destination.edition)
    }
    internal fun batchEditionId(): String = editionId
    internal fun batchItemId(): String = itemId
    internal fun requireCycle(): CycleRef = requireNotNull(cycle)
    internal fun batchPositionField(): FieldRef = positionField
    internal fun batchContinuationField(): FieldRef = continuationField
    internal fun batchCatalogObservation(): SecondaryContentIdentity? = target?.catalogObservation
    internal fun currentMutationSequence(): Long = mutationSequence
    internal fun batchCommandId(sequence: Long, slot: String): String = "$commandPrefix:$sequence:$slot"
    internal fun fieldBasis(field: FieldRef): Set<String> = basis[field].orEmpty()

    internal fun finishCompletionWrite(
        projected: SyncState,
        effectFields: Map<FieldRef, Set<String>>,
        completionField: FieldRef,
        completionId: String,
        progressId: String?,
        finalContinuationId: String?,
        zero: Position,
    ) {
        applyProjectionAcceptance(projected, effectFields)
        basis[completionField] = setOf(completionId)
        mutationSequence++
        if (progressId != null) {
            basis[positionField] = setOf(progressId)
            basis[continuationField] = setOf(finalContinuationId ?: progressId)
            branch = progressId
            lastPosition = zero
        }
        savedToken = snapshotToken()
    }

    internal fun updateContinuationBasis(continuationIds: Set<String>) {
        if (cycle == null || target == null || isPrivate || closed) return
        if (basis[continuationField] != continuationIds) {
            basis[continuationField] = continuationIds
            savedToken = snapshotToken()
        }
    }

    internal fun finishMarkWrite(projected: SyncState, fields: Map<FieldRef, Set<String>>) {
        applyProjectionAcceptance(projected, fields)
        mutationSequence++
        fields.forEach { (field, ids) -> basis[field] = ids }
        savedToken = snapshotToken()
    }

    private suspend fun projectionAcceptance(fields: Map<FieldRef, Set<String>>) {
        val destination = requireNotNull(target)
        val state = destination.repository.reviewedBackupStates(setOf(destination.edition))
            .getValue(destination.edition.id)
        applyProjectionAcceptance(state, fields)
    }

    private fun applyProjectionAcceptance(state: SyncState, fields: Map<FieldRef, Set<String>>) {
        val observed = effectBasis + fields
        val accepted = observed.filter { (field, ids) -> state.acceptsContentProjection(field, ids) }.keys
        effectBasis.putAll(fields)
        acceptedEffectFields = observed.keys
            .groupBy { it.kind }
            .filterValues { group -> group.all { it in accepted } }
            .keys
        acceptedBooleanEffects = observed.keys.groupBy { it.kind }.mapNotNull { (kind, group) ->
            if (group.any { it !in accepted }) return@mapNotNull null
            val values = group.mapNotNull { field ->
                (state.contentProjectionValue(field) as? Value.BooleanValue)?.value
            }.distinct()
            values.singleOrNull()?.let { kind to it }
        }.toMap()
        acceptedAllEffects = fields.keys.all { it in accepted }
    }
    val hasScope: Boolean get() = target != null
    private val editionId = target?.edition?.id.orEmpty()
    private val itemId = target?.item?.id.orEmpty()
    private val observedEditionId = snapshot?.editionAliases?.get(editionId) ?: editionId
    private val observedItemId = target?.item?.let { snapshot?.canonicalContentItem(it) } ?: itemId
    private val cycle = restored?.cycle ?: target?.takeIf { it.item != null }?.let {
        snapshot?.itemCycles?.get(observedItemId) ?: (
            snapshot?.editionCycles?.get(observedEditionId) ?: ProgressCycles.editionRoot(
                it.edition.collectionId,
                it.edition.stack,
                observedEditionId,
            )
            ).let { root ->
            val admitted = it.item?.let { key -> snapshot?.admittedContentItem(key) ?: key.id } ?: itemId
            CycleRef(root, ProgressCycles.itemRoot(root, admitted))
        }
    }
    private val basis = ConcurrentHashMap(
        (
            restored?.basis?.associate { it.field to it.operationIds }
                ?: openingBasis ?: target?.let { ContentOpeningBasis(requireNotNull(snapshot)).forTarget(it) }.orEmpty()
            ).mapKeys { (field, _) ->
            field.copy(
                editionId = if (field.editionId == observedEditionId) editionId else field.editionId,
                itemId = if (field.itemId == observedItemId) itemId else field.itemId,
            )
        },
    )
    private val positionField get() = FieldRef(Field.POSITION, editionId, itemId, cycle = cycle)
    private val continuationField get() = FieldRef(
        Field.CONTINUE,
        editionId,
        cycle = cycle?.let { CycleRef(it.editionCycleId, "continue") },
    )

    /** Publish these opening values and this session together as one view observation. */
    val observedValues: ObservedContentValues? = snapshot?.takeIf { target?.item != null }?.let { state ->
        fun boolean(field: Field) = (
            state.contentProjectionValue(
                FieldRef(field, editionId, itemId, cycle = cycle.takeIf { field == Field.COMPLETION }),
            ) as? Value.BooleanValue
            )?.value
        ObservedContentValues(
            completion = boolean(Field.COMPLETION),
            bookmark = boolean(Field.BOOKMARK),
            filler = boolean(Field.FILLER),
            position = (state.contentProjectionValue(positionField) as? Value.PositionValue)?.position,
        )
    }
    private var branch =
        restored?.branch ?: (snapshot?.contentProjectionValue(positionField) as? Value.PositionValue)?.branchId
            ?: cycle?.let(ProgressCycles::forwardBranch).orEmpty()
    private var lastPosition =
        restored?.lastPosition ?: (snapshot?.contentProjectionValue(positionField) as? Value.PositionValue)?.position
    private var activityId = restored?.activityId ?: UUID.randomUUID().toString()
    private val commandPrefix = restored?.commandPrefix ?: activityId
    private var checkpoint = restored?.checkpoint ?: 0L
    private var activityStart: String? = restored?.activityStart
    private var mutationSequence = restored?.mutationSequence ?: 0L
    private fun commandId(slot: String) = "$commandPrefix:$mutationSequence:$slot"
    private var barriers =
        restored?.barriers ?: openingBarriers ?: snapshot?.historyBarriersFor(editionId, itemId).orEmpty()
    private var barriersGeneration = if (restored != null) -1L else openingBarriersGeneration
    private val membershipSelectionHeads: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
        addAll(
            restored?.membershipSelectionHeads
                ?: openingMembershipSelectionHeads
                ?: target?.let { destination ->
                    val state = snapshot ?: return@let emptySet()
                    val canonical = state.editionAliases[destination.edition.id] ?: destination.edition.id
                    state.organization.membershipSelectionHeads[canonical].orEmpty()
                }.orEmpty(),
        )
    }

    @Volatile
    private var savedToken: Lazy<String?> = snapshotToken()

    fun resumeToken(): String? = if (isPrivate || !mutationContextCurrent()) null else savedToken.value

    fun matchesContinuationObservation(
        scope: SyncScope,
        edition: EditionKey,
        item: ItemKey,
        cycle: CycleRef,
        continuationProvenance: Set<String>,
        positionProvenance: Set<String>,
        historyOwner: String?,
    ): Boolean = !isPrivate &&
        isCurrentContext &&
        openingHistoryOwner == historyOwner &&
        openingScope == scope &&
        target?.edition == edition &&
        target?.item == item &&
        this.cycle == cycle &&
        basis[continuationField] == continuationProvenance &&
        basis[positionField] == positionProvenance

    fun ownsRestoredContinuation(
        scope: SyncScope,
        edition: EditionKey,
        item: ItemKey,
        cycle: CycleRef,
        continuationProvenance: Set<String>,
        positionProvenance: Set<String>,
        historyOwner: String?,
    ): Boolean = restoredContinuation &&
        matchesContinuationObservation(
            scope,
            edition,
            item,
            cycle,
            continuationProvenance,
            positionProvenance,
            historyOwner,
        )

    private fun snapshotToken(): Lazy<String?> {
        if (isPrivate) return lazyOf(null)
        val destination = target ?: return lazyOf(null)
        val token = ContentSessionToken(
            requireNotNull(openingScope),
            destination.edition,
            destination.item,
            cycle,
            basis.map { ContentSessionBasis(it.key, it.value) },
            branch,
            lastPosition,
            activityId,
            checkpoint,
            activityStart,
            barriers,
            mutationSequence,
            commandPrefix,
            openingHistoryOwner,
            membershipSelectionHeads.toSet(),
        )
        return lazy { Json.encodeToString(token) }
    }

    internal fun recoverCommitted(operations: List<StoredOperation>) {
        operations.forEach { stored ->
            val operation = stored.operation
            val sequence = operation.operationId.removePrefix("$commandPrefix:").substringBefore(":").toLongOrNull()
                ?: return@forEach
            if (sequence < mutationSequence) return@forEach
            when (val payload = operation.payload) {
                is Advance -> {
                    basis[positionField] = setOf(operation.operationId)
                    basis[continuationField] = setOf(operation.operationId)
                    branch = payload.branchId
                    lastPosition = payload.position
                }
                is Reposition -> {
                    basis[positionField] = setOf(operation.operationId)
                    basis[continuationField] = setOf(operation.operationId)
                    branch = payload.branchId
                    lastPosition = payload.position
                }
                is SetCompletion -> basis[FieldRef(Field.COMPLETION, editionId, itemId, cycle = cycle)] =
                    setOf(operation.operationId)
                is SetBookmark -> basis[FieldRef(Field.BOOKMARK, editionId, itemId)] = setOf(operation.operationId)
                is SetFiller -> basis[FieldRef(Field.FILLER, editionId, itemId)] = setOf(operation.operationId)
                is SetFavorite -> basis[FieldRef(Field.FAVORITE, editionId)] = setOf(operation.operationId)
                is RecordActivity -> {
                    if (payload.activityId != activityId) {
                        activityId = payload.activityId
                        barriers = payload.observedBarriers
                        checkpoint = 0
                        activityStart = payload.startOperationId
                    }
                    if (payload.checkpoint == 0L) activityStart = operation.operationId
                    checkpoint = maxOf(checkpoint, payload.checkpoint + 1)
                }
                is RedactedActivity -> payload.validation?.let {
                    if (payload.activityId != activityId) {
                        activityId = payload.activityId
                        barriers = it.observedBarriers
                        checkpoint = 0
                        activityStart = it.startOperationId
                    }
                    if (it.checkpoint == 0L) activityStart = operation.operationId
                    checkpoint = maxOf(checkpoint, it.checkpoint + 1)
                }
                is SetMemberships -> {
                    val categories = payload.categoryIds + basis.keys.filter {
                        it.kind == Field.MEMBERSHIP && it.editionId == editionId
                    }.mapNotNull { it.categoryId }
                    categories.forEach {
                        basis[FieldRef(Field.MEMBERSHIP, editionId = editionId, categoryId = it)] =
                            setOf(operation.operationId)
                    }
                    membershipSelectionHeads.removeAll(operation.basis)
                    membershipSelectionHeads.add(operation.operationId)
                }
                else -> Unit
            }
        }
        mutationSequence = maxOf(
            mutationSequence,
            operations.mapNotNull {
                it.operation.operationId.removePrefix("$commandPrefix:").substringBefore(":").toLongOrNull()
            }.maxOrNull()?.let { it + 1 } ?: 0,
        )
        savedToken = snapshotToken()
    }

    @Synchronized
    fun close() {
        releaseCatalog?.invoke()
        releaseCatalog = null
        closed = true
        seasonOpening = null
    }

    fun historyObservation(): Long = target?.repository?.historyBarrierGeneration ?: 0

    fun currentContinuationBasis(): Set<String> {
        if (cycle == null) return emptySet()
        return basis[continuationField].orEmpty()
    }

    fun adoptContinuationBasis(basis: Set<String>) {
        if (basis.isEmpty() || target == null || cycle == null || isPrivate || closed) return
        this.basis[continuationField] = basis.toSet()
        savedToken = snapshotToken()
    }

    suspend fun checkpoint(
        position: Position,
        completed: Boolean? = null,
        occurredAtUtcMs: Long? = null,
        elapsedMs: Long = 0,
        deliberate: Boolean = false,
        editionName: String = "",
        itemName: String = "",
        historyActivity: Boolean = true,
        historyObservation: Long = historyObservation(),
        updatePosition: Boolean = true,
    ): Boolean = mutex.withLock {
        if (isPrivate || !mutationContextCurrent()) return@withLock true
        val destination = target ?: run {
            completed?.let { legacyBooleanEffects = legacyBooleanEffects + (Field.COMPLETION to it) }
            return@withLock false
        }
        val activeCycle = requireNotNull(cycle)
        var refreshedBarriersGen: Long? = null
        val currentBarriers = if (occurredAtUtcMs != null) {
            if (destination.repository is IndexedReviewedStatePersistence) {
                val beforeGen = destination.repository.historyBarrierGeneration
                if (barriersGeneration >= 0L && beforeGen >= 0L && barriersGeneration == beforeGen) {
                    barriers
                } else {
                    val loaded = destination.repository.reviewedBackupStates(setOf(destination.edition))
                        .getValue(destination.edition.id)
                        .historyBarriersFor(editionId, itemId)
                    val afterGen = destination.repository.historyBarrierGeneration
                    refreshedBarriersGen = if (beforeGen >= 0L && afterGen == beforeGen) beforeGen else -1L
                    loaded
                }
            } else {
                destination.repository.state().historyBarriersFor(editionId, itemId)
            }
        } else {
            barriers
        }
        if (!mutationContextCurrent()) return@withLock true
        val historyInterrupted = !barriers.containsAll(currentBarriers)
        val currentObservation = historyObservation >= 0 &&
            historyObservation == destination.repository.historyBarrierGeneration
        val currentActivity = historyActivity && currentObservation
        if (historyInterrupted && currentActivity) {
            activityId = UUID.randomUUID().toString()
            checkpoint = 0
            activityStart = null
            barriers = barriers + currentBarriers
            refreshedBarriersGen?.let { barriersGeneration = it }
        } else if (!historyInterrupted) {
            refreshedBarriersGen?.let { barriersGeneration = it }
        } else {
            // Barriers were observed but not adopted into `this.barriers`; keep stale until adopted.
            barriersGeneration = -1L
        }
        require(elapsedMs >= 0)
        val commands = mutableListOf<SyncCommand>()
        val progressId = commandId("progress")
        val nextBranch = if (deliberate) progressId else branch
        val positionChanged = updatePosition &&
            (
                deliberate ||
                    lastPosition == null ||
                    (
                        scalar(position) >= scalar(requireNotNull(lastPosition)) &&
                            (historyActivity || position != lastPosition)
                        )
                )
        if (positionChanged) {
            val payload = if (deliberate) {
                Reposition(editionId, itemId, activeCycle, position, nextBranch, basis[continuationField].orEmpty())
            } else {
                Advance(editionId, itemId, activeCycle, position, nextBranch, basis[continuationField].orEmpty())
            }
            commands += SyncCommand(payload, basis[positionField].orEmpty(), progressId)
        }
        val completionField = FieldRef(Field.COMPLETION, editionId, itemId, cycle = activeCycle)
        val completionCommand = completed?.let {
            SyncCommand(
                SetCompletion(editionId, itemId, activeCycle, it, false),
                basis[completionField].orEmpty(),
                commandId("completion"),
            ).also(commands::add)
        }
        val historyId = occurredAtUtcMs?.takeIf {
            currentObservation && (!historyInterrupted || currentActivity)
        }?.let {
            commandId("history").also { id ->
                commands += SyncCommand(
                    RecordActivity(
                        activityId,
                        requireNotNull(destination.item),
                        activeCycle,
                        it,
                        checkpoint,
                        barriers,
                        editionName,
                        itemName,
                        activityStart,
                    ),
                    emptySet(),
                    id,
                )
            }
        }
        if (commands.isEmpty()) return@withLock true
        destination.authorContentBatch(
            commands,
            LocalContentMetadata(
                requireNotNull(destination.item),
                elapsedMs,
                (position as? Position.Milliseconds)?.durationMs,
            ),
        )
        val effectFields = mutableMapOf<FieldRef, Set<String>>()
        if (positionChanged) {
            effectFields[positionField] = setOf(progressId)
            effectFields[continuationField] = setOf(progressId)
        }
        completionCommand?.let { effectFields[completionField] = setOf(it.operationId) }
        projectionAcceptance(effectFields)
        if (positionChanged) {
            basis[positionField] = setOf(progressId)
            basis[continuationField] = setOf(progressId)
            branch = nextBranch
            lastPosition = position
        }
        completionCommand?.let { basis[completionField] = setOf(it.operationId) }
        mutationSequence++
        if (historyId != null) {
            if (activityStart == null) activityStart = historyId
            checkpoint++
        }
        savedToken = snapshotToken()
        true
    }

    suspend fun completion(value: Boolean, manual: Boolean = true, resetPosition: Boolean = false): Boolean =
        completeForBatch(value, manual, resetPosition, null).handled

    internal suspend fun completeForBatch(
        value: Boolean,
        manual: Boolean,
        resetPosition: Boolean,
        previous: AuthoredCompletionContinuation?,
        captureContinuation: Boolean = false,
    ): ContentCompletionResult = mutex.withLock {
        if (previous != null && (isPrivate || !previous.isCurrent() || !isCurrentContext)) {
            throw ContentConflictException()
        }
        if (isPrivate || !mutationContextCurrent()) return@withLock ContentCompletionResult(true)
        val destination = target ?: run {
            legacyBooleanEffects = legacyBooleanEffects + (Field.COMPLETION to value)
            return@withLock ContentCompletionResult(false)
        }
        if (previous != null) {
            if (previous.repository !== destination.repository ||
                previous.scope != openingScope ||
                previous.edition != destination.edition ||
                previous.field != continuationField
            ) {
                throw ContentConflictException()
            }
            basis[continuationField] = basis[continuationField].orEmpty() + previous.operationId
        }
        val activeCycle = requireNotNull(cycle)
        val field = FieldRef(Field.COMPLETION, editionId, itemId, cycle = cycle)
        val completionId = commandId("completion")
        val commands = mutableListOf(
            SyncCommand(
                SetCompletion(editionId, itemId, activeCycle, value, manual),
                basis[field].orEmpty(),
                completionId,
            ),
        )
        val progressId = commandId("progress")
        val zero = if (destination.edition.stack == Stack.MANGA) Position.Pages(0) else Position.Milliseconds(0)
        if (resetPosition) {
            commands += SyncCommand(
                Reposition(editionId, itemId, activeCycle, zero, progressId, basis[continuationField].orEmpty()),
                basis[positionField].orEmpty(),
                progressId,
            )
        }
        val committed = destination.authorContentBatch(commands)
        val effectFields = mutableMapOf(field to setOf(completionId))
        if (resetPosition) {
            effectFields[positionField] = setOf(progressId)
            effectFields[continuationField] = setOf(progressId)
        }
        projectionAcceptance(effectFields)
        basis[field] = setOf(completionId)
        mutationSequence++
        if (resetPosition) {
            basis[positionField] = setOf(progressId)
            basis[continuationField] = setOf(progressId)
            branch = progressId
            lastPosition = zero
        }
        savedToken = snapshotToken()
        ContentCompletionResult(
            true,
            if (resetPosition && captureContinuation) {
                AuthoredCompletionContinuation(
                    destination.repository,
                    requireNotNull(openingScope),
                    destination.edition,
                    continuationField,
                    committed.single { it.operation.operationId == progressId }.operation.operationId,
                ) { isCurrentContext }
            } else {
                null
            },
        )
    }

    suspend fun bookmark(value: Boolean): Boolean = mutate(FieldRef(Field.BOOKMARK, editionId, itemId)) {
        SetBookmark(editionId, itemId, value)
    }

    suspend fun filler(value: Boolean): Boolean = mutate(FieldRef(Field.FILLER, editionId, itemId)) {
        SetFiller(editionId, itemId, value)
    }

    suspend fun favorite(value: Boolean): Boolean = mutate(FieldRef(Field.FAVORITE, editionId)) {
        SetFavorite(editionId, value)
    }

    suspend fun localMemberships(categoryIds: Set<Long>): Boolean {
        if (isPrivate || !mutationContextCurrent()) return true
        if (target == null) return false
        throw ContentConflictException()
    }

    suspend fun memberships(categoryIds: Set<String>): Boolean = mutex.withLock {
        if (isPrivate || !mutationContextCurrent()) return@withLock true
        val destination = target ?: return@withLock false
        val membershipBasis = (
            basis.filterKeys { it.kind == Field.MEMBERSHIP && it.editionId == editionId }.values.flatten() +
                membershipSelectionHeads
            ).toSet()
        val operation = destination.authorContentBatch(
            listOf(SyncCommand(SetMemberships(editionId, categoryIds), membershipBasis, commandId("membership"))),
        ).single()
        val affectedCategories = categoryIds + basis.keys.filter {
            it.kind == Field.MEMBERSHIP && it.editionId == editionId
        }.mapNotNull { it.categoryId }
        val observedFields = affectedCategories.associate { categoryId ->
            val field = FieldRef(Field.MEMBERSHIP, editionId = editionId, categoryId = categoryId)
            field to setOf(operation.operation.operationId)
        }
        projectionAcceptance(observedFields)
        mutationSequence++
        affectedCategories.forEach { categoryId ->
            val field = FieldRef(Field.MEMBERSHIP, editionId = editionId, categoryId = categoryId)
            basis[field] = setOf(operation.operation.operationId)
        }
        membershipSelectionHeads.clear()
        membershipSelectionHeads.add(operation.operation.operationId)
        savedToken = snapshotToken()
        true
    }

    private suspend fun mutate(field: FieldRef, payload: () -> Payload): Boolean = mutex.withLock {
        if (isPrivate || !mutationContextCurrent()) return@withLock true
        val mutation = payload()
        val destination = target ?: run {
            val value = when (mutation) {
                is SetFavorite -> mutation.value
                is SetBookmark -> mutation.value
                is SetFiller -> mutation.value
                else -> null
            }
            value?.let { legacyBooleanEffects = legacyBooleanEffects + (field.kind to it) }
            return@withLock false
        }
        val operation = destination.authorContentBatch(
            listOf(SyncCommand(mutation, basis[field].orEmpty(), commandId("manual"))),
        ).single()
        if (field.kind == Field.FAVORITE) {
            val previous = ownFavoriteProjection
            ownFavoriteProjection = AuthoredFavoriteBasis(
                destination.repository,
                requireNotNull(openingScope),
                destination.edition,
                previous?.operationIds.orEmpty() + operation.operation.operationId,
                maxOf(previous?.sequence ?: -1, operation.operation.sequence),
            )
        }
        projectionAcceptance(mapOf(field to setOf(operation.operation.operationId)))
        mutationSequence++
        basis[field] = setOf(operation.operation.operationId)
        savedToken = snapshotToken()
        true
    }

    private fun scalar(position: Position): Long = when (position) {
        is Position.Pages -> position.pageIndex
        is Position.Milliseconds -> position.positionMs
    }
}

private fun SyncState.historyBarriersFor(editionId: String, itemId: String): Set<String> {
    fun edition(id: String) = editionAliases[id] ?: id
    fun item(id: String) = itemAliases[id] ?: id
    return history.barriers.filterValues {
        (it.editionId == null || edition(it.editionId) == edition(editionId)) &&
            (it.itemId == null || item(it.itemId) == item(itemId))
    }.keys
}

private class ContentOpeningBasis(private val state: SyncState) {
    private val memberships = state.registers.entries.asSequence()
        .filter { it.key.kind == Field.MEMBERSHIP }
        .groupBy({ it.key.editionId }, { it.key to it.value.provenance })

    private val history = state.history.barriers.entries.groupBy(
        { entry ->
            val barrier = entry.value
            (barrier.editionId?.let { state.editionAliases[it] ?: it }) to
                (barrier.itemId?.let { state.itemAliases[it] ?: it })
        },
        { it.key },
    )

    fun barriers(target: ContentSyncTarget): Set<String> {
        val edition = state.editionAliases[target.edition.id] ?: target.edition.id
        val item = target.item?.let(state::canonicalContentItem).orEmpty()
        return (
            history[null to null].orEmpty() + history[null to item].orEmpty() +
                history[edition to null].orEmpty() + history[edition to item].orEmpty()
            ).toSet()
    }

    fun membershipSelectionHeads(target: ContentSyncTarget): Set<String> {
        val edition = state.editionAliases[target.edition.id] ?: target.edition.id
        return state.organization.membershipSelectionHeads[edition].orEmpty()
    }

    fun forTarget(target: ContentSyncTarget): Map<FieldRef, Set<String>> {
        val edition = state.editionAliases[target.edition.id] ?: target.edition.id
        val result = memberships[edition].orEmpty().toMap().toMutableMap()
        fun retain(field: FieldRef) {
            state.registers[field]?.let { result[field] = it.provenance }
        }
        retain(FieldRef(Field.FAVORITE, edition))
        val key = target.item ?: return result
        val item = state.canonicalContentItem(key)
        val cycle = state.itemCycles[item] ?: (
            state.editionCycles[edition] ?: ProgressCycles.editionRoot(
                target.edition.collectionId,
                target.edition.stack,
                edition,
            )
            ).let { CycleRef(it, ProgressCycles.itemRoot(it, state.admittedContentItem(key))) }
        retain(FieldRef(Field.COMPLETION, edition, item, cycle = cycle))
        retain(FieldRef(Field.BOOKMARK, edition, item))
        retain(FieldRef(Field.FILLER, edition, item))
        retain(FieldRef(Field.POSITION, edition, item, cycle = cycle))
        retain(FieldRef(Field.CONTINUE, edition, cycle = CycleRef(cycle.editionCycleId, "continue")))
        return result
    }
}
