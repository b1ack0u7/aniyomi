package tachiyomi.presentation.core.components

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class AdaptiveSheetDismissTest {

    @Test
    fun `early swipe down cancelling open animation dismisses once settled back at closed anchor`() {
        shouldDismissAdaptiveSheet(
            openAttemptFinished = false,
            settledValue = 1,
            currentValue = 1,
            targetValue = 1,
            isAnimationRunning = false,
            isDragged = false,
            atDismissAnchor = true,
        ) shouldBe false

        // Early drag cancels animateTo(0), but sheet must stay mounted while dragging or settling.
        shouldDismissAdaptiveSheet(
            openAttemptFinished = true,
            settledValue = 1,
            currentValue = 1,
            targetValue = 1,
            isAnimationRunning = false,
            isDragged = true,
            atDismissAnchor = true,
        ) shouldBe false

        shouldDismissAdaptiveSheet(
            openAttemptFinished = true,
            settledValue = 1,
            currentValue = 1,
            targetValue = 1,
            isAnimationRunning = true,
            isDragged = false,
            atDismissAnchor = true,
        ) shouldBe false

        shouldDismissAdaptiveSheet(
            openAttemptFinished = true,
            settledValue = 1,
            currentValue = 1,
            targetValue = 1,
            isAnimationRunning = false,
            isDragged = false,
            atDismissAnchor = false,
        ) shouldBe false

        // Once early drag settles back at anchor 1, dismiss must fire even though settledValue never reached 0.
        shouldDismissAdaptiveSheet(
            openAttemptFinished = true,
            settledValue = 1,
            currentValue = 1,
            targetValue = 1,
            isAnimationRunning = false,
            isDragged = false,
            atDismissAnchor = true,
        ) shouldBe true
    }

    @Test
    fun `open sheet does not dismiss until closed anchor is reached`() {
        shouldDismissAdaptiveSheet(
            openAttemptFinished = true,
            settledValue = 0,
            currentValue = 0,
            targetValue = 0,
            isAnimationRunning = false,
            isDragged = false,
            atDismissAnchor = false,
        ) shouldBe false

        shouldDismissAdaptiveSheet(
            openAttemptFinished = true,
            settledValue = 0,
            currentValue = 1,
            targetValue = 1,
            isAnimationRunning = true,
            isDragged = false,
            atDismissAnchor = false,
        ) shouldBe false

        shouldDismissAdaptiveSheet(
            openAttemptFinished = true,
            settledValue = 1,
            currentValue = 1,
            targetValue = 1,
            isAnimationRunning = false,
            isDragged = false,
            atDismissAnchor = true,
        ) shouldBe true
    }

    @Test
    fun `scrim tap dismisses immediately if settled at closed anchor after open attempt started`() {
        resolveAdaptiveSheetDismissAction(
            openAttemptStarted = false,
            settledValue = 1,
            targetValue = 1,
            isAnimationRunning = false,
        ) shouldBe AdaptiveSheetDismissAction.NONE

        resolveAdaptiveSheetDismissAction(
            openAttemptStarted = true,
            settledValue = 1,
            targetValue = 0,
            isAnimationRunning = true,
        ) shouldBe AdaptiveSheetDismissAction.ANIMATE_CLOSE

        resolveAdaptiveSheetDismissAction(
            openAttemptStarted = true,
            settledValue = 0,
            targetValue = 0,
            isAnimationRunning = false,
        ) shouldBe AdaptiveSheetDismissAction.ANIMATE_CLOSE

        resolveAdaptiveSheetDismissAction(
            openAttemptStarted = true,
            settledValue = 0,
            targetValue = 1,
            isAnimationRunning = true,
        ) shouldBe AdaptiveSheetDismissAction.NONE

        resolveAdaptiveSheetDismissAction(
            openAttemptStarted = true,
            settledValue = 1,
            targetValue = 1,
            isAnimationRunning = false,
        ) shouldBe AdaptiveSheetDismissAction.DISMISS_IMMEDIATELY
    }
}
