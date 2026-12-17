package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.UUID

internal class ReviewedBackupSync(
    private val repository: SyncPersistence,
    private val sourceId: String,
    private val guard: () -> Unit,
) {
    private val stack = requireNotNull(repository.organizationStack)
    private val collection = repository.scope.collectionId

    suspend fun state(): SyncState = repository.state()

    private suspend fun author(payload: Payload, basis: Set<String> = emptySet()) {
        repository.author(payload, basis, Origin.IMPORT)
    }

    suspend fun witnesses(titles: List<Pair<Long, String>>): Map<Pair<Long, String>, String> {
        val keys = titles.filter { it.first != 0L }.associateWith { (source, url) ->
            EditionKey(collection, stack, source, url)
        }
        val states = repository.reviewedBackupStates(keys.values.toSet())
        return keys.mapValues { (_, key) -> witness(states.getValue(key.id), key.id) }
    }

    private fun witness(state: SyncState, editionId: String): String {
        val edition = state.editionAliases[editionId] ?: editionId
        val fields = (state.registers + state.organization.registers).filterKeys { it.editionId == edition }
            .entries.sortedBy { it.key.toString() }
            .joinToString { (field, register) -> "$field:${register.provenance.sorted()}" }
        val barriers = state.history.barriers.filterValues {
            it.editionId == null || (state.editionAliases[it.editionId] ?: it.editionId) == edition
        }.keys.sorted()
        return identityHash(edition, fields, barriers.toString())
    }

    suspend fun category(name: String, localId: Long): String {
        guard()
        val state = repository.reviewedBackupCategories()
        val bound = repository.categoryBindings().filterValues { it == localId }.keys
            .map { state.aliases[it] ?: it }.distinct().singleOrNull()
        if (bound != null && !state.categoryDeleted(bound)) return bound
        val stable = UUID.nameUUIDFromBytes(
            identityHash(collection, stack.name, name).encodeToByteArray(),
        ).toString()
        repository.bindCategory(stable, localId)
        if (state.registers[FieldRef(Field.CATEGORY_NAME, categoryId = stable)] == null) {
            author(CreateCategory(stable, name))
        }
        return stable
    }

    suspend fun restore(
        title: BackupImportTitle,
        localId: Long,
        localItems: Map<String, Long>,
        memberships: Set<String>,
        localHistoryUrls: Set<String> = emptySet(),
        omitProgress: Boolean = false,
        checkWitness: (String?) -> Unit,
    ): Map<String, Long> {
        check(title.sourceId != 0L)
        guard()
        val key = EditionKey(collection, stack, title.sourceId, title.url)
        val items = if (omitProgress) emptyList() else title.items.distinctBy { it.url }
        val effectiveHistoryUrls = if (omitProgress) emptySet() else localHistoryUrls
        val batch = restoreBatched(title, key, localId, localItems, memberships, items, checkWitness)
        batch?.let { (history, snapshot) ->
            if (title.parent != null) restoreSeason(title, key.id, snapshot)
            guard()
            if (omitProgress) return emptyMap()
            return reviewedLocalHistoryTargets(snapshot, key, history, effectiveHistoryUrls)
                .filterKeys(localItems::containsKey)
        }
        val (history, snapshot) = restoreSequential(title, key, localId, localItems, memberships, items, checkWitness)
        if (omitProgress) return emptyMap()
        return reviewedLocalHistoryTargets(snapshot, key, history, effectiveHistoryUrls)
            .filterKeys(localItems::containsKey)
    }

    private suspend fun restoreSequential(
        title: BackupImportTitle,
        key: EditionKey,
        localId: Long,
        localItems: Map<String, Long>,
        memberships: Set<String>,
        items: List<BackupImportItem>,
        checkWitness: (String?) -> Unit,
    ): Pair<Map<String, Long>, SyncState> {
        var state = state()
        checkWitness(witness(state, key.id))
        val edition = state.editionAliases[key.id] ?: key.id
        if (state.editions[edition].orEmpty().none { it.value.key == key }) {
            author(DeclareEdition(key, title.name.syncLabel(key.id), title.sourceName.syncLabel(key.id)))
        }
        repository.bindEdition(key, localId)
        if (title.includeFavorite) decide(FieldRef(Field.FAVORITE, edition), Value.BooleanValue(title.favorite))
        memberships.forEach {
            decide(FieldRef(Field.MEMBERSHIP, editionId = edition, categoryId = it), Value.BooleanValue(true))
        }
        val restoredHistory = mutableMapOf<String, Long>()
        for (item in items) {
            guard()
            val localItemId = localItems[item.url]
            if (localItemId == null && item.catalogAvailable) continue
            val itemKey = ItemKey(key.id, item.url)
            state = state()
            val child = state.itemAliases[itemKey.id] ?: itemKey.id
            if (!requiresSyncState(item, state, child)) continue
            if (state.items[child].orEmpty().none { it.value.key == itemKey }) {
                author(DeclareItem(itemKey, item.name.syncLabel(child)))
            }
            localItemId?.let { repository.bindItem(itemKey, it) }
            state = state()
            val cycle = requireNotNull(state.itemCycles[child])
            progressFields(item, edition, child, cycle).forEach { (field, value) -> decide(field, value) }
            if (item.historyUtcMs.isNotEmpty()) {
                restoreHistory(title, itemKey, edition, child, cycle, item.historyUtcMs)?.let {
                    restoredHistory[item.url] = it
                }
            }
        }
        restoreSeason(title, edition, if (title.includeSeason) state() else state)
        guard()
        return restoredHistory to state()
    }

    private suspend fun restoreBatched(
        title: BackupImportTitle,
        key: EditionKey,
        localId: Long,
        localItems: Map<String, Long>,
        memberships: Set<String>,
        items: List<BackupImportItem>,
        checkWitness: (String?) -> Unit,
    ): Pair<Map<String, Long>, SyncState>? {
        val context = currentCoroutineContext()
        return repository.writeReviewedBackupBatch(
            checkCurrent = {
                context.ensureActive()
                guard()
            },
            edition = key.takeIf { title.parent == null },
        ) { batch ->
            val initial = batch.state
            val edition = key.id
            checkWitness(witness(initial, edition))
            val children = items.mapNotNull { item ->
                val local = localItems[item.url]
                val child = ItemKey(edition, item.url)
                if ((local == null && item.catalogAvailable) || !requiresSyncState(item, initial, child.id)) {
                    null
                } else {
                    Triple(item, child, local)
                }
            }
            // The sequential path observes earlier choices when URLs share a canonical item.
            if (edition in initial.editionAliases ||
                children.any { (_, child) -> child.id in initial.itemAliases }
            ) {
                return@writeReviewedBackupBatch null
            }
            val declarations = buildList<Payload> {
                if (initial.editions[edition].orEmpty().none { it.value.key == key }) {
                    add(DeclareEdition(key, title.name.syncLabel(edition), title.sourceName.syncLabel(edition)))
                }
                children.forEach { (item, child) ->
                    if (initial.items[child.id].orEmpty().none { it.value.key == child }) {
                        add(DeclareItem(child, item.name.syncLabel(child.id)))
                    }
                }
            }
            val root = ProgressCycles.editionRoot(collection, stack, edition)
            val editionCycle = initial.editionCycles[edition] ?: root
            // A title reset initializes newly declared items with the reset's provenance.
            val needsDeclarationProjection = editionCycle != root &&
                children.any { (_, child) -> child.id !in initial.itemCycles }
            if (needsDeclarationProjection) batch.author(declarations)
            val snapshot = batch.state
            val history = mutableMapOf<String, Long>()
            val decisions = buildList {
                fun addChoice(field: FieldRef, value: Value) {
                    choice(snapshot, field, value)?.let(::add)
                }

                if (title.includeFavorite) {
                    addChoice(FieldRef(Field.FAVORITE, edition), Value.BooleanValue(title.favorite))
                }
                memberships.forEach {
                    addChoice(
                        FieldRef(Field.MEMBERSHIP, editionId = edition, categoryId = it),
                        Value.BooleanValue(true),
                    )
                }
                children.forEach { (item, child) ->
                    val childId = child.id
                    val cycle = snapshot.itemCycles[childId] ?: run {
                        check(!needsDeclarationProjection)
                        CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, childId))
                    }
                    progressFields(item, edition, childId, cycle).forEach { (field, value) ->
                        addChoice(field, value)
                    }
                    if (item.historyUtcMs.isNotEmpty()) {
                        val (latest, imported) = planHistory(
                            snapshot,
                            title,
                            child,
                            edition,
                            childId,
                            cycle,
                            item.historyUtcMs,
                        )
                        latest?.let { history[item.url] = it }
                        addAll(imported)
                    }
                }
                if (stack == Stack.ANIME && title.includeSeason && title.parent == null) {
                    addChoice(FieldRef(Field.SEASON_PARENT, edition), Value.SeasonParentValue(null, title.seasonNumber))
                }
            }
            batch.author(if (needsDeclarationProjection) decisions else declarations + decisions)
            batch.bindEdition(key, localId)
            children.forEach { (_, child, id) -> id?.let { batch.bindItem(child, it) } }
            history to batch.state
        }
    }

    private fun requiresSyncState(item: BackupImportItem, state: SyncState, child: String): Boolean =
        !item.catalogAvailable ||
            item.historyUtcMs.any { it > 0 } ||
            item.includeProgress &&
            (item.completed || item.bookmark || item.position > 0 || item.filler == true) ||
            (state.itemAliases[child] ?: child) in state.items

    private fun progressFields(
        item: BackupImportItem,
        edition: String,
        child: String,
        cycle: CycleRef,
    ): List<Pair<FieldRef, Value>> = buildList {
        if (!item.includeProgress) return@buildList
        add(FieldRef(Field.COMPLETION, edition, child, cycle = cycle) to Value.BooleanValue(item.completed))
        add(FieldRef(Field.BOOKMARK, edition, child) to Value.BooleanValue(item.bookmark))
        item.filler?.let { add(FieldRef(Field.FILLER, edition, child) to Value.BooleanValue(it)) }
        val position = if (stack == Stack.MANGA) {
            Position.Pages(item.position.coerceAtLeast(0))
        } else {
            Position.Milliseconds(item.position.coerceAtLeast(0))
        }
        add(FieldRef(Field.POSITION, edition, child, cycle = cycle) to Value.PositionValue(position, child))
    }

    private suspend fun restoreSeason(title: BackupImportTitle, edition: String, state: SyncState) {
        if (title.includeSeason && stack == Stack.ANIME) {
            val parent = title.parent?.takeIf { it.sourceId != 0L }?.let {
                EditionKey(collection, stack, it.sourceId, it.url).id
            }
            val parentId = parent?.let { state.editionAliases[it] ?: it }
            if (title.parent == null || parentId in state.editions) {
                val field = FieldRef(Field.SEASON_PARENT, edition)
                val decision = choice(state, field, Value.SeasonParentValue(parentId, title.seasonNumber))
                if (decision != null) {
                    guard()
                    author(decision, decision.previewBasis)
                }
                if (parentId != null) {
                    val field = FieldRef(Field.SEASON_ORDER, parentId)
                    val organization = (if (decision == null) state else state()).organization
                    val current = (organization.registers[field]?.value as? Value.IdsValue)?.ids.orEmpty()
                    val children = organization.effectiveSeasonParents.filterValues { it == parentId }.keys
                    val order = (current + children.sorted()).distinct().filter { it in children && it != edition }
                        .toMutableList()
                    order.add(title.seasonOrder.coerceIn(0, order.size.toLong()).toInt(), edition)
                    decide(field, Value.IdsValue(order))
                }
            }
        }
    }

    private suspend fun restoreHistory(
        title: BackupImportTitle,
        key: ItemKey,
        edition: String,
        child: String,
        cycle: CycleRef,
        times: List<Long>,
    ): Long? {
        val (latest, imported) = planHistory(state(), title, key, edition, child, cycle, times)
        for (decision in imported) {
            guard()
            author(decision)
        }
        return latest
    }

    private fun planHistory(
        state: SyncState,
        title: BackupImportTitle,
        key: ItemKey,
        edition: String,
        child: String,
        cycle: CycleRef,
        times: List<Long>,
    ): Pair<Long?, List<ImportDecision>> {
        if (state.history.barriers.values.any {
                (it.editionId == null || (state.editionAliases[it.editionId] ?: it.editionId) == edition) &&
                    (it.itemId == null || (state.itemAliases[it.itemId] ?: it.itemId) == child)
            }
        ) {
            return null to emptyList()
        }
        val known = state.history.eligibleActivities.values.filter {
            (state.itemAliases[it.item.id] ?: it.item.id) == child
        }.mapTo(hashSetOf()) { it.occurredAtUtcMs }
        val imported = times.distinct().filter { it > 0 && it !in known }.map { time ->
            val decision = identityHash("reviewed-backup-history", edition, child, time.toString())
            val activity = RecordActivity(
                decision,
                key,
                cycle,
                time,
                0,
                emptySet(),
                title.url.syncLabel(edition),
                key.url.syncLabel(child),
            )
            ImportDecision(sourceId, decision, emptySet(), activity = activity)
        }
        return (known + times).maxOrNull()?.takeIf { it > 0 } to imported
    }

    private suspend fun decide(field: FieldRef, value: Value) {
        val decision = choice(state(), field, value) ?: return
        guard()
        author(decision, decision.previewBasis)
    }

    private fun choice(state: SyncState, field: FieldRef, value: Value): ImportDecision? {
        val register = state.registers[field] ?: state.organization.registers[field]
        val known = register?.candidates?.singleOrNull()?.value
        if (known == value ||
            known is Value.PositionValue &&
            value is Value.PositionValue &&
            known.position == value.position
        ) {
            return null
        }
        val basis = register?.provenance.orEmpty()
        val decision =
            identityHash("reviewed-backup-choice", field.toString(), value.toString(), basis.sorted().toString())
        val choice = if (value is Value.PositionValue) {
            value.copy(branchId = ProgressCycles.importBranch(sourceId, decision))
        } else {
            value
        }
        return ImportDecision(sourceId, decision, basis, field, choice)
    }

    private fun String.syncLabel(fallback: String): String = takeIf {
        it.encodeToByteArray().size <= SyncWire.MAX_TEXT_BYTES
    } ?: fallback
}

internal fun reviewedLocalHistoryTargets(
    state: SyncState,
    key: EditionKey,
    history: Map<String, Long>,
    localHistoryUrls: Set<String>,
): Map<String, Long> {
    if (localHistoryUrls.isEmpty()) return history
    val edition = state.editionAliases[key.id] ?: key.id
    if (edition in state.blockedEditions) return history
    return history + localHistoryUrls.filter { url ->
        val item = ItemKey(key.id, url).id.let { state.itemAliases[it] ?: it }
        state.history.barriers.values.none {
            (it.editionId == null || (state.editionAliases[it.editionId] ?: it.editionId) == edition) &&
                (it.itemId == null || (state.itemAliases[it.itemId] ?: it.itemId) == item)
        }
    }.filterNot(history::containsKey).associateWith { 0L }
}
