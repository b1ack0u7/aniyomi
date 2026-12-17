package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.SetSeasonOrder
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPublicationTitleProgress
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value

internal data class PublicationTitleEvent(val sequence: Long, val bytes: ByteArray)

internal data class PublicationTitleCache(val revision: Pair<Long, Long>, val summary: PublicationTitleSummary)

internal class PublicationTitleSummary(
    private val sequences: Collection<Long>,
    private val globalHistorySequence: Long,
) {
    fun progress(confirmedThrough: Long) = SyncPublicationTitleProgress(
        total = sequences.size.toLong(),
        confirmed = if (globalHistorySequence >
            confirmedThrough
        ) {
            0
        } else {
            sequences.count { it <= confirmedThrough }.toLong()
        },
    )
}

internal fun publicationTitleProgress(
    primaryTitles: List<Pair<String, Long>>,
    confirmedThrough: Long,
    checkCurrent: () -> Unit,
    nonPrimaryPage: (afterSequence: Long, batchSize: Long) -> List<PublicationTitleEvent>,
): SyncPublicationTitleProgress = publicationTitleSummary(primaryTitles, checkCurrent, nonPrimaryPage)
    .progress(confirmedThrough)

internal fun publicationTitleSummary(
    primaryTitles: List<Pair<String, Long>>,
    checkCurrent: () -> Unit,
    nonPrimaryPage: (afterSequence: Long, batchSize: Long) -> List<PublicationTitleEvent>,
): PublicationTitleSummary {
    val titles = primaryTitles.toMap().toMutableMap()
    var globalHistorySequence = 0L
    fun include(edition: String?, sequence: Long) {
        if (edition != null) titles[edition] = maxOf(titles[edition] ?: 0L, sequence)
    }
    fun include(field: FieldRef?, choice: Value?, sequence: Long) {
        include(field?.editionId, sequence)
        when (field?.kind) {
            Field.SEASON_PARENT -> include((choice as? Value.SeasonParentValue)?.parentId, sequence)
            Field.SEASON_ORDER -> (choice as? Value.IdsValue)?.ids?.forEach { include(it, sequence) }
            else -> Unit
        }
    }
    var after = 0L
    while (true) {
        checkCurrent()
        val page = nonPrimaryPage(after, 128)
        require(page.size <= 128)
        for (row in page) {
            checkCurrent()
            require(row.sequence > after)
            val operation = StoredOperation.decode(row.bytes).operation
            require(operation.sequence == row.sequence)
            val payload = operation.payload
            when (payload) {
                is AliasEdition -> {
                    include(payload.from.id, row.sequence)
                    include(payload.to.id, row.sequence)
                }
                is AliasItem -> {
                    include(payload.from.editionId, row.sequence)
                    include(payload.to.editionId, row.sequence)
                }
                is SetMembership -> include(payload.editionId, row.sequence)
                is SetMemberships -> include(payload.editionId, row.sequence)
                is SetSeasonParent -> {
                    include(payload.editionId, row.sequence)
                    include(payload.parentId, row.sequence)
                }
                is SetSeasonOrder -> {
                    include(payload.parentId, row.sequence)
                    payload.editionIds.forEach { include(it, row.sequence) }
                }
                is RecordActivity -> include(payload.item.editionId, row.sequence)
                is RedactedActivity -> {
                    include(payload.editionId, row.sequence)
                    if (payload.editionId == null) globalHistorySequence = row.sequence
                }
                is ClearHistory -> {
                    include(payload.scope.editionId, row.sequence)
                    if (payload.scope.editionId == null) globalHistorySequence = row.sequence
                }
                is ImportDecision -> {
                    include(payload.activity?.item?.editionId, row.sequence)
                    include(payload.field, payload.choice, row.sequence)
                }
                is ResolveConflict -> include(payload.field, payload.choice, row.sequence)
                else -> include(SyncReducer.reviewedEditionId(payload), row.sequence)
            }
            after = row.sequence
        }
        if (page.size < 128) break
    }
    checkCurrent()
    return PublicationTitleSummary(titles.values.toList(), globalHistorySequence)
}
