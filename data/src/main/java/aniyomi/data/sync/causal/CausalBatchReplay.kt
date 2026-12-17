package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.Dot
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryActivity
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.RegisterState
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.ReviewedBackupBatch
import aniyomi.domain.sync.causal.ReviewedBackupBatchMode
import aniyomi.domain.sync.causal.ReviewedBackupBatchStats
import aniyomi.domain.sync.causal.SelectContinue
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetFiller
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import java.util.UUID

private class ReviewedBackupBatchObservation(private val observer: (ReviewedBackupBatchStats) -> Unit) {
    var replayCount = 0
    var lastReplayEvents = 0
    var operations = 0

    fun publish(mode: ReviewedBackupBatchMode) {
        val stats = ReviewedBackupBatchStats(mode, replayCount, lastReplayEvents, operations)
        // Diagnostics do not participate in the database transaction.
        runCatching { observer(stats) }
    }
}

internal class CausalBatchReplay(
    private val scope: SyncScope,
    private val stack: Stack,
    private val failpoint: (PersistencePoint) -> Unit,
    private val operation: (Payload, Map<String, Long>, Set<String>, Long, String) -> Operation,
    private val reduce: (List<Event>, Set<String>) -> SyncState,
    private val cancelledIds: (SyncStore) -> Set<String>,
    private val recordEditionBinding: (SyncStore, EditionKey, Long) -> Unit,
    private val recordItemBinding: (SyncStore, ItemKey, Long) -> Unit,
    private val rebuild: (SyncStore, SyncState?, List<Event>, List<Binding>?, Boolean) -> SyncState,
    private val redact: (SyncStore, SyncState?, List<Event>) -> Unit,
    private val patchConflictSummary: (
        SyncStore,
        StackConflictSummary,
        Map<String, SyncState>,
    ) -> StackConflictSummary =
        { _, previous, _ -> previous },
) {
    fun <T : Any> writeReviewedBatch(
        store: SyncStore,
        checkCurrent: () -> Unit,
        edition: EditionKey?,
        observer: ((ReviewedBackupBatchStats) -> Unit)?,
        authoringAllowed: Boolean,
        requireIndexed: Boolean = false,
        precomputedSnapshot: SyncState? = null,
        precomputedEvents: List<Event>? = null,
        block: (ReviewedBackupBatch) -> T?,
    ): T? {
        checkCurrent()
        require(edition == null || edition.collectionId == scope.collectionId && edition.stack == stack)
        val observation = observer?.let(::ReviewedBackupBatchObservation)
        val index = store.reviewedProjection
        if (requireIndexed) {
            while (!index.migrate(128, checkCurrent)) checkCurrent()
        }
        val scopedEdition = edition?.id?.takeIf {
            index.migrate(128, checkCurrent) && index.ready(it)
        }
        val scopedEvents by lazy { scopedEdition?.let(index::events).orEmpty() }
        val cancelled by lazy { cancelledIds(store) }
        var replayEvents: MutableList<Event>? = null
        fun fullEvents(): MutableList<Event> =
            replayEvents ?: (precomputedEvents ?: store.events()).toMutableList().also { replayEvents = it }
        fun replay(append: List<Event> = emptyList()): SyncState {
            val events = fullEvents()
            events.addAll(append)
            if (observation != null) {
                observation.replayCount++
                observation.lastReplayEvents = events.size
            }
            return reduce(events, cancelled)
        }

        val indexedState = scopedEdition?.let {
            index.projection(it) ?: SyncReducer.projectReviewedEdition(
                it,
                scopedEvents,
                emptyList(),
                store.checkpoints(),
                cancelled,
            )
        }
        if (requireIndexed && indexedState == null) return null
        val initial = indexedState ?: precomputedSnapshot ?: replay()
        // Pending operations can advance other devices' checkpoints after an individual import.
        if (initial.pendingOperationIds.isNotEmpty()) {
            observation?.publish(ReviewedBackupBatchMode.SKIPPED_PENDING)
            return null
        }
        check(!store.deferProjection)
        store.deferProjection = true
        var incremental = indexedState != null
        val indexedWrites = mutableListOf<Event>()
        var changed = false
        val affectedEditions = mutableSetOf<String>()
        val affectedItems = mutableSetOf<String>()
        var needsGlobalProjection = false
        val batch = object : StableReviewedBatch {
            private var latestState = initial
            private var session: SyncReducer.ReviewedEditionSession? = null
            private var sessionStarted = false
            private var projectionPending = false

            override val state: SyncState
                get() {
                    if (!projectionPending) return latestState
                    val projected = session?.project()
                    if (projected == null) {
                        incremental = false
                        session = null
                        latestState = replay()
                        require(indexedWrites.all { it.decoded.operationId in latestState.appliedOperationIds }) {
                            "Local backup batch is not applicable"
                        }
                    } else {
                        latestState = projected
                    }
                    projectionPending = false
                    return latestState
                }

            override fun author(payloads: List<Payload>) = append(
                payloads.map { payload ->
                    StableReviewedOperation(
                        UUID.randomUUID().toString(),
                        payload,
                        (payload as? ImportDecision)?.previewBasis.orEmpty(),
                    )
                },
            )

            override fun authorStable(operations: List<StableReviewedOperation>) {
                val unique = linkedMapOf<String, StableReviewedOperation>()
                operations.forEach { command ->
                    val prior = unique.putIfAbsent(command.operationId, command)
                    require(prior == null || prior == command) { "Stable incorporation operation changed" }
                }
                val existingMap = if (store is BulkSyncStore && unique.size > 1) {
                    store.eventsByIds(unique.keys)
                } else {
                    null
                }
                val fresh = unique.values.filter { command ->
                    val existing = existingMap?.get(command.operationId) ?: if (existingMap == null) {
                        store.eventById(command.operationId)
                    } else {
                        null
                    }
                    if (existing != null) {
                        require(
                            existing.status == "applied" &&
                                existing.decoded.origin == Origin.IMPORT &&
                                existing.decoded.payload == command.payload &&
                                existing.decoded.basis == command.basis &&
                                existing.originalHash == existing.operation.hash,
                        ) { "Stable incorporation operation changed" }
                    }
                    existing == null
                }
                append(fresh)
            }

            private fun append(commands: List<StableReviewedOperation>) {
                if (commands.isEmpty()) return
                check(authoringAllowed) { "Remote binding batch cannot author operations" }
                checkCurrent()
                changed = true
                val checkpoint = store.checkpoints()
                val context = checkpoint.toMutableMap()
                var sequence = store.sequence()
                require(sequence == (context[scope.deviceId] ?: 0L) + 1) { "Local stream blocked" }
                val written = commands.map { command ->
                    val payload = command.payload
                    checkCurrent()
                    when (payload) {
                        is DeclareEdition -> affectedEditions += payload.key.id
                        is DeclareItem -> affectedItems += payload.key.id
                        is ImportDecision -> {
                            payload.activity?.item?.let {
                                affectedItems += it.id
                                if (incremental) needsGlobalProjection = true
                            }
                            payload.field?.let { field ->
                                field.editionId?.let { affectedEditions += it }
                                field.itemId?.let { affectedItems += it }
                                if (field.kind !in REVIEWED_CONTENT_FIELDS) needsGlobalProjection = true
                            }
                        }
                        else -> error("Unsupported backup operation")
                    }
                    val stored = StoredOperation.create(
                        operation(payload, context.toMap(), command.basis, sequence, command.operationId)
                            .copy(origin = Origin.IMPORT),
                    )
                    context[scope.deviceId] = sequence
                    sequence = Math.addExact(sequence, 1)
                    Event(stored, stored.hash, "applied")
                }
                val operations = written.map { it.decoded }
                val admitted = scopedEdition?.takeIf { incremental }?.let { editionId ->
                    if (!index.fits(editionId, operations)) return@let false
                    if (!sessionStarted) {
                        session = SyncReducer.reviewedEditionSession(editionId, scopedEvents, checkpoint, cancelled)
                        sessionStarted = true
                    }
                    session?.append(operations, checkpoint) == true
                } == true
                if (!admitted) {
                    incremental = false
                    session = null
                    projectionPending = false
                    latestState = replay(written)
                } else {
                    indexedWrites.addAll(written)
                    projectionPending = true
                }
                require(admitted || operations.all { it.operationId in latestState.appliedOperationIds }) {
                    "Local backup batch is not applicable"
                }
                for (event in written) {
                    checkCurrent()
                    store.insertReviewed(event)
                    failpoint(PersistencePoint.EVENT)
                    store.enqueueReviewed(event)
                    failpoint(PersistencePoint.OUTBOX)
                }
                store.sequence(sequence)
                failpoint(PersistencePoint.SEQUENCE)
                store.checkpoint(scope.deviceId, sequence - 1)
                failpoint(PersistencePoint.CHECKPOINT)
                if (observation != null) observation.operations += written.size
            }

            override fun bindEdition(key: EditionKey, localId: Long) {
                checkCurrent()
                require(edition == null || edition == key)
                changed = true
                recordEditionBinding(store, key, localId)
                affectedEditions += key.id
            }

            override fun bindItem(key: ItemKey, localId: Long) {
                checkCurrent()
                require(edition == null || edition.id == key.editionId)
                changed = true
                recordItemBinding(store, key, localId)
                affectedItems += key.id
            }
        }
        val restored = try {
            val result = block(batch)
            check(result != null || !changed)
            if (changed) {
                checkCurrent()
                store.deferProjection = false
                val snapshot = batch.state
                val scoped = incremental ||
                    (
                        !needsGlobalProjection &&
                            snapshot.editionAliases.none { (alias, root) ->
                                alias in affectedEditions || root in affectedEditions
                            } &&
                            snapshot.itemAliases.none { (alias, root) ->
                                alias in affectedItems || root in affectedItems
                            } &&
                            !snapshot.hasAffectedSeasons(affectedEditions) &&
                            initial.history.eligibleActivities.none { (id, activity) ->
                                snapshot.history.eligibleActivities[id] != activity &&
                                    activity.item.id !in affectedItems
                            } &&
                            initial.registers.none { (field, register) ->
                                snapshot.registers[field] != register &&
                                    field.editionId !in affectedEditions &&
                                    field.itemId !in affectedItems
                            }
                        )
                val bindings = if (scoped) {
                    val scopedItems = if (snapshot.history.barriers.isNotEmpty() &&
                        snapshot.history.eligibleActivities.isNotEmpty()
                    ) {
                        snapshot.history.eligibleActivities.values.mapTo(mutableSetOf()) { it.item.id } + affectedItems
                    } else {
                        affectedItems
                    }
                    resolveBindingsByKind(store, affectedEditions, scopedItems)
                } else {
                    null
                }
                if (incremental) {
                    rebuild(store, snapshot, indexedWrites, bindings, true)
                    val editionId = requireNotNull(scopedEdition)
                    val orgFields = setOf(
                        Field.CATEGORY_NAME,
                        Field.CATEGORY_DELETED,
                        Field.CATEGORY_ORDER,
                        Field.MEMBERSHIP,
                        Field.SEASON_PARENT,
                        Field.SEASON_ORDER,
                    )
                    if (snapshot.organization.aliases.isEmpty() &&
                        snapshot.registers.filterKeys { it.kind in orgFields } == snapshot.organization.registers
                    ) {
                        index.saveProjection(editionId, snapshot)
                    } else {
                        index.invalidateEditionProjection(editionId)
                    }
                } else {
                    val events = if (!authoringAllowed && precomputedEvents != null && indexedWrites.isEmpty()) {
                        precomputedEvents
                    } else {
                        fullEvents()
                    }
                    val projected = rebuild(store, snapshot, events, bindings, false)
                    if (authoringAllowed || indexedWrites.isNotEmpty() || precomputedSnapshot == null) {
                        redact(store, projected, events)
                    }
                }
            }
            checkCurrent()
            result
        } finally {
            store.deferProjection = false
        }
        observation?.publish(
            when {
                restored == null -> ReviewedBackupBatchMode.SKIPPED_BY_CALLER
                incremental -> ReviewedBackupBatchMode.INDEXED
                else -> ReviewedBackupBatchMode.FULL_REPLAY
            },
        )
        return restored
    }

    private fun resolveBindingsByKind(
        store: SyncStore,
        editions: Collection<String>,
        items: Collection<String>,
    ): List<Binding> {
        if (store is BulkSyncStore) {
            val editionBindings = if (editions.isEmpty()) {
                emptyList()
            } else {
                store.bindings("edition", editions)
            }
            val itemBindings = if (items.isEmpty()) {
                emptyList()
            } else {
                store.bindings("item", items)
            }
            return editionBindings + itemBindings
        }
        return editions.mapNotNull { store.binding("edition", it) } +
            items.mapNotNull { store.binding("item", it) }
    }

    fun tryAuthorContentBatch(
        store: SyncStore,
        commands: List<SyncCommand>,
        observedContext: Map<String, Long>? = null,
    ): List<StoredOperation>? {
        val context = (observedContext ?: store.checkpoints()).toMutableMap()
        var sequence = store.sequence()
        require(sequence == (context[scope.deviceId] ?: 0L) + 1) { "Local stream blocked" }
        val operations = commands.map { command ->
            StoredOperation.create(
                operation(
                    command.payload,
                    context.toMap(),
                    command.basis,
                    sequence,
                    command.operationId,
                ).copy(origin = Origin.LOCAL_PUBLIC),
            ).also {
                context[scope.deviceId] = sequence
                sequence = Math.addExact(sequence, 1)
            }
        }
        if (tryReceiveIndexedDelivery(store, operations, local = true)) {
            operations.forEach {
                store.enqueue(it)
                failpoint(PersistencePoint.OUTBOX)
            }
            store.sequence(sequence)
            failpoint(PersistencePoint.SEQUENCE)
            return operations
        }
        if (commands.size == 1) return null
        val previous = store.events()
        if (previous.any { it.status == "pending" }) return null
        val written = operations.map { Event(it, it.hash, "applied") }
        val events = previous + written
        val projected = reduce(events, cancelledIds(store))
        if (operations.any { it.operation.operationId !in projected.appliedOperationIds }) return null
        written.forEach {
            store.insertReviewed(it)
            failpoint(PersistencePoint.EVENT)
            store.enqueue(it.operation)
            failpoint(PersistencePoint.OUTBOX)
        }
        store.sequence(sequence)
        failpoint(PersistencePoint.SEQUENCE)
        val scoped = scopedLocalBindings(store, projected, operations.map { it.operation }, hadPending = false)
        rebuild(store, projected, events, scoped, false)
        redact(store, projected, events)
        return operations
    }

    fun tryReceiveIndexedDelivery(
        store: SyncStore,
        incoming: List<StoredOperation>,
        local: Boolean = false,
    ): Boolean {
        check(!store.deferProjection)
        if (incoming.isEmpty()) return false
        val editions = incoming.map { stored ->
            val op = stored.operation
            if (op.collectionId != scope.collectionId ||
                op.stack != stack ||
                op.dataEpoch != scope.dataEpoch ||
                (if (local) op.deviceId != scope.deviceId else op.deviceId == scope.deviceId) ||
                op.origin == Origin.INCOGNITO
            ) {
                return false
            }
            when (val payload = op.payload) {
                is DeclareEdition, is DeclareItem, is SetFavorite, is SetCompletion, is SetBookmark,
                is SetFiller, is Advance, is Reposition, is ResetProgress, is SelectContinue, is RecordActivity,
                is SetMembership, is SetMemberships,
                -> Unit
                is ResolveConflict -> if (payload.field.kind !in REVIEWED_CONTENT_FIELDS) return false
                is ImportDecision -> {
                    val field = payload.field
                    if (field != null && field.kind !in REVIEWED_CONTENT_FIELDS) return false
                    payload.activity?.let { activity ->
                        if (op.origin != Origin.IMPORT ||
                            payload.recoverHistory ||
                            activity.checkpoint != 0L ||
                            activity.startOperationId != null ||
                            activity.observedBarriers.isNotEmpty()
                        ) {
                            return false
                        }
                    }
                }
                else -> return false
            }
            SyncReducer.reviewedEditionId(op.payload) ?: return false
        }
        val imports = incoming.mapNotNull { it.operation.payload as? ImportDecision }
        if (imports.map { it.importSourceId to it.decisionId }.distinct().size != imports.size) return false
        val importActivities = imports.mapNotNull { it.activity?.activityId }
        if (importActivities.distinct().size != importActivities.size) return false
        val importActivitySet = importActivities.toSet()
        val seenActivities = HashMap<String, Pair<String, Long>>()
        for (stored in incoming) {
            val activity = stored.operation.payload as? RecordActivity ?: continue
            if (activity.activityId in importActivitySet) return false
            val previous = seenActivities[activity.activityId]
            if (previous == null) {
                if (activity.checkpoint == 0L && activity.startOperationId != null) return false
                if (activity.checkpoint > 0L && activity.startOperationId == null) return false
                seenActivities[activity.activityId] = stored.operation.deviceId to activity.checkpoint
            } else {
                if (activity.startOperationId == null ||
                    previous.first != stored.operation.deviceId ||
                    activity.checkpoint <= previous.second
                ) {
                    return false
                }
                seenActivities[activity.activityId] = stored.operation.deviceId to activity.checkpoint
            }
        }
        val ids = mutableSetOf<String>()
        val dots = mutableSetOf<Pair<String, Long>>()
        val existingIds = if (store is BulkSyncStore) {
            store.eventsByIds(incoming.map { it.operation.operationId }).keys
        } else {
            null
        }
        if (incoming.any {
                val op = it.operation
                !ids.add(op.operationId) ||
                    !dots.add(op.deviceId to op.sequence) ||
                    (
                        if (existingIds !=
                            null
                        ) {
                            op.operationId in existingIds
                        } else {
                            store.eventById(op.operationId) != null
                        }
                        ) ||
                    store.eventByDot(op.deviceId, op.sequence) != null
            }
        ) {
            return false
        }
        val index = store.reviewedProjection
        if (!local) while (!index.migrate(128) {}) Unit
        val distinctEditions = editions.distinct()
        if (index.readyEditions(distinctEditions).size != distinctEditions.size) return false
        val checkpoint = store.checkpoints().toMutableMap()
        val contextTips = HashMap<Dot, Map<String, Long>>()
        val histories = mutableMapOf<String, MutableList<Operation>>()
        val appliedCategoryDeps = mutableMapOf<String, Int>()
        val addedCategoryDeps = mutableListOf<Operation>()
        val lastEditionOffset = mutableMapOf<String, Int>()
        var lastCategoryDepOffset = -1
        val projections = linkedMapOf<String, SyncState>()
        val touchedEditions = mutableSetOf<String>()
        val allEditionItems = mutableSetOf<String>()
        val touchedItemsByEdition = mutableMapOf<String, MutableSet<String>>()
        var categoryBindings: Map<String, Long?>? = null
        val cancelled = cancelledIds(store)
        var offset = 0
        while (offset < incoming.size) {
            val edition = editions[offset]
            var end = offset + 1
            while (end < incoming.size && editions[end] == edition) end++
            val additions = incoming.subList(offset, end).map { it.operation }
            if (!index.fits(edition, additions)) return false
            val prefix = checkpoint.toMutableMap()
            var needsContextTips = false
            for (op in additions) {
                if (op.sequence != (prefix[op.deviceId] ?: 0L) + 1L ||
                    (op.context[op.deviceId] ?: 0L) != op.sequence - 1L
                ) {
                    return false
                }
                if (op.context != prefix) {
                    needsContextTips = true
                    for ((device, seq) in op.context) {
                        if (seq < 0L || seq > (prefix[device] ?: 0L)) return false
                        if (seq == 0L) continue
                        val dot = Dot(device, op.stack, seq)
                        val tipContext = contextTips[dot]
                            ?: store.eventByDot(device, seq)
                                ?.takeIf { it.status == "applied" }
                                ?.decoded
                                ?.context
                                ?.also { contextTips[dot] = it }
                            ?: return false
                        if (!tipContext.all { (writer, required) -> (op.context[writer] ?: 0L) >= required }) {
                            return false
                        }
                    }
                }
                contextTips[op.dot] = op.context
                prefix[op.deviceId] = op.sequence
            }
            val history = histories.getOrPut(edition) {
                appliedCategoryDeps[edition] = 0
                index.events(edition).toMutableList()
            }
            val syncedDeps = appliedCategoryDeps.getValue(edition)
            if (syncedDeps < addedCategoryDeps.size) {
                history.addAll(addedCategoryDeps.subList(syncedDeps, addedCategoryDeps.size))
                appliedCategoryDeps[edition] = addedCategoryDeps.size
            }
            val projected = SyncReducer.projectReviewedEdition(
                edition,
                history,
                additions,
                checkpoint,
                cancelled,
                if (needsContextTips) contextTips else null,
            ) ?: return false
            val touchedCategories = mutableSetOf<String>()
            var hasMembershipOps = false
            for (op in additions) {
                when (val payload = op.payload) {
                    is SetMembership -> {
                        hasMembershipOps = true
                        touchedCategories += payload.categoryId
                    }
                    is SetMemberships -> {
                        hasMembershipOps = true
                        touchedCategories += payload.categoryIds
                    }
                    is ResolveConflict -> if (payload.field.kind == Field.MEMBERSHIP) {
                        hasMembershipOps = true
                        payload.field.categoryId?.let { touchedCategories += it }
                    }
                    else -> Unit
                }
            }
            if (hasMembershipOps) {
                val org = projected.organization
                if (org.aliases.isNotEmpty()) return false
                val bindings = categoryBindings ?: store.categoryBindings().also { categoryBindings = it }
                for (categoryId in touchedCategories) {
                    if (categoryId in org.pendingCategoryIds) return false
                    val deleted = org.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = categoryId)]
                    if (deleted == null ||
                        deleted.conflictId != null ||
                        deleted.value != Value.BooleanValue(false) ||
                        bindings[categoryId] == null
                    ) {
                        return false
                    }
                }
            }
            val touchedItems = touchedItemsByEdition.getOrPut(edition) { mutableSetOf() }
            for (op in additions) {
                recordTouchedTargets(op.payload, edition, touchedEditions, allEditionItems, touchedItems)
            }
            projections[edition] = projected
            history.addAll(additions)
            for (i in offset until end) {
                val op = incoming[i].operation
                val hasCategoryConflict =
                    op.payload is ResolveConflict || projected.organization.categoryConflicts.isNotEmpty()
                val membershipDep = SyncReducer.isReviewedMembershipDecision(op.payload) && hasCategoryConflict
                if (SyncReducer.reviewedOpeningCategoryDependency(op.payload) || membershipDep) {
                    addedCategoryDeps.add(op)
                    lastCategoryDepOffset = i
                }
            }
            appliedCategoryDeps[edition] = addedCategoryDeps.size
            lastEditionOffset[edition] = end - 1
            checkpoint.clear()
            checkpoint.putAll(prefix)
            offset = end
        }
        val preState = store.captureIndexedDeliveryPreState()
        val incomingEventsById = HashMap<String, Event>(incoming.size * 2)
        incoming.forEach { stored ->
            val event = Event(stored, stored.hash, "applied")
            incomingEventsById[stored.operation.operationId] = event
            store.insertReviewed(event)
            failpoint(PersistencePoint.EVENT)
        }
        checkpoint.forEach { (device, sequence) -> store.checkpoint(device, sequence) }
        failpoint(PersistencePoint.CHECKPOINT)

        val bindingsByEdition = LinkedHashMap<String, List<Binding>>(projections.size * 2)
        val relevantHistoryByEdition = LinkedHashMap<String, List<Operation>>(projections.size * 2)
        val missingHistoryIds = HashSet<String>()
        projections.forEach { (edition, projected) ->
            val includeEdition = edition in touchedEditions
            val items = if (edition in allEditionItems) {
                (
                    projected.items.keys +
                        projected.itemCycles.keys +
                        projected.history.eligibleActivities.values.map { it.item.id }
                    ).toMutableSet()
            } else {
                touchedItemsByEdition[edition]?.toMutableSet() ?: mutableSetOf()
            }
            // Preserve eligible items when an edition-scoped history barrier could run on this edition.
            if (includeEdition && projected.history.barriers.values.any { it.editionId != null && it.itemId == null }) {
                projected.history.eligibleActivities.values.mapTo(items) { it.item.id }
            }
            val editionIds = if (includeEdition) listOf(edition) else emptyList()
            bindingsByEdition[edition] = resolveBindingsByKind(store, editionIds, items)
            val relevant = histories.getValue(edition).filter { op ->
                when (val payload = op.payload) {
                    is RecordActivity -> payload.item.id in items
                    is ImportDecision -> payload.activity?.item?.id?.let { it in items } == true
                    is RedactedActivity -> payload.itemId?.let { it in items } == true
                    is SetMemberships -> includeEdition && payload.editionId == edition
                    is CreateCategory -> includeEdition
                    else -> false
                }
            }
            relevantHistoryByEdition[edition] = relevant
            for (op in relevant) {
                if (op.operationId !in incomingEventsById) missingHistoryIds.add(op.operationId)
            }
        }
        val persistedById = if (missingHistoryIds.isNotEmpty() && store is BulkSyncStore) {
            store.eventsByIds(missingHistoryIds)
        } else {
            emptyMap()
        }

        projections.forEach { (edition, projected) ->
            val bindings = bindingsByEdition.getValue(edition)
            val events = relevantHistoryByEdition.getValue(edition).map { op ->
                incomingEventsById[op.operationId]
                    ?: persistedById[op.operationId]
                    ?: store.eventById(op.operationId)
                    ?: StoredOperation.create(op).let { Event(it, it.hash, "applied") }
            }
            rebuild(store, projected, events, bindings, true)
            if (lastCategoryDepOffset <= lastEditionOffset.getValue(edition)) {
                index.saveProjection(edition, projected)
            }
        }
        val materializationNeutral = incoming.all { stored ->
            when (val payload = stored.operation.payload) {
                is SetFavorite,
                is SetMembership,
                is SetMemberships,
                is SetBookmark,
                is SetCompletion,
                is SetFiller,
                is Advance,
                is Reposition,
                is SelectContinue,
                is RecordActivity,
                -> true
                is ResolveConflict -> payload.field.kind in REVIEWED_CONTENT_FIELDS
                else -> false
            }
        } &&
            projections.keys.all { edition ->
                val editionBound = bindingsByEdition[edition].orEmpty().any {
                    it.kind == "edition" && it.stableId == edition && it.localId != null
                } ||
                    store.binding("edition", edition)?.localId != null
                if (!editionBound) return@all false
                val items = touchedItemsByEdition[edition].orEmpty()
                if (items.isEmpty()) return@all true
                val boundItems = bindingsByEdition[edition].orEmpty()
                    .filter { it.kind == "item" && it.localId != null }
                    .mapTo(HashSet()) { it.stableId }
                items.all { it in boundItems }
            }
        store.onIndexedDeliveryApplied(
            preState = preState,
            materializationNeutral = materializationNeutral,
            projections = projections,
            patchSummary = { previous -> patchConflictSummary(store, previous, projections) },
            patchState = { previous -> patchFullState(previous, incoming, projections) },
        )
        return true
    }

    private fun patchFullState(
        previous: SyncState,
        incoming: List<StoredOperation>,
        projections: Map<String, SyncState>,
    ): SyncState? {
        if (projections.isEmpty()) return previous
        if (previous.editionAliases.isNotEmpty() ||
            previous.itemAliases.isNotEmpty() ||
            previous.pendingOperationIds.isNotEmpty() ||
            previous.organization.aliases.isNotEmpty() ||
            previous.organization.seasonCycles.isNotEmpty()
        ) {
            return null
        }
        val touchedIds = projections.keys
        if (previous.organization.pendingSeasonParents.any { it in touchedIds }) return null
        var hasMembershipChange = false
        var hasActivityChange = false
        var hasEditionDeclaration = false
        var hasItemDeclaration = false
        for (stored in incoming) {
            when (val payload = stored.operation.payload) {
                // SetMembership/SetMemberships also write global CATEGORY_DELETED provenance via touch().
                is ImportDecision, is SetMembership, is SetMemberships -> return null
                is ResolveConflict -> if (payload.field.kind == Field.MEMBERSHIP) hasMembershipChange = true
                is RecordActivity -> hasActivityChange = true
                is DeclareEdition -> hasEditionDeclaration = true
                is DeclareItem -> hasItemDeclaration = true
                else -> Unit
            }
        }
        for (projected in projections.values) {
            if (projected.editionAliases.isNotEmpty() ||
                projected.itemAliases.isNotEmpty() ||
                projected.pendingOperationIds.isNotEmpty() ||
                projected.rejected.isNotEmpty() ||
                projected.organization.aliases.isNotEmpty() ||
                projected.organization.seasonCycles.isNotEmpty() ||
                projected.history.importConflicts.isNotEmpty() ||
                projected.history.invalidActivities.isNotEmpty()
            ) {
                return null
            }
        }
        val registers = LinkedHashMap<FieldRef, RegisterState<Value>>(previous.registers.size + 16)
        for ((field, register) in previous.registers) {
            val replace = field.editionId in touchedIds &&
                (
                    field.kind !in INDEXED_ORGANIZATION_FIELDS ||
                        (hasMembershipChange && field.kind == Field.MEMBERSHIP)
                    )
            if (!replace) registers[field] = register
        }
        for ((editionId, projected) in projections) {
            for ((field, register) in projected.registers) {
                if (field.editionId == editionId &&
                    (
                        field.kind !in INDEXED_ORGANIZATION_FIELDS ||
                            (hasMembershipChange && field.kind == Field.MEMBERSHIP)
                        )
                ) {
                    registers[field] = register
                }
            }
        }
        val organization = if (hasMembershipChange) {
            val orgRegisters = LinkedHashMap<FieldRef, RegisterState<Value>>(previous.organization.registers.size + 8)
            for ((field, register) in previous.organization.registers) {
                if (!(field.kind == Field.MEMBERSHIP && field.editionId in touchedIds)) {
                    orgRegisters[field] = register
                }
            }
            for ((editionId, projected) in projections) {
                for ((field, register) in projected.organization.registers) {
                    if (field.kind == Field.MEMBERSHIP && field.editionId == editionId) {
                        orgRegisters[field] = register
                    }
                }
            }
            val categoryConflicts = LinkedHashMap<String, MutableSet<String>>()
            for ((field, register) in orgRegisters) {
                val catId = field.categoryId ?: continue
                val conflictId = register.conflictId ?: continue
                categoryConflicts.getOrPut(catId) { linkedSetOf() }.add(conflictId)
            }
            val heads = LinkedHashMap(previous.organization.membershipSelectionHeads)
            for ((editionId, projected) in projections) {
                val updatedHeads = projected.organization.membershipSelectionHeads[editionId]
                if (updatedHeads.isNullOrEmpty()) heads.remove(editionId) else heads[editionId] = updatedHeads
            }
            previous.organization.copy(
                registers = orgRegisters,
                categoryConflicts = categoryConflicts,
                membershipSelectionHeads = heads,
            )
        } else {
            previous.organization
        }
        val editionCycles = LinkedHashMap(previous.editionCycles)
        for ((editionId, projected) in projections) {
            val cycle = projected.editionCycles[editionId]
            if (cycle != null) editionCycles[editionId] = cycle else editionCycles.remove(editionId)
        }
        val itemCycles = LinkedHashMap(previous.itemCycles)
        for (projected in projections.values) {
            itemCycles.putAll(projected.itemCycles)
        }
        val blocked = previous.blockedEditions.toSortedSet()
        blocked.removeAll(touchedIds)
        for (projected in projections.values) {
            blocked.addAll(projected.blockedEditions)
        }
        val applied = HashSet<String>(previous.appliedOperationIds.size + incoming.size * 2)
        applied.addAll(previous.appliedOperationIds)
        for (stored in incoming) {
            applied.add(stored.operation.operationId)
        }
        val history = if (hasActivityChange) {
            val eligible = LinkedHashMap<String, HistoryActivity>(previous.history.eligibleActivities.size + 4)
            for ((id, activity) in previous.history.eligibleActivities) {
                if (activity.item.editionId !in touchedIds) eligible[id] = activity
            }
            for (projected in projections.values) {
                eligible.putAll(projected.history.eligibleActivities)
            }
            previous.history.copy(eligibleActivities = eligible)
        } else {
            previous.history
        }
        val editions = if (hasEditionDeclaration) {
            LinkedHashMap(previous.editions).apply {
                for ((editionId, projected) in projections) {
                    projected.editions[editionId]?.let { put(editionId, it) }
                }
            }
        } else {
            previous.editions
        }
        val items = if (hasItemDeclaration) {
            LinkedHashMap(previous.items).apply {
                for (projected in projections.values) {
                    putAll(projected.items)
                }
            }
        } else {
            previous.items
        }
        return previous.copy(
            registers = registers,
            editionCycles = editionCycles,
            itemCycles = itemCycles,
            blockedEditions = blocked,
            appliedOperationIds = applied,
            organization = organization,
            history = history,
            editions = editions,
            items = items,
        )
    }

    private fun recordTouchedTargets(
        payload: Payload,
        edition: String,
        touchedEditions: MutableSet<String>,
        allEditionItems: MutableSet<String>,
        touchedItems: MutableSet<String>,
    ) {
        when (payload) {
            is DeclareEdition, is SetFavorite, is SetMembership, is SetMemberships -> touchedEditions += edition
            is DeclareItem -> touchedItems += payload.key.id
            is SetCompletion -> touchedItems += payload.itemId
            is SetBookmark -> touchedItems += payload.itemId
            is SetFiller -> touchedItems += payload.itemId
            is Advance -> touchedItems += payload.itemId
            is Reposition -> touchedItems += payload.itemId
            is ResetProgress -> {
                val itemId = payload.itemId
                if (itemId != null) {
                    touchedItems += itemId
                } else {
                    touchedEditions += edition
                    allEditionItems += edition
                }
            }
            is SelectContinue -> touchedItems += payload.itemId
            is RecordActivity -> touchedItems += payload.item.id
            is ResolveConflict -> {
                val itemId = payload.field.itemId
                if (itemId != null) touchedItems += itemId else touchedEditions += edition
            }
            is ImportDecision -> {
                payload.activity?.item?.id?.let { touchedItems += it }
                payload.field?.let { field ->
                    val itemId = field.itemId
                    if (itemId != null) touchedItems += itemId else touchedEditions += edition
                }
            }
            else -> touchedEditions += edition
        }
    }

    fun tryReceiveDeliveryBatch(store: SyncStore, incoming: List<StoredOperation>): Boolean {
        check(store.deferProjection)
        var hasActivityOps = false
        incoming.forEach { stored ->
            when (val payload = stored.operation.payload) {
                is RedactedActivity -> return false
                is RecordActivity -> hasActivityOps = true
                is ImportDecision -> payload.activity?.let { activity ->
                    if (stored.operation.origin != Origin.IMPORT ||
                        payload.recoverHistory ||
                        activity.checkpoint != 0L ||
                        activity.startOperationId != null
                    ) {
                        return false
                    }
                    hasActivityOps = true
                }
                else -> Unit
            }
        }
        val existing = if (hasActivityOps) store.events() else null
        if (existing != null) {
            if (existing.any { it.status == "pending" }) return false
            val blockedActivities = mutableSetOf<String>()
            val activityStreams = HashMap<String, Pair<String, Long>>()
            val decisions = mutableSetOf<Pair<String, String>>()
            existing.forEach { event ->
                if (event.status != "applied") return@forEach
                when (val payload = event.decoded.payload) {
                    is RecordActivity -> {
                        val previous = activityStreams[payload.activityId]
                        if (previous == null) {
                            activityStreams[payload.activityId] = event.decoded.deviceId to payload.checkpoint
                        } else if (previous.first != event.decoded.deviceId || payload.checkpoint <= previous.second) {
                            blockedActivities += payload.activityId
                        } else {
                            activityStreams[payload.activityId] = event.decoded.deviceId to payload.checkpoint
                        }
                    }
                    is ImportDecision -> {
                        decisions += payload.importSourceId to payload.decisionId
                        payload.activity?.let { blockedActivities += it.activityId }
                    }
                    is RedactedActivity -> {
                        blockedActivities += payload.activityId
                        payload.importSourceId?.let { source ->
                            decisions += source to requireNotNull(payload.decisionId)
                        }
                    }
                    else -> Unit
                }
            }
            incoming.forEach { stored ->
                when (val payload = stored.operation.payload) {
                    is ImportDecision -> {
                        if (!decisions.add(payload.importSourceId to payload.decisionId)) return false
                        payload.activity?.let { activity ->
                            if (activity.activityId in blockedActivities || activity.activityId in activityStreams) {
                                return false
                            }
                            blockedActivities += activity.activityId
                        }
                    }
                    is RecordActivity -> {
                        if (payload.activityId in blockedActivities) return false
                        val previous = activityStreams[payload.activityId]
                        if (previous == null) {
                            if (payload.checkpoint != 0L || payload.startOperationId != null) return false
                            activityStreams[payload.activityId] = stored.operation.deviceId to 0L
                        } else {
                            if (payload.startOperationId == null ||
                                previous.first != stored.operation.deviceId ||
                                payload.checkpoint <= previous.second
                            ) {
                                return false
                            }
                            activityStreams[payload.activityId] = stored.operation.deviceId to payload.checkpoint
                        }
                    }
                    else -> Unit
                }
            }
        }
        receiveDeliveryBatch(store, incoming, existing)
        return true
    }

    private fun receiveDeliveryBatch(store: SyncStore, incoming: List<StoredOperation>, existing: List<Event>?) {
        val inserted = mutableListOf<Event>()
        val preloaded = if (store is BulkSyncStore && incoming.size > 1) {
            store.eventsByIds(incoming.map { it.operation.operationId })
        } else {
            null
        }
        incoming.forEach { stored ->
            val op = stored.operation
            require(op.payload !is RedactedActivity) { "Untrusted redaction projection" }
            require(op.origin != Origin.INCOGNITO) { "Private operation" }
            require(
                op.collectionId == scope.collectionId &&
                    op.stack == stack &&
                    op.dataEpoch == scope.dataEpoch,
            ) { "Wrong sync scope" }
            val current = preloaded?.get(op.operationId) ?: if (preloaded == null) {
                store.eventById(op.operationId)
            } else {
                null
            }
            if (current != null) {
                require(current.originalHash == stored.hash && current.decoded.dot == op.dot) {
                    "Operation ID reused with different bytes"
                }
            } else {
                require(store.eventByDot(op.deviceId, op.sequence) == null) { "Dot already used" }
                require(op.deviceId != scope.deviceId) { "Cannot adopt local device stream" }
                store.insert(stored)
                failpoint(PersistencePoint.EVENT)
                inserted += Event(stored, stored.hash, "pending")
            }
        }
        if (inserted.isNotEmpty()) {
            val events = existing?.plus(inserted) ?: store.events()
            val state = rebuild(store, null, events, null, false)
            redact(store, state, events)
        }
    }

    fun scopedLocalBindings(
        store: SyncStore,
        state: SyncState,
        added: List<Operation>,
        hadPending: Boolean,
    ): List<Binding>? {
        if (hadPending || state.pendingOperationIds.isNotEmpty()) return null
        if (state.editionAliases.isNotEmpty() || state.itemAliases.isNotEmpty()) return null
        if (state.history.barriers.values.any { it.editionId != null && it.itemId == null }) return null
        if (added.isEmpty()) return null
        val editionIds = mutableSetOf<String>()
        val itemIds = mutableSetOf<String>()
        var categoryBindings: Map<String, Long?>? = null
        for (op in added) {
            when (val payload = op.payload) {
                is SetFavorite -> editionIds += payload.editionId
                is SetMemberships -> {
                    if (state.organization.categoryConflicts.isNotEmpty()) return null
                    val bindings = categoryBindings ?: store.categoryBindings().also { categoryBindings = it }
                    if (payload.categoryIds.any { bindings[it] == null }) return null
                    editionIds += payload.editionId
                }
                is SetBookmark -> itemIds += payload.itemId
                is SetFiller -> itemIds += payload.itemId
                is SetCompletion -> itemIds += payload.itemId
                is Advance -> itemIds += payload.itemId
                is Reposition -> itemIds += payload.itemId
                is SelectContinue -> itemIds += payload.itemId
                is RecordActivity -> itemIds += payload.item.id
                else -> return null
            }
        }
        val resolved = resolveBindingsByKind(store, editionIds, itemIds)
        if (resolved.size != editionIds.size + itemIds.size) return null
        return resolved.takeIf { it.isNotEmpty() }
    }

    private fun SyncState.hasAffectedSeasons(editions: Set<String>): Boolean =
        stack == Stack.ANIME &&
            organization.registers.any { (field, register) ->
                field.kind == Field.SEASON_PARENT &&
                    (
                        field.editionId in editions ||
                            register.candidates.any {
                                (it.value as? Value.SeasonParentValue)?.parentId in editions
                            }
                        )
            }

    private companion object {
        val REVIEWED_CONTENT_FIELDS = setOf(
            Field.FAVORITE,
            Field.POSITION,
            Field.COMPLETION,
            Field.BOOKMARK,
            Field.FILLER,
            Field.MEMBERSHIP,
            Field.CONTINUE,
        )
        val INDEXED_ORGANIZATION_FIELDS = setOf(
            Field.CATEGORY_NAME,
            Field.CATEGORY_DELETED,
            Field.MEMBERSHIP,
            Field.CATEGORY_ORDER,
            Field.SEASON_PARENT,
            Field.SEASON_ORDER,
        )
    }
}
