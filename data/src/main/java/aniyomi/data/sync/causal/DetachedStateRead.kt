package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.OrganizationContextCapture
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.ReviewedEditionProjectionCodec
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.SyncWire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class DetachedStateControl(val request: ByteArray, val receipt: ByteArray?)

internal data class DetachedStateCut(
    val events: List<EventProjection>,
    val controls: List<DetachedStateControl>,
    val categoryBindings: Map<String, Long?>,
    val cacheKey: SyncStateCacheKey? = null,
    val cachedState: SyncState? = null,
)

internal suspend fun readOrganizationContext(
    engine: DurableSyncEngine,
    isCurrent: () -> Boolean,
    decodings: EventDecodings? = null,
    cache: SyncStateCache? = null,
    read: suspend () -> DetachedStateCut,
): OrganizationContextCapture = withContext(Dispatchers.Default) {
    fun checkCurrent() {
        ensureActive()
        check(isCurrent()) { "Organization context expired" }
    }
    checkCurrent()
    val cut = read()
    cut.cachedState?.let { cached ->
        checkCurrent()
        return@withContext OrganizationContextCapture(cached, cut.categoryBindings)
    }
    withFullReplayWork {
        checkCurrent()
        val state = cut.reduce(engine, decodings, ::checkCurrent)
        cut.cacheKey?.let { key -> cache?.put(key, state) }
        OrganizationContextCapture(state, cut.categoryBindings)
    }
}

internal fun DetachedStateCut.reduce(
    engine: DurableSyncEngine,
    decodings: EventDecodings?,
    checkCurrent: () -> Unit,
): SyncState {
    cachedState?.let {
        checkCurrent()
        return it
    }
    val requests = controls.map {
        checkCurrent()
        PrivacyControlRequest.decode(it.request)
    }
    val receipts = controls.mapNotNull {
        checkCurrent()
        it.receipt?.let(PrivacyControlReceipt::decode)
    }
    val events = if (decodings != null) {
        decodings.decodeAll(events, checkCurrent)
    } else {
        events.map {
            checkCurrent()
            Event(StoredOperation.decode(it.bytes), it.originalHash, it.status)
        }
    }
    checkCurrent()
    val state = engine.state(events, engine.cancelledIds(requests, receipts))
    checkCurrent()
    return state
}

internal data class DetachedReviewedStateCut(
    val editions: List<String>,
    val cached: Map<String, String>,
    val indexed: Map<String, List<ByteArray>>,
    val checkpoints: Map<String, Long>,
    val full: DetachedStateCut?,
    val witness: SecondaryContentWitness,
    val cancelledOperationIds: Set<String> = emptySet(),
) {
    fun project(
        engine: DurableSyncEngine,
        decodings: EventDecodings?,
        cache: SyncStateCache?,
        checkCurrent: () -> Unit,
    ): DetachedReviewedProjection? {
        val fullState by lazy {
            full?.let { cut ->
                cut.cachedState ?: cut.reduce(engine, decodings, checkCurrent).also { state ->
                    cut.cacheKey?.let { key -> cache?.put(key, state) }
                }
            }
        }
        val generated = mutableMapOf<String, SyncState>()
        val states = editions.associateWith { id ->
            checkCurrent()
            val cachedState = cached[id]?.let { ReviewedEditionProjectionCodec.decode(id, it) }
            val indexedState = if (cachedState == null) {
                indexed[id]?.let { rows ->
                    val operations = rows.map {
                        checkCurrent()
                        SyncWire.decode(it)
                    }
                    SyncReducer.projectReviewedEdition(
                        id,
                        operations,
                        emptyList(),
                        checkpoints,
                        cancelledOperationIds,
                    )
                }
            } else {
                null
            }
            if (indexedState != null) generated[id] = indexedState
            cachedState ?: indexedState ?: fullState ?: return null
        }
        val encoded = generated.mapValues { (id, state) ->
            checkCurrent()
            ReviewedEditionProjectionCodec.encode(id, state)
        }
        checkCurrent()
        return DetachedReviewedProjection(states, encoded)
    }
}

internal data class DetachedReviewedProjection(val states: Map<String, SyncState>, val encoded: Map<String, String>)

internal suspend fun readReviewedStates(
    engine: DurableSyncEngine,
    persist: suspend (SecondaryContentWitness, Map<String, String>) -> Unit,
    decodings: EventDecodings? = null,
    cache: SyncStateCache? = null,
    read: suspend (full: Boolean) -> DetachedReviewedStateCut,
): Map<String, SyncState> = withContext(Dispatchers.Default) {
    val checkCurrent = { ensureActive() }
    checkCurrent()
    suspend fun persistAndReturn(
        cut: DetachedReviewedStateCut,
        result: DetachedReviewedProjection,
    ): Map<String, SyncState> {
        if (result.encoded.isNotEmpty()) {
            checkCurrent()
            persist(cut.witness, result.encoded)
        }
        checkCurrent()
        return result.states
    }
    val fastCut = read(false)
    fastCut.project(engine, decodings, cache, checkCurrent)?.let { return@withContext persistAndReturn(fastCut, it) }
    checkCurrent()
    val fullCut = read(true)
    val fullResult = if (fullCut.full?.cachedState != null) {
        checkCurrent()
        requireNotNull(fullCut.project(engine, decodings, cache, checkCurrent))
    } else {
        withFullReplayWork {
            checkCurrent()
            requireNotNull(fullCut.project(engine, decodings, cache, checkCurrent))
        }
    }
    persistAndReturn(fullCut, fullResult)
}
