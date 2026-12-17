package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LocalCategoryReferences
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.CategoryPreferenceWitness

class CategoryReferenceReviewLinksTest {
    private val previousContext = CategoryPreferenceWitness.context

    @BeforeEach
    fun publicContext() {
        ContentSessions.provider = null
        CategoryPreferenceWitness.context = { "test-context" }
    }

    @AfterEach
    fun restoreContext() {
        ContentSessions.provider = null
        CategoryPreferenceWitness.context = previousContext
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a fresh equal inspection replaces a previously consumed link`(stack: Stack) = runBlocking<Unit> {
        val first = pending(stack)
        var current: LocalCategoryReferences.Inspection? = first
        val links = CategoryReferenceReviewLinks { current }
        val old = requireNotNull(links.observe(first))
        old.target() shouldBe stack
        links.observe(first) shouldBe old
        old.target() shouldBe null
        val fresh = first.copy()
        fresh shouldBe first
        (fresh === first) shouldBe false
        current = fresh
        val replacement = requireNotNull(links.observe(fresh))

        (replacement === old) shouldBe false
        old.target() shouldBe null
        replacement.target() shouldBe stack
        replacement.target() shouldBe null
        links.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `coalescing a null transition does not retain ownership of the previous equal instance`(stack: Stack) =
        runBlocking<Unit> {
            val first = pending(stack)
            var current: LocalCategoryReferences.Inspection? = first
            val links = CategoryReferenceReviewLinks { current }
            val old = requireNotNull(links.observe(first))
            current = null
            current = first.copy()
            val replacement = requireNotNull(links.observe(current))

            old.target() shouldBe null
            replacement.target() shouldBe stack
            links.close()
            links.observe(first.copy()) shouldBe null
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `returning to a tab creates fresh ownership without reviving the old tab callback`(stack: Stack) =
        runBlocking<Unit> {
            val first = pending(stack)
            var current: LocalCategoryReferences.Inspection? = first
            val originalTab = CategoryReferenceReviewLinks { current }
            val old = requireNotNull(originalTab.observe(first))
            originalTab.close()
            current = pending(Stack.entries.single { it != stack })
            val otherTab = CategoryReferenceReviewLinks { current }
            val other = requireNotNull(otherTab.observe(current))
            other.target() shouldBe current?.stack
            otherTab.close()
            current = first
            val returnedTab = CategoryReferenceReviewLinks { current }
            val returned = requireNotNull(returnedTab.observe(first))

            old.target() shouldBe null
            other.target() shouldBe null
            returned.target() shouldBe stack
            returnedTab.close()
        }

    private fun pending(stack: Stack) = LocalCategoryReferences.Inspection(
        stack = stack,
        status = LocalCategoryReferences.InspectionStatus.PENDING,
        context = "test-context",
        scope = null,
        token = CategoryReferenceSafety.token(stack),
        providerGeneration = ContentSessions.providerGeneration,
        privacyGeneration = ContentPrivacyBoundary.generation,
    )
}
