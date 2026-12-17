package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportPreview
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

internal class ObservedDecisionIndex(
    private val store: SyncStore,
    private val imports: BackupImportStore,
    private val planner: BackupImportPlanner,
    private val state: SyncState,
) {
    private val appliedByDecisionId = HashMap<String, Pair<FieldRef, Value>>()
    private val observations = imports.observations().toMutableSet()

    init {
        for (event in store.events()) {
            if (event.decoded.operationId !in state.appliedOperationIds) continue
            val payload = event.decoded.payload as? ImportDecision ?: continue
            val field = payload.field ?: continue
            val value = payload.choice ?: continue
            val canonical = planner.normalized(state, field)
            val normalized = planner.normalizedValue(state, field, value)
            appliedByDecisionId[payload.decisionId] = canonical to normalized
        }
    }

    fun observed(
        decisionId: String,
        field: FieldRef,
        value: Value,
    ): Boolean {
        if (decisionId in observations) return true
        val applied = appliedByDecisionId[decisionId] ?: return false
        val canonical = planner.normalized(state, field)
        val normalized = planner.normalizedValue(state, field, value)
        return applied.first == canonical && planner.same(normalized, applied.second)
    }

    fun recordObservation(decisionId: String) {
        observations.add(decisionId)
    }

    fun record(decisionId: String, field: FieldRef, value: Value) {
        val canonical = planner.normalized(state, field)
        val normalized = planner.normalizedValue(state, field, value)
        appliedByDecisionId[decisionId] = canonical to normalized
        observations.add(decisionId)
    }
}

internal class BackupImportExecutor(
    private val scope: SyncScope,
    private val stack: Stack,
    private val engine: DurableSyncEngine,
    private val localEngine: LocalIncorporationEngine,
    private val planner: BackupImportPlanner,
    private val tracker: BackupImportProjectionTracker,
) {
    fun jobs(imports: BackupImportStore): List<LocalIncorporationJob> = imports.jobs().map(::result)

    private fun result(job: IncorporationStoredJob, localProgress: String? = null) = LocalIncorporationJob(
        job.id,
        scope,
        stack,
        job.completed,
        job.total,
        LocalIncorporationStatus.valueOf(job.status),
        localProgress ?: when (job.status) {
            LocalIncorporationStatus.STALE.name -> "Library changed; review the backup again"
            LocalIncorporationStatus.RUNNING.name -> "Resumable per-stack import; local baseline is preserved first"
            else -> null
        },
    )

    fun start(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        preview: BackupImportPreview,
        recover: Set<String>,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob {
        require(preview.scope == scope && preview.stack == stack) { "Wrong backup scope" }
        val current = planner.preview(store, local, imports, preview.source, isCurrent)
        require(current == preview) { "Backup import preview changed; review again" }
        require(preview.exclusions.drop(preview.source.exclusions.size).none { !it.startsWith("Season references ") }) {
            "Invalid backup entries must be resolved before starting"
        }
        val recoverableIds = preview.recoverableHistory.mapTo(HashSet()) { it.id }
        require(recover.all { it in recoverableIds }) { "History recovery selection was not previewed" }

        val state = engine.state(store)
        val barriers = HistoryBarrierIndex(state)
        val activitiesByItem = HashMap<String, MutableSet<Long>>()
        for (activity in state.history.eligibleActivities.values) {
            val canonical = state.itemAliases[activity.item.id] ?: activity.item.id
            activitiesByItem.getOrPut(canonical) { HashSet() }.add(activity.occurredAtUtcMs)
        }
        val accepted = imports.manifest(preview.source.importSourceId)
        val groupedTitles = planner.eligibleTitles(preview.source).groupBy { planner.key(it).id }
        val historyUnits = planner.historyUnits(preview.source, barriers, activitiesByItem, state, recover)
        val units = buildList {
            if (preview.source.categoriesPresent) {
                addAll(
                    preview.source.categories.map {
                        IncorporationUnit("category", planner.category(preview.source, it.id.toString()))
                    },
                )
                if (preview.source.categories.isNotEmpty()) add(IncorporationUnit("category-order", "order"))
            }
            addAll(
                groupedTitles.entries.map { (id, contributions) ->
                    IncorporationUnit("edition", planner.editionUnit(preview.source, id, contributions))
                },
            )
            if (stack == Stack.ANIME && preview.source.seasonsPresent) {
                addAll(
                    preview.source.titles.filter { it.includeSeason }
                        .map { IncorporationUnit("season", planner.key(it).id) }
                        .distinct(),
                )
                addAll(
                    preview.source.titles.filter { it.includeSeason }
                        .mapNotNull { it.parent }
                        .map { EditionKey(scope.collectionId, stack, it.sourceId, it.url).id }
                        .filter { it in groupedTitles || it in state.editions }
                        .distinct()
                        .map { IncorporationUnit("season-order", it) },
                )
            }
            addAll(historyUnits)
        }.filter { "${it.kind}:${it.id}" !in accepted }

        val baseline = tracker.buildBaseline(store, local, imports)
        val (bootstrap, localPlan) = if (units.isEmpty()) {
            "" to planner.preflightLocal(store, local, imports, state).second
        } else {
            val localJob = localEngine.start(store, baseline, preview.localPreview, isCurrent)
            val id = localJob.jobId
            id to local.jobs().find { it.id == id }?.let { stored ->
                Json.decodeFromString<IncorporationPlan>(stored.plan)
            }
        }
        planner.preflightSource(store, imports, preview.source, state, localPlan, recover)

        imports.jobs().filter { it.status == LocalIncorporationStatus.RUNNING.name }.forEach { old ->
            val stripped = stripPlanJson(old.plan)
            imports.save(old.copy(plan = stripped, status = LocalIncorporationStatus.STALE.name))
        }

        val activeHistoryPrefixes = units.asSequence()
            .filter { it.kind == "history" }
            .map { it.id.substringBefore(':') }
            .toHashSet()

        val scrubbedSource = preview.source.copy(
            titles = preview.source.titles.map { title ->
                val edition = planner.key(title).id
                title.copy(
                    items = title.items.map { item ->
                        val child = ItemKey(edition, item.url).id
                        item.copy(
                            historyUtcMs = item.historyUtcMs.filter { utc ->
                                val history = planner.historyId(edition, child, utc)
                                (!barriers.isSuppressed(edition, child) || history in recover) &&
                                    history in activeHistoryPrefixes
                            },
                        )
                    },
                )
            },
        )
        val planUnits = if (units.isEmpty()) {
            emptyList()
        } else {
            listOf(IncorporationUnit("local", bootstrap)) + units
        }
        val sparseFieldSet = localPlan?.let { lp ->
            val personal = SparsePersonalState(state)
            val lpFields = lp.snapshots.flatMap { frozen ->
                localEngine.fields(
                    state,
                    frozen.title,
                    frozen.categories,
                    frozen.skipFalseCategoryIds,
                    personal,
                ).map { it.first }
            }
            if (lpFields.isEmpty()) null else lpFields.mapTo(HashSet()) { it.toString() }
        }
        val plan = BackupImportPlan(
            scrubbedSource,
            planUnits,
            recover,
            preview.recoverableHistory.associate { it.id to it.barriers },
            bootstrap,
            sparseFields = sparseFieldSet,
        )
        val storedPlan = if (planUnits.isEmpty()) stripBackupPlan(plan) else plan
        val stored = IncorporationStoredJob(
            UUID.randomUUID().toString(),
            Json.encodeToString(storedPlan),
            planner.fingerprint(store, local, imports),
            0,
            planUnits.size,
            if (planUnits.isEmpty()) LocalIncorporationStatus.COMPLETE.name else LocalIncorporationStatus.RUNNING.name,
        )
        imports.save(stored)
        check(isCurrent()) { "Backup import context expired" }
        return result(stored)
    }

    fun resume(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        id: String,
        batchSize: Int,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob {
        require(batchSize in 1..32)
        return resumeInternal(store, local, imports, id, batchSize, isCurrent)
    }

    internal fun resumeAll(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        id: String,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob {
        var currentJob = resumeInternal(store, local, imports, id, Int.MAX_VALUE, isCurrent)
        while (currentJob.status == LocalIncorporationStatus.RUNNING) {
            currentJob = resumeInternal(store, local, imports, id, Int.MAX_VALUE, isCurrent)
        }
        return currentJob
    }

    private fun resumeInternal(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        id: String,
        batchSize: Int,
        isCurrent: () -> Boolean,
    ): LocalIncorporationJob {
        local.assertScopeOwnership()
        check(isCurrent()) { "Backup import context expired" }
        var job = requireNotNull(imports.jobs().singleOrNull { it.id == id }) { "Unknown backup import job" }
        if (job.status != LocalIncorporationStatus.RUNNING.name) return result(job)
        val expected = planner.fingerprint(store, local, imports)
        if (job.expected != expected) {
            job = job.copy(plan = stripPlanJson(job.plan), status = LocalIncorporationStatus.STALE.name)
            imports.save(job)
            return result(job)
        }
        val plan = Json.decodeFromString<BackupImportPlan>(job.plan)
        val source = plan.source
        val state = engine.state(store)
        val personal = SparsePersonalState(state)
        val observedIndex = ObservedDecisionIndex(store, imports, planner, state)
        val categoriesByStableId = source.categories.associateBy { planner.category(source, it.id.toString()) }
        val titlesByEditionId = planner.eligibleTitles(source).groupBy { planner.key(it).id }
        val declaredItemsByEdition = HashMap<String, MutableSet<String>>().apply {
            for (candidates in state.items.values) {
                for (candidate in candidates) {
                    val key = candidate.value.key
                    getOrPut(key.editionId) { HashSet() }.add(key.id)
                }
            }
        }
        val barriersIndex = HistoryBarrierIndex(state)
        val seasonTitlesByParentId = if (stack == Stack.ANIME && source.seasonsPresent) {
            source.titles.filter { it.includeSeason && it.parent != null }.groupBy {
                val p = it.parent!!
                EditionKey(scope.collectionId, stack, p.sourceId, p.url).id
            }
        } else {
            emptyMap()
        }
        val historyIndex = lazy {
            val map = HashMap<String, MutableList<Triple<BackupImportTitle, BackupImportItem, Long>>>()
            for (title in source.titles) {
                val edition = planner.key(title).id
                for (item in title.items) {
                    val child = ItemKey(edition, item.url).id
                    for (utc in item.historyUtcMs) {
                        if (utc > 0) {
                            val hId = planner.historyId(edition, child, utc)
                            map.getOrPut(hId) { mutableListOf() }.add(Triple(title, item, utc))
                        }
                    }
                }
            }
            map
        }
        var memoizedBaseline: IncorporationStore? = null
        var authorSession: DurableSyncEngine.DeferredAuthorSession? = null
        val declaredCategories = state.organization.registers.keys.mapNotNullTo(HashSet()) { it.categoryId }
        val declaredEditions = state.editions.keys.toHashSet()

        var localProgress: String? = null
        val touchedEditions = LinkedHashSet<String>()
        var touchedSeasons = false
        var touchedCategories = false
        var ranBackupUnit = false
        val steps = minOf(batchSize, job.total - job.completed)

        for (step in 0 until steps) {
            check(isCurrent()) { "Backup import context expired" }
            val unit = plan.units[job.completed]
            val done = if (unit.kind == "local") {
                if (ranBackupUnit) break
                val base =
                    memoizedBaseline ?: tracker.buildBaseline(store, local, imports).also { memoizedBaseline = it }
                val bootstrap = localEngine.resume(store, base, unit.id, 32, isCurrent)
                localProgress = "Preparing local baseline ${bootstrap.completed}/${bootstrap.total}"
                check(bootstrap.status != LocalIncorporationStatus.STALE) { "Local baseline changed" }
                bootstrap.status == LocalIncorporationStatus.COMPLETE
            } else {
                ranBackupUnit = true
                store.deferProjection = true
                store.deferSeasons = true
                store.projectionEditions = null
                val session = authorSession ?: engine.DeferredAuthorSession(store).also { authorSession = it }
                applyUnit(
                    store,
                    local,
                    imports,
                    plan,
                    unit,
                    state,
                    observedIndex,
                    categoriesByStableId,
                    titlesByEditionId,
                    declaredCategories,
                    declaredEditions,
                    declaredItemsByEdition,
                    barriersIndex,
                    seasonTitlesByParentId,
                    historyIndex,
                    personal,
                    session,
                )
                imports.accept(source.importSourceId, "${unit.kind}:${unit.id}")
                when (unit.kind) {
                    "edition" -> touchedEditions.add(unit.id.substringBefore(':'))
                    "history" -> historyIndex.value[unit.id.substringBefore(':')].orEmpty().forEach { (title, _, _) ->
                        touchedEditions.add(planner.key(title).id)
                    }
                    "season" -> {
                        touchedSeasons = true
                        touchedEditions.add(unit.id)
                    }
                    "season-order" -> touchedSeasons = true
                    "category", "category-order" -> touchedCategories = true
                }
                true
            }
            if (done) {
                val nextCompleted = job.completed + 1
                val nextStatus = if (nextCompleted == job.total) {
                    LocalIncorporationStatus.COMPLETE.name
                } else {
                    job.status
                }
                job = job.copy(completed = nextCompleted, status = nextStatus)
                if (unit.kind == "local" && batchSize == Int.MAX_VALUE) break
            } else {
                break
            }
        }

        if (ranBackupUnit) {
            val finished = authorSession?.finish()
            val allBindings = if (touchedEditions.isNotEmpty()) store.bindings() else emptyList()
            val scopedBindings = if (
                !touchedCategories &&
                !touchedSeasons &&
                touchedEditions.isNotEmpty() &&
                finished != null &&
                state.pendingOperationIds.isEmpty() &&
                finished.first.pendingOperationIds.isEmpty() &&
                finished.first.editionAliases.isEmpty() &&
                finished.first.itemAliases.isEmpty() &&
                finished.first.history.barriers.isEmpty()
            ) {
                val matching = allBindings.filter { binding ->
                    (binding.kind == "edition" && binding.stableId in touchedEditions) ||
                        (binding.kind == "item" && binding.parentId in touchedEditions)
                }
                val matchedEditionIds = matching.mapNotNullTo(HashSet()) {
                    if (it.kind == "edition") it.stableId else null
                }
                if (matchedEditionIds.containsAll(touchedEditions)) matching else null
            } else {
                null
            }
            store.deferProjection = false
            store.deferSeasons = !touchedSeasons
            store.projectionEditions = null
            engine.refresh(
                store,
                snapshot = finished?.first,
                events = finished?.second,
                reviewedBindings = scopedBindings,
            )
            val touchedTitleLocalIds = LinkedHashSet<Long>()
            if (touchedEditions.isNotEmpty()) {
                for (binding in allBindings) {
                    val localId = binding.localId ?: continue
                    if (binding.kind == "edition" && binding.stableId in touchedEditions) {
                        local.complete(binding.stableId, localId)
                        touchedTitleLocalIds.add(localId)
                    }
                }
            }
            tracker.rememberTouchedProjections(store, local, imports, touchedTitleLocalIds, touchedCategories)
        }

        val finalPlan = if (job.status == LocalIncorporationStatus.COMPLETE.name) {
            Json.encodeToString(stripBackupPlan(plan))
        } else {
            job.plan
        }
        job = job.copy(plan = finalPlan, expected = planner.fingerprint(store, local, imports))
        imports.save(job)
        check(isCurrent()) { "Backup import context expired" }
        return result(
            job,
            localProgress.takeIf { job.status == LocalIncorporationStatus.RUNNING.name },
        )
    }

    private fun stripBackupPlan(plan: BackupImportPlan): BackupImportPlan = plan.copy(
        source = plan.source.copy(
            titles = emptyList(),
            categories = emptyList(),
        ),
        units = emptyList(),
        recover = emptySet(),
        barriers = emptyMap(),
        sparseFields = null,
    )

    private fun stripPlanJson(planJson: String): String {
        if (planJson.isEmpty()) return planJson
        return runCatching {
            Json.encodeToString(stripBackupPlan(Json.decodeFromString<BackupImportPlan>(planJson)))
        }.getOrDefault("")
    }

    private fun applyUnit(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        plan: BackupImportPlan,
        unit: IncorporationUnit,
        state: SyncState,
        observedIndex: ObservedDecisionIndex,
        categoriesByStableId: Map<String, aniyomi.domain.sync.causal.BackupImportCategory>,
        titlesByEditionId: Map<String, List<BackupImportTitle>>,
        declaredCategories: MutableSet<String>,
        declaredEditions: MutableSet<String>,
        declaredItemsByEdition: MutableMap<String, MutableSet<String>>,
        barriersIndex: HistoryBarrierIndex,
        seasonTitlesByParentId: Map<String, List<BackupImportTitle>>,
        historyIndex: Lazy<Map<String, List<Triple<BackupImportTitle, BackupImportItem, Long>>>>,
        personal: SparsePersonalState,
        authorSession: DurableSyncEngine.DeferredAuthorSession,
    ) {
        val source = plan.source
        when (unit.kind) {
            "category" -> {
                val cat = categoriesByStableId.getValue(unit.id)
                if (declaredCategories.add(unit.id)) {
                    author(store, CreateCategory(unit.id, cat.name), "category:${unit.id}", session = authorSession)
                }
            }
            "category-order" -> {
                val order = source.categories.sortedWith(compareBy({ it.order }, { it.id }))
                    .map { planner.category(source, it.id.toString()) }
                decision(
                    store,
                    imports,
                    source,
                    FieldRef(Field.CATEGORY_ORDER),
                    Value.IdsValue(order),
                    state,
                    observedIndex,
                    authorSession,
                )
            }
            "edition" -> {
                val editionId = unit.id.substringBefore(':')
                val contributions = titlesByEditionId[editionId].orEmpty()
                val first = contributions.first()
                val editionKey = planner.key(first)
                val declaration = state.editions[editionId]?.firstOrNull()?.value
                    ?: DeclareEdition(editionKey, first.name, first.sourceName)
                if (declaredEditions.add(editionId)) {
                    author(store, declaration, "edition:$editionId", session = authorSession)
                }
                val localId = local.materialize(declaration)
                store.bind(
                    Binding(
                        "edition",
                        editionId,
                        localId,
                        editionKey.sourceId,
                        null,
                        ItemKey("fingerprint", editionKey.url).urlHash,
                    ),
                )
                authorSession.markValidBinding("edition", editionId)
                local.complete(editionId, localId)
                val declaredItems = declaredItemsByEdition.getOrPut(editionId) { HashSet() }
                for (contribution in contributions) {
                    val rawFields = planner.fields(source, contribution)
                    val detachedItems = contribution.items.filterNot { it.catalogAvailable }.mapTo(HashSet()) {
                        ItemKey(editionId, it.url).id
                    }
                    val selectedFields = personal.select(rawFields) +
                        rawFields.filter { it.first.itemId in detachedItems }
                    val requiredItems = personalItemReferences(selectedFields) +
                        contribution.items.filter { it.historyUtcMs.any { utc -> utc > 0 } }
                            .map { ItemKey(editionId, it.url).id }
                    val catalogDecls = contribution.items.filter { it.catalogAvailable }.map { item ->
                        DeclareItem(ItemKey(editionId, item.url), item.name)
                    }
                    val materializedCatalog = local.materializeItems(localId, catalogDecls)
                    val bindingsToSave = ArrayList<Binding>(catalogDecls.size)
                    val completedItems = ArrayList<Pair<String, Long>>(catalogDecls.size)
                    for (item in contribution.items) {
                        val itemKey = ItemKey(editionId, item.url)
                        val itemDecl = DeclareItem(itemKey, item.name)
                        if (itemKey.id in requiredItems && declaredItems.add(itemKey.id)) {
                            author(store, itemDecl, "item:${itemKey.id}", session = authorSession)
                        }
                        if (item.catalogAvailable) {
                            val childId = materializedCatalog.getValue(item.url)
                            if (itemKey.id in requiredItems) {
                                bindingsToSave.add(
                                    Binding("item", itemKey.id, childId, null, editionId, itemKey.urlHash),
                                )
                                authorSession.markValidBinding("item", itemKey.id)
                                completedItems.add(itemKey.id to childId)
                            }
                        }
                    }
                    if (store is BulkSyncStore) {
                        store.bindBatch(bindingsToSave)
                    } else {
                        bindingsToSave.forEach(store::bind)
                    }
                    local.completeBatch("item", completedItems)
                    selectedFields.forEach { (field, value) ->
                        decision(store, imports, source, field, value, state, observedIndex, authorSession)
                    }
                }
            }
            "season" -> {
                for (title in titlesByEditionId[unit.id].orEmpty()) {
                    if (!title.includeSeason) continue
                    val parent = title.parent?.let { EditionKey(scope.collectionId, stack, it.sourceId, it.url) }
                    if (parent == null || parent.id in titlesByEditionId || parent.id in declaredEditions) {
                        decision(
                            store,
                            imports,
                            source,
                            FieldRef(Field.SEASON_PARENT, unit.id),
                            Value.SeasonParentValue(parent?.id, title.seasonNumber),
                            state,
                            observedIndex,
                            authorSession,
                        )
                    }
                }
            }
            "season-order" -> {
                val children = seasonTitlesByParentId[unit.id].orEmpty()
                    .sortedWith(compareBy({ it.seasonOrder }, { planner.key(it).id }))
                    .map { planner.key(it).id }
                    .distinct()
                decision(
                    store,
                    imports,
                    source,
                    FieldRef(Field.SEASON_ORDER, unit.id),
                    Value.IdsValue(children),
                    state,
                    observedIndex,
                    authorSession,
                )
            }
            "history" -> {
                val prefix = unit.id.substringBefore(':')
                for ((title, item, utc) in historyIndex.value[prefix].orEmpty()) {
                    val edition = planner.key(title).id
                    val child = ItemKey(edition, item.url)
                    val isSuppressed = barriersIndex.isSuppressed(edition, child.id)
                    val recovery = prefix in plan.recover
                    val applicable = if (isSuppressed) {
                        val canonicalEdition = state.editionAliases[edition] ?: edition
                        val canonicalItem = state.itemAliases[child.id] ?: child.id
                        state.history.barriers.entries.mapNotNull { (opId, b) ->
                            val bEd = b.editionId?.let { state.editionAliases[it] ?: it }
                            val bIt = b.itemId?.let { state.itemAliases[it] ?: it }
                            if ((bEd == null || bEd == canonicalEdition) && (bIt == null || bIt == canonicalItem)) {
                                opId
                            } else {
                                null
                            }
                        }.toSet()
                    } else {
                        emptySet()
                    }
                    if (isSuppressed) {
                        require(recovery && plan.barriers[prefix] == applicable) {
                            "History barriers changed; review recovery again"
                        }
                    } else {
                        require(plan.barriers[prefix].isNullOrEmpty()) {
                            "History barriers changed; review recovery again"
                        }
                    }
                    val semantic = "history:${unit.id}"
                    val decisionId = identityHash("backup-import-decision", source.importSourceId, semantic)
                    author(
                        store,
                        ImportDecision(
                            source.importSourceId,
                            decisionId,
                            applicable,
                            activity = RecordActivity(
                                identityHash("backup-activity", prefix, utc.toString()),
                                child,
                                planner.cycle(edition, child.id),
                                utc,
                                0L,
                                applicable,
                                planner.historyLabel(title.url, edition),
                                planner.historyLabel(item.url, child.id),
                            ),
                            recoverHistory = recovery && isSuppressed,
                        ),
                        semantic,
                        applicable,
                        authorSession,
                    )
                    imports.observe(decisionId)
                    observedIndex.recordObservation(decisionId)
                }
            }
            else -> error("Unknown backup import unit")
        }
    }

    private fun author(
        store: SyncStore,
        payload: Payload,
        id: String,
        basis: Set<String> = emptySet(),
        session: DurableSyncEngine.DeferredAuthorSession? = null,
    ): StoredOperation {
        val operationId = identityHash("backup-import-operation", scope.deviceId, id)
        val existing = if (session != null) {
            session.findEventById(operationId)
        } else {
            store.eventById(operationId)?.operation
        }
        if (existing != null) {
            val operation = existing.operation
            require(
                operation.operationId == operationId &&
                    operation.payload == payload &&
                    operation.origin == Origin.IMPORT,
            )
            return existing
        }
        return session?.author(payload, basis, Origin.IMPORT, operationId)
            ?: engine.author(store, payload, basis, Origin.IMPORT, operationId)
    }

    private fun decision(
        store: SyncStore,
        imports: BackupImportStore,
        source: BackupImportSource,
        field: FieldRef,
        value: Value,
        state: SyncState,
        observedIndex: ObservedDecisionIndex,
        session: DurableSyncEngine.DeferredAuthorSession? = null,
    ) {
        val canonical = planner.normalized(state, field)
        val normalized = planner.normalizedValue(state, field, value)
        val semantic = identityHash(
            "backup-value-observation",
            canonical.toString(),
            if (normalized is Value.PositionValue) normalized.position.toString() else normalized.toString(),
        )
        if (observedIndex.observed(semantic, canonical, value)) return
        if (!planner.represented(state, canonical, value)) {
            val choice = if (value is Value.PositionValue) {
                value.copy(branchId = ProgressCycles.importBranch(source.importSourceId, semantic))
            } else {
                value
            }
            author(
                store,
                ImportDecision(source.importSourceId, semantic, emptySet(), canonical, choice),
                semantic,
                session = session,
            )
            observedIndex.record(semantic, canonical, choice)
        } else {
            observedIndex.recordObservation(semantic)
        }
        imports.observe(semantic)
    }
}
