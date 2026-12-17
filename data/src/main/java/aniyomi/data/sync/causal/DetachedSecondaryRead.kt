package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.ReviewedEditionProjectionCodec
import aniyomi.domain.sync.causal.SecondaryContentSnapshots
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.SyncWire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal suspend fun prepareProjectionPage(
    limit: Int,
    current: () -> Unit,
    read: suspend (Long) -> ReviewMigrationPage?,
    commit: suspend (ReviewMigrationPage, List<ReviewIndexEntry>) -> Boolean,
): Boolean {
    require(limit > 0)
    current()
    val page = read(limit.coerceAtMost(128).toLong()) ?: return true
    val entries = withContext(Dispatchers.Default) {
        page.rows.map {
            ensureActive()
            current()
            ReviewIndexEntry(SyncWire.decode(it.bytes), it.status)
        }
    }
    current()
    return commit(page, entries)
}

internal data class OpeningPayload(val bytes: ByteArray, val status: String)

private val fullReplayWork = Mutex()

internal suspend fun <T> withFullReplayWork(block: suspend () -> T): T = fullReplayWork.withLock { block() }

internal sealed interface DetachedSecondaryRead {
    fun project(
        editions: Set<EditionKey>,
        witness: SecondaryContentWitness,
        checkCurrent: () -> Unit,
    ): SecondaryContentSnapshots?

    class Cached(private val titles: Map<String, String>) : DetachedSecondaryRead {
        override fun project(
            editions: Set<EditionKey>,
            witness: SecondaryContentWitness,
            checkCurrent: () -> Unit,
        ): SecondaryContentSnapshots? {
            val states = titles.mapValues { (id, text) ->
                checkCurrent()
                ReviewedEditionProjectionCodec.decode(id, text) ?: return null
            }
            return SecondaryContentSnapshots(witness.scope, states, witness.categoryBindings)
        }
    }

    class Indexed(
        private val titles: Map<String, List<ByteArray>>,
        private val checkpoints: Map<String, Long>,
        private val cancelledOperationIds: Set<String> = emptySet(),
    ) :
        DetachedSecondaryRead {
        override fun project(
            editions: Set<EditionKey>,
            witness: SecondaryContentWitness,
            checkCurrent: () -> Unit,
        ): SecondaryContentSnapshots? {
            val states = titles.mapValues { (edition, bytes) ->
                val operations = bytes.mapIndexed { index, row ->
                    if (index % 64 == 0) checkCurrent()
                    SyncWire.decode(row)
                }
                SyncReducer.projectReviewedEdition(
                    edition,
                    operations,
                    emptyList(),
                    checkpoints,
                    cancelledOperationIds,
                ) ?: return null
            }
            return SecondaryContentSnapshots(witness.scope, states, witness.categoryBindings)
        }
    }

    data object NeedsFull : DetachedSecondaryRead {
        override fun project(
            editions: Set<EditionKey>,
            witness: SecondaryContentWitness,
            checkCurrent: () -> Unit,
        ): Nothing? = null
    }

    class CachedFull(private val state: SyncState) : DetachedSecondaryRead {
        override fun project(
            editions: Set<EditionKey>,
            witness: SecondaryContentWitness,
            checkCurrent: () -> Unit,
        ): SecondaryContentSnapshots {
            checkCurrent()
            return SecondaryContentSnapshots(
                witness.scope,
                editions.associate { it.id to state },
                witness.categoryBindings,
                state,
            )
        }
    }

    class Full(
        rows: List<OpeningPayload>,
        private val cancelled: Set<String>,
        private val cacheKey: SyncStateCacheKey? = null,
        private val cache: SyncStateCache? = null,
    ) : DetachedSecondaryRead {
        private val remaining = ArrayList(rows)

        override fun project(
            editions: Set<EditionKey>,
            witness: SecondaryContentWitness,
            checkCurrent: () -> Unit,
        ): SecondaryContentSnapshots {
            val accepted = ArrayList<Operation>(remaining.size)
            val rejected = mutableMapOf<String, String>()
            while (remaining.isNotEmpty()) {
                if (remaining.size % 64 == 0) checkCurrent()
                val row = remaining.removeAt(remaining.lastIndex)
                val operation = SyncWire.decode(row.bytes)
                if (row.status == "rejected") {
                    rejected[operation.operationId] = "durable-rejection"
                } else {
                    accepted += operation
                }
            }
            accepted.reverse()
            val state = SyncReducer.reduceForOpening(accepted, cancelled, checkCurrent)
            val full = state.copy(rejected = state.rejected + rejected)
            cacheKey?.let { key -> cache?.put(key, full) }
            return SecondaryContentSnapshots(
                witness.scope,
                editions.associate { it.id to full },
                witness.categoryBindings,
                full,
            )
        }
    }
}

internal suspend fun hydrateSecondarySelection(
    editions: Set<EditionKey>,
    witness: () -> SecondaryContentWitness,
    isCurrent: () -> Boolean,
    read: suspend (useCache: Boolean, forceFull: Boolean) -> DetachedSecondaryRead,
): SecondaryContentSnapshots = withContext(Dispatchers.Default) {
    fun checkCurrent() {
        ensureActive()
        check(isCurrent()) { "Library selection expired" }
    }
    checkCurrent()
    suspend fun project(input: DetachedSecondaryRead): SecondaryContentSnapshots? {
        checkCurrent()
        return input.project(editions, witness(), ::checkCurrent).also { checkCurrent() }
    }
    val initial = read(true, false)
    project(initial)?.let { return@withContext it }
    if (initial is DetachedSecondaryRead.Cached) {
        project(read(false, false))?.let { return@withContext it }
    }
    checkCurrent()
    val full = read(false, true)
    if (full is DetachedSecondaryRead.CachedFull) {
        return@withContext requireNotNull(project(full))
    }
    withFullReplayWork {
        checkCurrent()
        requireNotNull(project(full))
    }
}
