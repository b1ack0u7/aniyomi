package eu.kanade.tachiyomi.data.backup.cloud

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import java.nio.ByteBuffer
import java.security.MessageDigest

internal fun stableCategoryId(name: String): Int {
    val hash = MessageDigest.getInstance("SHA-256").digest("aniyomi-backup/category/v1\u0000$name".encodeToByteArray())
    return (ByteBuffer.wrap(hash).getInt() and Int.MAX_VALUE).coerceAtLeast(1)
}

private val mangaCategoryKeys = LibraryPreferences.mangaCategoryPreferenceKeys +
    DownloadPreferences.mangaCategoryPreferenceKeys
private val animeCategoryKeys = LibraryPreferences.animeCategoryPreferenceKeys +
    DownloadPreferences.animeCategoryPreferenceKeys

internal fun Backup.withCloudCategorySettings(): Backup = withCloudCategorySettings(
    categoryReferences(backupCategories),
    categoryReferences(backupAnimeCategories),
)

internal fun Backup.withSharedCategorySettings(): Backup = withCloudCategorySettings(
    unambiguousCategoryReferences(backupCategories),
    unambiguousCategoryReferences(backupAnimeCategories),
    requireCompleteSets = true,
)

private fun Backup.withCloudCategorySettings(
    manga: Map<Long, Int>,
    anime: Map<Long, Int>,
    requireCompleteSets: Boolean = false,
): Backup {
    return copy(
        backupPreferences = backupPreferences.mapNotNull { preference ->
            val references = when (preference.key) {
                in mangaCategoryKeys -> manga
                in animeCategoryKeys -> anime
                else -> return@mapNotNull preference
            }
            val mapped = when (val value = preference.value) {
                is IntPreferenceValue -> {
                    val id = value.value
                    val stableId = if (id == -1) id else references[id.toLong()] ?: return@mapNotNull null
                    IntPreferenceValue(stableId)
                }
                is StringSetPreferenceValue -> {
                    val mapped = value.value.map { id -> id.toLongOrNull()?.let(references::get) }
                    if (requireCompleteSets && mapped.any { it == null }) return@mapNotNull null
                    val ids = mapped.filterNotNull().map { it.toString() }.toSet()
                    if (ids.isEmpty() && value.value.isNotEmpty()) return@mapNotNull null
                    StringSetPreferenceValue(ids.toSortedSet())
                }
                else -> return@mapNotNull null
            }
            preference.copy(value = mapped)
        },
    )
}

private fun categoryReferences(categories: List<BackupCategory>): Map<Long, Int> {
    val references = categories.associate { it.id to stableCategoryId(it.name) }
    require(references.size == categories.size && references.values.toSet().size == categories.size)
    return references + (Category.UNCATEGORIZED_ID to Category.UNCATEGORIZED_ID.toInt())
}

private fun unambiguousCategoryReferences(categories: List<BackupCategory>): Map<Long, Int> {
    val counts = categories.groupingBy { it.id }.eachCount()
    return categories.groupBy { stableCategoryId(it.name) }.mapNotNull { (stable, matches) ->
        matches.singleOrNull()?.takeIf { counts[it.id] == 1 }?.let { it.id to stable }
    }.toMap() + (Category.UNCATEGORIZED_ID to Category.UNCATEGORIZED_ID.toInt())
}

internal fun Backup.localizeCloudSetting(preference: BackupPreference): BackupPreference? {
    val categories = when (preference.key) {
        in mangaCategoryKeys -> backupCategories
        in animeCategoryKeys -> backupAnimeCategories
        else -> return preference
    }
    val references = unambiguousCategoryReferences(categories).entries.associate { (local, stable) ->
        stable.toLong() to local
    }
    val value = when (val stored = preference.value) {
        is IntPreferenceValue -> {
            val id = if (stored.value == -1) -1L else references[stored.value.toLong()] ?: return null
            IntPreferenceValue(id.toInt())
        }
        is StringSetPreferenceValue -> StringSetPreferenceValue(
            stored.value.map { id ->
                id.toLongOrNull()?.let(references::get)?.toString() ?: return null
            }.toSet(),
        )
        else -> return null
    }
    return preference.copy(value = value)
}
