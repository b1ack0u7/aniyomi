package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CatalogAdmissionPreview
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.identityHash
import java.util.UUID

internal data class CatalogAdmissionRows(
    val edition: DeclareEdition,
    val item: DeclareItem?,
    val editionGeneration: Long,
    val itemGeneration: Long?,
    val editionBound: Boolean,
)

internal class CatalogAdmissionEngine(
    private val scope: SyncScope,
    private val stack: Stack,
    private val engine: DurableSyncEngine,
) {
    private data class Decision(
        val preview: CatalogAdmissionPreview,
        val rows: CatalogAdmissionRows,
        val editionKnown: Boolean,
        val itemKnown: Boolean,
    )

    fun preview(
        store: SyncStore,
        local: IncorporationStore,
        identity: SecondaryContentIdentity,
        isCurrent: () -> Boolean,
    ): CatalogAdmissionPreview = observe(store, local, identity, isCurrent).preview

    fun commit(
        store: SyncStore,
        local: IncorporationStore,
        preview: CatalogAdmissionPreview,
        isCurrent: () -> Boolean,
    ) {
        require(preview.scope == scope && preview.stack == stack)
        val decision = observe(store, local, preview.identity, isCurrent)
        require(decision.preview == preview) { "Catalog review changed" }
        val rows = decision.rows
        val identity = preview.identity
        if (!decision.editionKnown && !decision.itemKnown && store.reviewedProjection.ready(rows.edition.key.id)) {
            if (!rows.editionBound) engine.recordEditionBinding(store, rows.edition.key, identity.editionId)
            rows.item?.let { item ->
                engine.recordItemBinding(store, item.key, identity.itemId)
            }
            val commands = buildList {
                add(SyncCommand(rows.edition, emptySet(), UUID.randomUUID().toString()))
                rows.item?.let { add(SyncCommand(it, emptySet(), UUID.randomUUID().toString())) }
            }
            if (engine.tryAuthorContentBatch(store, commands) != null) {
                check(isCurrent()) { "Catalog review expired" }
                return
            }
            store.deferProjection = true
            engine.author(store, rows.edition, emptySet(), Origin.LOCAL_PUBLIC, null)
            rows.item?.let { item ->
                engine.author(store, item, emptySet(), Origin.LOCAL_PUBLIC, null)
            }
            store.deferProjection = false
            engine.refresh(store)
            check(isCurrent()) { "Catalog review expired" }
            return
        }
        store.deferProjection = true
        if (!decision.editionKnown) engine.author(store, rows.edition, emptySet(), Origin.LOCAL_PUBLIC, null)
        if (!rows.editionBound) engine.bindEdition(store, rows.edition.key, identity.editionId)
        rows.item?.let { item ->
            if (!decision.itemKnown) engine.author(store, item, emptySet(), Origin.LOCAL_PUBLIC, null)
            engine.bindItem(store, item.key, identity.itemId)
        }
        store.deferProjection = false
        engine.refresh(store)
        check(isCurrent()) { "Catalog review expired" }
    }

    private fun observe(
        store: SyncStore,
        local: IncorporationStore,
        identity: SecondaryContentIdentity,
        isCurrent: () -> Boolean,
    ): Decision {
        check(isCurrent()) { "Catalog review expired" }
        require(identity.editionId > 0 && identity.sourceId != 0L && identity.url.isNotEmpty())
        require(
            identity.itemId == -1L &&
                identity.itemUrl == null ||
                identity.itemId > 0 &&
                !identity.itemUrl.isNullOrEmpty(),
        )
        local.assertScopeOwnership()
        val rows = requireNotNull(local.catalogAdmission(identity))
        val edition = rows.edition.key
        val item = rows.item?.key
        require(!rows.editionBound || item != null) { "Edition is already incorporated" }
        val index = store.reviewedProjection
        val state = if (index.ready(edition.id)) {
            index.projection(edition.id) ?: SyncReducer.projectReviewedEdition(
                edition.id,
                index.events(edition.id),
                emptyList(),
                store.checkpoints(),
                engine.cancelledIds(store),
            )?.also { index.saveProjection(edition.id, it) }
        } else {
            null
        } ?: engine.state(store)
        require(edition.id !in state.blockedEditions)
        require(state.editionAliases[edition.id]?.let { it == edition.id } != false)
        require(item == null || state.itemAliases[item.id]?.let { it == item.id } != false)
        val knownEdition = state.editions[edition.id].orEmpty()
        val knownItem = item?.let { state.items[it.id] }.orEmpty()
        require(knownEdition.all { it.value.key == edition } && knownItem.all { it.value.key == item })
        require(!rows.editionBound || knownEdition.isNotEmpty()) { "Edition binding is incomplete" }
        val existingEditionBinding = store.binding("edition", edition.id)
        val existingItemBinding = item?.let { store.binding("item", it.id) }
        require(
            (existingEditionBinding == null || existingEditionBinding.localId == identity.editionId) &&
                existingItemBinding == null,
        ) { "Catalog identity already has another binding" }
        listOfNotNull(rows.edition, rows.item).forEach { declaration ->
            StoredOperation.create(
                Operation(scope.collectionId, stack, scope.dataEpoch, scope.deviceId, 1, "catalog-review", declaration),
            )
        }
        check(isCurrent()) { "Catalog review expired" }
        val fingerprint = identityHash(
            "local-catalog-admission",
            edition.id,
            rows.edition.name,
            rows.edition.sourceName,
            rows.editionGeneration.toString(),
            item?.id.orEmpty(),
            rows.item?.name.orEmpty(),
            rows.itemGeneration.toString(),
            rows.editionBound.toString(),
            knownEdition.joinToString(),
            knownItem.joinToString(),
        )
        val editionKnown = knownEdition.isNotEmpty()
        return Decision(
            CatalogAdmissionPreview(
                scope = scope,
                stack = stack,
                identity = identity,
                editionName = rows.edition.name,
                itemName = rows.item?.name,
                fingerprint = fingerprint,
                knownInCloud = editionKnown,
            ),
            rows,
            editionKnown,
            knownItem.isNotEmpty(),
        )
    }
}
