package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack

/** A local rule keeps its original permission across suspension and deferred effects. */
class CategoryReferenceUse private constructor(private val stack: Stack) {
    private val token = CategoryReferenceSafety.token(stack)
    private val privacy = ContentPrivacyBoundary.generation
    private val provider = ContentSessions.provider
    private val providerGeneration = ContentSessions.providerGeneration
    private val owner = provider?.historyIntentOwner(stack)

    fun isCurrent(): Boolean = CategoryReferenceSafety.allowed(stack) &&
        CategoryReferenceSafety.token(stack) == token &&
        ContentPrivacyBoundary.generation == privacy &&
        !ContentPrivacyBoundary.isChanging &&
        ContentSessions.provider === provider &&
        ContentSessions.providerGeneration == providerGeneration &&
        provider?.historyIntentOwner(stack) == owner

    companion object {
        fun capture(stack: Stack): CategoryReferenceUse? = CategoryReferenceUse(stack).takeIf { it.isCurrent() }
    }
}
