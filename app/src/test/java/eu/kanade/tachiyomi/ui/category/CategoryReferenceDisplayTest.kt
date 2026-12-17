package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

class CategoryReferenceDisplayTest {
    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        Stack.entries.forEach(CategoryReferenceSafety::invalidate)
    }

    @ParameterizedTest
    @MethodSource("referenceChanges")
    fun `new SQL or preference boundary revokes displayed ready and dialog without acknowledging it`(
        stack: Stack,
        preference: Boolean,
    ) {
        CategoryReferenceSafety.publishAllowed(stack, CategoryReferenceSafety.generation(stack)) shouldBe true
        val decisions = CategoryReferenceReviewDecisions()
        val displayed = revision(stack)
        val old = decisions.open("category-rule", displayed)
        CategoryReferenceReviewDecisions.isDisplayCurrent(displayed, revision(stack)) shouldBe true
        if (preference) {
            CategoryReferenceSafety.invalidatePreferences(
                stack,
            )
        } else {
            CategoryReferenceSafety.invalidate(stack)
        }
        val changed = revision(stack)
        CategoryReferenceSafety.changes(stack).value shouldBe CategoryReferenceSafety.token(stack)
        CategoryReferenceReviewDecisions.isDisplayCurrent(displayed, changed) shouldBe false
        decisions.invalidateRevision(changed) shouldBe true
        decisions.consume(old) shouldBe false
        CategoryReferenceSafety.allowed(stack) shouldBe false
        val reload = decisions.beginReload()
        val freshDisplay = revision(stack)
        decisions.isCurrentReload(reload) shouldBe true
        CategoryReferenceReviewDecisions.isDisplayCurrent(freshDisplay, revision(stack)) shouldBe true
        decisions.consume(decisions.open("category-rule", freshDisplay)) shouldBe true
        CategoryReferenceSafety.allowed(stack) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `counterpart boundary does not revoke this stack display or consume its open dialog`(stack: Stack) {
        val decisions = CategoryReferenceReviewDecisions()
        val displayed = revision(stack)
        val active = decisions.open("category-rule", displayed)
        val other = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA
        CategoryReferenceSafety.invalidate(other)
        CategoryReferenceSafety.invalidatePreferences(other)
        revision(stack) shouldBe displayed
        decisions.invalidateRevision(revision(stack)) shouldBe false
        CategoryReferenceReviewDecisions.isDisplayCurrent(displayed, revision(stack)) shouldBe true
        decisions.consume(active) shouldBe true
    }

    @ParameterizedTest
    @MethodSource("referenceChanges")
    fun `provider or privacy transition invalidates displayed session even if category references are unchanged`(
        stack: Stack,
        privacy: Boolean,
    ) {
        val decisions = CategoryReferenceReviewDecisions()
        val displayed = revision(stack)
        val active = decisions.open("category-rule", displayed)
        val referenceToken = CategoryReferenceSafety.token(stack)
        if (privacy) ContentPrivacyBoundary.invalidate() else ContentSessions.provider = ContentSessions.provider
        CategoryReferenceSafety.token(stack) shouldBe referenceToken
        val changed = revision(stack)
        CategoryReferenceReviewDecisions.isDisplayCurrent(displayed, changed) shouldBe false
        decisions.invalidateRevision(changed) shouldBe true
        decisions.consume(active) shouldBe false
    }

    private fun revision(stack: Stack) = CategoryReferenceReviewDecisions.Revision(
        CategoryReferenceSafety.changes(stack).value,
        ContentSessions.providerChanges.value,
        ContentPrivacyBoundary.changes.value,
    )

    companion object {
        @JvmStatic
        fun referenceChanges(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            listOf(Arguments.of(stack, false), Arguments.of(stack, true))
        }.stream()
    }
}
