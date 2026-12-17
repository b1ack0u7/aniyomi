package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryReferenceContextTest {
    @AfterEach
    fun clearProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a local owner permits its own context without an owner for the other stack`(stack: Stack) {
        ContentSessions.provider = ownerProvider(stack)
        val other = Stack.entries.single { it != stack }

        LocalCategoryReferences.contextFor(stack, false) shouldNotBe null
        LocalCategoryReferences.contextFor(other, false) shouldBe null
        LocalCategoryReferences.contextFor(stack, true) shouldNotBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `another stack owner never supplies a missing local owner`(stack: Stack) {
        ContentSessions.provider = ownerProvider(Stack.entries.single { it != stack })

        LocalCategoryReferences.contextFor(stack, false) shouldBe null
    }

    private fun ownerProvider(owned: Stack) = object : ContentSyncProvider {
        override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
        override fun historyIntentOwner(stack: Stack): String? = "local-owner".takeIf { stack == owned }
    }
}
