package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import kotlinx.coroutines.CancellationException

internal class LibraryContentObservation private constructor(
    private val stack: Stack,
    private val provider: ContentSyncProvider?,
    private val generation: Long,
    private val privacy: Long,
    private val owner: String?,
    private val repository: SyncPersistence?,
    private val witness: SecondaryContentWitness?,
) {
    private fun authorityCurrent() = provider === ContentSessions.provider &&
        generation == ContentSessions.providerGeneration &&
        privacy == ContentPrivacyBoundary.generation &&
        !ContentPrivacyBoundary.isChanging &&
        owner == provider?.historyIntentOwner(stack)

    suspend fun isCurrent(): Boolean {
        if (!authorityCurrent()) return false
        val currentRepository = try {
            provider?.organizationTarget(stack)
        } catch (error: IllegalStateException) {
            if (error is CancellationException) throw error
            return false
        }
        if (currentRepository !== repository) return false
        return try {
            repository?.secondaryContentWitness(::authorityCurrent) == witness && authorityCurrent()
        } catch (error: IllegalStateException) {
            if (error is CancellationException || authorityCurrent()) throw error
            false
        }
    }

    suspend fun requireCurrent(context: SecondaryContentContext) {
        if (isCurrent()) return
        if (context.usesDeferredLibraryContent) context.invalidateLibraryObservation()
        throw SecondaryContentSnapshotExpiredException()
    }

    companion object {
        suspend fun capture(stack: Stack): LibraryContentObservation {
            val provider = ContentSessions.provider
            val generation = ContentSessions.providerGeneration
            val privacy = ContentPrivacyBoundary.generation
            val owner = provider?.historyIntentOwner(stack)
            val repository = try {
                provider?.organizationTarget(stack)
            } catch (error: IllegalStateException) {
                if (error is CancellationException) throw error
                throw SecondaryContentSnapshotExpiredException()
            }
            fun current() = provider === ContentSessions.provider &&
                generation == ContentSessions.providerGeneration &&
                privacy == ContentPrivacyBoundary.generation &&
                !ContentPrivacyBoundary.isChanging &&
                owner == provider?.historyIntentOwner(stack)
            val witness = try {
                repository?.secondaryContentWitness(::current)
            } catch (error: IllegalStateException) {
                if (error is CancellationException || current()) throw error
                throw SecondaryContentSnapshotExpiredException()
            }
            return LibraryContentObservation(stack, provider, generation, privacy, owner, repository, witness).also {
                if (!it.isCurrent()) throw SecondaryContentSnapshotExpiredException()
            }
        }
    }
}
