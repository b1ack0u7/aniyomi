package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.ReviewedEditionProjectionCodec
import aniyomi.domain.sync.causal.SelectContinue
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCategoryOrder
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFiller
import aniyomi.domain.sync.causal.SetSeasonOrder
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.Value

internal data class IndexedReviewOperation(
    val editionId: String? = null,
    val itemId: String? = null,
    val relatedEditionId: String? = null,
    val kind: String,
    val categoryId: String? = null,
)

internal data class ReviewProjectionMigrationEvent(val rowId: Long, val bytes: ByteArray, val status: String)

internal data class ReviewMigrationPage(
    val cursor: Long,
    val limit: Long,
    val rows: List<ReviewProjectionMigrationEvent>,
)

internal class ReviewIndexEntry(operation: Operation, val status: String) {
    val operationId = operation.operationId
    val target = indexReviewedOperation(operation)
    val categoryDependency = SyncReducer.reviewedOpeningCategoryDependency(operation.payload) ||
        (operation.payload as? ClearHistory)?.let { it.scope.editionId == null } == true
    val importSourceId = (operation.payload as? ImportDecision)?.importSourceId
    val decisionId = (operation.payload as? ImportDecision)?.decisionId
    val activityId =
        ((operation.payload as? ImportDecision)?.activity ?: operation.payload as? RecordActivity)?.activityId
}

internal fun indexReviewedOperation(operation: Operation): IndexedReviewOperation {
    val payload = operation.payload
    val primaryEdition = SyncReducer.reviewedEditionId(payload)
    if (SyncReducer.reviewedOpeningCategoryDependency(payload)) {
        return IndexedReviewOperation(primaryEdition, kind = "other")
    }
    if (primaryEdition != null) {
        val item = when (payload) {
            is Advance -> payload.itemId
            is DeclareItem -> payload.key.id
            is ImportDecision -> payload.activity?.item?.id ?: payload.field?.itemId
            is RecordActivity -> payload.item.id
            is Reposition -> payload.itemId
            is ResetProgress -> payload.itemId
            is ResolveConflict -> payload.field.itemId
            is SelectContinue -> payload.itemId
            is SetBookmark -> payload.itemId
            is SetCompletion -> payload.itemId
            is SetFiller -> payload.itemId
            else -> null
        }
        val categoryId = when (payload) {
            is ImportDecision -> payload.field?.takeIf { it.kind == Field.MEMBERSHIP }?.categoryId
            is ResolveConflict -> payload.field.takeIf { it.kind == Field.MEMBERSHIP }?.categoryId
            else -> null
        }
        return IndexedReviewOperation(primaryEdition, item, kind = "primary", categoryId = categoryId)
    }
    return when (payload) {
        is ClearHistory -> if (payload.scope.editionId == null) {
            IndexedReviewOperation(kind = "other")
        } else {
            IndexedReviewOperation(payload.scope.editionId, payload.scope.itemId, kind = "primary")
        }
        is RedactedActivity -> IndexedReviewOperation(payload.editionId, payload.itemId, kind = "privacy")
        is SetSeasonParent -> IndexedReviewOperation(
            payload.editionId,
            relatedEditionId = payload.parentId,
            kind = "edition-fallback",
        )
        is SetSeasonOrder -> IndexedReviewOperation(payload.parentId, kind = "edition-fallback")
        is ImportDecision -> {
            if (SyncReducer.reviewedCategoryDependency(payload)) return IndexedReviewOperation(kind = "other")
            val activity = payload.activity
            val field = payload.field
            val edition = activity?.item?.editionId ?: field?.editionId
            val parent = (payload.choice as? Value.SeasonParentValue)?.parentId
            IndexedReviewOperation(
                edition,
                activity?.item?.id ?: field?.itemId,
                parent,
                if (edition == null) "global-fallback" else "edition-fallback",
            )
        }
        is ResolveConflict -> {
            val edition = payload.field.editionId
            if (payload.field.kind == Field.SEASON_PARENT || edition == null) {
                IndexedReviewOperation(kind = "global-fallback")
            } else {
                IndexedReviewOperation(edition, payload.field.itemId, kind = "edition-fallback")
            }
        }
        is AssociateCategories, is CreateCategory, is DeleteCategory, is EditCategory, is SetCategoryOrder ->
            IndexedReviewOperation(kind = "other")
        else -> IndexedReviewOperation(kind = "global-fallback")
    }
}

internal class ReviewedProjectionIndex(
    private val migration: () -> Pair<Long, Boolean>?,
    private val unindexedEvents: (Long, Long) -> List<ReviewProjectionMigrationEvent>,
    private val saveMigration: (Long, Boolean) -> Unit,
    private val putEvent: (String, IndexedReviewOperation, String, String?, String?, String?) -> Unit,
    private val invalidateProjection: (String) -> Unit,
    private val invalidateAllProjections: () -> Unit,
    private val requiresGlobalReplay: () -> Boolean,
    private val requiresEditionReplay: (String) -> Boolean,
    private val hasPending: () -> Boolean,
    private val hasLocalRedactions: () -> Boolean,
    private val hasForeignImportIdentities: (String, List<String>, String) -> Boolean,
    private val hasActivityIdentities: (List<String>) -> Boolean,
    private val storedEditionEvents: (String) -> List<ByteArray>,
    private val readProjection: (String) -> String?,
    private val putProjection: (String, String) -> Unit,
    private val replayEditions: ((List<String>) -> Set<String>)? = null,
    private val hasForeignActivityIdentities: ((List<String>, String) -> Boolean)? = null,
    private val hasPeerMembershipForCategory: ((String, String, String) -> Boolean)? = null,
) {
    private val invalidatedEditions = mutableSetOf<String>()
    private var allInvalidated = false

    fun migrate(batchSize: Long, checkCurrent: () -> Unit): Boolean {
        val page = migrationPage(batchSize) ?: return true
        if (page.cursor == 0L && !allInvalidated) {
            invalidateAllProjections()
            invalidatedEditions.clear()
            allInvalidated = true
        }
        page.rows.forEach { row ->
            checkCurrent()
            record(SyncWire.decode(row.bytes), row.status)
        }
        return advance(page)
    }

    fun migrationComplete() = migration()?.second == true

    fun continuationCapturePrepared() = migrationComplete() && !hasPending()

    fun migrationPage(limit: Long): ReviewMigrationPage? {
        val (cursor, complete) = migration() ?: (0L to false)
        if (complete) return null
        return ReviewMigrationPage(cursor, limit, unindexedEvents(cursor, limit))
    }

    fun commitMigrationPage(
        page: ReviewMigrationPage,
        entries: List<ReviewIndexEntry>,
        checkCurrent: () -> Unit,
    ): Boolean {
        val (cursor, complete) = migration() ?: (0L to false)
        if (complete) return true
        if (cursor != page.cursor) return false
        val current = unindexedEvents(cursor, page.limit)
        if (current.size != page.rows.size ||
            current.indices.any { index ->
                val old = page.rows[index]
                val row = current[index]
                row.rowId != old.rowId || row.status != old.status || !row.bytes.contentEquals(old.bytes)
            }
        ) {
            return false
        }
        if (cursor == 0L && !allInvalidated) {
            invalidateAllProjections()
            invalidatedEditions.clear()
            allInvalidated = true
        }
        entries.forEach {
            checkCurrent()
            record(it)
        }
        return advance(page)
    }

    private fun advance(page: ReviewMigrationPage): Boolean {
        val done = page.rows.size < page.limit
        saveMigration(page.rows.lastOrNull()?.rowId ?: page.cursor, done)
        return done
    }

    fun record(operation: Operation, status: String) = record(ReviewIndexEntry(operation, status))

    private fun record(entry: ReviewIndexEntry) {
        val target = entry.target
        putEvent(entry.operationId, target, entry.status, entry.importSourceId, entry.decisionId, entry.activityId)
        val membershipConflictCandidate = target.categoryId != null &&
            target.editionId != null &&
            hasPeerMembershipForCategory?.invoke(target.editionId, target.categoryId, entry.operationId) == true
        if ((entry.categoryDependency || membershipConflictCandidate) && !allInvalidated) {
            invalidateAllProjections()
            invalidatedEditions.clear()
            allInvalidated = true
        }
        target.editionId?.let(::invalidate)
        target.relatedEditionId?.let(::invalidate)
    }

    private fun invalidate(edition: String) {
        if (!allInvalidated && invalidatedEditions.add(edition)) invalidateProjection(edition)
    }

    fun ready(edition: String): Boolean =
        migration()?.second == true &&
            !hasPending() &&
            !requiresGlobalReplay() &&
            !hasLocalRedactions() &&
            !requiresEditionReplay(edition)

    fun readyForSparseReattach(edition: String): Boolean =
        migration()?.second == true && !hasPending() && !requiresEditionReplay(edition)

    fun readyEditions(editions: Collection<String>): Set<String> {
        if (editions.isEmpty() ||
            migration()?.second != true ||
            hasPending() ||
            requiresGlobalReplay() ||
            hasLocalRedactions()
        ) {
            return emptySet()
        }
        val requested = editions.toSet()
        val rejected = replayEditions?.invoke(requested.toList())
        return requested.filterTo(mutableSetOf()) { edition ->
            if (rejected == null) !requiresEditionReplay(edition) else edition !in rejected
        }
    }

    fun noMissingPrivacyControls(): Boolean = migrationComplete() && !hasLocalRedactions()

    fun fits(edition: String, operations: List<Operation>): Boolean {
        if (operations.any { SyncReducer.reviewedEditionId(it.payload) != edition }) return false
        val imports = operations.mapNotNull { it.payload as? ImportDecision }
        for ((source, decisions) in imports.groupBy { it.importSourceId }) {
            if (decisions.map { it.decisionId }.distinct().chunked(IDENTITY_QUERY_SIZE).any {
                    hasForeignImportIdentities(source, it, edition)
                }
            ) {
                return false
            }
        }
        val freshActivities = (
            imports.mapNotNull { it.activity?.activityId } +
                operations.mapNotNull {
                    (it.payload as? RecordActivity)?.takeIf { activity -> activity.checkpoint == 0L }?.activityId
                }
            ).distinct()
        if (freshActivities.chunked(IDENTITY_QUERY_SIZE).any { hasActivityIdentities(it) }) {
            return false
        }
        val continuationActivities = operations.mapNotNull {
            (it.payload as? RecordActivity)?.takeIf { activity -> activity.checkpoint > 0L }?.activityId
        }.distinct()
        if (continuationActivities.isNotEmpty()) {
            val checkForeign = hasForeignActivityIdentities ?: { ids, _ -> hasActivityIdentities(ids) }
            if (continuationActivities.chunked(IDENTITY_QUERY_SIZE).any { checkForeign(it, edition) }) {
                return false
            }
        }
        return true
    }

    fun eventBytes(edition: String): List<ByteArray> = storedEditionEvents(edition)

    fun events(edition: String): List<Operation> = eventBytes(edition).map(SyncWire::decode)

    fun projectionText(edition: String): String? = readProjection(edition)

    fun projection(edition: String): SyncState? = readProjection(edition)?.let {
        ReviewedEditionProjectionCodec.decode(edition, it)
    }

    fun invalidateEditionProjection(edition: String) = invalidate(edition)

    fun saveProjection(edition: String, state: SyncState) {
        if (state.organization.aliases.isNotEmpty() ||
            state.registers.filterKeys { it.kind in ORG_FIELDS } != state.organization.registers
        ) {
            invalidate(edition)
            return
        }
        saveEncodedProjection(edition, ReviewedEditionProjectionCodec.encode(edition, state))
    }

    fun saveEncodedProjection(edition: String, encoded: String) {
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_PROJECTION_BYTES) {
            invalidateProjection(edition)
            invalidatedEditions.add(edition)
            return
        }
        putProjection(edition, encoded)
        // The store is transaction-scoped; the next write must invalidate a newly saved projection.
        invalidatedEditions.remove(edition)
        allInvalidated = false
    }

    companion object {
        const val MAX_PROJECTION_BYTES = 1024L * 1024
        private const val IDENTITY_QUERY_SIZE = 500
        const val VERSION = 9L
        private val ORG_FIELDS = setOf(
            Field.CATEGORY_NAME,
            Field.CATEGORY_DELETED,
            Field.CATEGORY_ORDER,
            Field.MEMBERSHIP,
            Field.SEASON_PARENT,
            Field.SEASON_ORDER,
        )
    }
}
