package eu.kanade.tachiyomi.ui.category

import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import java.util.stream.Stream

class CategoryReferencePreferenceSelectionTest {
    @ParameterizedTest
    @MethodSource("references")
    fun `same local number with a new identity is never offered as the previous checked selection`(
        stack: Stack,
        key: String,
    ) {
        val raw: Any = if (isDefault(key)) 7 else setOf("7")
        val proof = "22222222-2222-2222-2222-222222222222\n7=previous-lifetime"
        val options = setOf(0L, 7L)
        val original = mapOf(7L to "previous-lifetime")
        val replacement = mapOf(7L to "replacement-lifetime")
        CategoryReferenceReviewDecisions.initialSelection(key, raw, proof, original, options) shouldBe setOf(7L)
        CategoryReferenceReviewDecisions.initialSelection(key, raw, proof, replacement, options) shouldBe emptySet()
        CategoryReferenceReviewDecisions.initialSelection(key, raw, null, replacement, options) shouldBe emptySet()
        CategoryReferenceReviewDecisions.initialSelection(key, raw, "broken", replacement, options) shouldBe emptySet()
        raw shouldBe if (isDefault(key)) 7 else setOf("7")
        keys(stack).contains(key) shouldBe true
    }

    @ParameterizedTest
    @MethodSource("references")
    fun `system category remains a valid choice while wrong preference types cannot imply a selection`(
        stack: Stack,
        key: String,
    ) {
        val raw: Any = if (isDefault(key)) 0 else setOf("0")
        val wrongType: Any = if (isDefault(key)) setOf("0") else 0
        val options = setOf(0L, 7L)
        CategoryReferenceReviewDecisions.initialSelection(key, raw, null, emptyMap(), options) shouldBe setOf(0L)
        CategoryReferenceReviewDecisions.initialSelection(key, wrongType, null, emptyMap(), options) shouldBe emptySet()
        CategoryReferenceReviewDecisions.initialSelection(key, raw, null, emptyMap(), emptySet()) shouldBe emptySet()
        raw shouldBe if (isDefault(key)) 0 else setOf("0")
        keys(stack).contains(key) shouldBe true
    }

    private fun isDefault(key: String) = key == LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY ||
        key == LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY

    companion object {
        private fun keys(stack: Stack): Set<String> = when (stack) {
            Stack.MANGA ->
                LibraryPreferences.mangaCategoryPreferenceKeys +
                    DownloadPreferences.mangaCategoryPreferenceKeys
            Stack.ANIME ->
                LibraryPreferences.animeCategoryPreferenceKeys +
                    DownloadPreferences.animeCategoryPreferenceKeys
        }

        @JvmStatic
        fun references(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            keys(stack).sorted().map { Arguments.of(stack, it) }
        }.stream()
    }
}
