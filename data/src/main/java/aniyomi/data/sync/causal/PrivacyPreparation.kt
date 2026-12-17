package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.validateSuppression
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal sealed interface PrivacyPreparation {
    data class Ready(val requests: List<PrivacyControlRequest>) : PrivacyPreparation
    data object NeedsIndex : PrivacyPreparation
    data object HistoryChanging : PrivacyPreparation
    data object NeedsReplay : PrivacyPreparation

    class Cut(
        private val account: String,
        private val writer: String,
        val revision: Long,
        val historyGeneration: Long,
        rows: List<OpeningPayload>,
        private val cancelled: Set<String>,
        private val existing: Set<String>,
    ) : PrivacyPreparation {
        private val remaining = ArrayList(rows)

        fun build(checkCurrent: () -> Unit): List<PrivacyControlRequest> {
            val operations = ArrayList<Operation>(remaining.size)
            val markers = mutableListOf<Pair<String, StoredOperation>>()
            val barriers = mutableListOf<Pair<String, StoredOperation>>()
            while (remaining.isNotEmpty()) {
                if (remaining.size % 64 == 0) checkCurrent()
                val row = remaining.removeAt(remaining.lastIndex)
                val operation = SyncWire.decode(row.bytes)
                if (row.status == "rejected") continue
                operations += operation
                when (val payload = operation.payload) {
                    is ClearHistory -> barriers += operation.operationId to StoredOperation.decode(row.bytes)
                    is RedactedActivity -> if (operation.deviceId == writer &&
                        !payload.invalidActivity &&
                        operation.operationId !in existing
                    ) {
                        markers += operation.operationId to StoredOperation.decode(row.bytes)
                    }
                    else -> Unit
                }
            }
            if (markers.isEmpty() || barriers.isEmpty()) return emptyList()
            operations.reverse()
            val state = SyncReducer.reduceForOpening(operations, cancelled, checkCurrent)
            val appliedBarriers = barriers.filter { it.first in state.appliedOperationIds }.sortedBy { it.first }
            return markers.asReversed().mapNotNull { (id, marker) ->
                checkCurrent()
                if (id !in state.appliedOperationIds) return@mapNotNull null
                appliedBarriers.firstNotNullOfOrNull { (_, barrier) ->
                    checkCurrent()
                    try {
                        PrivacyControlRequest.create(account, marker, barrier).also { it.validateSuppression(state) }
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                }
            }
        }
    }
}

internal suspend fun prepareLocalPrivacyControls(
    isCurrent: () -> Boolean,
    prepareIndex: suspend () -> Unit,
    read: suspend (captureReplay: Boolean) -> PrivacyPreparation,
    commit: suspend (PrivacyPreparation.Cut, List<PrivacyControlRequest>) -> List<PrivacyControlRequest>?,
): List<PrivacyControlRequest> = withContext(Dispatchers.Default) {
    fun checkCurrent() {
        ensureActive()
        check(isCurrent()) { "Privacy preparation expired" }
    }
    var result: List<PrivacyControlRequest>? = null
    while (result == null) {
        checkCurrent()
        when (val next = read(false)) {
            is PrivacyPreparation.Ready -> result = next.requests
            PrivacyPreparation.NeedsIndex -> prepareIndex()
            PrivacyPreparation.HistoryChanging -> delay(10)
            PrivacyPreparation.NeedsReplay -> {
                checkCurrent()
                result = when (val cut = read(true)) {
                    is PrivacyPreparation.Ready -> cut.requests
                    is PrivacyPreparation.Cut -> {
                        val requests = withFullReplayWork {
                            checkCurrent()
                            cut.build(::checkCurrent)
                        }
                        checkCurrent()
                        commit(cut, requests)
                    }
                    else -> null
                }
            }
            is PrivacyPreparation.Cut -> error("Privacy replay was not admitted")
        }
        if (result == null) yield()
    }
    result
}
