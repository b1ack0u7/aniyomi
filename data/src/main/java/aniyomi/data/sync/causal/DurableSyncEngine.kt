package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.CATEGORY_CONFLICT_FIELDS
import aniyomi.domain.sync.causal.CategoryAssociationPreview
import aniyomi.domain.sync.causal.CategoryDeletionPreview
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ConflictOperationOrigin
import aniyomi.domain.sync.causal.ContentContinuationItem
import aniyomi.domain.sync.causal.ContentContinuationSnapshot
import aniyomi.domain.sync.causal.ContentDecisionItem
import aniyomi.domain.sync.causal.ContentDecisionSnapshot
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.DurableReceipt
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HeldOperation
import aniyomi.domain.sync.causal.HistoryClearBinding
import aniyomi.domain.sync.causal.HistoryClearPreview
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalContentMetadata
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.OrganizationConflictPreview
import aniyomi.domain.sync.causal.OrganizationEdition
import aniyomi.domain.sync.causal.OrganizationState
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.ReviewedBackupBatch
import aniyomi.domain.sync.causal.ReviewedBackupBatchStats
import aniyomi.domain.sync.causal.SeasonConflictPreview
import aniyomi.domain.sync.causal.SeasonConflictResult
import aniyomi.domain.sync.causal.SeasonCyclePreview
import aniyomi.domain.sync.causal.SeasonProjectionSnapshot
import aniyomi.domain.sync.causal.SecondaryContentSnapshots
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCategoryOrder
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetFiller
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.SetSeasonOrder
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.validate
import aniyomi.domain.sync.causal.validateSuppression
import aniyomi.domain.sync.v3.ServerPrivacyConfirmation
import java.util.UUID

internal data class Event(val operation: StoredOperation, val originalHash: String, val status: String) {
    val decoded: Operation = operation.operation
    val bytes: ByteArray by lazy { operation.bytes() }
}

internal data class Binding(
    val kind: String,
    val stableId: String,
    val localId: Long?,
    val sourceId: Long?,
    val parentId: String?,
    val fingerprint: String,
)

internal data class LocalEdition(val source: Long, val url: String)
internal data class LocalItem(val parent: Long, val url: String)
internal data class ProjectedField(val field: FieldRef, val localId: Long, val value: Value)
internal data class ValidEditionBinding(val binding: Binding, val localUrl: String)
internal data class ValidItemBinding(val binding: Binding, val localParentId: Long, val localUrl: String)
internal data class BoundEditionTitle(val stableId: String, val localId: Long, val title: String)

internal interface SyncStore {
    fun snapshotLocalTitles(): List<IncorporationLocalTitle> = emptyList()
    fun snapshotLocalCategories(): List<IncorporationLocalCategory> = emptyList()
    fun snapshotLocalFingerprint(): String = ""
    var activatingSnapshot: String?
        get() = null
        set(value) = Unit
    var deferProjection: Boolean
    var deferSeasons: Boolean
    var projectionEditions: Set<Long>?

    fun sequence(): Long
    fun sequence(value: Long)
    fun events(): List<Event>
    fun identityAliases(): List<Payload> = events().filter { it.status == "applied" }
        .map { it.decoded.payload }
        .filter { it is aniyomi.domain.sync.causal.AliasEdition || it is aniyomi.domain.sync.causal.AliasItem }
    fun eventFingerprint(): String = events().sortedBy { it.decoded.operationId }
        .joinToString { "${it.operation.hash}:${it.status}" }
    fun eventById(id: String): Event? {
        val matches = events().filter { it.decoded.operationId == id }
        require(matches.size <= 1) { "Operation ID collision" }
        return matches.singleOrNull()
    }
    fun eventByDot(device: String, sequence: Long): Event? {
        val matches = events().filter { it.decoded.deviceId == device && it.decoded.sequence == sequence }
        require(matches.size <= 1) { "Dot collision" }
        return matches.singleOrNull()
    }
    fun insert(stored: StoredOperation, originalHash: String = stored.hash)
    fun insertReviewed(event: Event)
    fun redact(stored: StoredOperation)
    fun status(id: String, value: String)
    fun outbox(): List<StoredOperation>
    fun firstPublishable(): StoredOperation?
    fun matchesFirstPublishable(operation: StoredOperation): Boolean = firstPublishable() == operation
    fun publicationConfirmationPrefix(maxOperations: Int): List<PendingPublication>? = null
    fun removeConfirmedPublication(operation: StoredOperation) = acknowledge(
        DurableReceipt(
            operation.operation.collectionId,
            operation.operation.stack,
            operation.operation.dataEpoch,
            operation.operation.operationId,
            operation.hash,
        ),
    )
    fun publicationQueue(maxOperations: Int, maxBytes: Int): List<StoredOperation>
    fun lastPublicationSequence(): Long
    fun hasUnconfirmedPublication(sequence: Long): Boolean
    fun matchesAppliedPublication(operation: StoredOperation): Boolean
    fun matchesAppliedDelivery(operation: StoredOperation): Boolean
    fun matchesAppliedDeliveries(operations: List<StoredOperation>): Boolean = operations.all(::matchesAppliedDelivery)
    fun appliedDeliveryIds(operations: List<StoredOperation>): Set<String> =
        operations.filter(::matchesAppliedDelivery).mapTo(HashSet()) { it.operation.operationId }
    val reviewedProjection: ReviewedProjectionIndex
    fun enqueue(stored: StoredOperation)
    fun enqueueReviewed(event: Event)
    fun held(): List<HeldOperation>
    fun hold(id: String)
    fun acknowledge(receipt: DurableReceipt)
    fun checkpoints(): Map<String, Long>
    fun checkpoint(device: String, sequence: Long)
    fun controlRequests(): List<PrivacyControlRequest>
    fun controlReceipts(): List<PrivacyControlReceipt>
    fun hasUnconfirmedControls(): Boolean {
        val receipts = controlReceipts().mapTo(mutableSetOf()) { it.requestDigest }
        return controlRequests().any { it.digest !in receipts }
    }
    fun cancelledControlOperationIds(): Set<String>? = null
    fun saveControl(request: PrivacyControlRequest)
    fun saveControlReceipt(request: PrivacyControlRequest, receipt: PrivacyControlReceipt)
    fun deleteUnconfirmedControl(requestDigest: String) {}
    fun historyBarrierApplied()
    fun scrubIncorporationHistory(state: SyncState)
    fun bindings(): List<Binding>
    fun binding(kind: String, stableId: String): Binding? =
        bindings().firstOrNull { it.kind == kind && it.stableId == stableId }
    fun bind(binding: Binding)
    fun bindCategory(stableId: String, localId: Long)
    fun categoryBindings(): Map<String, Long?>
    fun associationCategory(localId: Long): AssociationCategory?
    fun projectCategories(state: SyncState, bindings: List<Binding>, events: List<Event>, membershipsOnly: Boolean)
    fun projectSeasons(state: SyncState, bindings: List<Binding>)
    fun projectDetachedSeasons(state: SyncState, bindings: List<Binding>) = Unit
    fun seasonStatuses(): Map<String, String> = emptyMap()
    fun seasonStatus(edition: String): String? = seasonStatuses()[edition]
    fun seasonProjections(): Map<String, SeasonProjectionSnapshot> = emptyMap()
    fun edition(id: Long): LocalEdition?
    fun item(id: Long): LocalItem?
    fun project(field: Field, id: Long, value: Value)
    fun rememberBackupProjections(fields: List<ProjectedField>) = Unit
    fun rememberBackupOrganizationProjection(state: SyncState, includeSeasons: Boolean, titles: List<Long>?) = Unit
    fun historyOwnershipConflict(edition: Long?, item: Long?): Boolean
    fun clearHistory(edition: Long?, item: Long?, preservedItems: List<Long> = emptyList())
    fun contentMetadata(itemId: Long, metadata: LocalContentMetadata)
    fun history(item: Long, timestamp: Long)
    fun cachedFullState(): SyncState? = null
    fun rememberFullState(state: SyncState) = Unit
    fun materializedRemoteRevision(): String? = null
    fun rememberMaterializedRemoteRevision(token: String) = Unit
    fun captureIndexedDeliveryPreState(): Any? = null
    fun onIndexedDeliveryApplied(
        preState: Any?,
        materializationNeutral: Boolean,
        projections: Map<String, SyncState>,
        patchSummary: (StackConflictSummary) -> StackConflictSummary,
        patchState: ((SyncState) -> SyncState?)? = null,
    ) = Unit
}

internal interface BulkSyncStore : SyncStore {
    fun eventsByIds(ids: Collection<String>): Map<String, Event>
    fun bindings(kind: String, stableIds: Collection<String>): List<Binding>
    fun bindingsForLocal(kind: String, localId: Long): List<Binding>
    fun validEditionBindings(): List<ValidEditionBinding>
    fun validEditionBindingsByIds(stableIds: Collection<String>): List<ValidEditionBinding>
    fun validItemBindings(): List<ValidItemBinding>
    fun validItemBindingsByIds(stableIds: Collection<String>): List<ValidItemBinding>
    fun itemParentsByLocalIds(localIds: Collection<Long>): Map<Long, Long>
    fun unsuppressedOutboxIds(): Set<String>
    fun holdBatch(ids: Collection<String>)
    fun clearHistoryBatch(itemIds: Collection<Long>)
    fun historyCandidateItems(editionId: Long?, itemId: Long?): List<Long>
    fun boundEditionTitles(stableIds: Collection<String>): List<BoundEditionTitle>
    fun bindBatch(bindings: List<Binding>) = bindings.forEach(::bind)
    fun redactWithStatus(stored: StoredOperation, status: String) = redact(stored)
}

internal class DurableSyncEngine(
    private val scope: SyncScope,
    private val stack: Stack,
    private val failpoint: (PersistencePoint) -> Unit,
    private val controlAccountId: String? = null,
    receiptVerifier: PrivacyReceiptVerifier = PrivacyReceiptVerifier.Reject,
) {
    private val controls = SyncControlProcessor(
        scope = scope,
        stack = stack,
        failpoint = failpoint,
        controlAccountId = controlAccountId,
        receiptVerifier = receiptVerifier,
        reduce = ::reduce,
        rebuild = { store, events -> rebuild(store, events = events) },
    )

    private val materializer = LocalProjectionMaterializer(
        stack = stack,
        failpoint = failpoint,
        reduce = ::reduce,
        cancelledIds = { store -> controls.cancelledIds(store) },
        redact = { store, snapshot, events -> controls.redact(store, snapshot, events) },
    )

    private val batchReplay = CausalBatchReplay(
        scope = scope,
        stack = stack,
        failpoint = failpoint,
        operation = ::operation,
        reduce = ::reduce,
        cancelledIds = { store -> controls.cancelledIds(store) },
        recordEditionBinding = ::recordEditionBinding,
        recordItemBinding = ::recordItemBinding,
        rebuild = { store, snapshot, events, reviewedBindings, indexedProjection ->
            rebuild(
                store = store,
                snapshot = snapshot,
                events = events,
                reviewedBindings = reviewedBindings,
                indexedProjection = indexedProjection,
            )
        },
        redact = { store, snapshot, events -> controls.redact(store, snapshot, events) },
        patchConflictSummary = { store, previous, updatedEditions ->
            materializer.patchConflictSummary(store, previous, updatedEditions)
        },
    )

    fun seasonDestinations(
        store: SyncStore,
        editionIds: Set<String>,
        isCurrent: () -> Boolean,
    ): List<OrganizationEdition> {
        check(isCurrent()) { "Organization context expired" }
        require(stack == Stack.ANIME)
        val snapshot = state(store)
        val canonicalIds = editionIds.map { snapshot.editionAliases[it] ?: it }.toSet()
        val validEditions = if (store is BulkSyncStore) {
            store.validEditionBindings()
                .filter { it.binding.localId != null && fingerprint(it.localUrl) == it.binding.fingerprint }
                .map { it.binding }
        } else {
            store.bindings().filter { it.kind == "edition" && valid(store, it) }
        }
        val destinations = validEditions.filter {
            (snapshot.editionAliases[it.stableId] ?: it.stableId) in canonicalIds
        }.mapNotNull { binding ->
            val canonical = snapshot.editionAliases[binding.stableId] ?: binding.stableId
            if (canonical in snapshot.blockedEditions) return@mapNotNull null
            val key = snapshot.editions[canonical].orEmpty().map { it.value.key }.distinct()
                .singleOrNull { it.id == binding.stableId } ?: return@mapNotNull null
            if (key.sourceId == 0L) return@mapNotNull null
            OrganizationEdition(key, requireNotNull(binding.localId))
        }.distinct()
        val unambiguous = destinations.groupBy { snapshot.editionAliases[it.key.id] ?: it.key.id }
            .filterValues { group -> group.map { it.localId }.distinct().size == 1 }
            .values.flatten()
        check(isCurrent()) { "Organization context expired" }
        return unambiguous.sortedWith(compareBy({ it.key.id }, { it.localId }))
    }

    private fun validateSeasonProjections(
        store: SyncStore,
        snapshot: SyncState,
        editions: List<OrganizationEdition>,
        members: Set<String>,
    ) {
        val projections = store.seasonProjections()
        val validEditionIds by lazy {
            val validList = if (store is BulkSyncStore) {
                store.validEditionBindings()
                    .filter { it.binding.localId != null && fingerprint(it.localUrl) == it.binding.fingerprint }
                    .map { it.binding }
            } else {
                store.bindings().filter { it.kind == "edition" && valid(store, it) }
            }
            validList.mapTo(hashSetOf()) { snapshot.editionAliases[it.stableId] ?: it.stableId }
        }
        members.forEach { id ->
            val localIds = editions.filter { (snapshot.editionAliases[it.key.id] ?: it.key.id) == id }
                .map { it.localId }.distinct()
            require(localIds.size == 1) { "Season destination is ambiguous" }
            val row = requireNotNull(projections[id]) { "Season sidecar disappeared" }
            val register = requireNotNull(snapshot.organization.registers[FieldRef(Field.SEASON_PARENT, id)])
            val value = register.value as? Value.SeasonParentValue
            val status = when {
                value == null -> "conflict"
                snapshot.organization.seasonCycles.any { id in it } -> "cycle"
                value.parentId != null &&
                    (
                        value.parentId in snapshot.organization.pendingSeasonParents ||
                            value.parentId !in validEditionIds
                        ) -> "pending"
                else -> "applied"
            }
            require(
                row.localId == localIds.single() &&
                    row.parentId == value?.parentId &&
                    row.number == value?.number &&
                    row.status == status,
            ) { "Season sidecar changed" }
        }
    }

    fun previewSeasonCycle(
        store: SyncStore,
        childId: String,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ): SeasonCyclePreview {
        check(isCurrent()) { "Organization context expired" }
        require(stack == Stack.ANIME)
        val snapshot = state(store)
        val child = snapshot.editionAliases[childId] ?: childId
        val members = requireNotNull(snapshot.organization.seasonCycles.singleOrNull { child in it }) {
            "Season has no observed cycle"
        }
        validateSeasonDestinations(store, snapshot, editions)
        val available = editions.map { snapshot.editionAliases[it.key.id] ?: it.key.id }.toSet()
        require(available.containsAll(members)) { "Season cycle requires every observed destination" }
        validateSeasonProjections(store, snapshot, editions, members)
        val register = requireNotNull(snapshot.organization.registers[FieldRef(Field.SEASON_PARENT, child)])
        require(register.conflictId == null && register.provenance.isNotEmpty())
        val parent = register.value as? Value.SeasonParentValue ?: error("Season edge is not unique")
        require(parent.parentId in members)
        check(isCurrent()) { "Organization context expired" }
        return SeasonCyclePreview(
            scope,
            child,
            parent,
            members,
            register.provenance,
            editions,
            snapshot,
            store.checkpoints(),
        )
    }

    fun breakSeasonCycle(
        store: SyncStore,
        preview: SeasonCyclePreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): SeasonConflictResult {
        check(isCurrent()) { "Organization context expired" }
        require(stack == Stack.ANIME && preview.scope == scope)
        validateSeasonDestinations(store, preview.state, preview.editions)
        val context = store.checkpoints()
        require((context[scope.deviceId] ?: 0L) == (preview.context[scope.deviceId] ?: 0L)) {
            "Local organization changed since preview"
        }
        require(preview.context.all { (device, sequence) -> sequence <= (context[device] ?: 0L) })
        val observed = decisionState(store, preview.context, preview.state)
        require(observed == preview.state) { "Season cycle preview changed" }
        require(observed.organization.seasonCycles.any { it == preview.members && preview.childId in it })
        val field = FieldRef(Field.SEASON_PARENT, preview.childId)
        val register = requireNotNull(observed.organization.registers[field])
        require(
            register.conflictId == null &&
                register.value == preview.parent &&
                register.provenance == preview.basis &&
                preview.parent.parentId in preview.members,
        ) { "Season cycle edge changed" }
        val payload = command.payload as? SetSeasonParent ?: error("Expected an explicit cycle edge removal")
        require(
            payload.editionId == preview.childId &&
                payload.parentId == null &&
                payload.number == preview.parent.number &&
                command.basis == preview.basis,
        )
        val now = state(store)
        validateSeasonDestinations(store, now, preview.editions)
        require(preview.editions.all { now.editionAliases[it.key.id] == observed.editionAliases[it.key.id] }) {
            "Season identity changed"
        }
        validateSeasonProjections(store, now, preview.editions, preview.members)
        val stored = author(store, payload, command.basis, Origin.LOCAL_PUBLIC, command.operationId, preview.context)
        check(isCurrent()) { "Organization context expired" }
        return SeasonConflictResult(stored, state(store), store.seasonStatuses())
    }

    private fun validateSeasonDestinations(store: SyncStore, snapshot: SyncState, editions: List<OrganizationEdition>) {
        require(stack == Stack.ANIME && editions.isNotEmpty())
        require(editions.map { it.key.id }.distinct().size == editions.size)
        editions.forEach { destination ->
            val key = destination.key
            require(key.stack == stack && key.collectionId == scope.collectionId && key.sourceId != 0L)
            val canonical = snapshot.editionAliases[key.id] ?: key.id
            require(
                canonical !in snapshot.blockedEditions &&
                    snapshot.editions[canonical].orEmpty().any { it.value.key == key },
            ) {
                "Season requires complete incorporation"
            }
            val binding = store.binding("edition", key.id)
            require(
                binding != null &&
                    binding.localId == destination.localId &&
                    binding.sourceId == key.sourceId &&
                    binding.fingerprint == fingerprint(key.url) &&
                    valid(store, binding),
            ) { "Season binding changed" }
        }
    }

    fun previewSeasonConflict(
        store: SyncStore,
        field: FieldRef,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ): SeasonConflictPreview {
        check(isCurrent()) { "Organization context expired" }
        require(stack == Stack.ANIME && field.kind in setOf(Field.SEASON_PARENT, Field.SEASON_ORDER))
        require(field.editionId != null && field.itemId == null && field.categoryId == null && field.cycle == null)
        val snapshot = state(store)
        validateSeasonDestinations(store, snapshot, editions)
        val register = requireNotNull(snapshot.organization.registers[field])
        val conflict = requireNotNull(register.conflictId) { "Season has no conflict" }
        val ids = setOf(requireNotNull(field.editionId)) + register.candidates.flatMap { candidate ->
            when (val value = candidate.value) {
                is Value.SeasonParentValue -> listOfNotNull(value.parentId)
                is Value.IdsValue -> value.ids
                else -> error("Invalid season candidate")
            }
        }
        val available = editions.map { snapshot.editionAliases[it.key.id] ?: it.key.id }.toSet()
        require(available.containsAll(ids)) { "Season alternative requires an observed destination" }
        validateSeasonProjections(
            store,
            snapshot,
            editions,
            ids.filter { FieldRef(Field.SEASON_PARENT, it) in snapshot.organization.registers }.toSet(),
        )
        check(isCurrent()) { "Organization context expired" }
        return SeasonConflictPreview(
            scope,
            field,
            register.candidates.map { it.value },
            conflict,
            register.provenance,
            editions,
            snapshot,
            store.checkpoints(),
            operationOrigins(store, register.candidates.flatMap { it.provenance }),
        )
    }

    fun resolveSeasonConflict(
        store: SyncStore,
        preview: SeasonConflictPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): SeasonConflictResult {
        check(isCurrent()) { "Organization context expired" }
        require(preview.scope == scope && stack == Stack.ANIME)
        require(
            preview.field.kind in setOf(Field.SEASON_PARENT, Field.SEASON_ORDER) &&
                preview.field.editionId != null &&
                preview.field.itemId == null &&
                preview.field.categoryId == null &&
                preview.field.cycle == null,
        )
        validateSeasonDestinations(store, preview.state, preview.editions)
        val context = store.checkpoints()
        require(context[scope.deviceId] == preview.context[scope.deviceId]) { "Local context changed" }
        require(preview.context.all { (device, sequence) -> sequence <= (context[device] ?: 0L) })
        val observed = decisionState(store, preview.context, preview.state)
        require(observed == preview.state) { "Season preview changed" }
        val now = state(store)
        validateSeasonDestinations(store, now, preview.editions)
        require(preview.editions.all { now.editionAliases[it.key.id] == observed.editionAliases[it.key.id] }) {
            "Season identity changed"
        }
        val register = requireNotNull(observed.organization.registers[preview.field])
        val payload = command.payload as? ResolveConflict ?: error("Expected explicit conflict resolution")
        require(
            payload.field == preview.field &&
                payload.conflictId == preview.conflictId &&
                register.conflictId == preview.conflictId &&
                register.provenance == preview.basis &&
                command.basis == preview.basis &&
                register.candidates.any { it.value == payload.choice } &&
                preview.candidates == register.candidates.map { it.value },
        )
        val referenced = setOf(requireNotNull(preview.field.editionId)) + preview.candidates.flatMap { value ->
            when (value) {
                is Value.SeasonParentValue -> listOfNotNull(value.parentId)
                is Value.IdsValue -> value.ids
                else -> error("Invalid season candidate")
            }
        }
        val available = preview.editions.map { observed.editionAliases[it.key.id] ?: it.key.id }.toSet()
        require(available.containsAll(referenced)) { "Season alternative requires an observed destination" }
        validateSeasonProjections(
            store,
            now,
            preview.editions,
            referenced.filter { FieldRef(Field.SEASON_PARENT, it) in now.organization.registers }.toSet(),
        )
        val stored = author(store, payload, command.basis, Origin.LOCAL_PUBLIC, command.operationId, preview.context)
        val statuses = store.seasonStatuses()
        check(isCurrent()) { "Organization context expired" }
        return SeasonConflictResult(stored, state(store), statuses)
    }

    fun previewOrganizationConflict(
        store: SyncStore,
        field: FieldRef,
        isCurrent: () -> Boolean,
    ): OrganizationConflictPreview {
        check(isCurrent()) { "Organization context expired" }
        require(field.kind in CATEGORY_CONFLICT_FIELDS)
        require(field.itemId == null && field.cycle == null)
        require((field.kind == Field.CATEGORY_ORDER) == (field.categoryId == null))
        require((field.kind == Field.MEMBERSHIP) == (field.editionId != null))
        val snapshot = state(store)
        val org = snapshot.organization
        val register = requireNotNull(org.registers[field])
        val conflictId = requireNotNull(register.conflictId) { "Field has no conflict" }
        val bindings = store.categoryBindings()
        val ids = setOfNotNull(field.categoryId) + register.candidates.flatMap { candidate ->
            (candidate.value as? Value.IdsValue)?.ids.orEmpty()
        }
        require(ids.isNotEmpty())
        ids.forEach { id ->
            val canonical = org.aliases[id] ?: id
            require(canonical !in org.pendingCategoryIds && bindings[canonical] != null) {
                "Category requires complete incorporation"
            }
            require(org.registers[FieldRef(Field.CATEGORY_NAME, categoryId = canonical)] != null)
            require(org.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = canonical)] != null)
            requireNotNull(store.associationCategory(requireNotNull(bindings[canonical])))
        }
        val membershipEdition = field.editionId?.let { snapshot.editionAliases[it] ?: it }
        val resolvedTitle = membershipEdition?.let {
            materializer.resolveConflictedEditionTitles(store, snapshot, setOf(it))[it]
        }
        val membershipTitle = membershipEdition?.let { canonical ->
            resolvedTitle?.second
                ?: snapshot.editions[canonical]?.firstOrNull()?.value?.name
                ?: canonical
        }
        val previewCategoryIds = previewCategoryLocalIds(field, org, ids, bindings)
        val conflictProvenanceIds = org.registers.asSequence()
            .filter { (candidateField, candidateRegister) ->
                candidateField.kind in CATEGORY_CONFLICT_FIELDS && candidateRegister.conflictId != null
            }
            .flatMap { (_, candidateRegister) ->
                candidateRegister.candidates.asSequence().flatMap { it.provenance.asSequence() }
            }
            .toSet()
        check(isCurrent()) { "Organization context expired" }
        return OrganizationConflictPreview(
            scope,
            field,
            register.candidates.map { it.value },
            conflictId,
            register.provenance,
            bindings,
            snapshot,
            store.checkpoints(),
            previewCategoryIds.map { requireNotNull(store.associationCategory(it)) },
            membershipTitle,
            resolvedTitle?.first,
            operationOrigins(store, conflictProvenanceIds),
        )
    }

    fun resolveOrganizationConflict(
        store: SyncStore,
        preview: OrganizationConflictPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): StoredOperation {
        check(isCurrent()) { "Organization context expired" }
        require(preview.scope == scope) { "Wrong category conflict scope" }
        val requested = command.payload as? ResolveConflict ?: error("Expected explicit conflict resolution")
        require(
            requested.field == preview.field &&
                requested.conflictId == preview.conflictId &&
                requested.choice in preview.candidates &&
                command.basis == preview.basis,
        )
        store.eventById(command.operationId)?.operation?.let { existing ->
            require(
                existing.operation.payload == command.payload &&
                    existing.operation.basis == command.basis &&
                    existing.operation.deviceId == scope.deviceId &&
                    existing.operation.origin == Origin.LOCAL_PUBLIC,
            ) { "Category receipt does not match this decision" }
            check(isCurrent()) { "Organization context expired" }
            return existing
        }
        require(preview.scope == scope && store.categoryBindings() == preview.bindings) { "Category binding changed" }
        val currentContext = store.checkpoints()
        require(currentContext[scope.deviceId] == preview.context[scope.deviceId]) { "Local context changed" }
        require(preview.context.all { (device, sequence) -> sequence <= (currentContext[device] ?: 0L) })
        val observed = decisionState(store, preview.context, preview.state)
        require(observed == preview.state) { "Conflict preview changed" }
        val currentState = state(store)
        require(currentState.organization.aliases == observed.organization.aliases) { "Category identity changed" }
        if (preview.field.kind == Field.MEMBERSHIP) {
            val editionId = requireNotNull(preview.field.editionId)
            require(currentState.editionAliases[editionId] == observed.editionAliases[editionId]) {
                "Content identity changed"
            }
        }
        val register = requireNotNull(observed.organization.registers[preview.field])
        val payload = command.payload as? ResolveConflict ?: error("Expected explicit conflict resolution")
        require(
            payload.field == preview.field &&
                payload.conflictId == preview.conflictId &&
                register.conflictId == preview.conflictId &&
                register.provenance == preview.basis &&
                command.basis == preview.basis &&
                register.candidates.any { it.value == payload.choice } &&
                preview.candidates == register.candidates.map { it.value },
        )
        val expectedIds = setOfNotNull(preview.field.categoryId) + register.candidates.flatMap { candidate ->
            (candidate.value as? Value.IdsValue)?.ids.orEmpty()
        }
        val expectedCategoryIds = previewCategoryLocalIds(
            preview.field,
            observed.organization,
            expectedIds,
            preview.bindings,
        )
        require(
            preview.categories == expectedCategoryIds.map { requireNotNull(store.associationCategory(it)) },
        ) { "Category rows or memberships changed" }
        val stored = if (preview.field.kind == Field.MEMBERSHIP) {
            tryAuthorContentBatch(store, listOf(command), preview.context)?.single()
        } else {
            null
        } ?: author(store, payload, command.basis, Origin.LOCAL_PUBLIC, command.operationId, preview.context)
        check(isCurrent()) { "Organization context expired" }
        return stored
    }

    fun resolveOrganizationConflictBatch(
        store: SyncStore,
        preview: OrganizationConflictPreview,
        commands: List<SyncCommand>,
        isCurrent: () -> Boolean,
    ): List<StoredOperation> {
        check(isCurrent()) { "Organization context expired" }
        require(preview.scope == scope) { "Wrong category conflict scope" }
        require(commands.isNotEmpty() && commands.map { it.operationId }.distinct().size == commands.size) {
            "Invalid category conflict batch"
        }
        val retries = commands.mapNotNull { store.eventById(it.operationId)?.operation }
        if (retries.isNotEmpty()) {
            require(retries.size == commands.size) { "Partial category conflict batch" }
            retries.zip(commands).forEach { (existing, command) ->
                require(
                    existing.operation.payload == command.payload &&
                        existing.operation.basis == command.basis &&
                        existing.operation.deviceId == scope.deviceId &&
                        existing.operation.origin == Origin.LOCAL_PUBLIC,
                ) { "Category receipt does not match this decision" }
            }
            check(isCurrent()) { "Organization context expired" }
            return retries
        }
        require(store.categoryBindings() == preview.bindings) { "Category binding changed" }
        val currentContext = store.checkpoints()
        require(currentContext[scope.deviceId] == preview.context[scope.deviceId]) { "Local context changed" }
        require(preview.context.all { (device, sequence) -> sequence <= (currentContext[device] ?: 0L) })
        val observed = decisionState(store, preview.context, preview.state)
        require(observed == preview.state) { "Conflict preview changed" }
        val currentState = state(store)
        require(currentState.organization.aliases == observed.organization.aliases) { "Category identity changed" }
        val seenFields = HashSet<FieldRef>(commands.size * 2)
        val checkedCategories = HashSet<String>()
        val org = observed.organization
        commands.forEach { command ->
            val payload = command.payload as? ResolveConflict ?: error("Expected explicit conflict resolution")
            val field = payload.field
            require(seenFields.add(field)) { "Duplicate field in category conflict batch" }
            require(field.kind in CATEGORY_CONFLICT_FIELDS)
            require(field.itemId == null && field.cycle == null)
            require((field.kind == Field.CATEGORY_ORDER) == (field.categoryId == null))
            require((field.kind == Field.MEMBERSHIP) == (field.editionId != null))
            require(
                !(field.kind == Field.CATEGORY_DELETED && payload.choice == Value.BooleanValue(true)),
            ) { "Category deletions must be resolved individually" }
            if (field.kind == Field.MEMBERSHIP) {
                val editionId = requireNotNull(field.editionId)
                require(currentState.editionAliases[editionId] == observed.editionAliases[editionId]) {
                    "Content identity changed"
                }
            }
            val register = requireNotNull(org.registers[field])
            require(
                register.conflictId == payload.conflictId &&
                    register.conflictId != null &&
                    command.basis == register.provenance &&
                    register.candidates.any { it.value == payload.choice },
            )
            val expectedIds = setOfNotNull(field.categoryId) + register.candidates.flatMap { candidate ->
                (candidate.value as? Value.IdsValue)?.ids.orEmpty()
            }
            require(expectedIds.isNotEmpty())
            expectedIds.forEach { id ->
                val canonical = org.aliases[id] ?: id
                if (checkedCategories.add(canonical)) {
                    require(canonical !in org.pendingCategoryIds && preview.bindings[canonical] != null) {
                        "Category requires complete incorporation"
                    }
                    require(org.registers[FieldRef(Field.CATEGORY_NAME, categoryId = canonical)] != null)
                    require(org.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = canonical)] != null)
                    requireNotNull(store.associationCategory(requireNotNull(preview.bindings[canonical])))
                }
            }
            if (field == preview.field) {
                val expectedCategoryIds = previewCategoryLocalIds(field, org, expectedIds, preview.bindings)
                require(
                    preview.categories == expectedCategoryIds.map { requireNotNull(store.associationCategory(it)) },
                ) { "Category rows or memberships changed" }
            }
        }
        val membershipOnly = commands.all { (it.payload as ResolveConflict).field.kind == Field.MEMBERSHIP }
        if (membershipOnly) {
            tryAuthorContentBatch(store, commands, preview.context)?.let { authored ->
                check(isCurrent()) { "Organization context expired" }
                return authored
            }
        }
        if (commands.size == 1) {
            val command = commands.single()
            return listOf(
                author(
                    store,
                    command.payload,
                    command.basis,
                    Origin.LOCAL_PUBLIC,
                    command.operationId,
                    preview.context,
                ),
            ).also { check(isCurrent()) { "Organization context expired" } }
        }
        val authorSession = DeferredAuthorSession(store)
        val evolvingContext = preview.context.toMutableMap()
        val authored = commands.map { command ->
            check(isCurrent()) { "Organization context expired" }
            authorSession.author(
                command.payload,
                command.basis,
                Origin.LOCAL_PUBLIC,
                command.operationId,
                evolvingContext.toMap(),
            ).also { evolvingContext[scope.deviceId] = it.operation.sequence }
        }
        val finished = authorSession.finish()
        if (finished != null) {
            refresh(store, snapshot = finished.first, events = finished.second)
        } else {
            refresh(store)
        }
        return authored.also { check(isCurrent()) { "Organization context expired" } }
    }

    private fun previewCategoryLocalIds(
        field: FieldRef,
        organization: OrganizationState,
        ids: Set<String>,
        bindings: Map<String, Long?>,
    ): List<Long> = when (field.kind) {
        Field.CATEGORY_DELETED, Field.CATEGORY_NAME, Field.MEMBERSHIP ->
            ids.mapNotNull { bindings[organization.aliases[it] ?: it] }.distinct().sorted()
        else ->
            (bindings.values.filterNotNull() + ids.mapNotNull { bindings[organization.aliases[it] ?: it] })
                .distinct()
                .sorted()
    }

    fun previewCategoryDeletion(
        store: SyncStore,
        localId: Long,
        isCurrent: () -> Boolean,
    ): CategoryDeletionPreview {
        check(isCurrent()) { "Organization context expired" }
        require(localId > 0) { "System category is not editable" }
        val bindings = store.categoryBindings()
        val organization = state(store).organization
        val ids = bindings.filterValues { it == localId }.keys
        require(ids.isNotEmpty()) { "Category requires explicit incorporation" }
        val categoryId = ids.map { organization.aliases[it] ?: it }.distinct().single()
        require(categoryId !in organization.pendingCategoryIds)
        require(organization.categoryConflicts[categoryId].isNullOrEmpty())
        require(organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = categoryId)] != null)
        require(organization.categoryDeleted(categoryId) == false)
        val row = requireNotNull(store.associationCategory(localId))
        val basis = organization.registers.filterKeys { it.categoryId == categoryId }
            .values.flatMap { it.provenance }.toSet()
        check(isCurrent()) { "Organization context expired" }
        return CategoryDeletionPreview(scope, categoryId, bindings, organization, row, basis)
    }

    fun deleteCategoryPreview(
        store: SyncStore,
        preview: CategoryDeletionPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): StoredOperation {
        require(preview.scope == scope)
        require(command.payload == DeleteCategory(preview.categoryId) && command.basis == preview.basis)
        store.eventById(command.operationId)?.operation?.let { existing ->
            require(
                existing.operation.payload == command.payload &&
                    existing.operation.basis == command.basis &&
                    existing.operation.deviceId == scope.deviceId &&
                    existing.operation.origin == Origin.LOCAL_PUBLIC,
            ) { "Category receipt does not match this decision" }
            check(isCurrent()) { "Organization context expired" }
            return existing
        }
        require(previewCategoryDeletion(store, preview.category.localId, isCurrent) == preview) {
            "Category deletion preview changed"
        }
        val result = author(store, command.payload, command.basis, Origin.LOCAL_PUBLIC, command.operationId)
        check(isCurrent()) { "Organization context expired" }
        return result
    }

    fun previewCategoryAssociation(
        store: SyncStore,
        localIds: Set<Long>,
        isCurrent: () -> Boolean,
    ): CategoryAssociationPreview {
        check(isCurrent()) { "Organization context expired" }
        require(localIds.size >= 2 && localIds.all { it > 0 }) { "Select personal categories" }
        val bindings = store.categoryBindings()
        val organization = state(store).organization
        val categories = localIds.map { local ->
            val ids = bindings.filterValues { it == local }.keys
            require(ids.isNotEmpty()) { "Category requires explicit incorporation" }
            ids.map { organization.aliases[it] ?: it }.distinct().single()
        }.toSet()
        require(categories.size == localIds.size) { "Categories already associated" }
        val fields = categories.flatMap { id ->
            listOf(FieldRef(Field.CATEGORY_NAME, categoryId = id), FieldRef(Field.CATEGORY_DELETED, categoryId = id))
        }
        categories.forEach { id ->
            require(id !in organization.pendingCategoryIds && organization.categoryConflicts[id].isNullOrEmpty())
            require(organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = id)]?.value is Value.TextValue)
            require(
                organization.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = id)]?.value ==
                    Value.BooleanValue(false),
            )
        }
        val basis = fields.flatMap { organization.registers[it]?.provenance.orEmpty() }.toSet()
        require(basis.isNotEmpty()) { "Association requires a complete preview" }
        val rows = localIds.sorted().map { requireNotNull(store.associationCategory(it)) }
        val canonical = categories.min()
        val retained = requireNotNull(bindings[canonical])
        check(isCurrent()) { "Organization context expired" }
        return CategoryAssociationPreview(scope, categories, bindings, organization, rows, retained, basis)
    }

    fun associateCategoryPreview(
        store: SyncStore,
        preview: CategoryAssociationPreview,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): StoredOperation {
        check(isCurrent()) { "Organization context expired" }
        require(preview.scope == scope)
        val expectedAssociation = AssociateCategories(preview.categoryIds, preview.basis)
        require(command.payload == expectedAssociation && command.basis == preview.basis)
        store.eventById(command.operationId)?.operation?.let { existing ->
            require(
                existing.operation.payload == command.payload &&
                    existing.operation.basis == command.basis &&
                    existing.operation.deviceId == scope.deviceId &&
                    existing.operation.origin == Origin.LOCAL_PUBLIC,
            ) { "Category receipt does not match this decision" }
            check(isCurrent()) { "Organization context expired" }
            return existing
        }
        val current = previewCategoryAssociation(store, preview.categories.map { it.localId }.toSet(), isCurrent)
        require(current == preview) { "Association preview changed" }
        check(isCurrent()) { "Organization context expired" }
        return author(store, command.payload, command.basis, Origin.LOCAL_PUBLIC, command.operationId).also {
            check(isCurrent()) { "Organization context expired" }
        }
    }

    fun validateContentCommand(
        store: SyncStore,
        payload: Payload,
        categoryBindings: Map<String, Long?>? = null,
    ) {
        val target = when (payload) {
            is SetFavorite -> "edition" to payload.editionId
            is SetMemberships -> "edition" to payload.editionId
            is Advance -> "item" to payload.itemId
            is Reposition -> "item" to payload.itemId
            is SetCompletion -> "item" to payload.itemId
            is SetBookmark -> "item" to payload.itemId
            is SetFiller -> "item" to payload.itemId
            is aniyomi.domain.sync.causal.RecordActivity -> "item" to payload.item.id
            else -> throw IllegalArgumentException("Unsupported content command")
        }
        require(store.binding(target.first, target.second)?.let { valid(store, it) } == true) {
            "Missing or stale content destination"
        }
        if (payload is SetMemberships && payload.categoryIds.isNotEmpty()) {
            val bindings = categoryBindings ?: store.categoryBindings()
            require(payload.categoryIds.all { bindings[it] != null }) { "Missing category destination" }
        }
    }

    fun validateSecondaryMemberships(
        store: SyncStore,
        expectedCategories: Map<String, Long?>,
        localIds: Set<Long>,
    ) {
        if (localIds.isEmpty()) return
        val bindings = store.categoryBindings()
        val organization = state(store).organization
        localIds.filter { it != 0L }.forEach { local ->
            val observed = expectedCategories.filterValues { it == local }
            require(observed.isNotEmpty() && bindings.filterValues { it == local } == observed) {
                "Local memberships require complete incorporation before a shared choice"
            }
            val canonical = observed.keys.map { organization.aliases[it] ?: it }.distinct().single()
            require(
                organization.categoryConflicts[canonical].isNullOrEmpty() &&
                    canonical !in organization.pendingCategoryIds &&
                    organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = canonical)]?.value
                        is Value.TextValue &&
                    organization.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = canonical)]?.value ==
                    Value.BooleanValue(false),
            ) { "A current membership requires category review before a shared choice" }
        }
    }

    fun authorOrganizationBatch(
        store: SyncStore,
        commands: List<SyncCommand>,
        expectedCategories: Map<String, Long?>,
        editions: List<OrganizationEdition>,
        isCurrent: () -> Boolean,
    ): List<StoredOperation> {
        check(isCurrent()) { "Organization context expired" }
        require(commands.isNotEmpty() && commands.map { it.operationId }.distinct().size == commands.size)
        val retries = commands.mapNotNull { store.eventById(it.operationId)?.operation }
        if (retries.isNotEmpty()) {
            require(retries.size == commands.size) { "Partial organization batch" }
            retries.zip(commands).forEach { (stored, command) ->
                require(
                    stored.operation.payload == command.payload &&
                        stored.operation.basis == command.basis &&
                        stored.operation.deviceId == scope.deviceId &&
                        stored.operation.origin == Origin.LOCAL_PUBLIC,
                )
            }
            return retries
        }
        val categoryBindings = store.categoryBindings()
        val actualByLocal = HashMap<Long, MutableSet<String>>()
        for ((id, local) in categoryBindings) {
            if (local != null) actualByLocal.getOrPut(local) { HashSet() }.add(id)
        }
        val expectedByLocal = HashMap<Long, MutableSet<String>>()
        for ((id, local) in expectedCategories) {
            if (local != null) expectedByLocal.getOrPut(local) { HashSet() }.add(id)
        }
        require(
            expectedCategories.all { (id, local) -> categoryBindings[id] == local } &&
                expectedByLocal.all { (local, expectedIds) -> actualByLocal[local] == expectedIds },
        ) {
            "Category binding changed"
        }
        val editionIds = HashSet<String>(editions.size * 2)
        editions.forEach { destination ->
            val key = destination.key
            require(key.collectionId == scope.collectionId && key.stack == stack)
            val binding = store.binding("edition", key.id)
            require(
                binding != null &&
                    binding.localId == destination.localId &&
                    binding.sourceId == key.sourceId &&
                    binding.fingerprint == fingerprint(key.url) &&
                    valid(store, binding),
            ) { "Season binding changed" }
            editionIds.add(key.id)
        }
        commands.forEach { command ->
            fun category(id: String) = require(expectedCategories[id] != null) { "Unobserved category" }
            fun edition(id: String) = require(id in editionIds) { "Unobserved season" }
            when (val payload = command.payload) {
                is CreateCategory -> Unit
                is EditCategory -> category(payload.categoryId)
                is DeleteCategory -> category(payload.categoryId)
                is SetCategoryOrder -> payload.categoryIds.forEach(::category)
                is SetMemberships -> {
                    edition(payload.editionId)
                    payload.categoryIds.forEach(::category)
                    validateContentCommand(store, payload, categoryBindings)
                }
                is SetFavorite -> {
                    edition(payload.editionId)
                    validateContentCommand(store, payload, categoryBindings)
                }
                is SetSeasonParent -> {
                    require(stack == Stack.ANIME)
                    edition(payload.editionId)
                    payload.parentId?.let(::edition)
                }
                is SetSeasonOrder -> {
                    require(stack == Stack.ANIME)
                    edition(payload.parentId)
                    payload.editionIds.forEach(::edition)
                }
                else -> error("Unsupported organization command")
            }
        }
        if (commands.all {
                it.payload is SetFavorite || it.payload is SetMemberships || it.payload is SetMembership
            }
        ) {
            check(isCurrent()) { "Organization context expired" }
            tryAuthorContentBatch(store, commands)?.let { authored ->
                check(isCurrent()) { "Organization context expired" }
                return authored
            }
        }
        if (commands.size == 1) {
            val command = commands.single()
            check(isCurrent()) { "Organization context expired" }
            return listOf(author(store, command.payload, command.basis, Origin.LOCAL_PUBLIC, command.operationId))
                .also { check(isCurrent()) { "Organization context expired" } }
        }
        val authorSession = DeferredAuthorSession(store)
        val authored = commands.map { command ->
            check(isCurrent()) { "Organization context expired" }
            authorSession.author(command.payload, command.basis, Origin.LOCAL_PUBLIC, command.operationId)
        }
        val finished = authorSession.finish()
        if (finished != null) {
            refresh(store, snapshot = finished.first, events = finished.second)
        } else {
            refresh(store)
        }
        return authored.also { check(isCurrent()) { "Organization context expired" } }
    }

    private fun operationOrigins(
        store: SyncStore,
        operationIds: Collection<String>,
    ): Map<String, ConflictOperationOrigin> {
        if (operationIds.isEmpty()) return emptyMap()
        val unique = operationIds.toSet()
        val events = if (store is BulkSyncStore) {
            store.eventsByIds(unique)
        } else {
            unique.mapNotNull { id -> store.eventById(id)?.let { id to it } }.toMap()
        }
        return events.mapValues { (_, event) ->
            ConflictOperationOrigin(event.decoded.deviceId, event.decoded.origin)
        }
    }

    private fun continuationItems(
        store: SyncStore,
        state: SyncState,
        editionId: String,
        candidateIds: Set<String>,
    ): Map<String, List<ContentDecisionItem>> {
        if (candidateIds.isEmpty()) return emptyMap()
        val rawItemIds = LinkedHashSet<String>(candidateIds.size * 2)
        rawItemIds.addAll(candidateIds)
        for (candidate in candidateIds) {
            state.items[candidate].orEmpty().forEach { rawItemIds.add(it.value.key.id) }
        }
        if (state.itemAliases.isNotEmpty()) {
            for ((alias, root) in state.itemAliases) {
                if (root in candidateIds) rawItemIds.add(alias)
            }
        }
        val validItemBindings = materializer.validItemBindingsByIds(store, rawItemIds).filter { binding ->
            binding.parentId?.let { state.editionAliases[it] ?: it } == editionId
        }.groupBy { state.itemAliases[it.stableId] ?: it.stableId }
        return candidateIds.associateWith { candidate ->
            val declarations = state.items[candidate].orEmpty().map { it.value }
            validItemBindings[candidate].orEmpty().mapNotNull { binding ->
                val declaration = declarations.filter { it.key.id == binding.stableId }
                    .minByOrNull { it.name } ?: return@mapNotNull null
                ContentDecisionItem(declaration.key, requireNotNull(binding.localId), declaration.name)
            }.distinct().sortedWith(compareBy({ it.key.id }, { it.localId }, { it.name }))
        }
    }

    private fun validateDecisionTarget(store: SyncStore, snapshot: ContentDecisionSnapshot) {
        require(
            snapshot.scope == scope &&
                snapshot.edition.stack == stack &&
                snapshot.edition.collectionId == scope.collectionId &&
                snapshot.editionLocalId > 0,
        )
        val edition = snapshot.edition
        val binding = store.binding("edition", edition.id)
        require(
            binding != null &&
                binding.localId == snapshot.editionLocalId &&
                binding.sourceId == edition.sourceId &&
                binding.fingerprint == fingerprint(edition.url) &&
                valid(store, binding),
        ) { "Edition binding changed" }
        require((snapshot.item == null) == (snapshot.itemLocalId == null))
        snapshot.item?.let { item ->
            require(item.editionId == edition.id && localItem(store, item) == snapshot.itemLocalId)
        }
    }

    fun captureContinuation(
        store: SyncStore,
        edition: EditionKey,
        editionLocalId: Long,
        editionGeneration: Long,
        physicalItems: List<ContentContinuationItem>,
        isCurrent: () -> Boolean,
    ): ContentContinuationSnapshot? {
        check(isCurrent()) { "Continuation observation expired" }
        require(edition.collectionId == scope.collectionId && edition.stack == stack)
        require(store.edition(editionLocalId) == LocalEdition(edition.sourceId, edition.url))
        if (edition.sourceId == 0L) return null
        val index = store.reviewedProjection
        if (!index.continuationCapturePrepared()) return null
        val context = store.checkpoints()
        val indexed = if (index.ready(edition.id)) {
            index.projection(edition.id) ?: SyncReducer.projectReviewedEdition(
                edition.id,
                index.events(edition.id),
                emptyList(),
                context,
                controls.cancelledIds(store),
            )?.also { index.saveProjection(edition.id, it) }
        } else {
            null
        }
        val state = indexed ?: store.cachedFullState() ?: state(store).also(store::rememberFullState)
        if (state.pendingOperationIds.isNotEmpty()) return null
        val canonical = state.editionAliases[edition.id] ?: edition.id
        val candidates = state.registers.filterKeys {
            it.kind == Field.CONTINUE && it.editionId == canonical
        }.values.flatMap { it.candidates }.mapNotNull { (it.value as? Value.NullableIdValue)?.id }.toSet()
        val items = candidates.associateWith { candidate ->
            physicalItems.filter { item ->
                val itemEdition = state.editionAliases[item.key.editionId] ?: item.key.editionId
                val itemId = state.itemAliases[item.key.id] ?: item.key.id
                itemEdition == canonical && itemId == candidate
            }.distinct()
        }
        val known = canonical in state.blockedEditions ||
            canonical in state.editionCycles ||
            state.editions.keys.any {
                (state.editionAliases[it] ?: it) == canonical
            } ||
            state.registers.keys.any { it.editionId == canonical }
        check(isCurrent()) { "Continuation observation expired" }
        return ContentContinuationSnapshot(
            scope, edition, editionLocalId, editionGeneration, state, context, items, !known,
            fullCollection = indexed == null,
        )
    }

    fun captureContentDecision(
        store: SyncStore,
        edition: EditionKey,
        editionLocalId: Long,
        item: ItemKey?,
        itemLocalId: Long?,
        isCurrent: () -> Boolean,
    ): ContentDecisionSnapshot {
        check(isCurrent()) { "Content decision context expired" }
        val state = state(store)
        val canonicalEdition = state.editionAliases[edition.id] ?: edition.id
        val continuationIds = state.registers.filterKeys {
            it.kind == Field.CONTINUE && it.editionId == canonicalEdition
        }.values.flatMap { it.candidates }.mapNotNull { (it.value as? Value.NullableIdValue)?.id }.toSet()
        val conflictProvenanceIds = state.registers.asSequence()
            .filter { (field, register) -> register.conflictId != null && field.editionId == canonicalEdition }
            .flatMap { (_, register) -> register.candidates.asSequence().flatMap { it.provenance.asSequence() } }
            .toSet()
        val snapshot = ContentDecisionSnapshot(
            scope,
            edition,
            editionLocalId,
            item,
            itemLocalId,
            state,
            store.checkpoints(),
            continuationItems(store, state, canonicalEdition, continuationIds),
            operationOrigins(store, conflictProvenanceIds),
        )
        validateDecisionTarget(store, snapshot)
        require(snapshot.state.editions[edition.id]?.any { it.value.key == edition } == true) { "Edition not declared" }
        if (item != null) {
            require(snapshot.state.items[item.id]?.any { it.value.key == item } == true) { "Item not declared" }
        }
        check(isCurrent()) { "Content decision context expired" }
        return snapshot
    }

    fun authorContentDecision(
        store: SyncStore,
        snapshot: ContentDecisionSnapshot,
        command: SyncCommand,
        isCurrent: () -> Boolean,
    ): StoredOperation {
        check(isCurrent()) { "Content decision context expired" }
        validateDecisionTarget(store, snapshot)
        val currentContext = store.checkpoints()
        require((currentContext[scope.deviceId] ?: 0L) == (snapshot.context[scope.deviceId] ?: 0L)) {
            "Local content changed since preview"
        }
        require(snapshot.context.all { (device, sequence) -> sequence <= (currentContext[device] ?: 0L) })
        val observed = decisionState(store, snapshot.context, snapshot.state)
        require(observed == snapshot.state) { "Preview changed" }
        val current = state(store)
        val snapshotItemId = snapshot.item?.id
        require(
            current.editionAliases[snapshot.edition.id] == observed.editionAliases[snapshot.edition.id] &&
                (snapshotItemId == null || current.itemAliases[snapshotItemId] == observed.itemAliases[snapshotItemId]),
        ) {
            "Content identity changed"
        }
        val editionId = observed.editionAliases[snapshot.edition.id] ?: snapshot.edition.id
        val itemId = snapshot.item?.id?.let { observed.itemAliases[it] ?: it }
        when (val payload = command.payload) {
            is ResolveConflict -> {
                require(
                    payload.field.editionId == editionId &&
                        payload.field.kind in setOf(
                            Field.FAVORITE,
                            Field.COMPLETION,
                            Field.BOOKMARK,
                            Field.FILLER,
                            Field.POSITION,
                            Field.CONTINUE,
                            Field.MEMBERSHIP,
                        ),
                )
                if (payload.field.kind == Field.MEMBERSHIP) {
                    require(
                        payload.field.itemId == null &&
                            payload.field.categoryId != null &&
                            payload.field.cycle == null,
                    )
                    require(current.organization.aliases == observed.organization.aliases) {
                        "Category identity changed"
                    }
                } else {
                    require(payload.field.itemId == null || payload.field.itemId == itemId)
                }
                val register = requireNotNull(observed.registers[payload.field])
                require(
                    register.conflictId == payload.conflictId &&
                        register.conflictId != null &&
                        command.basis == register.provenance &&
                        register.candidates.any { it.value == payload.choice },
                )
                if (payload.field.kind == Field.CONTINUE) {
                    val ids = register.candidates.mapNotNull { (it.value as? Value.NullableIdValue)?.id }.toSet()
                    val chosenId = (payload.choice as? Value.NullableIdValue)?.id
                    val captured = snapshot.continuationItems.filterKeys { it in ids }
                    require(captured.keys == ids) { "Continuation child is not incorporated" }
                    if (chosenId != null) {
                        require(!captured[chosenId].isNullOrEmpty()) {
                            "Continuation child is not incorporated"
                        }
                    }
                    require(continuationItems(store, current, editionId, ids) == captured) {
                        "Continuation child binding changed"
                    }
                }
            }
            is ResetProgress -> {
                require(payload.editionId == editionId && payload.itemId == itemId)
                val title = requireNotNull(observed.editionCycles[editionId])
                val expected = if (itemId == null) {
                    CycleRef(title, "title")
                } else {
                    requireNotNull(observed.itemCycles[itemId])
                }
                require(payload.base == expected && command.basis.isEmpty())
            }
            else -> error("Unsupported content decision")
        }
        val result = tryAuthorContentBatch(store, listOf(command), snapshot.context)?.single()
            ?: author(store, command.payload, command.basis, Origin.LOCAL_PUBLIC, command.operationId, snapshot.context)
        check(isCurrent()) { "Content decision context expired" }
        return result
    }

    fun authorContentDecisionBatch(
        store: SyncStore,
        snapshot: ContentDecisionSnapshot,
        commands: List<SyncCommand>,
        isCurrent: () -> Boolean,
    ): List<StoredOperation> {
        check(isCurrent()) { "Content decision context expired" }
        require(commands.isNotEmpty() && commands.map { it.operationId }.distinct().size == commands.size) {
            "Invalid content decision batch"
        }
        validateDecisionTarget(store, snapshot)
        val currentContext = store.checkpoints()
        require((currentContext[scope.deviceId] ?: 0L) == (snapshot.context[scope.deviceId] ?: 0L)) {
            "Local content changed since preview"
        }
        require(snapshot.context.all { (device, sequence) -> sequence <= (currentContext[device] ?: 0L) })
        val observed = decisionState(store, snapshot.context, snapshot.state)
        require(observed == snapshot.state) { "Preview changed" }
        val current = state(store)
        val snapshotItemId = snapshot.item?.id
        require(
            current.editionAliases[snapshot.edition.id] == observed.editionAliases[snapshot.edition.id] &&
                (snapshotItemId == null || current.itemAliases[snapshotItemId] == observed.itemAliases[snapshotItemId]),
        ) {
            "Content identity changed"
        }
        val editionId = observed.editionAliases[snapshot.edition.id] ?: snapshot.edition.id
        val allowedKinds = setOf(
            Field.FAVORITE,
            Field.COMPLETION,
            Field.BOOKMARK,
            Field.FILLER,
            Field.POSITION,
            Field.CONTINUE,
            Field.MEMBERSHIP,
        )
        val seenFields = HashSet<FieldRef>(commands.size * 2)
        val canonicalItemIds = LinkedHashSet<String>()
        val continuationCandidateIds = LinkedHashSet<String>()
        var checkedMembershipAliases = false
        commands.forEach { command ->
            val payload = command.payload as? ResolveConflict ?: error("Unsupported content decision")
            require(seenFields.add(payload.field)) { "Duplicate field in content decision batch" }
            require(payload.field.editionId == editionId && payload.field.kind in allowedKinds)
            if (payload.field.kind == Field.MEMBERSHIP) {
                require(
                    payload.field.itemId == null &&
                        payload.field.categoryId != null &&
                        payload.field.cycle == null,
                )
                if (!checkedMembershipAliases) {
                    require(current.organization.aliases == observed.organization.aliases) {
                        "Category identity changed"
                    }
                    checkedMembershipAliases = true
                }
            } else {
                payload.field.itemId?.let(canonicalItemIds::add)
            }
            val register = requireNotNull(observed.registers[payload.field])
            require(
                register.conflictId == payload.conflictId &&
                    register.conflictId != null &&
                    command.basis == register.provenance &&
                    register.candidates.any { it.value == payload.choice },
            )
            if (payload.field.kind == Field.CONTINUE) {
                val ids = register.candidates.mapNotNull { (it.value as? Value.NullableIdValue)?.id }.toSet()
                val chosenId = (payload.choice as? Value.NullableIdValue)?.id
                val captured = snapshot.continuationItems.filterKeys { it in ids }
                require(captured.keys == ids) { "Continuation child is not incorporated" }
                if (chosenId != null) {
                    require(!captured[chosenId].isNullOrEmpty()) {
                        "Continuation child is not incorporated"
                    }
                }
                continuationCandidateIds.addAll(ids)
            }
        }
        if (canonicalItemIds.isNotEmpty()) {
            val rawItemIdsByCanonical = LinkedHashMap<String, MutableSet<String>>(canonicalItemIds.size * 2)
            val allRawItemIds = LinkedHashSet<String>(canonicalItemIds.size * 2)
            for (canonicalItemId in canonicalItemIds) {
                val rawSet = LinkedHashSet<String>()
                if ((observed.itemAliases[canonicalItemId] ?: canonicalItemId) == canonicalItemId) {
                    rawSet.add(canonicalItemId)
                }
                observed.items[canonicalItemId].orEmpty().forEach { rawSet.add(it.value.key.id) }
                rawItemIdsByCanonical[canonicalItemId] = rawSet
            }
            if (observed.itemAliases.isNotEmpty()) {
                for ((alias, root) in observed.itemAliases) {
                    rawItemIdsByCanonical[root]?.add(alias)
                }
            }
            for ((canonicalItemId, rawSet) in rawItemIdsByCanonical) {
                require(observed.items[canonicalItemId].orEmpty().isNotEmpty()) { "Item not declared" }
                for (rawId in rawSet) {
                    require((current.itemAliases[rawId] ?: rawId) == (observed.itemAliases[rawId] ?: rawId)) {
                        "Content identity changed"
                    }
                }
                allRawItemIds.addAll(rawSet)
            }
            val validItemsByCanonical = materializer.validItemBindingsByIds(store, allRawItemIds)
                .groupBy { observed.itemAliases[it.stableId] ?: it.stableId }
            for (canonicalItemId in canonicalItemIds) {
                val declaredKeys = observed.items[canonicalItemId].orEmpty().map { it.value.key }
                val hasValidBinding = validItemsByCanonical[canonicalItemId].orEmpty().any { binding ->
                    val parentId = binding.parentId ?: return@any false
                    (observed.editionAliases[parentId] ?: parentId) == editionId &&
                        (current.editionAliases[parentId] ?: parentId) == editionId &&
                        declaredKeys.any { key ->
                            key.id == binding.stableId &&
                                key.editionId == parentId &&
                                key.urlHash == binding.fingerprint
                        }
                }
                require(hasValidBinding) { "Item binding changed" }
            }
        }
        if (continuationCandidateIds.isNotEmpty()) {
            val captured = snapshot.continuationItems.filterKeys { it in continuationCandidateIds }
            require(continuationItems(store, current, editionId, continuationCandidateIds) == captured) {
                "Continuation child binding changed"
            }
        }
        tryAuthorContentBatch(store, commands, snapshot.context)?.let { authored ->
            check(isCurrent()) { "Content decision context expired" }
            return authored
        }
        if (commands.size == 1) {
            val command = commands.single()
            return listOf(
                author(
                    store,
                    command.payload,
                    command.basis,
                    Origin.LOCAL_PUBLIC,
                    command.operationId,
                    snapshot.context,
                ),
            ).also { check(isCurrent()) { "Content decision context expired" } }
        }
        val authorSession = DeferredAuthorSession(store)
        val evolvingContext = snapshot.context.toMutableMap()
        val authored = commands.map { command ->
            check(isCurrent()) { "Content decision context expired" }
            authorSession.author(
                command.payload,
                command.basis,
                Origin.LOCAL_PUBLIC,
                command.operationId,
                evolvingContext.toMap(),
            ).also { evolvingContext[scope.deviceId] = it.operation.sequence }
        }
        val finished = authorSession.finish()
        if (finished != null) {
            refresh(store, snapshot = finished.first, events = finished.second)
        } else {
            refresh(store)
        }
        check(isCurrent()) { "Content decision context expired" }
        return authored
    }

    private fun historyBindings(store: SyncStore, target: HistoryScope): List<Binding> {
        val snapshot = state(store)
        return store.bindings().filter { binding ->
            target.editionId == null ||
                binding.kind == "edition" &&
                (snapshot.editionAliases[binding.stableId] ?: binding.stableId) == target.editionId ||
                binding.kind == "item" &&
                (binding.parentId?.let { snapshot.editionAliases[it] ?: it }) == target.editionId &&
                (target.itemId == null || (snapshot.itemAliases[binding.stableId] ?: binding.stableId) == target.itemId)
        }.sortedWith(compareBy({ it.kind }, { it.stableId }))
    }

    private fun validHistoryBindings(store: SyncStore, target: HistoryScope, bindings: List<Binding>): Boolean =
        when {
            target == HistoryScope() -> true
            target.itemId == null -> bindings.filter { it.kind == "edition" }.let { editions ->
                editions.any { valid(store, it) }
            }
            else -> bindings.any { it.kind == "edition" && valid(store, it) } &&
                bindings.any { it.kind == "item" && valid(store, it) }
        }

    private fun historyOwnershipConflict(store: SyncStore, target: HistoryScope, bindings: List<Binding>): Boolean =
        when {
            target.editionId == null -> store.historyOwnershipConflict(null, null)
            target.itemId == null -> bindings.filter { it.kind == "edition" }.any {
                store.historyOwnershipConflict(it.localId, null)
            }
            else -> bindings.filter { it.kind == "item" }.any {
                store.historyOwnershipConflict(null, it.localId)
            }
        }

    private fun Binding.historyClearBinding() =
        HistoryClearBinding(kind, stableId, localId, sourceId, parentId, fingerprint)

    fun previewHistoryClear(
        store: SyncStore,
        editionLocalId: Long?,
        itemLocalId: Long?,
        isCurrent: () -> Boolean,
    ): HistoryClearPreview {
        check(isCurrent()) { "History context expired" }
        require(itemLocalId == null || editionLocalId != null)
        val snapshot = state(store)
        val validEditions = HashMap<String, Boolean>()
        val edition = editionLocalId?.let { local ->
            val candidates = if (store is BulkSyncStore) {
                store.bindingsForLocal("edition", local).filter { materializer.valid(store, it, validEditions) }
            } else {
                materializer.validBindings(store).filter { it.kind == "edition" && it.localId == local }
            }
            requireNotNull(candidates.singleOrNull()) {
                "History title is not uniquely incorporated"
            }.also { binding ->
                require(snapshot.editions.values.flatten().any { it.value.key.id == binding.stableId })
            }
        }
        val item = itemLocalId?.let { local ->
            val candidates = if (store is BulkSyncStore) {
                store.bindingsForLocal("item", local)
                    .filter { it.parentId == edition?.stableId && materializer.valid(store, it, validEditions) }
            } else {
                materializer.validBindings(store).filter {
                    it.kind == "item" && it.localId == local && it.parentId == edition?.stableId
                }
            }
            requireNotNull(candidates.singleOrNull()) { "History child is not uniquely incorporated" }.also { binding ->
                require(snapshot.items.values.flatten().any { it.value.key.id == binding.stableId })
            }
        }
        val target = HistoryScope(
            edition?.stableId?.let { snapshot.editionAliases[it] ?: it },
            item?.stableId?.let { snapshot.itemAliases[it] ?: it },
        )
        val bindings = historyBindings(store, target)
        require(validHistoryBindings(store, target, bindings)) { "History binding changed" }
        require(!historyOwnershipConflict(store, target, bindings)) { "History ownership is ambiguous" }
        val preview = HistoryClearPreview(
            scope,
            stack,
            target,
            store.checkpoints(),
            bindings.map { it.historyClearBinding() },
        )
        check(isCurrent()) { "History context expired" }
        return preview
    }

    fun committedHistoryClear(
        store: SyncStore,
        preview: HistoryClearPreview,
        operationId: String,
        isCurrent: () -> Boolean,
    ): StoredOperation? {
        check(isCurrent()) { "History context expired" }
        require(preview.scope == scope && preview.stack == stack)
        val existing = store.eventById(operationId)
        if (existing == null) {
            check(isCurrent()) { "History context expired" }
            return null
        }
        require(
            existing.decoded.deviceId == scope.deviceId &&
                existing.decoded.origin == Origin.LOCAL_PUBLIC &&
                existing.decoded.basis.isEmpty() &&
                existing.decoded.payload == ClearHistory(preview.target) &&
                existing.decoded.context == preview.context &&
                existing.decoded.operationId in state(store).appliedOperationIds,
        ) { "History operation identity changed" }
        check(isCurrent()) { "History context expired" }
        return existing.operation
    }

    fun clearHistory(
        store: SyncStore,
        preview: HistoryClearPreview,
        operationId: String,
        isCurrent: () -> Boolean,
    ): StoredOperation {
        check(isCurrent()) { "History context expired" }
        require(preview.scope == scope && preview.stack == stack)
        committedHistoryClear(store, preview, operationId, isCurrent)?.let { return it }
        val bindings = historyBindings(store, preview.target)
        require(
            validHistoryBindings(store, preview.target, bindings) &&
                bindings.map { it.historyClearBinding() } == preview.bindings,
        ) {
            "History binding changed"
        }
        require(!historyOwnershipConflict(store, preview.target, bindings)) { "History ownership is ambiguous" }
        require(store.checkpoints() == preview.context) { "History changed since confirmation" }
        val result = author(
            store,
            ClearHistory(preview.target),
            emptySet(),
            Origin.LOCAL_PUBLIC,
            operationId,
            preview.context,
        )
        // Unbound legacy rows belong to this explicit local intent, never to a received scope's replay.
        if (preview.target.editionId == null) {
            val snapshot = state(store)
            val eligibleItems = snapshot.history.eligibleActivities.values.mapTo(HashSet()) {
                snapshot.itemAliases[it.item.id] ?: it.item.id
            }
            val preserved = materializer.validBindings(store).filter {
                it.kind == "item" && (snapshot.itemAliases[it.stableId] ?: it.stableId) in eligibleItems
            }.mapNotNull { it.localId }
            if (store is BulkSyncStore && preserved.size > 900) {
                val preservedSet = preserved.toHashSet()
                val candidates = store.historyCandidateItems(null, null).filter { it !in preservedSet }
                if (candidates.isNotEmpty()) store.clearHistoryBatch(candidates)
            } else {
                store.clearHistory(null, null, preserved)
            }
        }
        check(isCurrent()) { "History context expired" }
        return result
    }

    fun localItem(store: SyncStore, key: ItemKey): Long {
        val binding = requireNotNull(store.binding("item", key.id))
        require(valid(store, binding)) { "Missing or stale local binding" }
        require(binding.parentId == key.editionId && binding.fingerprint == key.urlHash) { "Wrong item identity" }
        return requireNotNull(binding.localId)
    }

    fun bindEdition(store: SyncStore, key: EditionKey, localId: Long) {
        recordEditionBinding(store, key, localId)
        rebuild(store)
    }

    internal fun recordEditionBinding(store: SyncStore, key: EditionKey, localId: Long) {
        require(key.collectionId == scope.collectionId && key.stack == stack)
        val local = requireNotNull(store.edition(localId)) { "Missing local edition" }
        require(local.source == key.sourceId && local.url == key.url) { "Wrong edition binding" }
        // Empty labels leave only bounded identity fields, below the wire size limit.
        operation(DeclareEdition(key, "", ""), emptyMap(), emptySet(), 1, "binding-check").validate()
        store.bind(Binding("edition", key.id, localId, key.sourceId, null, fingerprint(key.url)))
    }

    fun projectCapturedCatalog(
        store: SyncStore,
        edition: EditionKey,
        snapshot: SyncState,
        targets: Map<ItemKey, Long>,
    ) {
        require(edition.collectionId == scope.collectionId && edition.stack == stack)
        targets.forEach { (key, localId) ->
            require(key.editionId == edition.id && snapshot.hasCatalogIdentity(key))
            val existing = store.binding("item", key.id)
            require(existing?.localId == null || existing.localId == localId) { "Catalog identity is already in use" }
            recordItemBinding(store, key, localId)
        }
        val bindings = if (store is BulkSyncStore && targets.size > 1) {
            store.bindings("item", targets.keys.map { it.id })
        } else {
            targets.keys.map { requireNotNull(store.binding("item", it.id)) }
        }
        rebuild(store, snapshot, emptyList(), bindings, indexedProjection = true)
    }

    fun bindItem(store: SyncStore, key: ItemKey, localId: Long) {
        recordItemBinding(store, key, localId)
        rebuild(store)
    }

    internal fun recordItemBinding(store: SyncStore, key: ItemKey, localId: Long) {
        val parent = requireNotNull(store.binding("edition", key.editionId))
        require(valid(store, parent)) { "Stale parent binding" }
        val local = requireNotNull(store.item(localId))
        require(local.parent == parent.localId && local.url == key.url) { "Wrong item binding" }
        operation(DeclareItem(key, ""), emptyMap(), emptySet(), 1, "binding-check").validate()
        store.bind(Binding("item", key.id, localId, null, key.editionId, key.urlHash))
    }

    fun reviewedBackupCategories(store: SyncStore): OrganizationState {
        val index = store.reviewedProjection
        val categoryScope = ""
        if (index.ready(categoryScope)) {
            SyncReducer.projectReviewedEdition(
                categoryScope,
                index.events(categoryScope),
                emptyList(),
                store.checkpoints(),
                controls.cancelledIds(store),
            )?.let { return it.organization }
        }
        return state(store).organization
    }

    fun reviewedBackupStates(store: SyncStore, editions: Set<EditionKey>): Map<String, SyncState> =
        reviewedStates(store, editions).first

    fun secondaryContentSnapshots(store: SyncStore, editions: Set<EditionKey>): SecondaryContentSnapshots {
        val (states, full) = reviewedStates(store, editions)
        return SecondaryContentSnapshots(scope, states, store.categoryBindings(), full)
    }

    fun detachedReviewedStates(
        store: SyncStore,
        editions: Set<EditionKey>,
        full: Boolean,
        witness: SecondaryContentWitness,
        captureFull: () -> DetachedStateCut,
    ): DetachedReviewedStateCut {
        require(editions.all { it.collectionId == scope.collectionId && it.stack == stack })
        val ids = editions.map { it.id }
        val index = store.reviewedProjection
        val ready = index.readyEditions(ids)
        if (!full && ready.size < editions.size) {
            return DetachedReviewedStateCut(ids, emptyMap(), emptyMap(), emptyMap(), null, witness)
        }
        val cached = ready.mapNotNull { id -> index.projectionText(id)?.let { id to it } }.toMap()
        val indexed = ready.filter { full || it !in cached }.associateWith(index::eventBytes)
        return DetachedReviewedStateCut(
            ids,
            cached,
            indexed,
            store.checkpoints(),
            if (full) captureFull() else null,
            witness,
            if (indexed.isNotEmpty()) controls.cancelledIds(store) else emptySet(),
        )
    }

    fun detachedSecondaryRead(
        store: SyncStore,
        editions: Set<EditionKey>,
        useCache: Boolean,
        forceFull: Boolean,
        cacheKey: SyncStateCacheKey? = null,
        cache: SyncStateCache? = null,
        rows: () -> List<OpeningPayload>,
    ): DetachedSecondaryRead {
        require(editions.all { it.stack == stack && it.collectionId == scope.collectionId })
        val ids = editions.map { it.id }
        val index = store.reviewedProjection
        if (!forceFull && ids.size <= 8 && index.readyEditions(ids).size == ids.size) {
            if (useCache) {
                val cached = ids.mapNotNull { id -> index.projectionText(id)?.let { id to it } }.toMap()
                if (cached.size == ids.size) return DetachedSecondaryRead.Cached(cached)
            }
            return DetachedSecondaryRead.Indexed(
                ids.associateWith(index::eventBytes),
                store.checkpoints(),
                controls.cancelledIds(store),
            )
        }
        return if (forceFull) {
            val cached = cacheKey?.let { cache?.get(it) }
            if (cached != null) {
                DetachedSecondaryRead.CachedFull(cached)
            } else {
                DetachedSecondaryRead.Full(
                    rows(),
                    controls.cancelledIds(store),
                    cacheKey,
                    cache,
                )
            }
        } else {
            DetachedSecondaryRead.NeedsFull
        }
    }

    private fun reviewedStates(
        store: SyncStore,
        editions: Set<EditionKey>,
    ): Pair<Map<String, SyncState>, SyncState?> {
        require(editions.all { it.collectionId == scope.collectionId && it.stack == stack })
        val index = store.reviewedProjection
        val checkpoint by lazy { store.checkpoints() }
        val cancelled by lazy { controls.cancelledIds(store) }
        val full = lazy { state(store) }
        val readyEditions = index.readyEditions(editions.map { it.id })
        val states = editions.associate { key ->
            val edition = key.id
            val projection = if (edition in readyEditions) {
                index.projection(edition) ?: SyncReducer.projectReviewedEdition(
                    edition,
                    index.events(edition),
                    emptyList(),
                    checkpoint,
                    cancelled,
                )?.also { index.saveProjection(edition, it) }
            } else {
                null
            }
            edition to (projection ?: full.value)
        }
        return states to if (full.isInitialized()) full.value else null
    }

    fun <T : Any> writeReviewedBackupBatch(
        store: SyncStore,
        checkCurrent: () -> Unit,
        edition: EditionKey?,
        observer: ((ReviewedBackupBatchStats) -> Unit)?,
        block: (ReviewedBackupBatch) -> T?,
    ): T? = batchReplay.writeReviewedBatch(
        store,
        checkCurrent,
        edition,
        observer,
        authoringAllowed = true,
        block = block,
    )

    fun <T : Any> bindReviewedRemoteBatch(
        store: SyncStore,
        checkCurrent: () -> Unit,
        edition: EditionKey?,
        precomputedSnapshot: SyncState? = null,
        precomputedEvents: List<Event>? = null,
        block: (ReviewedBackupBatch) -> T?,
    ): T? = batchReplay.writeReviewedBatch(
        store,
        checkCurrent,
        edition,
        null,
        authoringAllowed = false,
        precomputedSnapshot = precomputedSnapshot,
        precomputedEvents = precomputedEvents,
        block = block,
    )

    fun <T : Any> writeLocalIncorporationBatch(
        store: SyncStore,
        checkCurrent: () -> Unit,
        edition: EditionKey,
        observer: ((ReviewedBackupBatchStats) -> Unit)? = null,
        block: (StableReviewedBatch) -> T?,
    ): T? = batchReplay.writeReviewedBatch(
        store,
        checkCurrent,
        edition,
        observer,
        authoringAllowed = true,
        requireIndexed = true,
    ) { block(it as StableReviewedBatch) }

    fun bindCategory(store: SyncStore, stableId: String, localId: Long) {
        require(localId > 0) { "System category cannot be bound" }
        StoredOperation.create(
            operation(CreateCategory(stableId, "binding"), emptyMap(), emptySet(), 1, "binding-check"),
        )
        require(!state(store).organization.categoryDeleted(stableId)) { "Category was deleted" }
        store.bindCategory(stableId, localId)
        rebuild(store)
    }

    fun author(
        store: SyncStore,
        payload: Payload,
        basis: Set<String>,
        origin: Origin,
        id: String?,
        observedContext: Map<String, Long>? = null,
    ): StoredOperation {
        require(origin == Origin.LOCAL_PUBLIC || origin == Origin.IMPORT) { "Not a public action" }
        require(payload !is RedactedActivity) { "Cannot author redaction" }
        val target = when (payload) {
            is SetFavorite -> "edition" to payload.editionId
            is Advance -> "item" to payload.itemId
            is Reposition -> "item" to payload.itemId
            is SetCompletion -> "item" to payload.itemId
            is SetBookmark -> "item" to payload.itemId
            is SetFiller -> "item" to payload.itemId
            else -> null
        }
        require(target == null || store.binding(target.first, target.second)?.let { valid(store, it) } == true) {
            "Missing or stale local binding"
        }
        val context = observedContext ?: store.checkpoints()
        val sequence = store.sequence()
        require(sequence == (context[scope.deviceId] ?: 0L) + 1) { "Local stream blocked" }
        val stored = StoredOperation.create(
            operation(payload, context, basis, sequence, id ?: UUID.randomUUID().toString()).copy(origin = origin),
        )
        val accepted = requireNotNull(accept(store, stored, local = true))
        store.sequence(Math.addExact(sequence, 1))
        failpoint(PersistencePoint.SEQUENCE)
        store.enqueue(stored)
        failpoint(PersistencePoint.OUTBOX)
        controls.redact(store, accepted.state, accepted.events)
        return stored
    }

    internal inner class DeferredAuthorSession(private val store: SyncStore) {
        private val events = store.events().toMutableList()
        private val existingById = HashMap<String, Event>(events.size * 2).apply {
            for (event in events) put(event.decoded.operationId, event)
        }
        private val existingDots = HashSet<aniyomi.domain.sync.causal.Dot>(events.size * 2).apply {
            for (event in events) add(event.decoded.dot)
        }
        private val checkpoints = store.checkpoints().toMutableMap()
        private var sequence = store.sequence()
        private val validBindings: MutableSet<Pair<String, String>> by lazy {
            HashSet<Pair<String, String>>().apply {
                for (binding in materializer.validBindings(store)) {
                    add(binding.kind to binding.stableId)
                }
            }
        }
        private val cancelled = controls.cancelledIds(store)
        private val pendingBatch = ArrayList<Event>()

        fun markValidBinding(kind: String, stableId: String) {
            validBindings.add(kind to stableId)
        }

        fun findEventById(id: String): StoredOperation? = existingById[id]?.operation

        fun author(
            payload: Payload,
            basis: Set<String>,
            origin: Origin,
            id: String?,
            observedContext: Map<String, Long>? = null,
        ): StoredOperation {
            require(origin == Origin.LOCAL_PUBLIC || origin == Origin.IMPORT) { "Not a public action" }
            require(payload !is RedactedActivity) { "Cannot author redaction" }
            val target = when (payload) {
                is SetFavorite -> "edition" to payload.editionId
                is Advance -> "item" to payload.itemId
                is Reposition -> "item" to payload.itemId
                is SetCompletion -> "item" to payload.itemId
                is SetBookmark -> "item" to payload.itemId
                is SetFiller -> "item" to payload.itemId
                else -> null
            }
            if (target != null && target !in validBindings) {
                require(store.binding(target.first, target.second)?.let { valid(store, it) } == true) {
                    "Missing or stale local binding"
                }
                validBindings.add(target)
            }
            val context = observedContext ?: checkpoints.toMap()
            val seq = sequence
            require(seq == (context[scope.deviceId] ?: 0L) + 1) { "Local stream blocked" }
            val stored = StoredOperation.create(
                operation(payload, context, basis, seq, id ?: UUID.randomUUID().toString()).copy(origin = origin),
            )
            val op = stored.operation
            val existing = existingById[op.operationId]
            if (existing != null) {
                require(existing.originalHash == stored.hash && existing.decoded.dot == op.dot) {
                    "Operation ID reused with different bytes"
                }
                throw IllegalArgumentException("Local operation ID already used")
            }
            require(op.dot !in existingDots) { "Dot already used" }
            store.insert(stored)
            failpoint(PersistencePoint.EVENT)
            val event = Event(stored, stored.hash, "pending")
            events.add(event)
            pendingBatch.add(event)
            existingById[op.operationId] = event
            existingDots.add(op.dot)
            sequence = Math.addExact(seq, 1)
            store.sequence(sequence)
            failpoint(PersistencePoint.SEQUENCE)
            store.enqueue(stored)
            failpoint(PersistencePoint.OUTBOX)
            checkpoints[scope.deviceId] = seq
            return stored
        }

        fun finish(): Pair<SyncState, List<Event>>? {
            if (pendingBatch.isEmpty()) return null
            val projected = reduce(events, cancelled)
            require(pendingBatch.all { it.decoded.operationId in projected.appliedOperationIds }) {
                "Local operation is not applicable"
            }
            val redacted = controls.redact(store, projected, events)
            return if (redacted) null else projected to events
        }
    }

    fun receive(store: SyncStore, bytes: ByteArray) = receive(store, StoredOperation.decode(bytes))

    fun receive(store: SyncStore, stored: StoredOperation) {
        require(stored.operation.payload !is RedactedActivity) { "Untrusted redaction projection" }
        require(stored.operation.origin != Origin.INCOGNITO) { "Private operation" }
        accept(store, stored, local = false)
    }

    fun tryAuthorContentBatch(
        store: SyncStore,
        commands: List<SyncCommand>,
        observedContext: Map<String, Long>? = null,
    ): List<StoredOperation>? = batchReplay.tryAuthorContentBatch(store, commands, observedContext)

    fun tryReceiveIndexedDelivery(
        store: SyncStore,
        incoming: List<StoredOperation>,
        local: Boolean = false,
    ): Boolean = batchReplay.tryReceiveIndexedDelivery(store, incoming, local)

    fun tryReceiveDeliveryBatch(store: SyncStore, incoming: List<StoredOperation>): Boolean =
        batchReplay.tryReceiveDeliveryBatch(store, incoming)

    private data class AcceptedEvent(val state: SyncState, val events: List<Event>)

    private fun accept(store: SyncStore, stored: StoredOperation, local: Boolean): AcceptedEvent? {
        val op = stored.operation
        require(op.collectionId == scope.collectionId && op.stack == stack && op.dataEpoch == scope.dataEpoch) {
            "Wrong sync scope"
        }
        val existing = store.eventById(op.operationId)
        if (existing != null) {
            require(existing.originalHash == stored.hash && existing.decoded.dot == op.dot) {
                "Operation ID reused with different bytes"
            }
            require(!local) { "Local operation ID already used" }
            return null
        }
        require(store.eventByDot(op.deviceId, op.sequence) == null) { "Dot already used" }
        require(local || op.deviceId != scope.deviceId) { "Cannot adopt local device stream" }
        val previous = store.events()
        val hadPending = previous.any { it.status == "pending" }
        store.insert(stored)
        failpoint(PersistencePoint.EVENT)
        val events = previous + Event(stored, stored.hash, "pending")
        val projected = reduce(events, controls.cancelledIds(store))
        require(!local || op.operationId in projected.appliedOperationIds) { "Local operation is not applicable" }
        val scoped = if (local) batchReplay.scopedLocalBindings(store, projected, listOf(op), hadPending) else null
        val state = rebuild(store, projected, events, reviewedBindings = scoped)
        if (!local) controls.redact(store, state, events)
        return AcceptedEvent(state, events)
    }

    fun boundEditionIds(store: SyncStore, snapshot: SyncState): Set<String> =
        materializer.boundEditionIds(store, snapshot)

    fun snapshotRequiresIncorporation(store: SyncStore, snapshot: SyncState = state(store)): Boolean =
        materializer.snapshotRequiresIncorporation(store, snapshot)

    fun validateSnapshotLocalProjection(store: SyncStore, incoming: SyncState? = null) {
        materializer.validateSnapshotLocalProjection(
            store,
            incoming,
            state(store),
            null,
            store.categoryBindings(),
        )
    }

    fun validateSnapshotEvents(
        store: SyncStore,
        events: List<Event>,
        controls: List<Pair<PrivacyControlRequest, PrivacyControlReceipt?>>,
        imported: Boolean,
        allowDeliveredOwnSuppression: Boolean = false,
    ) {
        prepareSnapshotMerge(store, events, controls, imported, allowDeliveredOwnSuppression)
    }

    private data class SnapshotMergePlan(
        val existing: Map<String, Event>,
        val combined: List<Event>,
        val state: SyncState,
        val currentCancelled: Set<String>,
        val requests: List<PrivacyControlRequest>,
        val receipts: List<PrivacyControlReceipt>,
    )

    private fun prepareSnapshotMerge(
        store: SyncStore,
        events: List<Event>,
        controls: List<Pair<PrivacyControlRequest, PrivacyControlReceipt?>>,
        imported: Boolean,
        allowDeliveredOwnSuppression: Boolean,
        serverControls: Map<String, ServerPrivacyConfirmation> = emptyMap(),
    ): SnapshotMergePlan {
        val existing = store.events().associateBy { it.decoded.operationId }
        val incomingById = events.associateBy { it.decoded.operationId }
        val requests = store.controlRequests()
        val receipts = store.controlReceipts()
        val knownControls = requests.associateBy { it.digest }
        val dots = existing.values.associateBy { it.decoded.dot }
        events.forEach { event ->
            val op = event.decoded
            val old = existing[op.operationId]
            require(op.deviceId != scope.deviceId || old != null) { "Cannot adopt local stream from snapshot" }
            if (old != null) {
                require(old.originalHash == event.originalHash && old.decoded.dot == op.dot) {
                    "Snapshot operation identity changed"
                }
                require(
                    old.decoded == op ||
                        old.decoded.copy(payload = op.payload) == op &&
                        (old.decoded.payload is RedactedActivity || op.payload is RedactedActivity),
                ) {
                    "Snapshot operation context changed"
                }
                if (op.payload is RedactedActivity && old.decoded != op) {
                    require(
                        old.decoded.payload !is RedactedActivity &&
                            this.controls.activityMarker(
                                old.decoded,
                                old.originalHash,
                                (op.payload as RedactedActivity).invalidActivity,
                            ) == op.payload,
                    ) {
                        "Snapshot marker changed"
                    }
                }
            }
            require(dots[op.dot]?.decoded?.operationId.let { it == null || it == op.operationId }) {
                "Snapshot dot already occupied"
            }
        }
        controls.forEach { (request, receipt) ->
            val marker = incomingById[request.marker.operation.operationId]
            val barrier = incomingById[request.barrier.operation.operationId]
            require(marker?.operation == request.marker && barrier?.operation == request.barrier) {
                "Snapshot control references missing operations"
            }
            if (imported && request.marker.operation.deviceId == scope.deviceId) {
                require(
                    request.digest in knownControls ||
                        allowDeliveredOwnSuppression &&
                        receipt?.outcome == PrivacyControlOutcome.SUPPRESSED,
                ) { "Unrequested local control" }
            }
            if (receipt != null) {
                require(request.accountId == controlAccountId) { "Wrong snapshot control account" }
                receipt.validateAgainst(request)
                val server = serverControls[request.digest]
                if (server == null) {
                    require(this.controls.let { true })
                    requireReceiptVerified(request, receipt)
                } else {
                    server.scope.requireMatches(scope, stack)
                    require(server.storageReceipt(request) == receipt) { "Server privacy witness changed" }
                }
            }
            if (imported) require(receipt != null) { "Snapshot control is not confirmed" }
        }
        val confirmedMarkers = controls.filter { it.second != null }.associateBy {
            it.first.marker.operation.operationId
        }
        if (imported) {
            events.filter { it.decoded.payload is RedactedActivity }.forEach { marker ->
                require(confirmedMarkers[marker.decoded.operationId]?.first?.marker == marker.operation) {
                    "Snapshot marker has no authenticated suppression proof"
                }
            }
        }
        val cutCancelled = controls.filter { it.second?.outcome == PrivacyControlOutcome.CANCELLED }
            .map { it.first.marker.operation.operationId }.toSet()
        val cut = reduce(events, cutCancelled)
        require(
            events.all { event ->
                when (event.status) {
                    "applied" -> event.decoded.operationId in cut.appliedOperationIds
                    "pending" -> event.decoded.operationId in cut.pendingOperationIds
                    "rejected" -> event.decoded.operationId in cut.rejected
                    else -> false
                }
            },
        ) { "Snapshot receipt status disagrees with reconstructed cut" }
        val currentCancelled = this.controls.cancelledIds(requests, receipts)
        val combined = if (existing.isEmpty() && incomingById.size == events.size) {
            events
        } else {
            combineSnapshot(existing, events)
        }
        val cancelled = currentCancelled + cutCancelled
        val state = if (combined === events && cancelled == cutCancelled) cut else reduce(combined, cancelled)
        val suppressed = this.controls.suppressedPayloadIds(events, state, combined)
        require(
            events.none {
                this.controls.activityId(it.decoded) != null &&
                    (
                        it.decoded.operationId in suppressed ||
                            existing[it.decoded.operationId]?.decoded?.payload is RedactedActivity
                        )
            },
        ) {
            "Snapshot contains suppressed historical payload"
        }
        controls.forEach { (request, _) ->
            if (request.barrier.operation.operationId in state.appliedOperationIds) request.validateSuppression(state)
        }
        return SnapshotMergePlan(existing, combined, state, currentCancelled, requests, receipts)
    }

    private val receiptVerifierField = receiptVerifier

    private fun requireReceiptVerified(request: PrivacyControlRequest, receipt: PrivacyControlReceipt) {
        require(receiptVerifierField.verify(request, receipt)) { "Untrusted snapshot privacy receipt" }
    }

    private fun combineSnapshot(store: SyncStore, incoming: List<Event>): List<Event> =
        combineSnapshot(store.events().associateBy { it.decoded.operationId }, incoming)

    private fun combineSnapshot(existing: Map<String, Event>, incoming: List<Event>): List<Event> {
        val events = existing.toMutableMap()
        incoming.forEach { event ->
            val old = events[event.decoded.operationId]
            if (old == null || old.decoded.payload !is RedactedActivity && event.decoded.payload is RedactedActivity) {
                events[event.decoded.operationId] = event
            }
        }
        return events.values.toList()
    }

    private fun snapshotCancelled(
        store: SyncStore,
        controls: List<Pair<PrivacyControlRequest, PrivacyControlReceipt?>>,
    ): Set<String> = this.controls.cancelledIds(store) +
        controls.filter { it.second?.outcome == PrivacyControlOutcome.CANCELLED }
            .map { it.first.marker.operation.operationId }

    fun snapshotState(
        store: SyncStore,
        events: List<Event>,
        controls: List<Pair<PrivacyControlRequest, PrivacyControlReceipt?>>,
    ): SyncState = reduce(combineSnapshot(store, events), snapshotCancelled(store, controls))

    fun mergeSnapshot(
        store: SyncStore,
        events: List<Event>,
        controls: List<Pair<PrivacyControlRequest, PrivacyControlReceipt?>>,
        imported: Boolean,
        allowDeliveredOwnSuppression: Boolean = false,
        skipValidation: Boolean = false,
        precomputedState: SyncState? = null,
    ) {
        if (!skipValidation) {
            validateSnapshotEvents(store, events, controls, imported, allowDeliveredOwnSuppression)
        }
        val knownControls = store.controlRequests().associateBy { it.marker.operation.operationId }
        val knownReceipts = store.controlReceipts().associateBy { it.requestDigest }
        val existing = store.events().associateBy { it.decoded.operationId }
        applySnapshotMerge(store, events, controls, knownControls, knownReceipts, existing, precomputedState)
    }

    private fun applySnapshotMerge(
        store: SyncStore,
        events: List<Event>,
        controls: List<Pair<PrivacyControlRequest, PrivacyControlReceipt?>>,
        knownControls: Map<String, PrivacyControlRequest>,
        knownReceipts: Map<String, PrivacyControlReceipt>,
        existing: Map<String, Event>,
        precomputedState: SyncState?,
    ) {
        controls.forEach { (request, receipt) ->
            val old = knownControls[request.marker.operation.operationId]
            require(old == null || old.digest == request.digest) { "Snapshot control changed" }
            if (old == null) store.saveControl(request)
            if (receipt != null) {
                val oldReceipt = knownReceipts[request.digest]
                require(oldReceipt == null || oldReceipt == receipt) { "Snapshot receipt changed" }
                if (oldReceipt == null) store.saveControlReceipt(request, receipt)
            }
        }
        val combinedEvents = existing.toMutableMap()
        events.forEach { event ->
            val old = existing[event.decoded.operationId]
            if (old == null) {
                store.insert(event.operation, event.originalHash)
                val insertedStatus = if (event.status == "rejected") {
                    store.status(event.decoded.operationId, "rejected")
                    "rejected"
                } else {
                    "pending"
                }
                combinedEvents[event.decoded.operationId] = event.copy(status = insertedStatus)
            } else if (old.decoded.payload !is RedactedActivity && event.decoded.payload is RedactedActivity) {
                store.redact(event.operation)
                store.hold(event.decoded.operationId)
                combinedEvents[event.decoded.operationId] = old.copy(operation = event.operation)
            }
        }
        val mergedEvents = combinedEvents.values.toList()
        val rebuilt = rebuild(store, snapshot = precomputedState, events = mergedEvents)
        this.controls.redact(store, snapshot = rebuilt, events = mergedEvents)
    }

    fun mergeDeliveredSnapshot(
        store: SyncStore,
        events: List<Event>,
        controls: List<Pair<PrivacyControlRequest, PrivacyControlReceipt?>>,
        serverControls: Map<String, ServerPrivacyConfirmation> = emptyMap(),
    ) {
        require(
            events.all {
                it.decoded.collectionId == scope.collectionId &&
                    it.decoded.dataEpoch == scope.dataEpoch &&
                    it.decoded.stack == stack &&
                    it.decoded.origin != Origin.INCOGNITO
            },
        ) { "Wrong delivery scope" }
        val plan = prepareSnapshotMerge(
            store,
            events,
            controls,
            imported = true,
            allowDeliveredOwnSuppression = true,
            serverControls,
        )
        val validatedBindings = materializer.validatedBindings(store)
        val categoryBindings = store.categoryBindings()
        val current = reduce(plan.existing.values.toList(), plan.currentCancelled)
        materializer.validateSnapshotLocalProjection(
            store,
            plan.state,
            current,
            capturedBindings = null,
            categoryBindings = categoryBindings,
            prevalidatedBindings = validatedBindings,
        )
        if (
            plan.state.pendingOperationIds.isNotEmpty() ||
            plan.state.rejected.isNotEmpty() ||
            plan.existing.values.any { it.status == "rejected" }
        ) {
            require(serverControls.isEmpty()) { "Server snapshot contains unresolved causal operations" }
            val hasRejected = plan.existing.values.any { it.status == "rejected" }
            applySnapshotMerge(
                store = store,
                events = events,
                controls = controls,
                knownControls = plan.requests.associateBy { it.marker.operation.operationId },
                knownReceipts = plan.receipts.associateBy { it.requestDigest },
                existing = plan.existing,
                precomputedState = if (hasRejected) null else plan.state,
            )
            return
        }
        val requests = plan.requests.associateBy { it.marker.operation.operationId }
        val receipts = plan.receipts.associateBy { it.requestDigest }
        controls.forEach { (request, receipt) ->
            val previous = requests[request.marker.operation.operationId]
            require(previous == null || previous.digest == request.digest) { "Snapshot control changed" }
            if (previous == null) store.saveControl(request)
            if (receipt != null) {
                val previousReceipt = receipts[request.digest]
                require(previousReceipt == null || previousReceipt == receipt) { "Snapshot receipt changed" }
                if (previousReceipt == null) store.saveControlReceipt(request, receipt)
            }
        }
        val persisted = plan.combined.associateBy { it.decoded.operationId }.toMutableMap()
        events.forEach { event ->
            val old = plan.existing[event.decoded.operationId]
            if (old == null) {
                val barrier = event.decoded.payload.let {
                    it is ClearHistory ||
                        it is aniyomi.domain.sync.causal.AliasEdition ||
                        it is aniyomi.domain.sync.causal.AliasItem
                }
                if (
                    !barrier &&
                    event.status == "applied" &&
                    event.decoded.operationId in plan.state.appliedOperationIds
                ) {
                    store.insertReviewed(event)
                } else {
                    store.insert(event.operation, event.originalHash)
                    val status = if (event.status == "rejected") "rejected" else "pending"
                    if (status == "rejected") store.status(event.decoded.operationId, status)
                    persisted[event.decoded.operationId] = event.copy(status = status)
                }
            } else if (old.decoded.payload !is RedactedActivity && event.decoded.payload is RedactedActivity) {
                store.redact(event.operation)
                store.hold(event.decoded.operationId)
                persisted[event.decoded.operationId] = event.copy(status = old.status)
            }
            failpoint(PersistencePoint.EVENT)
        }
        val merged = persisted.values.toList()
        val projected = rebuild(store, plan.state, merged, prevalidatedBindings = validatedBindings)
        this.controls.redact(store, snapshot = projected, events = merged)
    }

    fun state(store: SyncStore): SyncState =
        store.cachedFullState() ?: state(store.events(), controls.cancelledIds(store)).also(store::rememberFullState)

    fun state(events: List<Event>, cancelledOperationIds: Set<String>): SyncState = reduce(
        events,
        cancelledOperationIds,
    )

    fun conflictSummary(store: SyncStore, migrationReviewCount: Int): StackConflictSummary =
        conflictSummary(store, state(store), migrationReviewCount)

    fun conflictSummary(store: SyncStore, state: SyncState, migrationReviewCount: Int): StackConflictSummary =
        materializer.conflictSummary(store, state, migrationReviewCount)

    fun migrationContextReplay(store: SyncStore): MigrationContextReplay {
        val cancelled = controls.cancelledIds(store)
        return MigrationContextReplay(store.events()) { events ->
            val ids = events.mapTo(hashSetOf()) { it.decoded.operationId }
            reduce(events, cancelled.intersect(ids))
        }
    }

    private fun decisionState(store: SyncStore, context: Map<String, Long>, snapshot: SyncState): SyncState {
        val receipts = snapshot.pendingOperationIds + snapshot.rejected.keys
        if (store.checkpoints() == context) {
            val cached = store.cachedFullState()
            if (cached != null &&
                (cached.pendingOperationIds + cached.rejected.keys) == receipts &&
                receipts.none { it in cached.appliedOperationIds }
            ) {
                return cached
            }
        }
        val events = store.events()
        require(events.filter { it.decoded.operationId in receipts }.none { it.status == "applied" }) {
            "Preview receipt became applied"
        }
        // Unapplied receipts are visible in the preview without belonging to an accepted causal prefix.
        val observed = events.filter {
            it.decoded.sequence <= (context[it.decoded.deviceId] ?: 0L) ||
                it.decoded.operationId in receipts
        }
        val ids = observed.map { it.decoded.operationId }.toSet()
        return reduce(observed, controls.cancelledIds(store).intersect(ids))
    }

    internal fun cancelledIds(store: SyncStore): Set<String> = controls.cancelledIds(store)

    fun cancelledIds(
        requests: List<PrivacyControlRequest>,
        confirmed: List<PrivacyControlReceipt>,
    ): Set<String> = controls.cancelledIds(requests, confirmed)

    private fun reduce(events: List<Event>, cancelledOperationIds: Set<String>): SyncState {
        val state = SyncReducer.reduce(
            events.filter { it.status != "rejected" }.map { it.decoded },
            cancelledOperationIds,
        )
        val rejected = events.filter { it.status == "rejected" }.associate {
            it.decoded.operationId to "durable-rejection"
        }
        return state.copy(rejected = state.rejected + rejected)
    }

    fun acknowledge(store: SyncStore, receipt: DurableReceipt) {
        require(
            receipt.collectionId == scope.collectionId &&
                receipt.stack == stack &&
                receipt.dataEpoch == scope.dataEpoch,
        )
        val event = requireNotNull(store.eventById(receipt.operationId))
        require(event.decoded.deviceId == scope.deviceId) { "Receipt belongs to another device" }
        require(event.originalHash == receipt.operationHash) { "Wrong receipt hash" }
        require(receipt.operationId in state(store).appliedOperationIds) { "Cannot acknowledge unapplied operation" }
        require(controlAccountId == null || store.held().none { it.operationId == receipt.operationId }) {
            "Suppressed operation requires a verified privacy control receipt"
        }
        store.acknowledge(receipt)
        failpoint(PersistencePoint.ACK)
    }

    fun confirmOrdinaryPublication(store: SyncStore, stored: StoredOperation) {
        val operation = stored.operation
        require(
            operation.collectionId == scope.collectionId &&
                operation.stack == stack &&
                operation.dataEpoch == scope.dataEpoch &&
                operation.deviceId == scope.deviceId,
        )
        require(store.matchesAppliedPublication(stored)) { "Publication is held or was not applied locally" }
        store.acknowledge(
            DurableReceipt(scope.collectionId, stack, scope.dataEpoch, operation.operationId, stored.hash),
        )
        failpoint(PersistencePoint.ACK)
    }

    fun privacyPreparation(
        store: SyncStore,
        deliveryOnly: Boolean,
        hasLocalEvents: () -> Boolean,
        captureReplay: Boolean,
        revision: () -> Long,
        historyGeneration: Long,
        rows: () -> List<OpeningPayload>,
    ): PrivacyPreparation = controls.privacyPreparation(
        store,
        deliveryOnly,
        hasLocalEvents,
        captureReplay,
        revision,
        historyGeneration,
        rows,
    )

    fun commitPreparedPrivacy(
        store: SyncStore,
        requests: List<PrivacyControlRequest>,
        deliveryOnly: Boolean,
    ): List<PrivacyControlRequest> = controls.commitPreparedPrivacy(store, requests, deliveryOnly)

    fun reconcilePrivacy(
        store: SyncStore,
        request: PrivacyControlRequest,
        receipt: PrivacyControlReceipt,
        allowDeliveredOwnSuppression: Boolean = false,
    ) = controls.reconcilePrivacy(store, request, receipt, allowDeliveredOwnSuppression)

    fun reconcileServerPrivacy(
        store: SyncStore,
        request: PrivacyControlRequest,
        confirmation: ServerPrivacyConfirmation,
        allowDeliveredOwnSuppression: Boolean = false,
    ) = controls.reconcileServerPrivacy(store, request, confirmation, allowDeliveredOwnSuppression)

    fun reconcileServerPrivacyBatch(
        store: SyncStore,
        controls: List<Pair<PrivacyControlRequest, ServerPrivacyConfirmation>>,
        allowDeliveredOwnSuppression: Boolean = false,
    ) = this.controls.reconcileServerPrivacyBatch(store, controls, allowDeliveredOwnSuppression)

    private fun operation(
        payload: Payload,
        context: Map<String, Long>,
        basis: Set<String>,
        sequence: Long,
        id: String,
    ) = Operation(scope.collectionId, stack, scope.dataEpoch, scope.deviceId, sequence, id, payload, context, basis)

    fun refresh(
        store: SyncStore,
        useCachedState: Boolean = false,
        snapshot: SyncState? = null,
        events: List<Event>? = null,
        reviewedBindings: List<Binding>? = null,
    ): SyncState = rebuild(
        store,
        snapshot = snapshot ?: if (useCachedState) store.cachedFullState() else null,
        events = events ?: store.events(),
        reviewedBindings = reviewedBindings,
    )

    private fun rebuild(
        store: SyncStore,
        snapshot: SyncState? = null,
        events: List<Event> = store.events(),
        reviewedBindings: List<Binding>? = null,
        indexedProjection: Boolean = false,
        capturedBindings: List<Binding>? = null,
        prevalidatedBindings: LocalProjectionMaterializer.ValidatedBindings? = null,
    ): SyncState = materializer.rebuild(
        store,
        snapshot,
        events,
        reviewedBindings,
        indexedProjection,
        capturedBindings,
        prevalidatedBindings,
    )

    private fun valid(store: SyncStore, binding: Binding): Boolean = materializer.valid(store, binding)

    private fun fingerprint(url: String) = ItemKey("fingerprint", url).urlHash
}
