package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import tachiyomi.presentation.core.components.SectionCard
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun LazyItemScope.SyncSection(
    titleRes: StringResource? = null,
    highlighted: Boolean = true,
    minContentHeight: Dp = Dp.Unspecified,
    onContentHeightChanged: ((Int) -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!highlighted) {
        titleRes?.let { PreferenceGroupHeader(stringResource(it)) }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
        return
    }
    if (minContentHeight != Dp.Unspecified || onContentHeightChanged != null) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (titleRes != null) {
                Text(
                    modifier = Modifier.padding(horizontal = MaterialTheme.padding.extraLarge),
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            ElevatedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = MaterialTheme.padding.medium,
                        vertical = MaterialTheme.padding.small,
                    ),
                shape = MaterialTheme.shapes.extraLarge,
            ) {
                // Equalize side-by-side card height without IntrinsicSize; M3 AssistChip intrinsics mismeasure labels.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (minContentHeight != Dp.Unspecified) {
                                Modifier.heightIn(min = minContentHeight)
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (onContentHeightChanged != null) {
                                    Modifier.onSizeChanged { onContentHeightChanged(it.height) }
                                } else {
                                    Modifier
                                },
                            )
                            .padding(MaterialTheme.padding.medium),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        content = content,
                    )
                }
            }
        }
        return
    }
    SectionCard(titleRes) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}
