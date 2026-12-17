package eu.kanade.tachiyomi.ui.category

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CategoryReferenceReviewRevisionTest {
    @Test
    fun `a queued notification for the displayed revision preserves a freshly opened choice`() {
        val decisions = CategoryReferenceReviewDecisions()
        val request = decisions.beginReload()
        val displayed = CategoryReferenceReviewDecisions.Revision(1L to 2L, 3, 4)
        val fresh = decisions.open("default_category", displayed)

        decisions.invalidateRevision(displayed) shouldBe false
        decisions.isCurrentReload(request) shouldBe true
        CategoryReferenceReviewDecisions.isDisplayCurrent(displayed, displayed) shouldBe true
        decisions.consume(fresh) shouldBe true
    }

    @Test
    fun `a newer boundary cancels the old choice without discarding an in-flight reload result`() {
        val decisions = CategoryReferenceReviewDecisions()
        val request = decisions.beginReload()
        val displayed = CategoryReferenceReviewDecisions.Revision(1L to 2L, 3, 4)
        val old = decisions.open("default_category", displayed)
        val changed = displayed.copy(references = 2L to 2L)

        decisions.invalidateRevision(changed) shouldBe true
        CategoryReferenceReviewDecisions.isDisplayCurrent(displayed, changed) shouldBe false
        decisions.consume(old) shouldBe false
        decisions.isCurrentReload(request) shouldBe true
    }
}
