package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryReferenceUseTest {
    @AfterEach
    fun reset() {
        ContentSessions.provider = null
        Stack.entries.forEach(CategoryReferenceSafety::invalidate)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SQL invalidate followed by fresh validation cannot revive an older consumer permission`(stack: Stack) {
        permit(stack)
        val old = requireNotNull(CategoryReferenceUse.capture(stack))
        old.isCurrent() shouldBe true
        CategoryReferenceSafety.invalidate(stack)
        old.isCurrent() shouldBe false
        permit(stack)
        old.isCurrent() shouldBe false
        requireNotNull(CategoryReferenceUse.capture(stack)).isCurrent() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same-value preference revision followed by reopen cannot revive captured authorization`(stack: Stack) {
        permit(stack)
        val old = requireNotNull(CategoryReferenceUse.capture(stack))
        CategoryReferenceSafety.invalidatePreferences(stack)
        old.isCurrent() shouldBe false
        permit(stack)
        old.isCurrent() shouldBe false
        requireNotNull(CategoryReferenceUse.capture(stack)).isCurrent() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `same provider scope ABA published through setter invalidates old use`(stack: Stack) {
        val provider = OwnerProvider()
        ContentSessions.provider = provider
        permit(stack)
        val old = requireNotNull(CategoryReferenceUse.capture(stack))
        provider.owner = "scope-b"
        ContentSessions.provider = provider
        old.isCurrent() shouldBe false
        provider.owner = "scope-a"
        ContentSessions.provider = provider
        permit(stack)
        old.isCurrent() shouldBe false
        requireNotNull(CategoryReferenceUse.capture(stack)).isCurrent() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `changing the counterpart references does not revoke this stack local rule`(stack: Stack) {
        permit(stack)
        val own = requireNotNull(CategoryReferenceUse.capture(stack))
        val other = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA
        CategoryReferenceSafety.invalidate(other)
        CategoryReferenceSafety.invalidatePreferences(other)
        own.isCurrent() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `closed safety never creates a permission without an active provider`(stack: Stack) {
        ContentSessions.provider = null
        CategoryReferenceSafety.invalidate(stack)
        CategoryReferenceUse.capture(stack) shouldBe null
        permit(stack)
        CategoryReferenceUse.capture(stack) shouldNotBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy transition and return invalidates old permission even if local rules stay identical`(stack: Stack) {
        permit(stack)
        val old = requireNotNull(CategoryReferenceUse.capture(stack))
        ContentPrivacyBoundary.change { old.isCurrent() shouldBe false }
        permit(stack)
        old.isCurrent() shouldBe false
        requireNotNull(CategoryReferenceUse.capture(stack)).isCurrent() shouldBe true
    }

    private fun permit(stack: Stack) {
        CategoryReferenceSafety.publishAllowed(
            stack,
            CategoryReferenceSafety.generation(stack),
            CategoryReferenceSafety.preferenceGeneration(stack),
        ) shouldBe true
    }

    private class OwnerProvider : ContentSyncProvider {
        var owner = "scope-a"
        override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
        override fun historyIntentOwner(stack: Stack): String = owner
    }
}
