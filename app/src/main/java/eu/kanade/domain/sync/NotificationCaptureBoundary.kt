package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope

/** A pending physical lookup cannot adopt a new provider, scope or privacy origin. */
class NotificationCaptureBoundary(private val privateNow: () -> Boolean) {
    private val privacy = ContentPrivacyBoundary.generation
    private val generation = ContentSessions.providerGeneration
    private val provider = ContentSessions.provider
    private val initiallyPrivate = privateNow()
    private var closed = false
    private val targets = mutableMapOf<Pair<Stack, SecondaryContentIdentity>, ContentSyncTarget?>()
    private val organizations = mutableMapOf<Stack, SyncPersistence?>()
    private val scopes = mutableMapOf<SyncPersistence, SyncScope>()

    fun current(): Boolean {
        val valid = !closed &&
            !initiallyPrivate &&
            !privateNow() &&
            !ContentPrivacyBoundary.isChanging &&
            privacy == ContentPrivacyBoundary.generation &&
            generation == ContentSessions.providerGeneration &&
            provider === ContentSessions.provider &&
            scopes.all { (repository, scope) -> repository.scope == scope }
        if (!valid) closed = true
        return valid
    }

    suspend fun observeTargets(stack: Stack, items: List<SecondaryContentIdentity>): Boolean {
        if (!current()) return false
        val organization = provider?.organizationTarget(stack)
        organizations[stack] = organization
        organization?.let { scopes.putIfAbsent(it, it.scope) }
        if (!current()) return false
        items.forEach { identity ->
            val target = provider?.target(stack, identity.editionId, identity.itemId)
            targets[stack to identity] = target
            target?.let { scopes.putIfAbsent(it.repository, it.repository.scope) }
            if (!current()) return false
        }
        return current()
    }

    suspend fun validate(): Boolean {
        if (!current()) return false
        for ((stack, observed) in organizations) {
            if (provider?.organizationTarget(stack) !== observed || !current()) {
                closed = true
                return false
            }
        }
        for ((key, observed) in targets) {
            if (provider?.target(key.first, key.second.editionId, key.second.itemId) != observed || !current()) {
                closed = true
                return false
            }
        }
        return current()
    }
}
