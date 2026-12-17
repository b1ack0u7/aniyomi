package eu.kanade.tachiyomi.ui.category

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CategoryReferenceCallbacksTest {
    @Test
    fun `cancelled callback cannot consume or dismiss a newer decision for the same setting`() {
        val decisions = CategoryReferenceReviewDecisions()
        val old = decisions.open("default_category")
        decisions.cancel(old) shouldBe true
        val fresh = decisions.open("default_category")
        decisions.consume(old) shouldBe false
        decisions.cancel(old) shouldBe false
        decisions.consume(fresh) shouldBe true
        decisions.consume(fresh) shouldBe false
    }

    @Test
    fun `a stale setting callback cannot acquire ownership of a different setting dialog`() {
        val decisions = CategoryReferenceReviewDecisions()
        val old = decisions.open("include")
        val fresh = decisions.open("exclude")
        old.preferenceKey shouldBe "include"
        fresh.preferenceKey shouldBe "exclude"
        decisions.consume(old) shouldBe false
        decisions.cancel(old) shouldBe false
        decisions.cancel(fresh) shouldBe true
    }

    @Test
    fun `reload invalidates open callbacks and older asynchronous reload results`() {
        val decisions = CategoryReferenceReviewDecisions()
        val oldLoad = decisions.beginReload()
        val old = decisions.open("default_category")
        val currentLoad = decisions.beginReload()
        decisions.isCurrentReload(oldLoad) shouldBe false
        decisions.isCurrentReload(currentLoad) shouldBe true
        decisions.consume(old) shouldBe false
        val fresh = decisions.open("default_category")
        decisions.consume(fresh) shouldBe true
        decisions.consume(fresh) shouldBe false
    }
}
