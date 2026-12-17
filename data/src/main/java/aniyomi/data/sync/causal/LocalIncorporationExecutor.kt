package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RemoteLibraryMaterialization
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import aniyomi.domain.sync.causal.trailingSlashAlternate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

internal val PREFERRED_EDITION_DECLARATION: Comparator<DeclareEdition> =
    compareBy<DeclareEdition>({ it.name.isBlank() }, { it.name }, { it.sourceName })

internal class LocalIncorporationExecutor(
    private val scope: SyncScope,
    private val stack: Stack,
    private val engine: DurableSyncEngine,
    private val planner: LocalIncorporationPlanner,
    private val omitProgressForSource: (Long) -> Boolean = planner.omitProgressForSource,
) {
    private val importSource = LocalIncorporationPlanner.importSource(scope, stack)

    private val batch = LocalIncorporationBatch(scope, stack, engine, planner)

    private fun decisionId(id: String) = identityHash("local-incorporation-decision", id)
    private fun seasonReceipt(season: IncorporationSeason) = "season:${identityHash(season.toString())}"
    private fun categoryOrderReceipt(order: List<String>) = "category-order:${identityHash(order.toString())}"

    fun start(
        store: SyncStore,
        local: IncorporationStore,
        preview: LocalIncorporationPreview,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob {
        val (plan, previousJobs) = planner.buildStartPlan(store, local, preview, isCurrent = isCurrent)
        val completeOnStart = plan.units.isEmpty()
        val storedPlan = if (completeOnStart) {
            plan.copy(
                seasons = emptyList(),
                categoryOrders = emptyList(),
                snapshots = emptyList(),
                categorySnapshots = emptyList(),
                seasonOrders = emptyList(),
            )
        } else {
            plan
        }
        val job = IncorporationStoredJob(
            UUID.randomUUID().toString(),
            Json.encodeToString(storedPlan),
            planner.revisionFingerprint(local),
            0,
            plan.units.size,
            if (completeOnStart) LocalIncorporationStatus.COMPLETE.name else LocalIncorporationStatus.RUNNING.name,
        )
        previousJobs.forEach { old ->
            val previousPlan = Json.decodeFromString<IncorporationPlan>(old.plan)
            local.saveJob(
                old.copy(
                    plan = Json.encodeToString(
                        previousPlan.copy(
                            seasons = emptyList(),
                            categoryOrders = emptyList(),
                            snapshots = emptyList(),
                            categorySnapshots = emptyList(),
                            seasonOrders = emptyList(),
                        ),
                    ),
                    status = "SUPERSEDED",
                ),
            )
        }
        local.saveJob(job)
        check(isCurrent()) { "Incorporation context expired" }
        return result(job, plan.automaticRestore)
    }

    fun jobs(local: IncorporationStore): List<LocalIncorporationJob> = local.jobs().map { stored ->
        val automatic = stored.status != LocalIncorporationStatus.COMPLETE.name &&
            stored.plan.isNotEmpty() &&
            runCatching { Json.decodeFromString<IncorporationPlan>(stored.plan).automaticRestore }.getOrDefault(false)
        result(stored, automatic)
    }

    fun resume(
        store: SyncStore,
        local: IncorporationStore,
        id: String,
        batchSize: Int,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob {
        require(batchSize > 0)
        local.assertScopeOwnership()
        require(!local.hasPendingBackupImport()) { "Finish or resolve the pending backup import first" }
        check(isCurrent()) { "Incorporation context expired" }
        var job = requireNotNull(local.job(id) ?: local.jobs().singleOrNull { it.id == id }) {
            "Unknown incorporation job"
        }
        if (job.status != LocalIncorporationStatus.RUNNING.name) {
            val auto = runCatching {
                Json.decodeFromString<IncorporationPlan>(job.plan).automaticRestore
            }.getOrDefault(false)
            return result(job, auto)
        }
        var planRevision = local.planRevision(id)
        var plan = Json.decodeFromString<IncorporationPlan>(job.plan)
        val remoteOnly = plan.snapshots.isEmpty() &&
            plan.categorySnapshots.isEmpty() &&
            plan.categoryOrders.isEmpty() &&
            plan.seasons.isEmpty() &&
            plan.seasonOrders.isEmpty() &&
            plan.units.all { it.kind == "edition" }
        val indexed = remoteOnly && plan.units.drop(job.completed).all { store.reviewedProjection.ready(it.id) }
        val expected = planner.revisionFingerprint(local)
        if (job.expected != expected) {
            val stalePlan = plan.copy(
                snapshots = plan.snapshots.map { frozen ->
                    if (frozen.title.items.any { it.history != null }) {
                        frozen.copy(
                            title = frozen.title.copy(items = frozen.title.items.map { it.copy(history = null) }),
                        )
                    } else {
                        frozen
                    }
                },
            )
            job = job.copy(plan = Json.encodeToString(stalePlan), status = LocalIncorporationStatus.STALE.name)
            local.saveJob(job)
            return result(job, plan.automaticRestore)
        }
        var snapshots = plan.snapshots.toMutableList()
        var snapshotIndicesByEdition = indexSnapshotsByEdition(snapshots)
        var categorySnapshotsByStableId = plan.categorySnapshots.groupBy { it.stableId }
        val clearedEditions = HashSet<String>()
        var planDirty = false
        fun clearEditionHistoryInMemory(editionId: String) {
            val indices = snapshotIndicesByEdition[editionId] ?: return
            for (idx in indices) {
                val frozen = snapshots[idx]
                if (frozen.title.items.any { it.history != null }) {
                    snapshots[idx] = frozen.copy(
                        title = frozen.title.copy(items = frozen.title.items.map { it.copy(history = null) }),
                    )
                    planDirty = true
                }
            }
        }
        fun flushDirtyPlan() {
            if (!planDirty) return
            plan = plan.copy(snapshots = snapshots.toList())
            job = job.copy(plan = Json.encodeToString(plan))
            local.saveJob(job)
            planRevision = local.planRevision(id)
            planDirty = false
        }
        val batch = if (plan.automaticRestore && !indexed) 1 else batchSize
        val stateCache = IncorporationStateCache()
        var normalExit = false
        try {
            repeat(minOf(batch, job.total - job.completed)) {
                check(isCurrent()) { "Incorporation context expired" }
                store.deferProjection = false
                store.deferSeasons = false
                store.projectionEditions = null
                val unit = plan.units[job.completed]
                when (unit.kind) {
                    "category" -> category(
                        store,
                        local,
                        categorySnapshotsByStableId[unit.id].orEmpty(),
                        unit.id,
                        job.id,
                    )
                    "category-order" -> categoryOrder(store, local, plan, unit.id.toInt(), job.id)
                    "edition" -> incorporate(
                        store,
                        local,
                        unit.id,
                        plan,
                        snapshotIndicesByEdition[unit.id]?.map { snapshots[it] }.orEmpty(),
                        job.id,
                        isCurrent,
                        stateCache,
                    )
                    "season" -> season(store, local, plan, unit.id.toInt(), job.id)
                    "season-order" -> seasonOrder(store, local, plan, unit.id.toInt(), job.id)
                    else -> error("Unknown incorporation unit")
                }
                val savedPlan = if (planRevision == null || local.planRevision(id) != planRevision) {
                    requireNotNull(local.job(id)) { "Unknown incorporation job" }.plan
                } else {
                    job.plan
                }
                if (savedPlan != job.plan) {
                    val decoded = Json.decodeFromString<IncorporationPlan>(savedPlan)
                    plan = decoded
                    snapshots = decoded.snapshots.toMutableList()
                    snapshotIndicesByEdition = indexSnapshotsByEdition(snapshots)
                    categorySnapshotsByStableId = decoded.categorySnapshots.groupBy { it.stableId }
                    job = job.copy(plan = savedPlan)
                    planDirty = false
                    clearedEditions.forEach(::clearEditionHistoryInMemory)
                }
                if (unit.kind == "edition") {
                    clearedEditions += unit.id
                    clearEditionHistoryInMemory(unit.id)
                }
                val completedNow = job.completed + 1
                val isComplete = completedNow == job.total
                if (isComplete) {
                    plan = plan.copy(
                        seasons = emptyList(),
                        categoryOrders = emptyList(),
                        snapshots = emptyList(),
                        categorySnapshots = emptyList(),
                        seasonOrders = emptyList(),
                    )
                    job = job.copy(
                        plan = Json.encodeToString(plan),
                        completed = completedNow,
                        expected = planner.revisionFingerprint(local),
                        status = LocalIncorporationStatus.COMPLETE.name,
                    )
                    local.saveJob(job)
                    planRevision = local.planRevision(id)
                    planDirty = false
                } else {
                    job = job.copy(
                        completed = completedNow,
                        expected = planner.revisionFingerprint(local),
                    )
                    local.saveJobProgress(job)
                }
                check(isCurrent()) { "Incorporation context expired" }
            }
            flushDirtyPlan()
            normalExit = true
        } finally {
            if (!normalExit && planDirty) {
                runCatching { flushDirtyPlan() }
            }
        }
        return result(job, plan.automaticRestore)
    }

    private fun indexSnapshotsByEdition(
        snapshots: List<IncorporationFrozenTitle>,
    ): Map<String, MutableList<Int>> {
        val byEdition = HashMap<String, MutableList<Int>>(snapshots.size * 2)
        snapshots.forEachIndexed { index, frozen ->
            byEdition.getOrPut(planner.key(frozen.title).id) { mutableListOf() }.add(index)
        }
        return byEdition
    }

    private fun result(job: IncorporationStoredJob, automaticRestore: Boolean = false) = LocalIncorporationJob(
        job.id,
        scope,
        stack,
        job.completed,
        job.total,
        LocalIncorporationStatus.valueOf(job.status),
        if (job.status == LocalIncorporationStatus.STALE.name) "Library changed; review a new preview" else null,
        automaticRestore = automaticRestore,
    )

    fun author(store: SyncStore, payload: Payload, id: String): StoredOperation {
        val operationId = identityHash("local-incorporation-operation", id)
        val existing = store.eventById(operationId)?.operation
        if (existing != null) {
            val operation = existing.operation
            require(
                operation.operationId == operationId &&
                    operation.payload == payload &&
                    operation.origin == Origin.IMPORT,
            )
            return existing
        }
        return engine.author(store, payload, emptySet(), Origin.IMPORT, operationId)
    }

    private fun category(
        store: SyncStore,
        local: IncorporationStore,
        frozenCategories: List<IncorporationFrozenCategory>,
        stableId: String,
        job: String,
    ) {
        if (frozenCategories.isEmpty()) return
        store.deferProjection = true
        val snapshot = engine.state(store)
        val catsById = local.categories().associateBy { it.id }
        val events = store.events()
        val representedCache = RepresentedCache()
        val declared = events.any { (it.decoded.payload as? CreateCategory)?.categoryId == stableId }
        val bindings = store.categoryBindings()
        frozenCategories.forEach { category ->
            val current = local.generation("category", category.localId) == category.generation
            if (current) {
                val retiredId = category.retiredLocalId
                if (retiredId != null && retiredId != category.localId) {
                    local.mergeAndDeleteCategory(retiredId, category.localId)
                    if (store.categoryBindings()[stableId] != category.localId) {
                        store.bindCategory(stableId, category.localId)
                    }
                } else if (bindings[stableId] != category.localId) {
                    store.bindCategory(stableId, category.localId)
                }
            }
            val liveName = if (current) catsById[category.localId]?.name ?: category.name else category.name
            if (!declared) {
                author(store, CreateCategory(stableId, liveName), "$job:category:$stableId:$liveName")
            } else {
                val nameField = FieldRef(Field.CATEGORY_NAME, categoryId = stableId)
                val nameValue = Value.TextValue(liveName)
                if (!planner.represented(snapshot, nameField, nameValue, events, representedCache)) {
                    decision(store, job, "$stableId:category-name:$liveName", nameField, nameValue)
                }
                val deletedField = FieldRef(Field.CATEGORY_DELETED, categoryId = stableId)
                val deletedValue = Value.BooleanValue(false)
                if (!planner.represented(snapshot, deletedField, deletedValue, events, representedCache)) {
                    decision(store, job, "$stableId:category-presence", deletedField, deletedValue)
                }
            }
            if (current) local.complete("category:$stableId", category.localId, "category")
        }
        store.deferProjection = false
        engine.refresh(store)
    }

    private fun categoryOrder(
        store: SyncStore,
        local: IncorporationStore,
        plan: IncorporationPlan,
        index: Int,
        job: String,
    ) {
        val order = plan.categoryOrders[index]
        store.deferProjection = true
        decision(store, job, "category-order:$order", FieldRef(Field.CATEGORY_ORDER), Value.IdsValue(order))
        store.deferProjection = false
        store.deferSeasons = true
        store.projectionEditions = emptySet()
        engine.refresh(store)
        local.complete(categoryOrderReceipt(order), -1, "work")
    }

    private fun decision(
        store: SyncStore,
        job: String,
        id: String,
        field: FieldRef,
        value: Value,
    ): StoredOperation {
        val state = engine.state(store)
        val canonical = planner.normalizedField(state, field)
        val choice = planner.normalizedValue(state, field, value)
        val observation = decisionId("$job:$id")
        return author(
            store,
            ImportDecision(importSource, observation, emptySet(), canonical, choice),
            "$job:decision:$id",
        )
    }

    fun materializeRemote(
        store: SyncStore,
        local: IncorporationStore,
        batchSize: Int,
        isCurrent: () -> Boolean,
    ): RemoteLibraryMaterialization {
        require(batchSize in 1..32)
        check(isCurrent()) { "Remote materialization context expired" }
        local.assertScopeOwnership()
        if (!local.approved()) return RemoteLibraryMaterialization(0, complete = false, requiresReview = true)
        if (local.hasPendingBackupImport() || store.hasUnconfirmedPublication(store.lastPublicationSequence())) {
            return RemoteLibraryMaterialization(0, complete = false, requiresReview = false)
        }
        if (store.hasUnconfirmedControls()) {
            return RemoteLibraryMaterialization(0, complete = false)
        }
        // Read-only receivers need a writer row for detached catalog export and reattachment.
        store.sequence()
        val token = local.invalidationToken()
        val lastMaterialized = store.materializedRemoteRevision()
        if (lastMaterialized == token) {
            check(isCurrent()) { "Remote materialization context expired" }
            return RemoteLibraryMaterialization(0, complete = true, requiresReview = false)
        }
        var snapshot = engine.state(store)
        if (snapshot.pendingOperationIds.isNotEmpty()) return RemoteLibraryMaterialization(0, complete = false)
        if (reconcileTrailingSlashAliases(store, snapshot)) {
            snapshot = engine.state(store)
            if (snapshot.pendingOperationIds.isNotEmpty()) return RemoteLibraryMaterialization(0, complete = false)
        }
        val cachedEvents = lazy { store.events() }
        val bound = engine.boundEditionIds(store, snapshot)
        val retained = (store.bindings().filter { it.kind == "edition" }.map { it.stableId } + local.receiptIds())
            .mapTo(mutableSetOf()) { snapshot.editionAliases[it] ?: it }
        val declarations = snapshot.editions.values.flatten().map { it.value }
            .groupBy { snapshot.editionAliases[it.key.id] ?: it.key.id }.toSortedMap()
        val organization = snapshot.organization
        val blockedCategories = organization.pendingCategoryIds + organization.categoryConflicts.keys
        val blockedOrganization = organization.registers.filter { (field, register) ->
            register.conflictId != null ||
                field.kind == Field.MEMBERSHIP &&
                field.categoryId in blockedCategories &&
                register.candidates.any { (it.value as? Value.BooleanValue)?.value == true } ||
                field.kind == Field.SEASON_PARENT &&
                (register.value as? Value.SeasonParentValue)?.parentId?.let {
                    it in organization.pendingSeasonParents
                } == true
        }.keys.mapNotNull { it.editionId } + organization.seasonCycles.flatten()
        val blocked = (
            snapshot.blockedEditions + snapshot.registers.filterValues { it.conflictId != null }
                .keys.mapNotNull { it.editionId } + blockedOrganization
            ).mapTo(mutableSetOf()) { snapshot.editionAliases[it] ?: it }
        var applied = 0
        var editionsCreated = 0
        var examined = 0
        var remaining = false
        var review = false
        var omittedAnyProgress = false
        val omitCache = HashMap<Long, Boolean>()
        val omitProgress: (Long) -> Boolean = { sourceId ->
            omitCache.getOrPut(sourceId) { omitProgressForSource(sourceId) }
        }
        val stateCache = IncorporationStateCache()
        val personalItems = stateCache.personalStateItemReferences(snapshot)
        val allBindings = store.bindings()
        val boundEditionsByCanonical = allBindings
            .filter { it.kind == "edition" && it.localId != null }
            .groupBy { snapshot.editionAliases[it.stableId] ?: it.stableId }
        val activeItemBindings = allBindings.filter { it.kind == "item" && it.localId != null }
        val retainedItemIds = allBindings.filter { it.kind == "item" }.mapTo(mutableSetOf()) { it.stableId }
        val boundItemIds = activeItemBindings.mapTo(mutableSetOf()) { it.stableId }
        val boundLocalItemIds = activeItemBindings.mapNotNullTo(mutableSetOf()) { it.localId }
        val itemsByEdition = stateCache.itemsByEdition(snapshot)
        for ((canonical, editions) in declarations) {
            check(isCurrent()) { "Remote materialization context expired" }
            if (canonical in bound) {
                val boundBindings = boundEditionsByCanonical[canonical].orEmpty()
                for (editionBinding in boundBindings) {
                    val parentLocalId = editionBinding.localId ?: continue
                    val localEdition = store.edition(parentLocalId) ?: continue
                    val editionKey = EditionKey(scope.collectionId, stack, localEdition.source, localEdition.url)
                    if (editionBinding.stableId != editionKey.id) continue
                    val editionItems = itemsByEdition[editionBinding.stableId].orEmpty().filter { item ->
                        val canonicalItem = snapshot.itemAliases[item.key.id] ?: item.key.id
                        item.key.id !in boundItemIds && canonicalItem in personalItems
                    }
                    if (editionItems.isEmpty()) continue
                    if (omitProgress(localEdition.source)) {
                        omittedAnyProgress = true
                        continue
                    }
                    val preloadedItems = local.findItems(parentLocalId)
                    fun lookupLocalItem(url: String): Long? =
                        if (preloadedItems != null) preloadedItems[url] else local.findItem(parentLocalId, url)
                    val matchedLocalIds = mutableSetOf<Long>()
                    val exactMatches = mutableListOf<Triple<ItemKey, Long, Boolean>>()
                    val unmatchedItems = mutableListOf<DeclareItem>()
                    editionItems.forEach { item ->
                        val existingLocalId = lookupLocalItem(item.key.url)
                        if (existingLocalId != null) {
                            if (existingLocalId !in boundLocalItemIds && matchedLocalIds.add(existingLocalId)) {
                                exactMatches += Triple(item.key, existingLocalId, false)
                            }
                        } else {
                            unmatchedItems += item
                        }
                    }
                    val fallbackMatches = mutableListOf<Triple<ItemKey, Long, Boolean>>()
                    val stillUnmatched = mutableListOf<DeclareItem>()
                    unmatchedItems.forEach { item ->
                        val altUrl = trailingSlashAlternate(item.key.url)
                        val altLocalId = altUrl?.let(::lookupLocalItem)
                        if (altLocalId != null &&
                            altLocalId !in boundLocalItemIds &&
                            altLocalId !in matchedLocalIds &&
                            lookupLocalItem(item.key.url) == null
                        ) {
                            matchedLocalIds += altLocalId
                            fallbackMatches += Triple(item.key, altLocalId, true)
                        } else {
                            stillUnmatched += item
                        }
                    }
                    val unboundMatches = exactMatches + fallbackMatches
                    // Only materialize never-bound sparse items on uninitialized remote-stub titles (CAT-02).
                    val isRemoteStubOnly = !local.isTitleInitialized(parentLocalId) &&
                        preloadedItems != null &&
                        preloadedItems.values.all { it in boundLocalItemIds }
                    val toMaterialize = if (stillUnmatched.isNotEmpty() && isRemoteStubOnly) {
                        stillUnmatched.filter { it.key.id !in retainedItemIds }
                    } else {
                        emptyList()
                    }
                    if (unboundMatches.isEmpty() && toMaterialize.isEmpty()) continue
                    if (examined == batchSize) {
                        remaining = true
                        break
                    }
                    examined++
                    val outcome = engine.bindReviewedRemoteBatch(
                        store,
                        { check(isCurrent()) { "Remote materialization context expired" } },
                        editionKey,
                        precomputedSnapshot = snapshot,
                        precomputedEvents = cachedEvents.value,
                    ) { batch ->
                        var boundAny = false
                        val createdReceipts = mutableListOf<Pair<String, Long>>()
                        unboundMatches.forEach { (itemKey, localItemId, needsAlign) ->
                            val retainedItem = store.binding("item", itemKey.id)
                            if (retainedItem?.localId == null || retainedItem.localId == localItemId) {
                                if (needsAlign) {
                                    if (local.findItem(parentLocalId, itemKey.url) != null) return@forEach
                                    local.alignItemUrl(localItemId, itemKey.url)
                                }
                                batch.bindItem(itemKey, localItemId)
                                retainedItemIds += itemKey.id
                                boundItemIds += itemKey.id
                                boundLocalItemIds += localItemId
                                boundAny = true
                            }
                        }
                        if (toMaterialize.isNotEmpty()) {
                            val itemsToCreate = toMaterialize.filter {
                                store.binding("item", it.key.id) == null
                            }
                            if (itemsToCreate.isNotEmpty()) {
                                val createdByUrl = local.materializeItems(parentLocalId, itemsToCreate)
                                itemsToCreate.forEach { item ->
                                    val localItemId = requireNotNull(createdByUrl[item.key.url])
                                    batch.bindItem(item.key, localItemId)
                                    retainedItemIds += item.key.id
                                    boundItemIds += item.key.id
                                    boundLocalItemIds += localItemId
                                    createdReceipts += item.key.id to localItemId
                                    boundAny = true
                                }
                            }
                        }
                        boundAny to createdReceipts
                    }
                    if (outcome != null) {
                        if (outcome.second.isNotEmpty()) local.completeBatch("item", outcome.second)
                        if (outcome.first) applied++
                    }
                }
                if (remaining) break
                continue
            }
            val keys = editions.map { it.key }.distinct()
            val declaration = editions.minWith(PREFERRED_EDITION_DECLARATION)
            if (canonical in retained ||
                canonical in blocked ||
                keys.size != 1 ||
                !planner.valid(declaration.key, declaration.name)
            ) {
                review = true
                continue
            }
            if (examined == batchSize) {
                remaining = true
                break
            }
            examined++
            val altEditionKey = trailingSlashAlternate(declaration.key.url)?.let { declaration.key.copy(url = it) }
            val exactId = local.findEdition(declaration.key)
            val altId = altEditionKey?.let(local::findEdition)
            if (exactId != null && altId != null) {
                review = true
                continue
            }
            val alignFromLocalId = when {
                exactId != null -> {
                    if (!local.isUntouchedBrowseStub(exactId)) {
                        review = true
                        continue
                    }
                    null
                }
                altId != null -> {
                    if (!local.isUntouchedBrowseStub(altId)) {
                        review = true
                        continue
                    }
                    altId
                }
                else -> null
            }
            if (!incorporateRemote(
                    store,
                    local,
                    declaration.key.id,
                    sparseItems = true,
                    isCurrent = isCurrent,
                    precomputedSnapshot = snapshot,
                    precomputedEvents = cachedEvents.value,
                    alignFromLocalId = alignFromLocalId,
                    boundLocalItemIds = boundLocalItemIds,
                    boundItemIds = boundItemIds,
                    omitProgress = omitProgress,
                    onOmittedProgress = { omittedAnyProgress = true },
                    stateCache = stateCache,
                )
            ) {
                return RemoteLibraryMaterialization(
                    applied,
                    complete = false,
                    requiresReview = review,
                    editionsCreated = editionsCreated,
                )
            }
            applied++
            editionsCreated++
        }
        check(isCurrent()) { "Remote materialization context expired" }
        val complete = !remaining && !review
        if (complete && !omittedAnyProgress) {
            val completedToken = local.invalidationToken()
            store.rememberMaterializedRemoteRevision(completedToken)
        }
        return RemoteLibraryMaterialization(
            applied,
            complete,
            requiresReview = review,
            editionsCreated = editionsCreated,
        )
    }

    private fun reconcileTrailingSlashAliases(store: SyncStore, snapshot: SyncState): Boolean {
        val candidateItemPairs = mutableListOf<Pair<Pair<ItemKey, Set<String>>, Pair<ItemKey, Set<String>>>>()
        val itemsByEdition = HashMap<String, MutableMap<String, Pair<ItemKey, MutableSet<String>>>>()
        for (candidates in snapshot.items.values) {
            for (candidate in candidates) {
                val key = candidate.value.key
                val byUrl = itemsByEdition.getOrPut(key.editionId) { LinkedHashMap() }
                byUrl.getOrPut(key.url) { key to linkedSetOf() }.second.addAll(candidate.provenance)
            }
        }
        for (byUrl in itemsByEdition.values) {
            for ((url, entry) in byUrl) {
                if (!url.endsWith('/')) continue
                val trimmedUrl = trailingSlashAlternate(url) ?: continue
                val trimmed = byUrl[trimmedUrl] ?: continue
                val canonFrom = snapshot.itemAliases[entry.first.id] ?: entry.first.id
                val canonTo = snapshot.itemAliases[trimmed.first.id] ?: trimmed.first.id
                if (canonFrom != canonTo) {
                    candidateItemPairs += (entry.first to entry.second) to (trimmed.first to trimmed.second)
                }
            }
        }
        val candidateEditionPairs = mutableListOf<Pair<Pair<EditionKey, Set<String>>, Pair<EditionKey, Set<String>>>>()
        val editionsBySource = HashMap<Long, MutableMap<String, Pair<EditionKey, MutableSet<String>>>>()
        for (candidates in snapshot.editions.values) {
            for (candidate in candidates) {
                val key = candidate.value.key
                if (key.collectionId != scope.collectionId || key.stack != stack) continue
                val byUrl = editionsBySource.getOrPut(key.sourceId) { LinkedHashMap() }
                byUrl.getOrPut(key.url) { key to linkedSetOf() }.second.addAll(candidate.provenance)
            }
        }
        for (byUrl in editionsBySource.values) {
            for ((url, entry) in byUrl) {
                if (!url.endsWith('/')) continue
                val trimmedUrl = trailingSlashAlternate(url) ?: continue
                val trimmed = byUrl[trimmedUrl] ?: continue
                val canonFrom = snapshot.editionAliases[entry.first.id] ?: entry.first.id
                val canonTo = snapshot.editionAliases[trimmed.first.id] ?: trimmed.first.id
                if (canonFrom != canonTo) {
                    candidateEditionPairs += (entry.first to entry.second) to (trimmed.first to trimmed.second)
                }
            }
        }
        if (candidateItemPairs.isEmpty() && candidateEditionPairs.isEmpty()) return false
        val provenanceIds = buildSet {
            candidateItemPairs.forEach { (from, to) ->
                addAll(from.second)
                addAll(to.second)
            }
            candidateEditionPairs.forEach { (from, to) ->
                addAll(from.second)
                addAll(to.second)
            }
        }
        val eventsById = if (store is BulkSyncStore) {
            store.eventsByIds(provenanceIds)
        } else {
            provenanceIds.mapNotNull { id -> store.eventById(id)?.let { id to it } }.toMap()
        }
        fun areConcurrent(leftIds: Set<String>, rightIds: Set<String>): Boolean {
            val leftOps = leftIds.mapNotNull { eventsById[it]?.decoded }
            val rightOps = rightIds.mapNotNull { eventsById[it]?.decoded }
            return leftOps.any { left ->
                rightOps.any { right ->
                    left.deviceId != right.deviceId &&
                        (left.context[right.deviceId] ?: 0L) < right.sequence &&
                        (right.context[left.deviceId] ?: 0L) < left.sequence
                }
            }
        }
        var authoredAny = false
        for ((from, to) in candidateEditionPairs) {
            if (!areConcurrent(from.second, to.second)) continue
            val opId = identityHash("trailing-slash-alias-edition", scope.deviceId, from.first.id, to.first.id)
            if (store.eventById(opId) != null) continue
            val evidence = identityHash("trailing-slash-edition", from.first.id, to.first.id)
            engine.author(store, AliasEdition(from.first, to.first, evidence), emptySet(), Origin.LOCAL_PUBLIC, opId)
            authoredAny = true
        }
        for ((from, to) in candidateItemPairs) {
            if (!areConcurrent(from.second, to.second)) continue
            val opId = identityHash("trailing-slash-alias-item", scope.deviceId, from.first.id, to.first.id)
            if (store.eventById(opId) != null) continue
            val evidence = identityHash("trailing-slash-item", from.first.id, to.first.id)
            engine.author(store, AliasItem(from.first, to.first, evidence), emptySet(), Origin.LOCAL_PUBLIC, opId)
            authoredAny = true
        }
        return authoredAny
    }

    private fun incorporateRemote(
        store: SyncStore,
        local: IncorporationStore,
        stableId: String,
        sparseItems: Boolean,
        isCurrent: () -> Boolean,
        precomputedSnapshot: SyncState? = null,
        precomputedEvents: List<Event>? = null,
        alignFromLocalId: Long? = null,
        boundLocalItemIds: MutableSet<Long>? = null,
        boundItemIds: MutableSet<String>? = null,
        omitProgress: (Long) -> Boolean = omitProgressForSource,
        onOmittedProgress: () -> Unit = {},
        stateCache: IncorporationStateCache = IncorporationStateCache(),
    ): Boolean {
        val indexed = store.reviewedProjection.takeIf { it.ready(stableId) }?.events(stableId)
        val declaration = indexed?.mapNotNull { it.payload as? DeclareEdition }
            ?.filter { it.key.id == stableId }?.minWithOrNull(PREFERRED_EDITION_DECLARATION)
            ?: (precomputedSnapshot ?: engine.state(store)).editions.values.flatten().map { it.value }
                .filter { it.key.id == stableId }.minWithOrNull(PREFERRED_EDITION_DECLARATION)
            ?: return false
        val imported = engine.bindReviewedRemoteBatch(
            store,
            { check(isCurrent()) },
            declaration.key,
            precomputedSnapshot = precomputedSnapshot,
            precomputedEvents = precomputedEvents,
        ) { batch ->
            val snapshot = batch.state
            val selected = snapshot.editions.values.flatten().map { it.value }
                .filter { it.key.id == stableId }.minWith(PREFERRED_EDITION_DECLARATION)
            if (alignFromLocalId != null && local.findEdition(selected.key) == null) {
                local.alignEditionUrl(alignFromLocalId, selected.key.url)
            }
            val localId = local.materialize(selected)
            batch.bindEdition(selected.key, localId)
            val omitTitleProgress = omitProgress(selected.key.sourceId)
            if (!omitTitleProgress) {
                suppressUnboundLegacyHistory(local, localId, snapshot, scope, stack)
            }
            val selectedItems = if (sparseItems) stateCache.personalStateItemReferences(snapshot) else null
            val eligibleRemoteItems = stateCache.itemsByEdition(snapshot)[stableId].orEmpty().filter {
                selectedItems == null || (snapshot.itemAliases[it.key.id] ?: it.key.id) in selectedItems
            }
            val sharedItems = if (omitTitleProgress) {
                if (eligibleRemoteItems.isNotEmpty()) onOmittedProgress()
                emptyList()
            } else {
                eligibleRemoteItems
            }
            val knownBoundLocalItemIds = boundLocalItemIds ?: store.bindings().asSequence()
                .filter { it.kind == "item" }
                .mapNotNull { it.localId }
                .toMutableSet()
            val preloadedItems = local.findItems(localId)?.toMutableMap()
            for (item in sharedItems) {
                check(isCurrent()) { "Incorporation context expired" }
                val exactId = if (preloadedItems != null) {
                    preloadedItems[item.key.url]
                } else {
                    local.findItem(localId, item.key.url)
                }
                if (exactId == null) {
                    val altUrl = trailingSlashAlternate(item.key.url)
                    val altLocalId = altUrl?.let { url ->
                        if (preloadedItems != null) preloadedItems[url] else local.findItem(localId, url)
                    }
                    if (altLocalId != null && altLocalId !in knownBoundLocalItemIds) {
                        local.alignItemUrl(altLocalId, item.key.url)
                        if (preloadedItems != null) {
                            preloadedItems.remove(altUrl)
                            preloadedItems[item.key.url] = altLocalId
                        }
                    }
                }
            }
            val materializedByUrl = local.materializeItems(localId, sharedItems)
            val materialized = buildMap(sharedItems.size) {
                for (item in sharedItems) {
                    check(isCurrent()) { "Incorporation context expired" }
                    val itemId = requireNotNull(materializedByUrl[item.key.url])
                    batch.bindItem(item.key, itemId)
                    knownBoundLocalItemIds += itemId
                    boundItemIds?.add(item.key.id)
                    put(item.key.id, itemId)
                }
            }
            localId to materialized
        } ?: return false
        local.complete(stableId, imported.first)
        if (imported.second.isNotEmpty()) {
            local.completeBatch("item", imported.second.entries.map { (itemId, localItemId) -> itemId to localItemId })
        }
        return true
    }

    private fun incorporate(
        store: SyncStore,
        local: IncorporationStore,
        stableId: String,
        plan: IncorporationPlan,
        contributions: List<IncorporationFrozenTitle>,
        job: String,
        isCurrent: () -> Boolean,
        stateCache: IncorporationStateCache = IncorporationStateCache(),
    ) {
        val omitCache = HashMap<Long, Boolean>()
        val omitProgress: (Long) -> Boolean = { sourceId ->
            omitCache.getOrPut(sourceId) { omitProgressForSource(sourceId) }
        }
        val effectiveContributions = contributions.map { frozen ->
            if (omitProgress(frozen.title.source)) {
                frozen.copy(title = frozen.title.copy(items = emptyList()))
            } else {
                frozen
            }
        }
        if (effectiveContributions.isEmpty() &&
            incorporateRemote(
                store,
                local,
                stableId,
                plan.sparseItems,
                isCurrent,
                omitProgress = omitProgress,
                stateCache = stateCache,
            )
        ) {
            return
        }
        if (batch.incorporate(store, local, stableId, plan, effectiveContributions, job, isCurrent, stateCache)) return
        val snapshot = engine.state(store)
        val personal = if (plan.sparseItems) stateCache.personalState(snapshot) else null
        val contributionFields = effectiveContributions.map { frozen ->
            val selected = if (plan.sparseItems) {
                planner.fields(snapshot, frozen.title, frozen.categories, frozen.skipFalseCategoryIds, personal)
            } else {
                planner.rawFields(frozen.title, frozen.categories, frozen.skipFalseCategoryIds)
            }
            frozen to selected
        }
        val representedHistory = snapshot.history.eligibleActivities.values.mapTo(HashSet()) {
            (snapshot.itemAliases[it.item.id] ?: it.item.id) to it.occurredAtUtcMs
        }
        val declaration = snapshot.editions.values.flatten().map { it.value }
            .filter { it.key.id == stableId }.minWithOrNull(PREFERRED_EDITION_DECLARATION)
            ?: effectiveContributions.first().title.let {
                DeclareEdition(planner.key(it), it.name, it.sourceName)
            }
        val omitTitleProgress = omitProgress(declaration.key.sourceId)
        store.deferProjection = true
        store.deferSeasons = stack == Stack.ANIME
        store.projectionEditions = null
        val authorSession = engine.DeferredAuthorSession(store)
        fun authorDeferred(payload: Payload, id: String): StoredOperation {
            val operationId = identityHash("local-incorporation-operation", id)
            val existing = authorSession.findEventById(operationId)
            if (existing != null) {
                val operation = existing.operation
                require(
                    operation.operationId == operationId &&
                        operation.payload == payload &&
                        operation.origin == Origin.IMPORT,
                )
                return existing
            }
            return authorSession.author(payload, emptySet(), Origin.IMPORT, operationId)
        }
        if (snapshot.editions.values.flatten().none { it.value.key.id == stableId }) {
            authorDeferred(declaration, "$job:edition:$stableId")
        }
        val localId = local.materialize(declaration)
        val wasBoundBefore = store.binding("edition", stableId)?.localId == localId
        store.bind(
            Binding(
                "edition",
                declaration.key.id,
                localId,
                declaration.key.sourceId,
                null,
                ItemKey(declaration.key.id, declaration.key.url).urlHash,
            ),
        )
        authorSession.markValidBinding("edition", declaration.key.id)
        store.projectionEditions = setOf(localId)
        if (!omitTitleProgress) {
            suppressUnboundLegacyHistory(local, localId, snapshot, scope, stack)
        }

        val requiredItems = mutableSetOf<String>()
        val existingItems = LinkedHashMap<String, DeclareItem>()
        for (candidates in snapshot.items.values) {
            for (candidate in candidates) {
                if (candidate.value.key.editionId == stableId) {
                    existingItems.putIfAbsent(candidate.value.key.id, candidate.value)
                }
            }
        }
        contributionFields.forEach { (frozen, selectedFields) ->
            val sparseRequired = if (plan.sparseItems) {
                personalItemReferences(selectedFields) +
                    frozen.title.items.filter { (it.history ?: 0) > 0 }.map { ItemKey(stableId, it.url).id }
            } else {
                frozen.title.items.map { ItemKey(stableId, it.url).id }.toSet()
            }
            frozen.title.items.forEach { child ->
                val childKey = ItemKey(stableId, child.url)
                if (plan.sparseItems && childKey.id !in sparseRequired) return@forEach
                requiredItems += snapshot.itemAliases[childKey.id] ?: childKey.id
                if (childKey.id !in existingItems) {
                    val itemDecl = DeclareItem(childKey, child.name)
                    authorDeferred(itemDecl, "$job:item:${childKey.id}")
                    existingItems[childKey.id] = itemDecl
                }
            }
        }
        val selectedItems = if (plan.sparseItems) personalStateItemReferences(snapshot) + requiredItems else null
        val sharedItems = if (omitTitleProgress) {
            emptyList()
        } else {
            existingItems.values.filter {
                it.key.editionId == stableId &&
                    (selectedItems == null || (snapshot.itemAliases[it.key.id] ?: it.key.id) in selectedItems)
            }
        }
        val sharedItemsById = sharedItems.associateBy { it.key.id }
        val materialized = sharedItems.associate { item ->
            check(isCurrent()) { "Incorporation context expired" }
            val childId = local.materialize(item, localId)
            store.bind(Binding("item", item.key.id, childId, null, stableId, item.key.urlHash))
            authorSession.markValidBinding("item", item.key.id)
            item.key.id to childId
        }
        val observations by lazy {
            val ids = store.reviewedProjection.events(stableId).map { it.operationId }
            if (store is BulkSyncStore) {
                store.eventsByIds(ids).values.toList()
            } else {
                ids.mapNotNull {
                    store.eventById(it)
                }
            }
        }
        val titleImported = local.incorporated(stableId, localId)
        val newIds = materialized.filter { (id, childId) -> !local.incorporated(id, childId, "item") }.keys
        val representedCache = RepresentedCache()
        contributionFields.forEach { (frozen, fields) ->
            val original = frozen.title
            val originalItems = original.items.associateBy { ItemKey(stableId, it.url).id }
            fields.forEach { (field, value) ->
                val needed = if (original.fieldMask != null) {
                    true
                } else {
                    when (field.kind) {
                        Field.FAVORITE ->
                            !titleImported ||
                                !planner.represented(snapshot, field, value, observations, representedCache)
                        Field.MEMBERSHIP -> !local.incorporated(
                            "membership:$stableId:${field.categoryId}",
                            localId,
                        ) ||
                            !planner.represented(snapshot, field, value, observations, representedCache)
                        Field.CONTINUE -> {
                            val converged = wasBoundBefore &&
                                titleImported &&
                                planner.normalizedField(snapshot, field) in snapshot.registers
                            !converged &&
                                (
                                    (value as Value.NullableIdValue).id in newIds ||
                                        !planner.represented(snapshot, field, value, observations, representedCache)
                                    )
                        }
                        else -> {
                            val itemId = requireNotNull(field.itemId)
                            itemId in newIds ||
                                !planner.represented(snapshot, field, value, observations, representedCache)
                        }
                    }
                }
                if (needed) {
                    val keyId = if (field.kind == Field.POSITION) {
                        val child = originalItems.getValue(requireNotNull(field.itemId))
                        "${field.itemId}:position:${child.position}"
                    } else {
                        "$stableId:${field.kind}:${field.itemId}:${field.categoryId}:$value"
                    }
                    val observation = decisionId("$job:$keyId")
                    val rawChoice = if (value is Value.PositionValue) {
                        value.copy(branchId = ProgressCycles.importBranch(importSource, observation))
                    } else {
                        value
                    }
                    val canonical = planner.normalizedField(snapshot, field)
                    val choice = planner.normalizedValue(snapshot, field, rawChoice)
                    authorDeferred(
                        ImportDecision(importSource, observation, emptySet(), canonical, choice),
                        "$job:decision:$keyId",
                    )
                }
            }
            original.items.forEach { child ->
                val timestamp = child.history?.takeIf { it > 0 } ?: return@forEach
                val childKey = ItemKey(stableId, child.url)
                val canonical = snapshot.itemAliases[childKey.id] ?: childKey.id
                if (incorporationHistorySuppressed(snapshot, stableId, childKey.id)) return@forEach
                if ((canonical to timestamp) !in representedHistory && childKey.id in materialized) {
                    val observation = decisionId("${childKey.id}:legacy-history:$timestamp")
                    authorDeferred(
                        ImportDecision(
                            importSource,
                            observation,
                            emptySet(),
                            activity = RecordActivity(
                                identityHash("local-incorporation-activity", importSource, observation),
                                childKey,
                                planner.root(stableId, childKey.id),
                                timestamp,
                                0L,
                                emptySet(),
                                declaration.name,
                                sharedItemsById[childKey.id]?.name ?: child.name,
                            ),
                        ),
                        "$job:history:${childKey.id}:$timestamp",
                    )
                }
            }
        }
        val finished = authorSession.finish()
        store.deferProjection = false
        store.deferSeasons = false
        store.projectionEditions = null
        if (finished != null) {
            engine.refresh(store, snapshot = finished.first, events = finished.second)
        } else {
            engine.refresh(store)
        }
        local.complete(stableId, localId)
        if (materialized.isNotEmpty()) {
            local.completeBatch("item", materialized.entries.map { (id, childId) -> id to childId })
        }
        contributions.flatMap { it.categories.values }.distinct().forEach { category ->
            local.complete("membership:$stableId:$category", localId)
        }
    }

    private fun season(store: SyncStore, local: IncorporationStore, plan: IncorporationPlan, index: Int, job: String) {
        val season = plan.seasons[index]
        store.deferProjection = true
        decision(
            store,
            job,
            "${season.editionId}:season-parent:${season.parentId}:${season.number}",
            FieldRef(Field.SEASON_PARENT, season.editionId),
            Value.SeasonParentValue(season.parentId, season.number),
        )
        store.deferProjection = false
        store.deferSeasons = false
        store.projectionEditions = null
        engine.refresh(store)
        val localId = store.binding("edition", season.editionId)?.localId
            ?: store.bindings().single { it.kind == "edition" && it.stableId == season.editionId }.localId
        local.complete(seasonReceipt(season), requireNotNull(localId))
    }

    private fun seasonOrder(
        store: SyncStore,
        local: IncorporationStore,
        plan: IncorporationPlan,
        index: Int,
        job: String,
    ) {
        val order = plan.seasonOrders[index]
        store.deferProjection = true
        decision(
            store,
            job,
            "season-order:${identityHash(order.toString())}",
            FieldRef(Field.SEASON_ORDER, order.parentId),
            Value.IdsValue(order.editions),
        )
        store.deferProjection = false
        store.deferSeasons = false
        store.projectionEditions = null
        engine.refresh(store)
        local.complete("season-order:${identityHash(order.toString())}", -1, "work")
    }
}
