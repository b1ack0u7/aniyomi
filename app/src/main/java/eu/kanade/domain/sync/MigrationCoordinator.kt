package eu.kanade.domain.sync

import androidx.compose.runtime.Immutable
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.MigrationPlan
import aniyomi.domain.sync.causal.MigrationSnapshot
import aniyomi.domain.sync.causal.Stack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MigrationCoordinator(
    private val stack: Stack,
    private val privateNow: (Long?) -> Boolean,
    private val legacy: () -> MigrationPersistence,
    private val scope: CoroutineScope? = null,
    private val privateChanges: (Long?) -> Flow<Boolean> = { emptyFlow() },
    private val copyAssociationsAllowed: (Set<Long>) -> Boolean = { true },
) {
    enum class RejectionReason {
        LOCAL_SOURCE,
        INCOMPATIBLE_ANIME_SHAPE,
        RELATED_TARGET,
        CATALOG_LOAD_FAILED,
        UNRESOLVED_SYNC_CONFLICT,
        TOPOLOGY_CONFLICT,
        DATA_CHANGED,
        PRIVATE_OR_CHANGED,
        UNAVAILABLE,
    }

    @Immutable
    data class State(
        val loading: Boolean = false,
        val snapshot: MigrationSnapshot? = null,
        val plan: MigrationPlan? = null,
        val complete: Boolean = false,
        val rejected: Boolean = false,
        val rejectionReason: RejectionReason? = null,
        val closed: Boolean = false,
    )

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private val mutex = Mutex()
    private var entry: MigrationEntry? = null
    private var persistence: MigrationPersistence? = null
    private var current: () -> Boolean = { false }
    private var closed = false
    private var committed = false
    private var navigated = false
    private var completedDestination: aniyomi.domain.sync.causal.SecondaryContentIdentity? = null
    private var associationAccounts: Map<Long, Long> = emptyMap()
    private var transferAssociations = false

    private fun accountsCurrent() = !transferAssociations ||
        associationAccounts.all { (service, revision) ->
            !TrackerIncomingAccounts.isChanging(service) && TrackerIncomingAccounts.generation(service) == revision
        }
    private val watchers = mutableListOf<Job>()
    private var repository: aniyomi.domain.sync.causal.SyncPersistence? = null
    private var repositoryScope: aniyomi.domain.sync.causal.SyncScope? = null
    private var capturedProvider: aniyomi.domain.sync.causal.ContentSyncProvider? = null

    private suspend fun validate(): Boolean {
        if (!current() || entry?.validate?.invoke() != true || !current()) return false
        val observed = capturedProvider?.organizationTarget(stack)
        return observed === repository && observed?.scope == repositoryScope && current()
    }

    fun close() {
        closed = true
        completedDestination = null
        mutableState.value = State(closed = true)
        watchers.forEach { it.cancel() }
        watchers.clear()
    }

    private fun invalidatePrivateOrChanged() {
        if (closed) return
        closed = true
        completedDestination = null
        mutableState.value = State(rejected = true, rejectionReason = RejectionReason.PRIVATE_OR_CHANGED)
        watchers.forEach { it.cancel() }
        watchers.clear()
    }

    suspend fun observe(
        sourceId: Long,
        destinationId: Long,
        entry: MigrationEntry?,
        refreshCatalog: suspend (MigrationSnapshot, MigrationPersistence, isCurrent: () -> Boolean) -> Unit,
    ) = mutex.withLock {
        if (closed || this.entry != null) return@withLock
        if (entry == null) {
            mutableState.value = State(rejected = true, rejectionReason = RejectionReason.UNAVAILABLE)
            return@withLock
        }
        this.entry = entry
        val provider = ContentSessions.provider
        capturedProvider = provider
        val providerGeneration = ContentSessions.providerGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        val owner = provider?.historyIntentOwner(stack)
        current = {
            !closed &&
                (if (committed) entry.ownerCurrent() else entry.current()) &&
                provider === ContentSessions.provider &&
                providerGeneration == ContentSessions.providerGeneration &&
                privacyGeneration == ContentPrivacyBoundary.generation &&
                !ContentPrivacyBoundary.isChanging &&
                provider?.historyIntentOwner(stack) == owner &&
                repository?.scope == repositoryScope &&
                accountsCurrent() &&
                !privateNow(null) &&
                !privateNow(entry.source.sourceId) &&
                !privateNow(entry.destination.sourceId)
        }
        mutableState.value = State(loading = true)
        scope?.let { observerScope ->
            fun watch(changes: Flow<*>) {
                val job = observerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    changes.collect { if (!current()) invalidatePrivateOrChanged() }
                }
                if (closed) job.cancel() else watchers += job
            }
            watch(ContentSessions.providerChanges)
            watch(ContentPrivacyBoundary.changes)
            watch(TrackerIncomingAccounts.changes)
            listOf(null, entry.source.sourceId, entry.destination.sourceId).distinct().forEach {
                watch(privateChanges(it))
            }
        }
        runObserved {
            check(current() && entry.validate() && current())
            repository = provider?.organizationTarget(stack)
            repositoryScope = repository?.scope
            check(current())
            persistence = repository ?: legacy()
            val initial = requireNotNull(persistence).observeMigration(sourceId, destinationId, current)
            check(initial.source.identity == entry.source && initial.destination.identity == entry.destination)
            associationAccounts = initial.source.associations.map { it.serviceId }.distinct()
                .associateWith(TrackerIncomingAccounts::generation)
            check(entry.validate() && current())
            try {
                refreshCatalog(initial, requireNotNull(persistence), current)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (!current()) throw error
                throw CatalogLoadException(error)
            }
            check(validate())
            val snapshot = requireNotNull(persistence).observeMigration(sourceId, destinationId, current)
            check(snapshot.source.identity == entry.source && snapshot.destination.identity == entry.destination)
            check(current())
            mutableState.value = State(snapshot = snapshot)
        }
    }

    suspend fun review(choices: MigrationChoices) = mutex.withLock {
        val snapshot = state.value.snapshot ?: return@withLock
        if (state.value.complete || state.value.loading) return@withLock
        transferAssociations = choices.associations
        mutableState.update { it.copy(loading = true, rejected = false, rejectionReason = null) }
        runObserved {
            check(validate())
            val services = snapshot.source.associations.map { it.serviceId }.toSet()
            check(!choices.associations || copyAssociationsAllowed(services))
            val plan = requireNotNull(persistence).planMigration(snapshot, choices, current)
            check(current())
            mutableState.update { it.copy(loading = false, plan = plan) }
        }
    }

    suspend fun submit(
        choices: MigrationChoices,
        autoCommitIf: (MigrationPlan) -> Boolean,
    ) = mutex.withLock {
        val snapshot = state.value.snapshot ?: return@withLock
        if (state.value.complete || state.value.loading) return@withLock
        transferAssociations = choices.associations
        mutableState.update { it.copy(loading = true, plan = null, rejected = false, rejectionReason = null) }
        runObserved {
            check(validate())
            val services = snapshot.source.associations.map { it.serviceId }.toSet()
            check(!choices.associations || copyAssociationsAllowed(services))
            val activePersistence = requireNotNull(persistence)
            val plan = activePersistence.planMigration(snapshot, choices, current)
            check(current())
            if (autoCommitIf(plan)) {
                val result = activePersistence.commitMigration(plan, emptySet(), current)
                check(result.complete && result.planId == plan.id)
                completedDestination = result.destination
                committed = true
                if (current()) {
                    mutableState.update { it.copy(loading = false, plan = plan, complete = true) }
                }
            } else {
                mutableState.update { it.copy(loading = false, plan = plan) }
            }
        }
    }

    suspend fun confirm(recoverHistory: Set<String>) = mutex.withLock {
        val plan = state.value.plan ?: return@withLock
        if (state.value.complete || state.value.loading) return@withLock
        mutableState.update { it.copy(loading = true, rejected = false, rejectionReason = null) }
        runObserved {
            check(validate())
            val result = requireNotNull(persistence).commitMigration(plan, recoverHistory, current)
            check(result.complete && result.planId == plan.id)
            completedDestination = result.destination
            committed = true
            if (current()) mutableState.update { it.copy(loading = false, complete = true) }
        }
    }

    suspend fun inspect(block: () -> Unit) = mutex.withLock {
        if (committed || state.value.complete || !current()) return@withLock
        runObserved {
            if (entry?.validate?.invoke() == true && current()) block()
        }
    }

    suspend fun completeNavigation(
        onDestination: () -> Unit,
        onReceiptOnly: () -> Unit,
        onFallback: () -> Unit = {},
    ) = mutex.withLock {
        if (navigated || !state.value.complete || !current()) return@withLock
        runObserved {
            val observed = capturedProvider?.organizationTarget(stack)
            if (observed !== repository || observed?.scope != repositoryScope || !current()) {
                onFallback()
                return@runObserved
            }
            val destination = completedDestination
            if (destination == null) {
                if (current()) {
                    navigated = true
                    onReceiptOnly()
                } else {
                    onFallback()
                }
            } else if (SecondaryContentRows.current(stack, listOf(destination)) && current()) {
                navigated = true
                onDestination()
            } else {
                onFallback()
            }
        }
    }

    private suspend fun runObserved(block: suspend () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (!closed) {
                val reason = classifyFailure(error)
                mutableState.update { it.copy(loading = false, rejected = true, rejectionReason = reason) }
            }
        }
    }

    private fun classifyFailure(error: Exception): RejectionReason {
        if (error is CatalogLoadException) {
            return if (!current()) RejectionReason.PRIVATE_OR_CHANGED else RejectionReason.CATALOG_LOAD_FAILED
        }
        val message = error.message.orEmpty()
        return when {
            !current() -> RejectionReason.PRIVATE_OR_CHANGED
            message.contains("Local editions are outside migration sync") -> RejectionReason.LOCAL_SOURCE
            message.contains("Different anime catalog shapes") -> RejectionReason.INCOMPATIBLE_ANIME_SHAPE
            message.contains("Related migration targets") -> RejectionReason.RELATED_TARGET
            message.contains("unresolved discrepancies") -> RejectionReason.UNRESOLVED_SYNC_CONFLICT
            message.contains("cycle", ignoreCase = true) ||
                message.contains("already replaced", ignoreCase = true) ||
                message.contains("already has a reviewed replacement", ignoreCase = true) ||
                message.contains(
                    "Migration destination conflict",
                    ignoreCase = true,
                ) -> RejectionReason.TOPOLOGY_CONFLICT
            message.contains("Migration preview changed") ||
                message.contains("Migration plan changed") ||
                message.contains("Source history barriers changed") ||
                message.contains("Migration context expired") -> RejectionReason.DATA_CHANGED
            else -> RejectionReason.UNAVAILABLE
        }
    }

    private class CatalogLoadException(cause: Exception) : Exception(cause)
}
