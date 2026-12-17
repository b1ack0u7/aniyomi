package eu.kanade.tachiyomi.ui.category

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CategoryReferenceSelectionTest {
    @Test
    fun `valid witnessed selections retain only the available current options`() {
        CategoryReferenceReviewDecisions.initialSelection(
            "library_update_categories",
            setOf("7", "8"),
            "revision\n7=first\n8=second",
            mapOf(7L to "first", 8L to "second"),
            setOf(7L),
        ) shouldBe setOf(7L)
    }

    @Test
    fun `a reused local row remains unchecked while its original durable value is retained`() {
        val durableValue = 7
        val displayed = CategoryReferenceReviewDecisions.initialSelection(
            "default_category",
            durableValue,
            "revision\n7=first-lifetime",
            mapOf(7L to "new-lifetime"),
            setOf(0L, 7L),
        )

        displayed shouldBe emptySet()
        durableValue shouldBe 7
    }

    @Test
    fun `matching row proofs do not preselect settings stored with the wrong type`() {
        val current = mapOf(7L to "first")
        val proof = "revision\n7=first"
        CategoryReferenceReviewDecisions.initialSelection(
            "default_category",
            setOf("7"),
            proof,
            current,
            setOf(7L),
        ) shouldBe emptySet()
        CategoryReferenceReviewDecisions.initialSelection(
            "library_update_categories",
            7,
            proof,
            current,
            setOf(7L),
        ) shouldBe emptySet()
    }

    @Test
    fun `the system category remains selectable without a personal row witness`() {
        CategoryReferenceReviewDecisions.initialSelection(
            "default_category",
            0,
            null,
            emptyMap(),
            setOf(0L),
        ) shouldBe setOf(0L)
        CategoryReferenceReviewDecisions.initialSelection(
            "library_update_categories",
            setOf("0"),
            null,
            emptyMap(),
            setOf(0L),
        ) shouldBe setOf(0L)
    }
}
