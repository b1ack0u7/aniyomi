package tachiyomi.presentation.core.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

val TwoPanelFirstMaxWidth = 450.dp

fun twoPanelFirstWidth(totalWidth: Dp): Dp {
    return (totalWidth.coerceAtLeast(0.dp) / 2).coerceAtMost(TwoPanelFirstMaxWidth)
}

fun twoPanelSecondWidth(totalWidth: Dp): Dp {
    val clampedTotal = totalWidth.coerceAtLeast(0.dp)
    return clampedTotal - twoPanelFirstWidth(clampedTotal)
}

fun twoPanelEndPanelWidth(
    totalWidth: Dp,
    startPadding: Dp = 0.dp,
    endPadding: Dp = 0.dp,
): Dp {
    val clampedTotal = totalWidth.coerceAtLeast(0.dp)
    val clampedStart = startPadding.coerceAtLeast(0.dp)
    val clampedEnd = endPadding.coerceAtLeast(0.dp)
    val availableWidth = (clampedTotal - clampedStart - clampedEnd).coerceAtLeast(0.dp)
    return (twoPanelSecondWidth(availableWidth) + clampedEnd).coerceAtMost(clampedTotal)
}

@Composable
fun TwoPanelBox(
    startContent: @Composable BoxScope.() -> Unit,
    endContent: @Composable BoxScope.() -> Unit,
    modifier: Modifier = Modifier,
    contentWindowInsets: WindowInsets = WindowInsets(0),
) {
    val direction = LocalLayoutDirection.current
    val padding = contentWindowInsets.asPaddingValues()
    val startPadding = padding.calculateStartPadding(direction)
    val endPadding = padding.calculateEndPadding(direction)
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val width = (maxWidth - startPadding - endPadding).coerceAtLeast(0.dp)
        val firstWidth = twoPanelFirstWidth(width)
        val secondWidth = twoPanelSecondWidth(width)
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .width(firstWidth + startPadding),
            content = startContent,
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .width(secondWidth + endPadding),
            content = endContent,
        )
    }
}
