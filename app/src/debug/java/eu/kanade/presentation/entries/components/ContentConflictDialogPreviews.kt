package eu.kanade.presentation.entries.components

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

@Preview
@Composable
fun ContentConflictDialogPreview() {
    ContentConflictPreview(longContent = false)
}

@Preview
@Composable
fun ContentConflictLongDialogPreview() {
    ContentConflictPreview(longContent = true)
}

@Composable
private fun ContentConflictPreview(longContent: Boolean) {
    var selected by remember { mutableStateOf<Int?>(null) }
    var visible by remember { mutableStateOf(true) }
    TachiyomiPreviewTheme {
        Surface(Modifier.fillMaxSize()) {
            if (visible) {
                val choices = if (longContent) {
                    List(8) { index ->
                        "Alternative ${index + 1}: A long value that wraps onto several lines " +
                            "and remains fully readable"
                    }
                } else {
                    listOf(
                        stringResource(
                            AYMR.strings.sync_content_alternative,
                            1,
                            stringResource(AYMR.strings.sync_content_yes),
                        ),
                        stringResource(
                            AYMR.strings.sync_content_alternative,
                            2,
                            stringResource(AYMR.strings.sync_content_no),
                        ),
                    )
                }
                ContentConflictDialog(
                    editionTitle = if (longContent) {
                        "A long title that takes several lines without hiding the alternatives " +
                            "or the confirmation buttons"
                    } else {
                        "Kimi wa Houkago Insomnia"
                    },
                    itemName = "Episodio 5",
                    notice = stringResource(AYMR.strings.sync_content_conflict_notice),
                    sections = listOf(
                        ContentConflictSection(
                            label = stringResource(AYMR.strings.sync_content_completion),
                            notices = emptyList(),
                            choices = choices,
                            selectedIndex = selected,
                            enabled = true,
                        ),
                    ),
                    canConfirm = selected != null,
                    onChoose = { _, choice -> selected = choice },
                    onConfirm = { visible = false },
                    onDismiss = { visible = false },
                )
            }
        }
    }
}
