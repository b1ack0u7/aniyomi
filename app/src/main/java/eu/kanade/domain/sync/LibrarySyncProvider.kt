package eu.kanade.domain.sync

import aniyomi.data.sync.causal.LibrarySyncBindings
import aniyomi.domain.sync.causal.ContentSessionBatchTarget
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentSnapshots
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter

internal class LibrarySyncProvider(
    private val owner: String,
    private val bindings: LibrarySyncBindings,
    repositories: Map<Stack, SyncPersistence>,
    private val isCurrent: () -> Boolean,
) : ContentSyncProvider {
    @Volatile
    private var repositories = repositories.toMap()

    fun extend(owner: String, repositories: Map<Stack, SyncPersistence>): Boolean {
        if (owner != this.owner ||
            !isCurrent() ||
            this.repositories.any { (stack, existing) ->
                repositories[stack] !== existing
            }
        ) {
            return false
        }
        this.repositories = repositories.toMap()
        return true
    }

    override suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long): Boolean {
        check(isCurrent()) { "Library Sync provider expired" }
        return bindings.permitsLocalContent(stack, editionId, itemId).also { check(isCurrent()) }
    }

    override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? {
        check(isCurrent()) { "Library Sync provider expired" }
        val repository = repositories[stack] ?: return null
        val selected = bindings.find(stack, repository.scope, editionId, itemId)
        check(isCurrent()) { "Library Sync provider expired" }
        if (selected != null) return ContentSyncTarget(repository, selected.edition, selected.item)
        val catalog = repository.catalogContentTarget(editionId, itemId, isCurrent) ?: return null
        check(isCurrent()) { "Library Sync provider expired" }
        return ContentSyncTarget(repository, catalog.edition, catalog.item, catalog.observation)
    }

    override suspend fun targets(
        stack: Stack,
        identities: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean,
    ): List<ContentSyncTarget?> {
        fun current() = this.isCurrent() && isCurrent()
        check(current()) { "Library Sync provider expired" }
        val repository = repositories[stack] ?: return List(identities.size) { null }
        val scope = repository.scope
        val selected = bindings.findAll(stack, scope, identities)
        check(current() && repository.scope == scope) { "Library Sync provider expired" }
        val unboundByEdition = LinkedHashMap<Long, MutableList<Long>>()
        selected.forEachIndexed { index, binding ->
            if (binding == null) {
                val identity = identities[index]
                unboundByEdition.getOrPut(identity.editionId) { mutableListOf() }.add(identity.itemId)
            }
        }
        val catalogByEdition = if (unboundByEdition.isEmpty()) {
            emptyMap()
        } else {
            unboundByEdition.mapValues { (editionId, itemIds) ->
                repository.catalogContentTargets(editionId, itemIds.distinct(), ::current)
            }
        }
        check(current() && repository.scope == scope) { "Library Sync provider expired" }
        return selected.mapIndexed { index, binding ->
            if (binding != null) {
                ContentSyncTarget(repository, binding.edition, binding.item)
            } else {
                val identity = identities[index]
                catalogByEdition[identity.editionId]?.get(identity.itemId)?.let {
                    ContentSyncTarget(repository, it.edition, it.item, it.observation)
                }
            }
        }
    }

    override suspend fun capture(
        stack: Stack,
        editionId: Long,
        itemIds: List<Long>,
        isCurrent: () -> Boolean,
    ): ContentSessionBatchTarget? {
        fun current() = this.isCurrent() && isCurrent()
        check(current())
        val repository = repositories[stack] ?: return null
        if (bindings.permitsLocalContent(stack, editionId, -1L)) return null
        val captured = repository.captureContentSessions(editionId, itemIds, ::current) ?: return null
        check(current() && repository.scope == captured.scope)
        return ContentSessionBatchTarget(repository, captured)
    }

    override suspend fun captureSecondary(
        stack: Stack,
        repository: SyncPersistence,
        editions: Set<EditionKey>,
        isCurrent: () -> Boolean,
    ): SecondaryContentSnapshots {
        fun current() = this.isCurrent() && isCurrent()
        check(current() && repositories[stack] === repository)
        return repository.captureSecondaryContent(editions, ::current).also { check(current()) }
    }

    override fun continuationChanges(stack: Stack): Flow<aniyomi.domain.sync.causal.ContentContinuationRevision> {
        val repository = repositories[stack] ?: return emptyFlow()
        return repository.continuationChanges().filter { isCurrent() && it.scope == repository.scope }
    }

    override suspend fun captureContinuation(
        stack: Stack,
        editionId: Long,
        isCurrent: () -> Boolean,
    ): aniyomi.domain.sync.causal.ContentContinuationSnapshot? {
        fun current() = this.isCurrent() && isCurrent()
        check(current())
        val repository = repositories[stack] ?: return null
        if (bindings.permitsLocalContent(stack, editionId, -1L)) return null
        val snapshot = repository.captureContinuation(editionId, ::current)
        check(snapshot == null || snapshot.scope == repository.scope)
        check(current())
        return snapshot
    }

    override suspend fun organizationTarget(stack: Stack): SyncPersistence? {
        check(isCurrent()) { "Library Sync provider expired" }
        return repositories[stack]
    }

    override fun historyIntentOwner(stack: Stack): String? = repositories[stack]?.scope?.takeIf { isCurrent() }?.let {
        "$owner:${it.collectionId}:${it.dataEpoch}:${it.deviceId}"
    }
}
