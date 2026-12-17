package eu.kanade.presentation.category.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun categoryReferenceLabel(key: String): String = stringResource(
    when (key) {
        "default_category", "default_anime_category" -> AYMR.strings.sync_reference_default
        "library_update_categories", "animelib_update_categories" -> AYMR.strings.sync_reference_updates_include
        "library_update_categories_exclude", "animelib_update_categories_exclude" ->
            AYMR.strings.sync_reference_updates_exclude
        "download_new_categories", "download_new_anime_categories" -> AYMR.strings.sync_reference_download_include
        "download_new_categories_exclude", "download_new_anime_categories_exclude" ->
            AYMR.strings.sync_reference_download_exclude
        else -> AYMR.strings.sync_reference_remove_exclude
    },
)

@Composable
fun CategoryLocalReferenceEffects(keys: List<String>) {
    if (keys.isEmpty()) return
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(AYMR.strings.sync_reference_effect_notice))
            keys.forEach { Text(categoryReferenceLabel(it), style = MaterialTheme.typography.labelLarge) }
        }
    }
}
