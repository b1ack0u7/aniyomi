package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class BackupImportProjectionTracker(
    private val scope: SyncScope,
    private val stack: Stack,
    private val engine: DurableSyncEngine,
    private val localEngine: LocalIncorporationEngine,
) {
    fun localCategories(store: SyncStore, local: IncorporationStore): Map<Long, String> {
        val bindings = store.categoryBindings()
        val byLocal = bindings.entries.associate { it.value to it.key }
        return local.categories().associate { category ->
            val id = byLocal[category.id]
                ?: identityHash("category", scope.collectionId, scope.deviceId, category.id.toString())
            category.id to id
        }
    }

    fun projectionKey(local: IncorporationStore, title: IncorporationLocalTitle, field: FieldRef): String {
        val child = title.items.find { ItemKey(field.editionId!!, it.url).id == field.itemId }
        return listOf(
            "field",
            field.kind.name,
            title.id.toString(),
            local.generation("edition", title.id).toString(),
            child?.id?.toString().orEmpty(),
            child?.let { local.generation("item", it.id).toString() }.orEmpty(),
        ).joinToString(":")
    }

    private fun projectionKeyIndexed(
        editionGeneration: Long,
        itemByUrlId: Map<String, Pair<IncorporationLocalItem, Long?>>,
        titleId: Long,
        field: FieldRef,
    ): String {
        val childPair = field.itemId?.let { itemByUrlId[it] }
        return listOf(
            "field",
            field.kind.name,
            titleId.toString(),
            editionGeneration.toString(),
            childPair?.first?.id?.toString().orEmpty(),
            childPair?.second?.toString().orEmpty(),
        ).joinToString(":")
    }

    fun projectedValue(value: Value): String = Json.encodeToString(value)

    fun seasonKey(local: IncorporationStore, title: IncorporationLocalTitle): String =
        "season:${title.id}:${local.generation("edition", title.id)}"

    private fun seasonValueIndexed(
        title: IncorporationLocalTitle,
        parent: IncorporationLocalTitle?,
        parentGen: Long?,
    ): String = identityHash(
        title.parent.toString(),
        title.seasonNumber.toString(),
        title.seasonOrder.toString(),
        title.seasonProjectionSuppressed.toString(),
        parent?.source.toString(),
        parent?.url.orEmpty(),
        parentGen.toString(),
    )

    fun seasonValue(local: IncorporationStore, title: IncorporationLocalTitle): String {
        val parent = title.parent?.let(local::title)
        val parentGen = parent?.let { local.generation("edition", it.id) }
        return seasonValueIndexed(title, parent, parentGen)
    }

    fun orderValue(local: IncorporationStore): String = identityHash(
        local.categories().sortedWith(compareBy({ it.order }, { it.id })).map {
            it.id to local.generation("category", it.id)
        }.toString(),
    )

    fun buildBaseline(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
    ): IncorporationStore {
        val projected = imports.projections()
        val categories = localCategories(store, local)
        val state = engine.state(store)
        val personal = SparsePersonalState(state)
        var cachedRawTitles: List<IncorporationLocalTitle>? = null
        var cachedRawTitlesById: Map<Long, IncorporationLocalTitle>? = null
        var cachedTitles: List<IncorporationLocalTitle>? = null
        var cachedCategories: List<IncorporationLocalCategory>? = null
        var cachedCategoryOrder: Boolean? = null
        val cachedSingleTitles = HashMap<Long, IncorporationLocalTitle?>()
        val generations = HashMap<Pair<String, Long>, Long?>()

        fun preloadGenerations(titles: List<IncorporationLocalTitle>, categoryIds: Collection<Long>) {
            val missingEditions = titles.map { it.id }.filter { ("edition" to it) !in generations }
            if (missingEditions.isNotEmpty()) {
                val map = local.generations("edition", missingEditions)
                missingEditions.forEach { id -> generations["edition" to id] = map[id] }
            }
            val missingItems = titles.flatMap { it.items }.map { it.id }.filter { ("item" to it) !in generations }
            if (missingItems.isNotEmpty()) {
                val map = local.generations("item", missingItems)
                missingItems.forEach { id -> generations["item" to id] = map[id] }
            }
            val missingCats = categoryIds.filter { ("category" to it) !in generations }
            if (missingCats.isNotEmpty()) {
                val map = local.generations("category", missingCats)
                missingCats.forEach { id -> generations["category" to id] = map[id] }
            }
        }

        fun generationOf(kind: String, id: Long): Long? =
            generations.getOrPut(kind to id) { local.generation(kind, id) }

        fun rawTitlesList(): List<IncorporationLocalTitle> =
            cachedRawTitles ?: local.titles().also { loaded ->
                cachedRawTitles = loaded
                preloadGenerations(loaded, categories.keys)
            }

        fun rawTitleById(id: Long): IncorporationLocalTitle? {
            val map = cachedRawTitlesById
            return if (map != null) map[id] else cachedSingleTitles[id] ?: local.title(id)
        }

        fun transformTitle(title: IncorporationLocalTitle): IncorporationLocalTitle {
            val editionId = EditionKey(scope.collectionId, stack, title.source, title.url).id
            val edGen = generationOf("edition", title.id) ?: 0L
            val itemByUrlId = HashMap<String, Pair<IncorporationLocalItem, Long?>>(title.items.size * 2)
            for (child in title.items) {
                itemByUrlId[ItemKey(editionId, child.url).id] = child to generationOf("item", child.id)
            }
            val raw = localEngine.rawFields(title, categories)
            val fields = personal.select(raw)
            val mask = fields.filter { (field, value) ->
                if (field.kind == Field.MEMBERSHIP) {
                    false
                } else {
                    val pKey = projectionKeyIndexed(edGen, itemByUrlId, title.id, field)
                    projected[pKey] != projectedValue(value)
                }
            }.mapTo(HashSet()) { it.first.toString() }
            val currentMemberships = identityHash(
                title.categories.sorted().map { it to generationOf("category", it) }.toString(),
            )
            if (projected["memberships:${title.id}:$edGen"] != currentMemberships) {
                for ((field, _) in fields) {
                    if (field.kind == Field.MEMBERSHIP) mask.add(field.toString())
                }
            }
            val parentTitle = title.parent?.let(::rawTitleById)
            val parentGen = parentTitle?.let { generationOf("edition", it.id) }
            val currentSeasonValue = seasonValueIndexed(title, parentTitle, parentGen)
            val currentSeasonKey = "season:${title.id}:$edGen"
            return title.copy(
                fieldMask = mask,
                seasonProjectionSuppressed = title.seasonProjectionSuppressed ||
                    projected[currentSeasonKey] == currentSeasonValue,
            )
        }

        return object : IncorporationStore by local {
            override fun hasPendingBackupImport(): Boolean = false

            override fun categories(): List<IncorporationLocalCategory> =
                cachedCategories ?: local.categories().also { cachedCategories = it }

            override fun titles(): List<IncorporationLocalTitle> =
                cachedTitles ?: rawTitlesList().also { list ->
                    cachedRawTitlesById = list.associateBy { it.id }
                }.map(::transformTitle).also { cachedTitles = it }

            override fun title(id: Long): IncorporationLocalTitle? =
                cachedSingleTitles.getOrPut(id) { local.title(id)?.let(::transformTitle) }

            override fun titlesByIds(ids: Collection<Long>): List<IncorporationLocalTitle> {
                if (ids.isEmpty()) return emptyList()
                val missing = ids.distinct().filter { it !in cachedSingleTitles }
                if (missing.isNotEmpty()) {
                    val loaded = local.titlesByIds(missing)
                    preloadGenerations(loaded, categories.keys)
                    val loadedById = loaded.associateBy { it.id }
                    missing.forEach { id ->
                        cachedSingleTitles[id] = loadedById[id]?.let(::transformTitle)
                    }
                }
                return ids.mapNotNull { cachedSingleTitles[it] }
            }

            override fun includeCategoryOrder(): Boolean =
                cachedCategoryOrder ?: (
                    local.includeCategoryOrder() && projected["category-order"] != orderValue(this)
                    ).also {
                    cachedCategoryOrder = it
                }
        }
    }

    fun rememberAllProjections(store: SyncStore, local: IncorporationStore, imports: BackupImportStore) {
        val categories = localCategories(store, local)
        val rawTitles = local.titles()
        val titlesById = rawTitles.associateBy { it.id }
        val edGens = local.generations("edition", rawTitles.map { it.id })
        val itemGens = local.generations("item", rawTitles.flatMap { t -> t.items.map { it.id } })
        val catBindings = store.categoryBindings()
        val catIds = (
            categories.keys + rawTitles.flatMap {
                it.categories
            } + catBindings.values.filterNotNull()
            ).distinct()
        val catGens = local.generations("category", catIds)
        for (title in rawTitles) {
            val editionId = EditionKey(scope.collectionId, stack, title.source, title.url).id
            val edGen = edGens[title.id] ?: 0L
            val itemByUrlId = HashMap<String, Pair<IncorporationLocalItem, Long?>>(title.items.size * 2)
            for (child in title.items) {
                itemByUrlId[ItemKey(editionId, child.url).id] = child to itemGens[child.id]
            }
            localEngine.rawFields(title.copy(fieldMask = null), categories).forEach { (field, value) ->
                if (field.kind != Field.MEMBERSHIP) {
                    imports.projected(projectionKeyIndexed(edGen, itemByUrlId, title.id, field), projectedValue(value))
                }
            }
            val parentTitle = title.parent?.let(titlesById::get)
            val parentGen = parentTitle?.let { edGens[it.id] }
            imports.projected("season:${title.id}:$edGen", seasonValueIndexed(title, parentTitle, parentGen))
            imports.projected(
                "memberships:${title.id}:$edGen",
                identityHash(title.categories.sorted().map { it to catGens[it] }.toString()),
            )
        }
        imports.projected("category-order", orderValue(local))
        catBindings.forEach { (id, row) ->
            if (row != null && catGens[row] != null) {
                local.complete("category:$id", row, "category")
            }
        }
    }

    fun rememberTouchedProjections(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        touchedTitleLocalIds: Set<Long>,
        updateCategories: Boolean,
    ) {
        if (touchedTitleLocalIds.isEmpty() && !updateCategories) return
        val categories = localCategories(store, local)
        val touchedTitles = if (touchedTitleLocalIds.size > 1) {
            local.titlesByIds(touchedTitleLocalIds)
        } else {
            touchedTitleLocalIds.mapNotNull(local::title)
        }
        val touchedById = touchedTitles.associateBy { it.id }
        val missingParentIds = touchedTitles.mapNotNull { it.parent }.filter { it !in touchedById }.distinct()
        val parentTitlesById = if (missingParentIds.size > 1) {
            local.titlesByIds(missingParentIds).associateBy { it.id }
        } else {
            missingParentIds.mapNotNull(local::title).associateBy { it.id }
        }
        val edIds = (touchedTitles.map { it.id } + touchedTitles.mapNotNull { it.parent }).distinct()
        val edGens = local.generations("edition", edIds)
        val itemGens = local.generations("item", touchedTitles.flatMap { t -> t.items.map { it.id } })
        val catBindings = if (updateCategories) store.categoryBindings() else emptyMap()
        val catIds = (touchedTitles.flatMap { it.categories } + catBindings.values.filterNotNull()).distinct()
        val catGens = local.generations("category", catIds)
        for (title in touchedTitles) {
            val editionId = EditionKey(scope.collectionId, stack, title.source, title.url).id
            val edGen = edGens[title.id] ?: 0L
            val itemByUrlId = HashMap<String, Pair<IncorporationLocalItem, Long?>>(title.items.size * 2)
            for (child in title.items) {
                itemByUrlId[ItemKey(editionId, child.url).id] = child to itemGens[child.id]
            }
            localEngine.rawFields(title.copy(fieldMask = null), categories).forEach { (field, value) ->
                if (field.kind != Field.MEMBERSHIP) {
                    imports.projected(projectionKeyIndexed(edGen, itemByUrlId, title.id, field), projectedValue(value))
                }
            }
            val parentTitle = title.parent?.let { touchedById[it] ?: parentTitlesById[it] }
            val parentGen = parentTitle?.let { edGens[it.id] }
            imports.projected("season:${title.id}:$edGen", seasonValueIndexed(title, parentTitle, parentGen))
            imports.projected(
                "memberships:${title.id}:$edGen",
                identityHash(title.categories.sorted().map { it to catGens[it] }.toString()),
            )
        }
        if (updateCategories) {
            imports.projected("category-order", orderValue(local))
            catBindings.forEach { (id, row) ->
                if (row != null && catGens[row] != null) {
                    local.complete("category:$id", row, "category")
                }
            }
        }
    }

    fun rememberProjectedFields(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        fields: List<ProjectedField>,
    ) {
        if (fields.isEmpty()) return
        val supported = setOf(Field.FAVORITE, Field.COMPLETION, Field.BOOKMARK, Field.FILLER, Field.POSITION)
        val candidateFields = fields.filter { it.field.kind in supported }
        if (candidateFields.isEmpty()) return
        if (!imports.hasFieldProjections()) return
        val previous = imports.projections()
        val distinctItemLocalIds = candidateFields.mapNotNullTo(HashSet()) { projected ->
            projected.localId.takeIf { projected.field.itemId != null }
        }
        val parentCache = HashMap<Long, Long?>(distinctItemLocalIds.size * 2)
        if (store is BulkSyncStore && distinctItemLocalIds.isNotEmpty()) {
            val parents = store.itemParentsByLocalIds(distinctItemLocalIds)
            for (localId in distinctItemLocalIds) {
                parentCache[localId] = parents[localId]
            }
        }
        val editions = candidateFields.groupBy { projected ->
            if (projected.field.itemId == null) {
                projected.localId
            } else {
                parentCache.getOrPut(projected.localId) { store.item(projected.localId)?.parent }
            }
        }
        val distinctTitleIds = editions.keys.filterNotNull()
        val titlesById: Map<Long, IncorporationLocalTitle> = if (distinctTitleIds.size <= 1) {
            distinctTitleIds.mapNotNull(local::title).associateBy { it.id }
        } else {
            local.titlesByIds(distinctTitleIds).associateBy { it.id }
        }
        val validTitleIds = editions.keys.filterNotNull()
        val edGens = local.generations("edition", validTitleIds)
        val itemIds = validTitleIds.flatMap { titlesById[it]?.items.orEmpty().map { item -> item.id } }
        val itemGens = local.generations("item", itemIds)
        editions.forEach { (localTitleId, projections) ->
            val title = localTitleId?.let { titlesById[it] ?: local.title(it) } ?: return@forEach
            val edition = EditionKey(scope.collectionId, stack, title.source, title.url).id
            val items = title.items.associate { it.id to ItemKey(edition, it.url).id }
            val observed = localEngine.rawFields(title.copy(fieldMask = null), emptyMap())
                .associateBy { it.first.kind to it.first.itemId }
            val edGen = edGens[title.id] ?: 0L
            val itemByUrlId = title.items.associate {
                ItemKey(edition, it.url).id to (it to itemGens[it.id])
            }
            for ((field, localId, value) in projections) {
                val child = if (field.itemId == null) null else items[localId] ?: continue
                val (_, actualValue) = observed[field.kind to child] ?: continue
                val key =
                    projectionKeyIndexed(edGen, itemByUrlId, title.id, field.copy(editionId = edition, itemId = child))
                val matches = if (actualValue is Value.PositionValue && value is Value.PositionValue) {
                    when (val actual = actualValue.position) {
                        is Position.Pages -> actual.pageIndex == (value.position as? Position.Pages)?.pageIndex
                        is Position.Milliseconds ->
                            actual.positionMs == (value.position as? Position.Milliseconds)?.positionMs
                    }
                } else {
                    actualValue == value
                }
                if (key in previous && matches) imports.projected(key, projectedValue(actualValue))
            }
        }
    }

    fun rememberProjectedOrganization(
        store: SyncStore,
        local: IncorporationStore,
        imports: BackupImportStore,
        state: SyncState,
        includeSeasons: Boolean,
        reviewedTitles: List<Long>?,
    ) {
        if (reviewedTitles?.isEmpty() == true) return
        val trackOrder = reviewedTitles == null && imports.hasCategoryOrderProjection()
        val trackMemberships = imports.hasMembershipProjections()
        val trackSeasons = includeSeasons && stack == Stack.ANIME && imports.hasSeasonProjections()
        if (!trackOrder && !trackMemberships && !trackSeasons) return
        val previous = imports.projections()
        val order = state.organization.registers[FieldRef(Field.CATEGORY_ORDER)]?.value as? Value.IdsValue
        if (trackOrder && order != null) {
            val bindings = store.categoryBindings()
            val rows = order.ids.mapNotNull { bindings[state.organization.aliases[it] ?: it] }.distinct()
            val actual = local.categories().sortedWith(compareBy({ it.order }, { it.id })).map { it.id }
            if (rows == actual && rows.size == order.ids.size) {
                imports.projected("category-order", orderValue(local))
            }
        }
        if (!trackMemberships && !trackSeasons) return
        val titles = when {
            reviewedTitles == null -> local.titles()
            reviewedTitles.size > 1 -> local.titlesByIds(reviewedTitles)
            else -> reviewedTitles.mapNotNull(local::title)
        }
        val titlesById = titles.associateBy { it.id }
        val edIds = (titles.map { it.id } + titles.mapNotNull { it.parent }).distinct()
        val edGens = local.generations("edition", edIds)
        val catGens = if (trackMemberships) {
            local.generations("category", titles.flatMap { it.categories }.distinct())
        } else {
            emptyMap()
        }
        val statuses = if (trackSeasons && reviewedTitles == null) {
            store.seasonStatuses()
        } else {
            emptyMap()
        }
        val catBindings = if (trackMemberships) store.categoryBindings() else emptyMap()
        val trueMembershipsByEdition = if (trackMemberships) {
            HashMap<String, MutableSet<Long>>().apply {
                for ((field, reg) in state.organization.registers) {
                    val editionId = field.editionId
                    val categoryId = field.categoryId
                    if (field.kind == Field.MEMBERSHIP &&
                        reg.value == Value.BooleanValue(true) &&
                        editionId != null &&
                        categoryId != null
                    ) {
                        val canonicalCat = state.organization.aliases[categoryId] ?: categoryId
                        val localCat = catBindings[canonicalCat] ?: continue
                        if (!state.organization.categoryDeleted(canonicalCat)) {
                            val canonicalEd = state.editionAliases[editionId] ?: editionId
                            getOrPut(canonicalEd) { HashSet() }.add(localCat)
                        }
                    }
                }
            }
        } else {
            emptyMap()
        }
        titles.forEach { title ->
            val edGen = edGens[title.id] ?: 0L
            val edition = EditionKey(scope.collectionId, stack, title.source, title.url).id
            val canonical = state.editionAliases[edition] ?: edition
            val membershipKey = "memberships:${title.id}:$edGen"
            if (membershipKey in previous) {
                val expectedCats = trueMembershipsByEdition[canonical].orEmpty()
                if (expectedCats == title.categories.toSet()) {
                    imports.projected(
                        membershipKey,
                        identityHash(title.categories.sorted().map { it to catGens[it] }.toString()),
                    )
                }
            }
            if (!trackSeasons) return@forEach
            val key = "season:${title.id}:$edGen"
            if (key !in previous) return@forEach
            val parent = state.organization.registers[FieldRef(Field.SEASON_PARENT, canonical)]
                ?.value as? Value.SeasonParentValue ?: return@forEach
            val parentTitle = title.parent?.let { titlesById[it] ?: local.title(it) }
            val actualParent = parentTitle?.let {
                EditionKey(scope.collectionId, stack, it.source, it.url).id
            }?.let { state.editionAliases[it] ?: it }
            val desiredParent = parent.parentId?.let { state.editionAliases[it] ?: it }
            val status = if (reviewedTitles == null) statuses[canonical] else store.seasonStatus(canonical)
            if (status == "applied" &&
                actualParent == desiredParent &&
                title.seasonNumber == parent.number
            ) {
                val parentGen = parentTitle?.let { edGens[it.id] }
                imports.projected(key, seasonValueIndexed(title, parentTitle, parentGen))
            }
        }
    }
}
