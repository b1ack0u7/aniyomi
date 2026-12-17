package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ActivityValidation
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DurableReceipt
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.validateSuppression
import aniyomi.domain.sync.v3.ServerPrivacyConfirmation

internal class SyncControlProcessor(
    private val scope: SyncScope,
    private val stack: Stack,
    private val failpoint: (PersistencePoint) -> Unit,
    private val controlAccountId: String?,
    private val receiptVerifier: PrivacyReceiptVerifier,
    private val reduce: (List<Event>, Set<String>) -> SyncState,
    private val rebuild: (SyncStore, List<Event>) -> SyncState,
) {
    fun suppressedPayloadIds(
        events: List<Event>,
        state: SyncState,
        barrierEvents: List<Event> = events,
    ): Set<String> {
        val globalBarriers = ArrayList<Operation>()
        val editionBarriers = HashMap<String, MutableList<Operation>>()
        val itemBarriers = HashMap<Pair<String, String>, MutableList<Operation>>()
        for (event in barrierEvents) {
            val op = event.decoded
            if (op.operationId !in state.appliedOperationIds) continue
            val clear = op.payload as? ClearHistory ?: continue
            val clearScope = clear.scope
            val editionId = clearScope.editionId?.let { state.editionAliases[it] ?: it }
            val itemId = clearScope.itemId?.let { state.itemAliases[it] ?: it }
            when {
                editionId == null -> globalBarriers.add(op)
                itemId == null -> editionBarriers.getOrPut(editionId) { ArrayList() }.add(op)
                else -> itemBarriers.getOrPut(editionId to itemId) { ArrayList() }.add(op)
            }
        }
        val hasBarriers = globalBarriers.isNotEmpty() || editionBarriers.isNotEmpty() || itemBarriers.isNotEmpty()
        val result = HashSet<String>(state.history.suppressedOperationIds.size * 2)
        result.addAll(state.history.suppressedOperationIds)

        fun matchesBarrier(operation: Operation, activity: RecordActivity, barrier: Operation): Boolean {
            if (barrier.operationId in activity.observedBarriers) return false
            val imported = operation.payload as? ImportDecision
            if (imported != null &&
                imported.recoverHistory &&
                barrier.operationId in imported.previewBasis &&
                (operation.context[barrier.deviceId] ?: 0L) >= barrier.sequence
            ) {
                return false
            }
            return true
        }

        for (event in events) {
            val operation = event.decoded
            val activity = (operation.payload as? RecordActivity)
                ?: (operation.payload as? ImportDecision)?.activity
                ?: continue
            val opId = operation.operationId
            if (opId in state.rejected) {
                result.add(opId)
                continue
            }
            if (!hasBarriers || opId in state.appliedOperationIds) continue
            val canonicalEdition = state.editionAliases[activity.item.editionId] ?: activity.item.editionId
            val canonicalItem = state.itemAliases[activity.item.id] ?: activity.item.id
            val suppressedByBarrier =
                globalBarriers.any { matchesBarrier(operation, activity, it) } ||
                    editionBarriers[canonicalEdition]?.any { matchesBarrier(operation, activity, it) } == true ||
                    itemBarriers[canonicalEdition to canonicalItem]?.any { matchesBarrier(operation, activity, it) } ==
                    true
            if (suppressedByBarrier) {
                result.add(opId)
            }
        }
        return result
    }

    fun redact(store: SyncStore, snapshot: SyncState? = null, events: List<Event> = store.events()): Boolean {
        val state = snapshot ?: reduce(events, cancelledIds(store))
        val suppressed = suppressedPayloadIds(events, state)
        if (suppressed.isEmpty()) return false
        val unsuppressedOutbox = if (store is BulkSyncStore) store.unsuppressedOutboxIds() else null
        val toHold = if (unsuppressedOutbox == null) {
            suppressed.toList()
        } else {
            suppressed.filter { it in unsuppressedOutbox }
        }
        if (store is BulkSyncStore) {
            if (toHold.isNotEmpty()) store.holdBatch(toHold)
        } else {
            toHold.forEach(store::hold)
        }
        var redactedAny = false
        val holdAfterRedact = mutableListOf<String>()
        for (event in events) {
            val operation = event.decoded
            if (operation.operationId !in suppressed) continue
            if (operation.payload is RedactedActivity) continue
            val marker = activityMarker(
                operation,
                event.originalHash,
                activityId(operation) in state.history.invalidActivities,
            ) ?: continue
            val redacted = StoredOperation.create(operation.copy(payload = marker))
            if (store is BulkSyncStore) {
                val liveStatus = when (operation.operationId) {
                    in state.appliedOperationIds -> "applied"
                    in state.rejected -> "rejected"
                    else -> "pending"
                }
                store.redactWithStatus(redacted, liveStatus)
            } else {
                store.redact(redacted)
            }
            redactedAny = true
            if (unsuppressedOutbox == null || operation.operationId in unsuppressedOutbox) {
                holdAfterRedact += operation.operationId
            }
        }
        if (holdAfterRedact.isNotEmpty()) {
            if (store is BulkSyncStore) {
                store.holdBatch(holdAfterRedact)
            } else {
                holdAfterRedact.forEach(store::hold)
            }
        }
        return redactedAny
    }

    fun activityId(operation: Operation): String? =
        (operation.payload as? RecordActivity)?.activityId
            ?: (operation.payload as? ImportDecision)?.activity?.activityId

    fun activityMarker(operation: Operation, originalHash: String, invalid: Boolean): RedactedActivity? {
        val imported = operation.payload as? ImportDecision
        val activity = (operation.payload as? RecordActivity) ?: imported?.activity ?: return null
        return RedactedActivity(
            operation.operationId, originalHash, operation.dot, activity.activityId,
            imported?.importSourceId, imported?.decisionId, imported?.let(SyncWire::payloadHash),
            activity.item.editionId, activity.item.id, invalid, activity.item.urlHash,
            validation = ActivityValidation(
                activity.cycle,
                activity.checkpoint,
                activity.observedBarriers,
                activity.startOperationId,
            ),
        )
    }

    fun cancelledIds(store: SyncStore): Set<String> =
        store.cancelledControlOperationIds() ?: cancelledIds(store.controlRequests(), store.controlReceipts())

    fun cancelledIds(
        requests: List<PrivacyControlRequest>,
        confirmed: List<PrivacyControlReceipt>,
    ): Set<String> {
        val receipts = confirmed.filter { it.outcome == PrivacyControlOutcome.CANCELLED }
            .mapTo(HashSet()) { it.requestDigest }
        if (receipts.isEmpty()) return emptySet()
        return requests.filter { it.digest in receipts }.mapTo(HashSet()) { it.marker.operation.operationId }
    }

    fun privacyPreparation(
        store: SyncStore,
        deliveryOnly: Boolean,
        hasLocalEvents: () -> Boolean,
        captureReplay: Boolean,
        revision: () -> Long,
        historyGeneration: Long,
        rows: () -> List<OpeningPayload>,
    ): PrivacyPreparation {
        val account = requireNotNull(controlAccountId) { "Privacy control account is not configured" }
        if (!store.reviewedProjection.migrationComplete()) {
            if (hasLocalEvents()) return PrivacyPreparation.NeedsIndex
        } else if (!store.reviewedProjection.noMissingPrivacyControls()) {
            if (historyGeneration < 0) return PrivacyPreparation.HistoryChanging
            if (!captureReplay) return PrivacyPreparation.NeedsReplay
            return PrivacyPreparation.Cut(
                account,
                scope.deviceId,
                revision(),
                historyGeneration,
                rows(),
                cancelledIds(store),
                store.controlRequests().mapTo(mutableSetOf()) { it.marker.operation.operationId },
            )
        }
        return PrivacyPreparation.Ready(availablePrivacyControls(store, deliveryOnly))
    }

    fun commitPreparedPrivacy(
        store: SyncStore,
        requests: List<PrivacyControlRequest>,
        deliveryOnly: Boolean,
    ): List<PrivacyControlRequest> {
        requests.forEach {
            store.saveControl(it)
            failpoint(PersistencePoint.CONTROL_REQUEST)
        }
        return availablePrivacyControls(store, deliveryOnly)
    }

    private fun availablePrivacyControls(store: SyncStore, deliveryOnly: Boolean): List<PrivacyControlRequest> {
        val requests = store.controlRequests()
        val confirmedDigests = if (deliveryOnly) {
            store.controlReceipts().mapTo(mutableSetOf()) { it.requestDigest }
        } else {
            emptySet()
        }
        val confirmedOperationIds = if (deliveryOnly) {
            requests.mapNotNullTo(mutableSetOf()) { request ->
                request.marker.operation.operationId.takeIf { request.digest in confirmedDigests }
            }
        } else {
            emptySet()
        }
        return requests.filter {
            it.marker.operation.deviceId == scope.deviceId &&
                (
                    !deliveryOnly ||
                        it.digest !in confirmedDigests &&
                        it.marker.operation.operationId !in confirmedOperationIds
                    )
        }
    }

    fun reconcilePrivacy(
        store: SyncStore,
        request: PrivacyControlRequest,
        receipt: PrivacyControlReceipt,
        allowDeliveredOwnSuppression: Boolean = false,
    ) {
        require(request.accountId == requireNotNull(controlAccountId)) { "Wrong control account" }
        receipt.validateAgainst(request)
        require(receiptVerifier.verify(request, receipt)) { "Untrusted privacy receipt" }
        reconcileAuthenticatedPrivacy(store, request, receipt, allowDeliveredOwnSuppression)
    }

    fun reconcileServerPrivacy(
        store: SyncStore,
        request: PrivacyControlRequest,
        confirmation: ServerPrivacyConfirmation,
        allowDeliveredOwnSuppression: Boolean = false,
    ) {
        confirmation.validate(request)
        confirmation.scope.requireMatches(scope, stack)
        require(confirmation.accountId == controlAccountId) { "Wrong server control account" }
        val receipt = confirmation.storageReceipt(request)
        reconcileAuthenticatedPrivacy(
            store,
            request,
            receipt,
            allowDeliveredOwnSuppression,
            allowDeliveredOwnCancellation = allowDeliveredOwnSuppression,
        )
    }

    fun reconcileServerPrivacyBatch(
        store: SyncStore,
        controls: List<Pair<PrivacyControlRequest, ServerPrivacyConfirmation>>,
        allowDeliveredOwnSuppression: Boolean = false,
    ) {
        if (controls.isEmpty()) return
        val allowDeliveredOwnCancellation = allowDeliveredOwnSuppression
        val controlRequestsByOpId = store.controlRequests().associateByTo(mutableMapOf()) {
            it.marker.operation.operationId
        }
        val controlReceiptsByDigest = store.controlReceipts().associateByTo(mutableMapOf()) {
            it.requestDigest
        }
        val neededEventIds = HashSet<String>(controls.size * 2)
        var allDirectTargetMatch = true
        for ((request, _) in controls) {
            val markerOp = request.marker.operation
            val payload = markerOp.payload as RedactedActivity
            val barrierOp = request.barrier.operation
            val barrierScope = (barrierOp.payload as ClearHistory).scope
            neededEventIds.add(markerOp.operationId)
            neededEventIds.add(barrierOp.operationId)
            if ((barrierScope.editionId != null && barrierScope.editionId != payload.editionId) ||
                (barrierScope.itemId != null && barrierScope.itemId != payload.itemId)
            ) {
                allDirectTargetMatch = false
            }
        }
        val fastLoaded = if (allDirectTargetMatch && store is BulkSyncStore) {
            store.eventsByIds(neededEventIds).takeIf { it.size == neededEventIds.size }
        } else {
            null
        }
        val eventsById: MutableMap<String, Event>
        val occupiedDots: MutableSet<aniyomi.domain.sync.causal.Dot>
        if (fastLoaded != null) {
            eventsById = fastLoaded.toMutableMap()
            occupiedDots = mutableSetOf()
        } else {
            val allEvents = store.events()
            eventsById = allEvents.associateByTo(mutableMapOf()) { it.decoded.operationId }
            occupiedDots = allEvents.mapTo(mutableSetOf()) { it.decoded.dot }
        }
        var cachedBeforeState: SyncState? = null
        var eventsDirtyForReduction = false
        var needsRebuild = false
        val localAcknowledgements = mutableListOf<DurableReceipt>()

        for ((request, confirmation) in controls) {
            confirmation.validate(request)
            confirmation.scope.requireMatches(scope, stack)
            require(confirmation.accountId == controlAccountId) { "Wrong server control account" }
            val receipt = confirmation.storageReceipt(request)
            val marker = request.marker.operation
            require(
                marker.collectionId == scope.collectionId &&
                    marker.stack == stack &&
                    marker.dataEpoch == scope.dataEpoch,
            )
            val payload = marker.payload as RedactedActivity
            val oldRequest = controlRequestsByOpId[marker.operationId]
            val supersededUnconfirmed = oldRequest != null &&
                oldRequest.digest != request.digest &&
                oldRequest.digest !in controlReceiptsByDigest &&
                oldRequest.marker == request.marker &&
                allowDeliveredOwnSuppression &&
                (
                    receipt.outcome == PrivacyControlOutcome.SUPPRESSED ||
                        allowDeliveredOwnCancellation &&
                        receipt.outcome == PrivacyControlOutcome.CANCELLED
                    )
            if (marker.deviceId == scope.deviceId) {
                require(
                    oldRequest?.digest == request.digest ||
                        supersededUnconfirmed ||
                        allowDeliveredOwnSuppression &&
                        (
                            receipt.outcome == PrivacyControlOutcome.SUPPRESSED ||
                                allowDeliveredOwnCancellation &&
                                receipt.outcome == PrivacyControlOutcome.CANCELLED
                            ),
                ) { "Unrequested local control" }
            }
            require(oldRequest == null || oldRequest.digest == request.digest || supersededUnconfirmed) {
                "Control identity changed"
            }
            val oldReceipt = controlReceiptsByDigest[request.digest]
            require(oldReceipt == null || oldReceipt == receipt) { "Terminal receipt changed" }
            val barrierScope = (request.barrier.operation.payload as ClearHistory).scope
            val directTargetMatch =
                (barrierScope.editionId == null || barrierScope.editionId == payload.editionId) &&
                    (barrierScope.itemId == null || barrierScope.itemId == payload.itemId)
            if (!directTargetMatch) {
                val before = if (cachedBeforeState != null && !eventsDirtyForReduction) {
                    cachedBeforeState
                } else {
                    val currentEvents = if (eventsDirtyForReduction) store.events() else eventsById.values.toList()
                    reduce(currentEvents, cancelledIds(store)).also {
                        cachedBeforeState = it
                        eventsDirtyForReduction = false
                    }
                }
                if (before.appliedOperationIds.contains(request.barrier.operation.operationId)) {
                    request.validateSuppression(before)
                }
            }
            var mutatedEvents = false
            fun insertTechnical(stored: StoredOperation, originalHash: String): Event? {
                val op = stored.operation
                val existing = eventsById[op.operationId]
                if (existing != null) {
                    require(existing.originalHash == originalHash && existing.decoded.dot == op.dot) {
                        "Control operation identity changed"
                    }
                    if (op.payload is RedactedActivity) {
                        require(existing.status != "rejected") { "Cannot reconcile rejected activity" }
                        val original = existing.decoded
                        require(original.copy(payload = op.payload) == op) { "Control context changed" }
                        val priorMarker = original.payload as? RedactedActivity
                        val expectedMarker = priorMarker ?: activityMarker(original, existing.originalHash, false)
                        require(expectedMarker == op.payload) { "Control marker changed" }
                        if (priorMarker == null) {
                            store.redact(stored)
                            eventsById[op.operationId] = existing.copy(operation = stored)
                            mutatedEvents = true
                            eventsDirtyForReduction = true
                        }
                        store.hold(op.operationId)
                    } else {
                        require(existing.operation == stored) { "Control barrier changed" }
                    }
                    return existing
                } else {
                    require(op.deviceId != scope.deviceId) { "Cannot adopt local stream through control" }
                    require(op.dot !in occupiedDots) { "Control dot already occupied" }
                    store.insert(stored, originalHash)
                    eventsById[op.operationId] = Event(stored, originalHash, "pending")
                    occupiedDots.add(op.dot)
                    mutatedEvents = true
                    eventsDirtyForReduction = true
                    failpoint(PersistencePoint.EVENT)
                    return null
                }
            }
            if (supersededUnconfirmed) {
                store.deleteUnconfirmedControl(requireNotNull(oldRequest).digest)
            }
            if (oldRequest == null || supersededUnconfirmed) {
                store.saveControl(request)
                controlRequestsByOpId[marker.operationId] = request
            }
            val existingMarker = insertTechnical(request.marker, payload.originalHash)
            val existingBarrier = insertTechnical(request.barrier, request.barrier.hash)
            val cancelledChanged = oldReceipt == null && receipt.outcome == PrivacyControlOutcome.CANCELLED
            if (oldReceipt == null) {
                store.saveControlReceipt(request, receipt)
                controlReceiptsByDigest[request.digest] = receipt
                if (cancelledChanged) eventsDirtyForReduction = true
            }
            failpoint(PersistencePoint.CONTROL_RECEIPT)
            val stateUnchanged = !mutatedEvents &&
                !cancelledChanged &&
                existingMarker?.status == "applied" &&
                existingBarrier?.status == "applied"
            if (!stateUnchanged) needsRebuild = true
            if (marker.deviceId == scope.deviceId) {
                localAcknowledgements += DurableReceipt(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    marker.operationId,
                    payload.originalHash,
                )
            }
        }
        if (needsRebuild) {
            val updatedEvents = store.events()
            val after = rebuild(store, updatedEvents)
            redact(store, snapshot = after, events = updatedEvents)
        }
        localAcknowledgements.forEach(store::acknowledge)
        repeat(controls.size) {
            failpoint(PersistencePoint.CONTROL_RELEASE)
        }
    }

    private fun reconcileAuthenticatedPrivacy(
        store: SyncStore,
        request: PrivacyControlRequest,
        receipt: PrivacyControlReceipt,
        allowDeliveredOwnSuppression: Boolean,
        allowDeliveredOwnCancellation: Boolean = false,
    ) {
        val marker = request.marker.operation
        require(
            marker.collectionId == scope.collectionId && marker.stack == stack && marker.dataEpoch == scope.dataEpoch,
        )
        val payload = marker.payload as RedactedActivity
        val existingReceipts = store.controlReceipts()
        val oldRequest = store.controlRequests().find { it.marker.operation.operationId == marker.operationId }
        val supersededUnconfirmed = oldRequest != null &&
            oldRequest.digest != request.digest &&
            existingReceipts.none { it.requestDigest == oldRequest.digest } &&
            oldRequest.marker == request.marker &&
            allowDeliveredOwnSuppression &&
            (
                receipt.outcome == PrivacyControlOutcome.SUPPRESSED ||
                    allowDeliveredOwnCancellation &&
                    receipt.outcome == PrivacyControlOutcome.CANCELLED
                )
        if (marker.deviceId == scope.deviceId) {
            require(
                oldRequest?.digest == request.digest ||
                    supersededUnconfirmed ||
                    allowDeliveredOwnSuppression &&
                    (
                        receipt.outcome == PrivacyControlOutcome.SUPPRESSED ||
                            allowDeliveredOwnCancellation &&
                            receipt.outcome == PrivacyControlOutcome.CANCELLED
                        ),
            ) { "Unrequested local control" }
        }
        require(oldRequest == null || oldRequest.digest == request.digest || supersededUnconfirmed) {
            "Control identity changed"
        }
        val oldReceipt = existingReceipts.find { it.requestDigest == request.digest }
        require(oldReceipt == null || oldReceipt == receipt) { "Terminal receipt changed" }
        val events = store.events()
        val eventsById = events.associateBy { it.decoded.operationId }
        val barrierScope = (request.barrier.operation.payload as ClearHistory).scope
        val directTargetMatch =
            (barrierScope.editionId == null || barrierScope.editionId == payload.editionId) &&
                (barrierScope.itemId == null || barrierScope.itemId == payload.itemId)
        if (!directTargetMatch) {
            val before = reduce(events, cancelledIds(store))
            if (before.appliedOperationIds.contains(request.barrier.operation.operationId)) {
                request.validateSuppression(before)
            }
        }
        var mutatedEvents = false
        fun insertTechnical(stored: StoredOperation, originalHash: String): Event? {
            val op = stored.operation
            val existing = eventsById[op.operationId]
            if (existing != null) {
                require(existing.originalHash == originalHash && existing.decoded.dot == op.dot) {
                    "Control operation identity changed"
                }
                if (op.payload is RedactedActivity) {
                    require(existing.status != "rejected") { "Cannot reconcile rejected activity" }
                    val original = existing.decoded
                    require(original.copy(payload = op.payload) == op) { "Control context changed" }
                    val priorMarker = original.payload as? RedactedActivity
                    val expectedMarker = priorMarker ?: activityMarker(original, existing.originalHash, false)
                    require(expectedMarker == op.payload) { "Control marker changed" }
                    if (priorMarker == null) {
                        store.redact(stored)
                        mutatedEvents = true
                    }
                    store.hold(op.operationId)
                } else {
                    require(existing.operation == stored) { "Control barrier changed" }
                }
                return existing
            } else {
                require(op.deviceId != scope.deviceId) { "Cannot adopt local stream through control" }
                require(events.none { it.decoded.dot == op.dot }) { "Control dot already occupied" }
                store.insert(stored, originalHash)
                mutatedEvents = true
                failpoint(PersistencePoint.EVENT)
                return null
            }
        }
        if (supersededUnconfirmed) store.deleteUnconfirmedControl(requireNotNull(oldRequest).digest)
        if (oldRequest == null || supersededUnconfirmed) store.saveControl(request)
        val existingMarker = insertTechnical(request.marker, payload.originalHash)
        val existingBarrier = insertTechnical(request.barrier, request.barrier.hash)
        val cancelledChanged = oldReceipt == null && receipt.outcome == PrivacyControlOutcome.CANCELLED
        if (oldReceipt == null) store.saveControlReceipt(request, receipt)
        failpoint(PersistencePoint.CONTROL_RECEIPT)
        val stateUnchanged = !mutatedEvents &&
            !cancelledChanged &&
            existingMarker?.status == "applied" &&
            existingBarrier?.status == "applied"
        if (!stateUnchanged) {
            val updatedEvents = if (mutatedEvents) store.events() else events
            val after = rebuild(store, updatedEvents)
            redact(store, snapshot = after, events = updatedEvents)
        }
        if (marker.deviceId == scope.deviceId) {
            store.acknowledge(
                DurableReceipt(scope.collectionId, stack, scope.dataEpoch, marker.operationId, payload.originalHash),
            )
        }
        failpoint(PersistencePoint.CONTROL_RELEASE)
    }
}
