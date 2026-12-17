package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CatalogContentTarget
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.identityHash
import aniyomi.domain.sync.causal.trailingSlashAlternate
import tachiyomi.data.Database
import tachiyomi.mi.data.AnimeDatabase

internal data class PreparedSparseCatalogAdmission(
    val declareCommands: List<SyncCommand>,
    val remappedKeys: Map<String, ItemKey>,
)

internal fun Database.sparseCatalogTargets(
    scope: SyncScope,
    editionLocalId: Long,
    itemLocalIds: List<Long>,
): Map<Long, CatalogContentTarget> {
    val parent = mangaQueries.getMangaById(editionLocalId).executeAsOneOrNull() ?: return emptyMap()
    val edition = EditionKey(scope.collectionId, Stack.MANGA, parent.source_id, parent.remote_url)
    val bindings = syncQueries.getBindingSnapshotsForLocal("edition", editionLocalId)
    val binding = bindings.singleOrNull() ?: return emptyMap()
    if (binding.collectionId != scope.collectionId ||
        binding.dataEpoch != scope.dataEpoch ||
        binding.stableId != edition.id ||
        binding.sourceId != edition.sourceId ||
        binding.urlFingerprint != ItemKey(edition.id, edition.url).urlHash
    ) {
        return emptyMap()
    }
    val generation = syncIncorporationQueries.generation("edition", editionLocalId).executeAsOneOrNull()
        ?: return emptyMap()
    val ids = itemLocalIds.filter { it > 0 }.distinct()
    val children = ids.chunked(900).flatMap { syncSecondaryQueries.sparseCatalogItems(it).executeAsList() }
    val childBindings = ids.chunked(900).flatMap {
        syncSecondaryQueries.rowBindingSnapshots("item", it)
    }.groupBy { it.localId }
    val keys = children.associate { it.id to ItemKey(edition.id, it.remote_url) }
    val altKeys = children.mapNotNull { row ->
        trailingSlashAlternate(row.remote_url)?.let { row.id to ItemKey(edition.id, it) }
    }.toMap()
    val allKeyIds = (keys.values.map { it.id } + altKeys.values.map { it.id }).distinct()
    val retainedBindings = allKeyIds.chunked(900).flatMap {
        syncSecondaryQueries.sparseRetainedItems(scope.collectionId, scope.dataEpoch, it).executeAsList()
    }.associateBy { it.stable_id }
    val knownItems = allKeyIds.chunked(900).flatMap {
        syncSecondaryQueries.sparseKnownItems(scope.collectionId, scope.dataEpoch, it).executeAsList()
    }.mapNotNullTo(HashSet<String>()) { it.item_id }
    return children.mapNotNull { row ->
        if (row.parent_id != editionLocalId ||
            row.generation == null ||
            childBindings[row.id].orEmpty().isNotEmpty()
        ) {
            return@mapNotNull null
        }
        val rawItem = keys.getValue(row.id)
        val altItem = altKeys[row.id]
        val useAlt = rawItem.id !in retainedBindings &&
            rawItem.id !in knownItems &&
            altItem != null &&
            (altItem.id in retainedBindings || altItem.id in knownItems) &&
            retainedBindings[altItem.id]?.local_id == null &&
            syncIncorporationQueries.findItem(editionLocalId, altItem.url).executeAsOneOrNull() == null
        val item = if (useAlt) requireNotNull(altItem) else rawItem
        val retained = retainedBindings[item.id]
        if (retained != null &&
            (
                retained.parent_stable_id != edition.id ||
                    retained.url_fingerprint != item.urlHash ||
                    retained.local_id != null
                )
        ) {
            return@mapNotNull null
        }
        if (retained == null &&
            (
                row.completed ||
                    row.bookmark ||
                    row.position > 0 ||
                    false ||
                    row.has_history
                )
        ) {
            return@mapNotNull null
        }
        row.id to CatalogContentTarget(
            edition,
            item,
            SecondaryContentIdentity(
                editionLocalId, edition.sourceId, edition.url, row.id, row.remote_url,
                generation, row.generation, bindings.map { it.toString() }.toSet(), emptySet(),
            ),
        )
    }.toMap()
}

internal fun Database.prepareSparseCatalogTargets(
    scope: SyncScope,
    observations: List<SecondaryContentIdentity>,
    store: SyncStore,
    engine: DurableSyncEngine,
    batchOperationId: String,
): PreparedSparseCatalogAdmission {
    if (observations.isEmpty()) return PreparedSparseCatalogAdmission(emptyList(), emptyMap())
    val distinctObservations = observations.distinctBy { it.itemId }
    val remappedKeys = HashMap<String, ItemKey>()
    val declareCommands = mutableListOf<SyncCommand>()
    val editionsByLocalId = HashMap<Long, EditionKey>()
    val itemBindings = distinctObservations.map { it.itemId }.chunked(900).flatMap { ids ->
        syncSecondaryQueries.rowBindingSnapshots("item", ids)
    }.groupBy { it.localId }
    val unboundByEdition = LinkedHashMap<Long, MutableList<SecondaryContentIdentity>>()
    for (observation in distinctObservations) {
        val edition = editionsByLocalId.getOrPut(observation.editionId) {
            val parent = requireNotNull(mangaQueries.getMangaById(observation.editionId).executeAsOneOrNull())
            require(parent.source_id == observation.sourceId && parent.remote_url == observation.url)
            EditionKey(scope.collectionId, Stack.MANGA, parent.source_id, parent.remote_url)
        }
        val rawItem = ItemKey(edition.id, requireNotNull(observation.itemUrl))
        val altUrl = trailingSlashAlternate(rawItem.url)
        val altItem = altUrl?.let { ItemKey(edition.id, it) }
        val current = itemBindings[observation.itemId].orEmpty()
        if (current.isNotEmpty()) {
            require(current.size == 1)
            val bound = current.single()
            val matched = when {
                bound.stableId == rawItem.id && bound.urlFingerprint == rawItem.urlHash -> rawItem
                altItem != null && bound.stableId == altItem.id && bound.urlFingerprint == altItem.urlHash -> altItem
                else -> error("Catalog item binding mismatch")
            }
            require(
                bound.collectionId == scope.collectionId &&
                    bound.dataEpoch == scope.dataEpoch &&
                    bound.parentStableId == edition.id,
            )
            engine.localItem(store, matched)
            if (matched != rawItem) remappedKeys[rawItem.id] = matched
        } else {
            unboundByEdition.getOrPut(observation.editionId) { mutableListOf() }.add(observation)
        }
    }
    if (unboundByEdition.isEmpty()) return PreparedSparseCatalogAdmission(emptyList(), remappedKeys)
    val neededEditions = unboundByEdition.keys.mapTo(linkedSetOf()) { editionsByLocalId.getValue(it) }
    val snapshots = engine.reviewedBackupStates(store, neededEditions)
    val declaredIds = HashSet<String>()
    for ((editionLocalId, group) in unboundByEdition) {
        val edition = editionsByLocalId.getValue(editionLocalId)
        val snapshot = snapshots.getValue(edition.id)
        val capturedByItem = sparseCatalogTargets(scope, editionLocalId, group.map { it.itemId })
        for (observation in group) {
            val captured = requireNotNull(capturedByItem[observation.itemId]) { "Catalog item needs review" }
            require(captured.observation == observation) { "Catalog item changed after observation" }
            val rawItem = ItemKey(edition.id, requireNotNull(observation.itemUrl))
            val altUrl = trailingSlashAlternate(rawItem.url)
            val altItem = altUrl?.let { ItemKey(edition.id, it) }
            val targetItem = if (snapshot.hasCatalogIdentity(rawItem)) {
                rawItem
            } else if (altItem != null &&
                snapshot.hasCatalogIdentity(altItem) &&
                store.binding("item", altItem.id)?.localId == null &&
                syncIncorporationQueries.findItem(observation.editionId, requireNotNull(altUrl)).executeAsOneOrNull() ==
                null
            ) {
                syncIncorporationQueries.alignItemUrl(altUrl, observation.itemId)
                altItem
            } else {
                val local = requireNotNull(chapterQueries.getChapterById(observation.itemId).executeAsOneOrNull())
                val opId = identityHash("catalog-first-mutation", batchOperationId, observation.itemId.toString())
                if (declaredIds.add(rawItem.id) && store.eventById(opId) == null) {
                    declareCommands += SyncCommand(DeclareItem(rawItem, local.remote_name), emptySet(), opId)
                }
                rawItem
            }
            engine.recordItemBinding(store, targetItem, observation.itemId)
            if (targetItem != rawItem) remappedKeys[rawItem.id] = targetItem
        }
    }
    return PreparedSparseCatalogAdmission(declareCommands, remappedKeys)
}

internal fun Database.admitSparseCatalogTarget(
    scope: SyncScope,
    observation: SecondaryContentIdentity,
    store: SyncStore,
    engine: DurableSyncEngine,
    operationId: String,
): ItemKey {
    val parent = requireNotNull(mangaQueries.getMangaById(observation.editionId).executeAsOneOrNull())
    require(parent.source_id == observation.sourceId && parent.remote_url == observation.url)
    val edition = EditionKey(scope.collectionId, Stack.MANGA, parent.source_id, parent.remote_url)
    val rawItem = ItemKey(edition.id, requireNotNull(observation.itemUrl))
    val altUrl = trailingSlashAlternate(rawItem.url)
    val altItem = altUrl?.let { ItemKey(edition.id, it) }
    val current = syncQueries.getBindingSnapshotsForLocal("item", observation.itemId)
    if (current.isNotEmpty()) {
        require(current.size == 1)
        val bound = current.single()
        val matched = when {
            bound.stableId == rawItem.id && bound.urlFingerprint == rawItem.urlHash -> rawItem
            altItem != null && bound.stableId == altItem.id && bound.urlFingerprint == altItem.urlHash -> altItem
            else -> error("Catalog item binding mismatch")
        }
        require(
            bound.collectionId == scope.collectionId &&
                bound.dataEpoch == scope.dataEpoch &&
                bound.parentStableId == edition.id,
        )
        engine.localItem(store, matched)
        return matched
    }
    val captured = requireNotNull(
        sparseCatalogTargets(scope, observation.editionId, listOf(observation.itemId))[
            observation.itemId,
        ],
    ) { "Catalog item needs review" }
    require(captured.observation == observation) { "Catalog item changed after observation" }
    val local = requireNotNull(chapterQueries.getChapterById(observation.itemId).executeAsOneOrNull())
    val snapshot = engine.reviewedBackupStates(store, setOf(edition)).getValue(edition.id)
    val targetItem = if (snapshot.hasCatalogIdentity(rawItem)) {
        rawItem
    } else if (altItem != null &&
        snapshot.hasCatalogIdentity(altItem) &&
        store.binding("item", altItem.id)?.localId == null &&
        syncIncorporationQueries.findItem(observation.editionId, requireNotNull(altUrl)).executeAsOneOrNull() == null
    ) {
        syncIncorporationQueries.alignItemUrl(altUrl, observation.itemId)
        altItem
    } else {
        engine.author(
            store,
            DeclareItem(rawItem, local.remote_name),
            emptySet(),
            aniyomi.domain.sync.causal.Origin.LOCAL_PUBLIC,
            operationId,
        )
        rawItem
    }
    engine.bindItem(store, targetItem, observation.itemId)
    return targetItem
}

internal fun AnimeDatabase.sparseCatalogTargets(
    scope: SyncScope,
    editionLocalId: Long,
    itemLocalIds: List<Long>,
): Map<Long, CatalogContentTarget> {
    val parent = animeQueries.getAnimeById(editionLocalId).executeAsOneOrNull() ?: return emptyMap()
    val edition = EditionKey(scope.collectionId, Stack.ANIME, parent.source_id, parent.remote_url)
    val bindings = syncQueries.getBindingSnapshotsForLocal("edition", editionLocalId)
    val binding = bindings.singleOrNull() ?: return emptyMap()
    if (binding.collectionId != scope.collectionId ||
        binding.dataEpoch != scope.dataEpoch ||
        binding.stableId != edition.id ||
        binding.sourceId != edition.sourceId ||
        binding.urlFingerprint != ItemKey(edition.id, edition.url).urlHash
    ) {
        return emptyMap()
    }
    val generation = syncIncorporationQueries.generation("edition", editionLocalId).executeAsOneOrNull()
        ?: return emptyMap()
    val ids = itemLocalIds.filter { it > 0 }.distinct()
    val children = ids.chunked(900).flatMap { syncSecondaryQueries.sparseCatalogItems(it).executeAsList() }
    val childBindings = ids.chunked(900).flatMap {
        syncSecondaryQueries.rowBindingSnapshots("item", it)
    }.groupBy { it.localId }
    val keys = children.associate { it.id to ItemKey(edition.id, it.remote_url) }
    val altKeys = children.mapNotNull { row ->
        trailingSlashAlternate(row.remote_url)?.let { row.id to ItemKey(edition.id, it) }
    }.toMap()
    val allKeyIds = (keys.values.map { it.id } + altKeys.values.map { it.id }).distinct()
    val retainedBindings = allKeyIds.chunked(900).flatMap {
        syncSecondaryQueries.sparseRetainedItems(scope.collectionId, scope.dataEpoch, it).executeAsList()
    }.associateBy { it.stable_id }
    val knownItems = allKeyIds.chunked(900).flatMap {
        syncSecondaryQueries.sparseKnownItems(scope.collectionId, scope.dataEpoch, it).executeAsList()
    }.mapNotNullTo(HashSet<String>()) { it.item_id }
    return children.mapNotNull { row ->
        if (row.parent_id != editionLocalId ||
            row.generation == null ||
            childBindings[row.id].orEmpty().isNotEmpty()
        ) {
            return@mapNotNull null
        }
        val rawItem = keys.getValue(row.id)
        val altItem = altKeys[row.id]
        val useAlt = rawItem.id !in retainedBindings &&
            rawItem.id !in knownItems &&
            altItem != null &&
            (altItem.id in retainedBindings || altItem.id in knownItems) &&
            retainedBindings[altItem.id]?.local_id == null &&
            syncIncorporationQueries.findItem(editionLocalId, altItem.url).executeAsOneOrNull() == null
        val item = if (useAlt) requireNotNull(altItem) else rawItem
        val retained = retainedBindings[item.id]
        if (retained != null &&
            (
                retained.parent_stable_id != edition.id ||
                    retained.url_fingerprint != item.urlHash ||
                    retained.local_id != null
                )
        ) {
            return@mapNotNull null
        }
        if (retained == null &&
            (
                row.completed ||
                    row.bookmark ||
                    row.position > 0 ||
                    row.filler == true ||
                    row.has_history
                )
        ) {
            return@mapNotNull null
        }
        row.id to CatalogContentTarget(
            edition,
            item,
            SecondaryContentIdentity(
                editionLocalId, edition.sourceId, edition.url, row.id, row.remote_url,
                generation, row.generation, bindings.map { it.toString() }.toSet(), emptySet(),
            ),
        )
    }.toMap()
}

internal fun AnimeDatabase.prepareSparseCatalogTargets(
    scope: SyncScope,
    observations: List<SecondaryContentIdentity>,
    store: SyncStore,
    engine: DurableSyncEngine,
    batchOperationId: String,
): PreparedSparseCatalogAdmission {
    if (observations.isEmpty()) return PreparedSparseCatalogAdmission(emptyList(), emptyMap())
    val distinctObservations = observations.distinctBy { it.itemId }
    val remappedKeys = HashMap<String, ItemKey>()
    val declareCommands = mutableListOf<SyncCommand>()
    val editionsByLocalId = HashMap<Long, EditionKey>()
    val itemBindings = distinctObservations.map { it.itemId }.chunked(900).flatMap { ids ->
        syncSecondaryQueries.rowBindingSnapshots("item", ids)
    }.groupBy { it.localId }
    val unboundByEdition = LinkedHashMap<Long, MutableList<SecondaryContentIdentity>>()
    for (observation in distinctObservations) {
        val edition = editionsByLocalId.getOrPut(observation.editionId) {
            val parent = requireNotNull(animeQueries.getAnimeById(observation.editionId).executeAsOneOrNull())
            require(parent.source_id == observation.sourceId && parent.remote_url == observation.url)
            EditionKey(scope.collectionId, Stack.ANIME, parent.source_id, parent.remote_url)
        }
        val rawItem = ItemKey(edition.id, requireNotNull(observation.itemUrl))
        val altUrl = trailingSlashAlternate(rawItem.url)
        val altItem = altUrl?.let { ItemKey(edition.id, it) }
        val current = itemBindings[observation.itemId].orEmpty()
        if (current.isNotEmpty()) {
            require(current.size == 1)
            val bound = current.single()
            val matched = when {
                bound.stableId == rawItem.id && bound.urlFingerprint == rawItem.urlHash -> rawItem
                altItem != null && bound.stableId == altItem.id && bound.urlFingerprint == altItem.urlHash -> altItem
                else -> error("Catalog item binding mismatch")
            }
            require(
                bound.collectionId == scope.collectionId &&
                    bound.dataEpoch == scope.dataEpoch &&
                    bound.parentStableId == edition.id,
            )
            engine.localItem(store, matched)
            if (matched != rawItem) remappedKeys[rawItem.id] = matched
        } else {
            unboundByEdition.getOrPut(observation.editionId) { mutableListOf() }.add(observation)
        }
    }
    if (unboundByEdition.isEmpty()) return PreparedSparseCatalogAdmission(emptyList(), remappedKeys)
    val neededEditions = unboundByEdition.keys.mapTo(linkedSetOf()) { editionsByLocalId.getValue(it) }
    val snapshots = engine.reviewedBackupStates(store, neededEditions)
    val declaredIds = HashSet<String>()
    for ((editionLocalId, group) in unboundByEdition) {
        val edition = editionsByLocalId.getValue(editionLocalId)
        val snapshot = snapshots.getValue(edition.id)
        val capturedByItem = sparseCatalogTargets(scope, editionLocalId, group.map { it.itemId })
        for (observation in group) {
            val captured = requireNotNull(capturedByItem[observation.itemId]) { "Catalog item needs review" }
            require(captured.observation == observation) { "Catalog item changed after observation" }
            val rawItem = ItemKey(edition.id, requireNotNull(observation.itemUrl))
            val altUrl = trailingSlashAlternate(rawItem.url)
            val altItem = altUrl?.let { ItemKey(edition.id, it) }
            val targetItem = if (snapshot.hasCatalogIdentity(rawItem)) {
                rawItem
            } else if (altItem != null &&
                snapshot.hasCatalogIdentity(altItem) &&
                store.binding("item", altItem.id)?.localId == null &&
                syncIncorporationQueries.findItem(observation.editionId, requireNotNull(altUrl)).executeAsOneOrNull() ==
                null
            ) {
                syncIncorporationQueries.alignItemUrl(altUrl, observation.itemId)
                altItem
            } else {
                val local = requireNotNull(episodeQueries.getEpisodeById(observation.itemId).executeAsOneOrNull())
                val opId = identityHash("catalog-first-mutation", batchOperationId, observation.itemId.toString())
                if (declaredIds.add(rawItem.id) && store.eventById(opId) == null) {
                    declareCommands += SyncCommand(DeclareItem(rawItem, local.remote_name), emptySet(), opId)
                }
                rawItem
            }
            engine.recordItemBinding(store, targetItem, observation.itemId)
            if (targetItem != rawItem) remappedKeys[rawItem.id] = targetItem
        }
    }
    return PreparedSparseCatalogAdmission(declareCommands, remappedKeys)
}

internal fun AnimeDatabase.admitSparseCatalogTarget(
    scope: SyncScope,
    observation: SecondaryContentIdentity,
    store: SyncStore,
    engine: DurableSyncEngine,
    operationId: String,
): ItemKey {
    val parent = requireNotNull(animeQueries.getAnimeById(observation.editionId).executeAsOneOrNull())
    require(parent.source_id == observation.sourceId && parent.remote_url == observation.url)
    val edition = EditionKey(scope.collectionId, Stack.ANIME, parent.source_id, parent.remote_url)
    val rawItem = ItemKey(edition.id, requireNotNull(observation.itemUrl))
    val altUrl = trailingSlashAlternate(rawItem.url)
    val altItem = altUrl?.let { ItemKey(edition.id, it) }
    val current = syncQueries.getBindingSnapshotsForLocal("item", observation.itemId)
    if (current.isNotEmpty()) {
        require(current.size == 1)
        val bound = current.single()
        val matched = when {
            bound.stableId == rawItem.id && bound.urlFingerprint == rawItem.urlHash -> rawItem
            altItem != null && bound.stableId == altItem.id && bound.urlFingerprint == altItem.urlHash -> altItem
            else -> error("Catalog item binding mismatch")
        }
        require(
            bound.collectionId == scope.collectionId &&
                bound.dataEpoch == scope.dataEpoch &&
                bound.parentStableId == edition.id,
        )
        engine.localItem(store, matched)
        return matched
    }
    val captured = requireNotNull(
        sparseCatalogTargets(scope, observation.editionId, listOf(observation.itemId))[
            observation.itemId,
        ],
    ) { "Catalog item needs review" }
    require(captured.observation == observation) { "Catalog item changed after observation" }
    val local = requireNotNull(episodeQueries.getEpisodeById(observation.itemId).executeAsOneOrNull())
    val snapshot = engine.reviewedBackupStates(store, setOf(edition)).getValue(edition.id)
    val targetItem = if (snapshot.hasCatalogIdentity(rawItem)) {
        rawItem
    } else if (altItem != null &&
        snapshot.hasCatalogIdentity(altItem) &&
        store.binding("item", altItem.id)?.localId == null &&
        syncIncorporationQueries.findItem(observation.editionId, requireNotNull(altUrl)).executeAsOneOrNull() == null
    ) {
        syncIncorporationQueries.alignItemUrl(altUrl, observation.itemId)
        altItem
    } else {
        engine.author(
            store,
            DeclareItem(rawItem, local.remote_name),
            emptySet(),
            aniyomi.domain.sync.causal.Origin.LOCAL_PUBLIC,
            operationId,
        )
        rawItem
    }
    engine.bindItem(store, targetItem, observation.itemId)
    return targetItem
}

internal fun SyncState.hasCatalogIdentity(key: ItemKey): Boolean {
    val parent = editionAliases[key.editionId] ?: key.editionId
    return items[itemAliases[key.id] ?: key.id].orEmpty().any {
        (editionAliases[it.value.key.editionId] ?: it.value.key.editionId) == parent
    }
}
