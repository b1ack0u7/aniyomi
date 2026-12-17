package aniyomi.domain.sync.causal

import tachiyomi.domain.history.model.HistoryEntryIdentity
import java.util.UUID

/** A confirmation is bound to the observed provider incarnation, privacy boundary and database preview. */
class HistoryDeletionDecision private constructor(
    val stack: Stack,
    val editionLocalId: Long?,
    val itemLocalId: Long?,
    val preview: HistoryClearPreview?,
    private val provider: ContentSyncProvider?,
    private val providerGeneration: Long,
    private val privacyGeneration: Long,
    private val repository: SyncPersistence?,
    val operationId: String,
    val owner: String?,
    val observedIdentity: HistoryEntryIdentity?,
) {
    val durable: Boolean get() = preview != null

    fun isCurrent(privateNow: () -> Boolean = { false }): Boolean = !ContentPrivacyBoundary.isChanging &&
        ContentPrivacyBoundary.generation == privacyGeneration &&
        ContentSessions.provider === provider &&
        ContentSessions.providerGeneration == providerGeneration &&
        provider?.historyIntentOwner(stack) == owner &&
        (repository != null || provider == null || provider.permitsLegacyHistory(stack)) &&
        (
            repository == null ||
                (
                    repository.scope == preview?.scope &&
                        repository.organizationStack == stack &&
                        preview.stack == stack
                    )
            )

    fun matchesIdentity(identity: HistoryEntryIdentity?): Boolean = identity != null &&
        observedIdentity?.let {
            it.sourceId == identity.sourceId &&
                it.editionUrl == identity.editionUrl &&
                (itemLocalId == null || it.itemUrl == identity.itemUrl)
        } == true

    private fun verifyObservedIdentity(snapshot: HistoryClearPreview) {
        if (editionLocalId == null) return
        val identity = checkNotNull(observedIdentity) { "History identity must be observed" }
        val edition = EditionKey(snapshot.scope.collectionId, stack, identity.sourceId, identity.editionUrl)
        check(
            snapshot.bindings.any {
                it.kind == "edition" &&
                    it.localId == editionLocalId &&
                    it.stableId == edition.id &&
                    it.sourceId == identity.sourceId &&
                    it.fingerprint == ItemKey("fingerprint", identity.editionUrl).urlHash
            },
        ) { "Observed history title changed" }
        if (itemLocalId != null) {
            val item = ItemKey(edition.id, checkNotNull(identity.itemUrl))
            check(
                snapshot.bindings.any {
                    it.kind == "item" &&
                        it.localId == itemLocalId &&
                        it.stableId == item.id &&
                        it.parentId == edition.id &&
                        it.fingerprint == item.urlHash
                },
            ) { "Observed history child changed" }
        }
    }

    suspend fun confirm(privateNow: () -> Boolean): Boolean {
        check(isCurrent(privateNow)) { "History confirmation is stale" }
        val actual = provider?.organizationTarget(stack)
        check(actual === repository && provider?.historyIntentOwner(stack) == owner) { "History destination changed" }
        check(isCurrent(privateNow)) { "History confirmation is stale" }
        val observed = preview ?: return false
        verifyObservedIdentity(observed)
        requireNotNull(repository).clearHistory(observed, operationId) { isCurrent(privateNow) }
        return true
    }

    companion object {
        suspend fun capture(
            stack: Stack,
            editionLocalId: Long? = null,
            itemLocalId: Long? = null,
            privateNow: () -> Boolean = { false },
        ): HistoryDeletionDecision = captureObserved(stack, editionLocalId, itemLocalId, null, privateNow)

        suspend fun captureObserved(
            stack: Stack,
            editionLocalId: Long?,
            itemLocalId: Long?,
            observedIdentity: HistoryEntryIdentity?,
            privateNow: () -> Boolean = { false },
        ): HistoryDeletionDecision {
            require(observedIdentity == null || editionLocalId != null)
            require(itemLocalId == null || observedIdentity == null || observedIdentity.itemUrl != null)
            check(!ContentPrivacyBoundary.isChanging)
            val provider = ContentSessions.provider
            val generation = ContentSessions.providerGeneration
            val privacy = ContentPrivacyBoundary.generation
            val owner = provider?.historyIntentOwner(stack)
            val repository = provider?.organizationTarget(stack)
            check(repository == null || repository.organizationStack == stack) { "History stack mismatch" }
            val current = {
                !ContentPrivacyBoundary.isChanging &&
                    ContentPrivacyBoundary.generation == privacy &&
                    ContentSessions.provider === provider &&
                    ContentSessions.providerGeneration == generation &&
                    provider?.historyIntentOwner(stack) == owner
            }
            check(current())
            require(itemLocalId == null || editionLocalId != null)
            if (repository == null) {
                check(provider == null || provider.permitsLegacyHistory(stack)) {
                    "Provider must explicitly establish an unscoped legacy stack"
                }
            }
            if (repository == null && editionLocalId != null) {
                check(provider?.target(stack, editionLocalId, itemLocalId ?: -1L) == null) {
                    "Incorporated history cannot fall back to legacy deletion"
                }
            }
            val preview = repository?.previewHistoryClear(editionLocalId, itemLocalId, current)
            check(current())
            check(
                repository == null ||
                    (
                        repository.scope == preview?.scope &&
                            repository.organizationStack == stack &&
                            preview.stack == stack
                        ),
            )
            return HistoryDeletionDecision(
                stack, editionLocalId, itemLocalId, preview, provider, generation, privacy, repository,
                UUID.randomUUID().toString(), owner, observedIdentity,
            ).also { if (preview != null) it.verifyObservedIdentity(preview) }
        }
    }
}
