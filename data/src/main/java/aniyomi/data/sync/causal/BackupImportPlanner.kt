package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportConstraint
import aniyomi.domain.sync.causal.BackupImportConstraintException
import aniyomi.domain.sync.causal.BackupImportHistory
import aniyomi.domain.sync.causal.BackupImportPreview
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.IncorporationCategory
import aniyomi.domain.sync.causal.IncorporationEntry
import aniyomi.domain.sync.causal.IncorporationItem
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDiscrepancy
import aniyomi.domain.sync.causal.SyncDiscrepancySource
import aniyomi.domain.sync.causal.SyncDisplayValue
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class BackupImportPlanner(
    private val scope: SyncScope,
    private val stack: Stack,
    private val engine: DurableSyncEngine,
    private val localEngine: LocalIncorporationEngine,
    private val tracker: BackupImportProjectionTracker,
) {
    fun key(title: BackupImportTitle): EditionKey =
        EditionKey(scope.collectionId, stack, title.sourceId, title.url)

    fun category(source: BackupImportSource, categoryId: String): String =
        identityHash("backup-category", source.importSourceId, categoryId)

    fun cycle(editionId: String, itemId: String): CycleRef {
        val editionRoot = ProgressCycles.editionRoot(scope.collectionId, stack, editionId)
        return CycleRef(editionRoot, ProgressCycles.itemRoot(editionRoot, itemId))
    }

    fun valid(source: BackupImportSource, title: BackupImportTitle): Boolean {
        if (!WireValidation.isValidUrl(title.url)) return false
        val edition = key(title)
        if (!WireValidation.isValidDeclareEdition(scope, stack, edition, title.name, title.sourceName)) return false
        for (item in title.items) {
            if (!WireValidation.isValidUrl(item.url)) return false
            if (!WireValidation.isValidDeclareItem(edition.id, ItemKey(edition.id, item.url), item.name, 0)) {
                return false
            }
            if (item.position < 0) return false
        }
        return true
    }

    fun validSeasonParent(title: BackupImportTitle): Boolean {
        if (!WireValidation.isValidUrl(title.url)) return false
        val rawParent = title.parent
        if (rawParent != null && !WireValidation.isValidUrl(rawParent.url)) return false
        val number = title.seasonNumber
        if (number != null && !WireValidation.isValidText(number)) return false
        val edition = key(title)
        val parent = rawParent?.let { EditionKey(scope.collectionId, stack, it.sourceId, it.url) }
        if (!WireValidation.isValidToken(edition.id)) return false
        if (parent != null && !WireValidation.isValidToken(parent.id)) return false
        return parent == null || parent.id != edition.id
    }

    fun eligibleTitles(source: BackupImportSource): List<BackupImportTitle> =
        source.titles.filter { valid(source, it) }

    fun fingerprint(store: SyncStore, local: IncorporationStore, imports: BackupImportStore): String = identityHash(
        "aniyomi-sync/v1/backup-import",
        scope.collectionId,
        scope.dataEpoch,
        scope.deviceId,
        stack.name,
        local.revision().toString(),
        store.eventFingerprint(),
        store.bindings().sortedBy { it.stableId }.joinToString(),
        imports.projections().entries.sortedBy { it.key }.joinToString(),
    )

    fun historyLabel(url: String, stableId: String): String =
        if (WireValidation.utf8ByteLength(url) in 0..SyncWire.MAX_TEXT_BYTES) url else stableId

    fun historyId(edition: String, item: String, utc: Long): String =
        identityHash("backup-history", edition, item, utc.toString())

    fun editionUnit(source: BackupImportSource, edition: String, contributions: List<BackupImportTitle>): String =
        "$edition:${identityHash(WireValidation.safeIdentityInput(Json.encodeToString(contributions)))}"

    fun fields(source: BackupImportSource, title: BackupImportTitle): List<Pair<FieldRef, Value>> {
        val edition = key(title).id
        val out = mutableListOf<Pair<FieldRef, Value>>()
        if (title.includeFavorite) {
            out += FieldRef(Field.FAVORITE, edition) to Value.BooleanValue(title.favorite)
        }
        val categoryIds = title.categories.map { category(source, it.toString()) }.distinct().sorted()
        if (title.includeCategories) {
            categoryIds.forEach { catId ->
                out += FieldRef(Field.MEMBERSHIP, edition, categoryId = catId) to Value.BooleanValue(true)
            }
        }
        val continuation = selectContinuationCandidate(
            title.items.filter { it.includeProgress },
            position = { it.position },
            completed = { it.completed },
            historyTimestamp = { it.historyUtcMs.maxOrNull() },
        )
        title.items.forEach { item ->
            if (!item.includeProgress) return@forEach
            val child = ItemKey(edition, item.url).id
            out += FieldRef(Field.COMPLETION, edition, child, cycle = cycle(edition, child)) to
                Value.BooleanValue(item.completed)
            out += FieldRef(Field.BOOKMARK, edition, child) to Value.BooleanValue(item.bookmark)
            out += FieldRef(Field.POSITION, edition, child, cycle = cycle(edition, child)) to Value.PositionValue(
                if (stack == Stack.MANGA) Position.Pages(item.position) else Position.Milliseconds(item.position),
                ProgressCycles.forwardBranch(cycle(edition, child)),
            )
            val filler = item.filler
            if (stack == Stack.ANIME && filler != null) {
                out += FieldRef(Field.FILLER, edition, child) to Value.BooleanValue(filler)
            }
        }
        if (title.items.any { it.includeProgress }) {
            out += FieldRef(
                Field.CONTINUE,
                edition,
                cycle = CycleRef(ProgressCycles.editionRoot(scope.collectionId, stack, edition), "continue"),
            ) to Value.NullableIdValue(
                continuation?.let { ItemKey(edition, it.url).id },
            )
        }
        return out
    }

    fun normalized(state: SyncState, field: FieldRef): FieldRef {
        val edition = field.editionId?.let { state.editionAliases[it] ?: it }
        val item = field.itemId?.let { state.itemAliases[it] ?: it }
        val category = field.categoryId?.let { state.organization.aliases[it] ?: it }
        val cycle = field.cycle?.let { c ->
            CycleRef(
                if (field.editionId != null && field.editionId != edition) {
                    ProgressCycles.editionRoot(scope.collectionId, stack, edition!!)
                } else {
                    c.editionCycleId
                },
                if (field.itemId != null && field.itemId != item) {
                    ProgressCycles.itemRoot(
                        if (field.editionId != null && field.editionId != edition) {
                            ProgressCycles.editionRoot(scope.collectionId, stack, edition!!)
                        } else {
                            c.editionCycleId
                        },
                        item!!,
                    )
                } else {
                    c.itemCycleId
                },
            )
        }
        return field.copy(editionId = edition, itemId = item, categoryId = category, cycle = cycle)
    }

    fun normalizedValue(state: SyncState, field: FieldRef, value: Value): Value = when (value) {
        is Value.IdsValue -> when (field.kind) {
            Field.CATEGORY_ORDER -> Value.IdsValue(
                value.ids.map { state.organization.aliases[it] ?: it }.distinct(),
            )
            Field.SEASON_ORDER -> Value.IdsValue(value.ids.map { state.editionAliases[it] ?: it }.distinct())
            else -> value
        }
        is Value.NullableIdValue -> Value.NullableIdValue(value.id?.let { state.itemAliases[it] ?: it })
        is Value.SeasonParentValue -> value.copy(parentId = value.parentId?.let { state.editionAliases[it] ?: it })
        else -> value
    }

    fun same(a: Value, b: Value): Boolean {
        if (a !is Value.PositionValue || b !is Value.PositionValue) return a == b
        val pa = a.position
        val pb = b.position
        return when {
            pa is Position.Pages && pb is Position.Pages -> pa.pageIndex == pb.pageIndex
            pa is Position.Milliseconds && pb is Position.Milliseconds ->
                pa.positionMs == pb.positionMs && (pa.durationMs == null || pa.durationMs == pb.durationMs)
            else -> a == b
        }
    }

    fun represented(state: SyncState, field: FieldRef, value: Value): Boolean {
        val canonical = normalized(state, field)
        val normalized = normalizedValue(state, field, value)
        val reg = state.registers[canonical] ?: state.organization.registers[canonical]
        return reg?.candidates?.any { same(normalized, it.value) } == true
    }

    fun preflightLocal(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        state: SyncState,
    ): Pair<aniyomi.domain.sync.causal.LocalIncorporationPreview, IncorporationPlan?> {
        val baseline = tracker.buildBaseline(store, local, imports)
        val preview = localEngine.preview(store, baseline) { true }
        if (preview.exclusions.isNotEmpty()) {
            throw BackupImportConstraintException(BackupImportConstraint.LOCAL_ORGANIZATION)
        }
        if (preview.entries.isEmpty() && preview.categories.isEmpty()) return preview to null
        val (builtPlan, _) = runCatching {
            LocalIncorporationPlanner(scope, stack, engine).buildStartPlan(
                store,
                baseline,
                preview,
                verifiedPreview = true,
            ) { true }
        }.getOrElse { error ->
            if (error is BackupImportConstraintException) throw error
            throw BackupImportConstraintException(BackupImportConstraint.LOCAL_ORGANIZATION)
        }
        return preview to builtPlan
    }

    fun preflightSource(
        store: SyncStore,
        imports: BackupImportStore,
        source: BackupImportSource,
        state: SyncState,
        localPlan: IncorporationPlan? = null,
        recover: Set<String> = emptySet(),
    ) {
        val checkpoint = store.checkpoints()
        val validationStore = object : SyncStore by store {
            override fun checkpoints() = checkpoint
        }
        fun field(field: FieldRef, value: Value, constraint: BackupImportConstraint) {
            if (!WireValidation.isValidValue(stack, field.kind, value)) {
                throw BackupImportConstraintException(constraint)
            }
            if (field.kind == Field.CATEGORY_NAME ||
                field.kind == Field.CATEGORY_ORDER ||
                field.kind == Field.SEASON_ORDER
            ) {
                requireBackupImportPayload(
                    scope,
                    stack,
                    validationStore,
                    ImportDecision(source.importSourceId, "preflight", emptySet(), field, value),
                    constraint,
                )
            }
        }
        val accepted = imports.manifest(source.importSourceId)
        val titles = eligibleTitles(source)
        val titlesById = titles.associateBy { key(it).id }
        val declaredEditions = HashSet<String>()
        for (title in titles) {
            val edition = key(title)
            if (declaredEditions.add(edition.id)) {
                if (!WireValidation.isValidDeclareEdition(scope, stack, edition, title.name, title.sourceName)) {
                    throw BackupImportConstraintException(BackupImportConstraint.LOCAL_ORGANIZATION)
                }
            }
            for (item in title.items) {
                if (!WireValidation.isValidDeclareItem(edition.id, ItemKey(edition.id, item.url), item.name, 0)) {
                    throw BackupImportConstraintException(BackupImportConstraint.LOCAL_ORGANIZATION)
                }
            }
            for ((f, v) in fields(source, title)) {
                field(f, v, BackupImportConstraint.LOCAL_ORGANIZATION)
            }
            for (item in title.items) {
                val itemKey = ItemKey(edition.id, item.url)
                for (utc in item.historyUtcMs) {
                    if (utc <= 0) continue
                    val id = historyId(edition.id, itemKey.id, utc)
                    if ("history:$id" in accepted) continue
                    requireBackupImportPayload(
                        scope,
                        stack,
                        validationStore,
                        RecordActivity(
                            identityHash("backup-activity", id, utc.toString()),
                            itemKey,
                            cycle(edition.id, itemKey.id),
                            utc,
                            0L,
                            emptySet(),
                            historyLabel(title.url, edition.id),
                            historyLabel(item.url, itemKey.id),
                        ),
                        BackupImportConstraint.LOCAL_ORGANIZATION,
                    )
                }
            }
        }
        if (source.categoriesPresent) {
            for (cat in source.categories) {
                val catId = category(source, cat.id.toString())
                if (!WireValidation.isValidToken(catId) || !WireValidation.isValidText(cat.name)) {
                    throw BackupImportConstraintException(BackupImportConstraint.FILE_CATEGORIES)
                }
            }
            if (source.categories.isNotEmpty()) {
                val order = source.categories.sortedWith(compareBy({ it.order }, { it.id }))
                    .map { category(source, it.id.toString()) }
                field(FieldRef(Field.CATEGORY_ORDER), Value.IdsValue(order), BackupImportConstraint.FILE_CATEGORIES)
            }
        }
        if (stack == Stack.ANIME && source.seasonsPresent) {
            val seasonObs = mutableListOf<BackupImportSeasonObservation>()
            localPlan?.units.orEmpty().filter { it.kind == "season" }.forEach { unit ->
                val s = localPlan!!.seasons[unit.id.toInt()]
                seasonObs += BackupImportSeasonObservation(
                    s.editionId,
                    Value.SeasonParentValue(s.parentId, s.number),
                    BackupImportConstraint.LOCAL_ORGANIZATION,
                )
            }
            for (title in titles) {
                if (!title.includeSeason) continue
                val rawParent = title.parent
                if (rawParent != null && (rawParent.sourceId == 0L || !WireValidation.isValidUrl(rawParent.url))) {
                    val excludedParent = rawParent.sourceId == 0L ||
                        source.titles.any {
                            it.sourceId == rawParent.sourceId &&
                                it.url == rawParent.url &&
                                !valid(source, it)
                        }
                    if (excludedParent) continue
                    throw BackupImportConstraintException(BackupImportConstraint.FILE_ORGANIZATION)
                }
                val parent = rawParent?.let { EditionKey(scope.collectionId, stack, it.sourceId, it.url) }
                if (parent != null && parent.id !in titlesById && parent.id !in state.editions) {
                    val excludedParent = source.titles.any {
                        WireValidation.isValidUrl(it.url) && key(it).id == parent.id && !valid(source, it)
                    }
                    if (excludedParent) continue
                    throw BackupImportConstraintException(BackupImportConstraint.FILE_ORGANIZATION)
                }
                val sVal = Value.SeasonParentValue(parent?.id, title.seasonNumber)
                field(FieldRef(Field.SEASON_PARENT, key(title).id), sVal, BackupImportConstraint.FILE_ORGANIZATION)
                seasonObs += BackupImportSeasonObservation(
                    key(title).id,
                    sVal,
                    BackupImportConstraint.FILE_ORGANIZATION,
                )
            }
            requireBackupSeasonGraph(state, seasonObs)
            val byParent = titles.filter { title ->
                val p = title.parent ?: return@filter false
                if (!WireValidation.isValidUrl(p.url)) return@filter false
                val pId = EditionKey(scope.collectionId, stack, p.sourceId, p.url).id
                title.includeSeason && (pId in titlesById || pId in state.editions)
            }.groupBy {
                val p = it.parent!!
                EditionKey(scope.collectionId, stack, p.sourceId, p.url).id
            }
            for ((parentId, children) in byParent) {
                val orderedIds = children.sortedWith(compareBy({ it.seasonOrder }, { key(it).id }))
                    .map { key(it).id }.distinct()
                field(
                    FieldRef(Field.SEASON_ORDER, parentId),
                    Value.IdsValue(orderedIds),
                    BackupImportConstraint.FILE_ORGANIZATION,
                )
            }
        }
        recover.size
    }

    fun historyUnits(
        source: BackupImportSource,
        barriers: HistoryBarrierIndex,
        activitiesByItem: Map<String, Set<Long>>,
        state: SyncState,
        recover: Set<String>,
    ): List<IncorporationUnit> {
        val seen = HashSet<IncorporationUnit>()
        val result = mutableListOf<IncorporationUnit>()
        val canonicalEditions = state.editionAliases
        for (title in eligibleTitles(source)) {
            val edition = key(title).id
            val canonicalEdition = canonicalEditions[edition] ?: edition
            for (item in title.items) {
                val child = ItemKey(edition, item.url).id
                val canonicalItem = state.itemAliases[child] ?: child
                val existingTimes = activitiesByItem[canonicalItem].orEmpty()
                val suppressed = barriers.isSuppressed(edition, child)
                val applicable = if (suppressed) {
                    state.history.barriers.entries.mapNotNull { (opId, b) ->
                        val bEd = b.editionId?.let { canonicalEditions[it] ?: it }
                        val bIt = b.itemId?.let { state.itemAliases[it] ?: it }
                        if ((bEd == null || bEd == canonicalEdition) && (bIt == null || bIt == canonicalItem)) {
                            opId
                        } else {
                            null
                        }
                    }.sorted()
                } else {
                    emptyList()
                }
                for (utc in item.historyUtcMs) {
                    if (utc <= 0 || utc in existingTimes) continue
                    val id = historyId(edition, child, utc)
                    if (!suppressed || id in recover) {
                        val unit = IncorporationUnit("history", "$id:${identityHash(applicable.toString())}")
                        if (seen.add(unit)) result += unit
                    }
                }
            }
        }
        return result
    }

    fun preview(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        source: BackupImportSource,
        isCurrent: () -> Boolean,
    ): BackupImportPreview {
        local.assertScopeOwnership()
        check(isCurrent()) { "Backup import context expired" }
        val state = engine.state(store)
        val (current, localPlan) = preflightLocal(store, local, imports, state)
        preflightSource(store, imports, source, state, localPlan)
        val currentEntriesById = current.entries.associateBy { it.stableId }
        val barriers = HistoryBarrierIndex(state)
        val activitiesByItem = HashMap<String, MutableSet<Long>>()
        for (activity in state.history.eligibleActivities.values) {
            val canonical = state.itemAliases[activity.item.id] ?: activity.item.id
            activitiesByItem.getOrPut(canonical) { HashSet() }.add(activity.occurredAtUtcMs)
        }
        val accepted = imports.manifest(source.importSourceId)
        val fileTitles = eligibleTitles(source)
        val groupedFileTitles = fileTitles.groupBy { key(it).id }
        val itemsByEdition = HashMap<String, MutableList<DeclareItem>>()
        val seenDecls = HashSet<String>()
        for (candidates in state.items.values) {
            for (candidate in candidates) {
                val decl = candidate.value
                if (seenDecls.add(decl.key.id)) {
                    itemsByEdition.getOrPut(decl.key.editionId) { mutableListOf() }.add(decl)
                }
            }
        }

        val editionNames = HashMap<String, String>(groupedFileTitles.size + current.entries.size)
        val itemNames = HashMap<String, String>()
        for (entry in current.entries) {
            editionNames[entry.stableId] = entry.name
            for (it in entry.items) itemNames[it.stableId] = it.name
        }
        for ((id, decls) in state.editions) {
            editionNames.putIfAbsent(id, decls.first().value.name)
        }
        for (decls in itemsByEdition.values) {
            for (decl in decls) itemNames.putIfAbsent(decl.key.id, decl.name)
        }
        for ((id, contributions) in groupedFileTitles) {
            val first = contributions.first()
            editionNames.putIfAbsent(id, first.name)
            for (c in contributions) {
                for (it in c.items) itemNames.putIfAbsent(ItemKey(id, it.url).id, it.name)
            }
        }
        val categoryNames = HashMap<String, String>()
        for (cat in current.categories) categoryNames[cat.stableId] = cat.name
        for (cat in source.categories) categoryNames[category(source, cat.id.toString())] = cat.name

        val discrepancies = mutableListOf<SyncDiscrepancy>()
        val recoverable = mutableListOf<BackupImportHistory>()
        val localFieldsByEdition = HashMap<String, MutableMap<FieldRef, MutableList<Value>>>()
        localPlan?.snapshots.orEmpty().forEach { frozen ->
            val frozenEdition = EditionKey(scope.collectionId, stack, frozen.title.source, frozen.title.url).id
            if (frozenEdition in groupedFileTitles) {
                val byField = localFieldsByEdition.getOrPut(frozenEdition) { HashMap() }
                val raw = localEngine.rawFields(frozen.title, frozen.categories, frozen.skipFalseCategoryIds)
                for ((field, value) in raw) {
                    val canonicalField = normalized(state, field)
                    byField.getOrPut(canonicalField) { mutableListOf() }.add(normalizedValue(state, field, value))
                }
            }
        }

        val entries = groupedFileTitles.entries.map { (editionId, contributions) ->
            check(isCurrent()) { "Backup import context expired" }
            val title = contributions.first()
            val existing = currentEntriesById[editionId]
            val localFields = localFieldsByEdition[editionId]
            val details = existing?.details.orEmpty().toMutableList()
            val items = LinkedHashMap<String, IncorporationItem>()
            existing?.items?.forEach { items.putIfAbsent(it.stableId, it) }
            itemsByEdition[editionId].orEmpty().forEach {
                items.putIfAbsent(it.key.id, IncorporationItem(it.key.id, it.name, it.key.url))
            }
            for (contribution in contributions) {
                details += "Backup favorite=${contribution.favorite}"
                if (contribution.categories.isNotEmpty()) {
                    details +=
                        "Backup categories=${contribution.categories.sorted()}"
                }
                if (stack == Stack.ANIME && contribution.includeSeason) {
                    details += "Backup season=${contribution.parent}/${contribution.seasonNumber}"
                }
                for ((field, value) in fields(source, contribution)) {
                    val canonical = normalized(state, field)
                    val shared = (state.registers[canonical] ?: state.organization.registers[canonical])
                        ?.candidates.orEmpty().map { it.value }
                    val localValues = localFields?.get(canonical).orEmpty()
                    val existingValues = shared + localValues
                    if (existingValues.any { !same(value, it) }) {
                        discrepancies += SyncDiscrepancy(
                            SyncDiscrepancySource.BACKUP_CONTRIBUTION,
                            title.name,
                            field.kind,
                            SyncDisplayValue.fromValue(value, editionNames, itemNames, categoryNames),
                            existingValues.map {
                                SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames)
                            },
                            itemName = field.itemId?.let { itemNames[it] },
                            editionStableId = editionId,
                            itemStableId = field.itemId,
                        )
                    }
                }
                for (item in contribution.items) {
                    val child = ItemKey(editionId, item.url)
                    items.putIfAbsent(child.id, IncorporationItem(child.id, item.name, item.url))
                    if (item.includeProgress) {
                        details +=
                            "${item.name}: completed=${item.completed}; bookmark=${item.bookmark}; position=${item.position}"
                    }
                    val canonicalItem = state.itemAliases[child.id] ?: child.id
                    val suppressed = barriers.isSuppressed(editionId, child.id)
                    if (suppressed) {
                        val matchingBarriers = state.history.barriers.entries.mapNotNull { (opId, b) ->
                            if ((
                                    b.editionId == null ||
                                        (state.editionAliases[b.editionId] ?: b.editionId) ==
                                        (state.editionAliases[editionId] ?: editionId)
                                    ) &&
                                (b.itemId == null || (state.itemAliases[b.itemId] ?: b.itemId) == canonicalItem)
                            ) {
                                opId
                            } else {
                                null
                            }
                        }.toSet()
                        for (utc in item.historyUtcMs.distinct()) {
                            if (utc <= 0) continue
                            val id = historyId(editionId, child.id, utc)
                            recoverable += BackupImportHistory(
                                id,
                                editionId,
                                child.id,
                                utc,
                                matchingBarriers,
                                title.sourceId,
                                title.url,
                                item.url,
                            )
                        }
                    }
                }
            }
            val unitId = editionUnit(source, editionId, contributions)
            IncorporationEntry(
                editionId,
                title.name,
                title.sourceId,
                title.url,
                existing?.localId,
                existing?.localId != null || existing?.matching == true || (editionId in state.editions),
                items.values.toList(),
                details,
                "edition:$unitId" in accepted && existing?.incorporated != false,
            )
        }

        val currentCatsByName = current.categories.groupBy { it.name }
        val categories = if (source.categoriesPresent) {
            source.categories.map { cat ->
                val stableId = category(source, cat.id.toString())
                IncorporationCategory(stableId, null, cat.name, cat.order)
            }
        } else {
            emptyList()
        }
        for (imported in categories) {
            currentCatsByName[imported.name].orEmpty()
                .filter { it.stableId != imported.stableId }
                .forEach { existing ->
                    discrepancies += SyncDiscrepancy(
                        SyncDiscrepancySource.CATEGORY_ASSOCIATION,
                        imported.name,
                        null,
                        SyncDisplayValue.CategoryVal(imported.stableId, imported.name),
                        listOf(SyncDisplayValue.CategoryVal(existing.stableId, existing.name)),
                        categoryStableId = imported.stableId,
                    )
                }
        }

        if (stack == Stack.ANIME && source.seasonsPresent) {
            fileTitles.filter { it.includeSeason && validSeasonParent(it) }.forEach { title ->
                val editionId = key(title).id
                val parent = title.parent?.let { EditionKey(scope.collectionId, stack, it.sourceId, it.url).id }
                val value = Value.SeasonParentValue(parent, title.seasonNumber)
                val alternatives = state.organization.registers[FieldRef(Field.SEASON_PARENT, editionId)]
                    ?.candidates.orEmpty().map { it.value }
                if (alternatives.any { it != value }) {
                    discrepancies += SyncDiscrepancy(
                        SyncDiscrepancySource.BACKUP_CONTRIBUTION,
                        title.name,
                        Field.SEASON_PARENT,
                        SyncDisplayValue.fromValue(value, editionNames, itemNames, categoryNames),
                        alternatives.map { SyncDisplayValue.fromValue(it, editionNames, itemNames, categoryNames) },
                        editionStableId = editionId,
                    )
                }
            }
        }

        val invalidTitles = source.titles.filter { it.sourceId != 0L && !valid(source, it) }
        val exclusions = source.exclusions +
            invalidTitles.map { "Excluded invalid backup title: ${it.name}" }
        val seasonExclusions = if (stack == Stack.ANIME && source.seasonsPresent) {
            val excludedPairs = invalidTitles.mapTo(HashSet()) { it.sourceId to it.url }
            val excludedIds = invalidTitles.filter { WireValidation.isValidUrl(it.url) }.mapTo(HashSet()) { key(it).id }
            fileTitles.filter { it.includeSeason }.mapNotNull { title ->
                val rawParent = title.parent
                when {
                    !validSeasonParent(title) -> "Excluded invalid backup season: ${title.name}"
                    rawParent != null &&
                        (
                            rawParent.sourceId == 0L ||
                                (rawParent.sourceId to rawParent.url) in excludedPairs ||
                                EditionKey(scope.collectionId, stack, rawParent.sourceId, rawParent.url).id in
                                excludedIds
                            ) ->
                        "Season references excluded title: ${title.name}"
                    else -> null
                }
            }
        } else {
            emptyList()
        }

        return BackupImportPreview(
            source,
            scope,
            stack,
            identityHash(
                fingerprint(store, local, imports),
                WireValidation.safeIdentityInput(Json.encodeToString(source)),
                accepted.sorted().toString(),
            ),
            entries + current.entries.filter { entry -> groupedFileTitles[entry.stableId] == null },
            current.discrepancies + discrepancies,
            categories + current.categories,
            exclusions + seasonExclusions,
            recoverable.distinct(),
            current,
        )
    }
}
