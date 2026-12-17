package eu.kanade.tachiyomi.ui.category

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.category.model.Category

class CategoryMemoryOverlayTest {
    private val first = Category(1, "Public", 0, 21, false)
    private val second = Category(2, "Second", 1, 34, false)

    @Test
    fun `temporary names overlay current public flags and newly received rows`() {
        val overlay = CategoryMemoryOverlay()
        overlay.rename(first.id, "Temporary")
        overlay.project(listOf(first.copy(flags = 55, hidden = true), second)) shouldBe listOf(
            first.copy(name = "Temporary", flags = 55, hidden = true),
            second,
        )
        overlay.clear()
        val current = listOf(first.copy(name = "Remote"), second)
        overlay.project(current) shouldBe current
    }

    @Test
    fun `private create delete hidden and order stay in overlay`() {
        val overlay = CategoryMemoryOverlay()
        overlay.create("Private")
        overlay.delete(first.id)
        overlay.hide(second.id, true)
        overlay.reorder(listOf(-1, second.id))
        overlay.project(listOf(first, second)).map { it.name to it.hidden } shouldBe listOf(
            "Private" to false,
            "Second" to true,
        )
        overlay.clear()
        overlay.project(listOf(first, second)) shouldBe listOf(first, second)
    }

    @Test
    fun `observed disappearance discards field overrides before id is reused`() {
        val overlay = CategoryMemoryOverlay()
        overlay.rename(first.id, "Temporary")
        overlay.hide(first.id, true)
        overlay.project(emptyList()) shouldBe emptyList()
        val reused = first.copy(name = "Another", flags = 81)
        overlay.project(listOf(reused)) shouldBe listOf(reused)
    }

    @Test
    fun `system category is never projected or mutated`() {
        val overlay = CategoryMemoryOverlay()
        overlay.rename(0, "Private")
        overlay.delete(0)
        overlay.hide(0, true)
        overlay.project(listOf(first.copy(id = 0), second)) shouldBe listOf(second)
    }
}
