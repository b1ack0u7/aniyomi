package tachiyomi.presentation.core.components

import androidx.compose.ui.unit.dp
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class TwoPanelBoxTest {

    @Test
    fun `split divides evenly on compact widths below clamp threshold`() {
        twoPanelFirstWidth(600.dp) shouldBe 300.dp
        twoPanelSecondWidth(600.dp) shouldBe 300.dp
        twoPanelEndPanelWidth(600.dp) shouldBe 300.dp

        twoPanelFirstWidth(800.dp) shouldBe 400.dp
        twoPanelSecondWidth(800.dp) shouldBe 400.dp
        twoPanelEndPanelWidth(800.dp) shouldBe 400.dp
    }

    @Test
    fun `split reaches first panel max width at 900dp boundary`() {
        twoPanelFirstWidth(900.dp) shouldBe TwoPanelFirstMaxWidth
        twoPanelSecondWidth(900.dp) shouldBe 450.dp
        twoPanelEndPanelWidth(900.dp) shouldBe 450.dp
    }

    @Test
    fun `split clamps first panel and gives remainder to second panel on wide tablets`() {
        twoPanelFirstWidth(1280.dp) shouldBe 450.dp
        twoPanelSecondWidth(1280.dp) shouldBe 830.dp
        twoPanelEndPanelWidth(1280.dp) shouldBe 830.dp
    }

    @Test
    fun `end panel width accounts for horizontal insets while keeping panel seam aligned`() {
        val totalWidth = 1280.dp
        val startInset = 24.dp
        val endInset = 48.dp

        val availableWidth = totalWidth - startInset - endInset
        val expectedSeam = startInset + twoPanelFirstWidth(availableWidth)
        val endPanelWidth = twoPanelEndPanelWidth(
            totalWidth = totalWidth,
            startPadding = startInset,
            endPadding = endInset,
        )

        endPanelWidth shouldBe 806.dp
        (totalWidth - endPanelWidth) shouldBe expectedSeam
    }

    @Test
    fun `split guards against zero or inset-exceeding widths`() {
        twoPanelFirstWidth(0.dp) shouldBe 0.dp
        twoPanelSecondWidth(0.dp) shouldBe 0.dp
        twoPanelEndPanelWidth(0.dp, startPadding = 24.dp, endPadding = 48.dp) shouldBe 0.dp
    }
}
