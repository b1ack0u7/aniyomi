package tachiyomi.core.common.preference

import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CategoryPreferenceContext2b12Test {
    @AfterEach
    fun clearHooks() {
        CategoryPreferenceWitness.context = null
        CategoryPreferenceWitness.identities = null
    }

    @Test
    fun `a context captured for one preference cannot supply a missing owner for another key`() {
        val rows = mapOf(7L to "row-lifetime")
        CategoryPreferenceWitness.identities = { rows }
        CategoryPreferenceWitness.context = { key -> "manga-owner".takeIf { key == "default_category" } }
        val observed = CategoryPreferenceWitness.captureContext("default_category")

        CategoryPreferenceWitness.encode("default_category", 7, rows, observed) shouldNotBe null
        assertThrows<IllegalStateException> {
            CategoryPreferenceWitness.encode("default_anime_category", 7, rows, observed)
        }
    }
}
