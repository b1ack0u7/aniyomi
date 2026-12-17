package eu.kanade.presentation.more.settings.screen.data

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import aniyomi.domain.sync.causal.Stack
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.ui.model.AppTheme
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.sync.ExtensionSyncRegistry
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal const val INCOGNITO_MANGA_EXTENSIONS_SETTING_KEY = "incognito_manga_extensions"
internal const val INCOGNITO_ANIME_EXTENSIONS_SETTING_KEY = "incognito_anime_extensions"

internal fun isIncognitoExtensionsSettingKey(key: String): Boolean =
    key == INCOGNITO_MANGA_EXTENSIONS_SETTING_KEY || key == INCOGNITO_ANIME_EXTENSIONS_SETTING_KEY

internal fun parseIncognitoExtensionPackages(value: String?): List<String> =
    value?.split(',')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()

internal fun formatIncognitoExtensionNames(
    packages: List<String>,
    nameLookup: (String) -> String?,
): String = packages.map { pkg ->
    nameLookup(pkg)?.takeIf(String::isNotBlank)
        ?: pkg.substringAfter("eu.kanade.tachiyomi.animeextension.")
            .substringAfter("eu.kanade.tachiyomi.extension.")
            .ifBlank { pkg }
}.joinToString(", ")

private fun resolveIncognitoExtensionName(key: String, pkgName: String): String? = runCatching {
    if (key == INCOGNITO_ANIME_EXTENSIONS_SETTING_KEY) {
        val manager = Injekt.get<AnimeExtensionManager>()
        manager.installedExtensionsFlow.value.firstOrNull { it.pkgName == pkgName }?.name
            ?: manager.availableExtensionsFlow.value.firstOrNull { it.pkgName == pkgName }?.name
            ?: ExtensionSyncRegistry.candidates.value
                .firstOrNull { Stack.ANIME in it.stacks && it.packageName == pkgName }?.name
    } else {
        val manager = Injekt.get<MangaExtensionManager>()
        manager.installedExtensionsFlow.value.firstOrNull { it.pkgName == pkgName }?.name
            ?: manager.availableExtensionsFlow.value.firstOrNull { it.pkgName == pkgName }?.name
            ?: ExtensionSyncRegistry.candidates.value
                .firstOrNull { Stack.MANGA in it.stacks && it.packageName == pkgName }?.name
    }
}.getOrNull()

@Composable
internal fun syncSettingLabel(key: String): String = when (key) {
    "library_sorting_mode" -> stringResource(AYMR.strings.sync_manage_manga_sort)
    "animelib_sorting_mode" -> stringResource(AYMR.strings.sync_manage_anime_sort)
    INCOGNITO_MANGA_EXTENSIONS_SETTING_KEY, INCOGNITO_ANIME_EXTENSIONS_SETTING_KEY -> stringResource(
        AYMR.strings.sync_manage_library_setting,
        stringResource(AYMR.strings.sync_setting_incognito_extensions),
        stringResource(
            if (key == INCOGNITO_MANGA_EXTENSIONS_SETTING_KEY) AYMR.strings.label_manga else AYMR.strings.label_anime,
        ),
    )
    "default_category", "default_anime_category" -> stringResource(
        AYMR.strings.sync_manage_library_setting,
        stringResource(MR.strings.default_category),
        stringResource(if (key == "default_category") AYMR.strings.label_manga else AYMR.strings.label_anime),
    )
    "pref_theme_mode_key" -> stringResource(AYMR.strings.sync_setting_theme_mode)
    "pref_app_theme" -> stringResource(AYMR.strings.sync_setting_app_theme)
    "pref_theme_dark_amoled_key" -> stringResource(AYMR.strings.sync_setting_amoled)
    "pref_display_mode_library", "pref_display_mode_anime_library" -> stringResource(
        AYMR.strings.sync_manage_library_setting,
        stringResource(MR.strings.action_display_mode),
        stringResource(
            if (key == "pref_display_mode_library") AYMR.strings.label_manga else AYMR.strings.label_anime,
        ),
    )
    else -> {
        val anime = key.startsWith("pref_filter_animelib_")
        val prefix = if (anime) "pref_filter_animelib_" else "pref_filter_library_"
        val filter = key.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
        val label = when (filter) {
            "downloaded_v2" -> MR.strings.label_downloaded
            "unread_v2" -> if (anime) AYMR.strings.action_filter_unseen else MR.strings.action_filter_unread
            "started_v2" -> MR.strings.label_started
            "bookmarked_v2" -> MR.strings.action_filter_bookmarked
            "completed_v2" -> MR.strings.label_completed_titles
            else -> null
        }
        if (label != null) {
            stringResource(
                AYMR.strings.sync_manage_library_setting,
                stringResource(label),
                stringResource(if (anime) AYMR.strings.label_anime else AYMR.strings.label_manga),
            )
        } else {
            readableSettingKey(key)
        }
    }
}

internal fun readableSettingKey(key: String): String = key
    .removePrefix("pref_")
    .removeSuffix("_key")
    .removeSuffix("_v2")
    .replace('_', ' ')
    .replaceFirstChar { it.titlecase() }

internal fun resolveAppThemeTitleRes(value: String): StringResource? =
    AppTheme.entries.firstOrNull { it.name == value }?.titleRes

internal fun humanizeEnumToken(token: String): String = token
    .lowercase()
    .split('_')
    .filter(String::isNotBlank)
    .joinToString(" ") { part -> part.replaceFirstChar { it.titlecase() } }
    .ifBlank { token }

internal fun resolveCategorySettingName(value: String, categoryNames: Map<Long, String>): String? {
    val id = value.toLongOrNull() ?: return null
    return categoryNames[id]?.takeIf(String::isNotBlank)
}

@Composable
internal fun syncSettingValue(
    key: String,
    value: String?,
    categoryNames: Map<Long, String> = emptyMap(),
): String {
    if (value == null) return stringResource(AYMR.strings.backup_sync_setting_absent)
    if (isIncognitoExtensionsSettingKey(key)) {
        val packages = parseIncognitoExtensionPackages(value)
        if (packages.isEmpty()) return stringResource(AYMR.strings.sync_reference_summary_none)
        return formatIncognitoExtensionNames(packages) { pkg -> resolveIncognitoExtensionName(key, pkg) }
    }
    if (key == "default_category" || key == "default_anime_category") {
        if (value == "-1") return stringResource(MR.strings.default_category_summary)
        if (value == "0") return stringResource(MR.strings.default_category)
        val direct = resolveCategorySettingName(value, categoryNames)
        if (direct != null) return direct
        val rawValue = value
        val loadedName by produceState<String?>(initialValue = null, key, rawValue) {
            val id = rawValue.toLongOrNull() ?: return@produceState
            val categories = runCatching {
                if (key == "default_anime_category") {
                    Injekt.get<GetAnimeCategories>().await()
                } else {
                    Injekt.get<GetMangaCategories>().await()
                }
            }.getOrNull().orEmpty()
            this.value = categories.firstOrNull { cat -> cat.id == id }?.name?.takeIf(String::isNotBlank)
        }
        return loadedName ?: value
    }
    if (key == "pref_app_theme") {
        val titleRes = resolveAppThemeTitleRes(value)
        return if (titleRes != null) stringResource(titleRes) else humanizeEnumToken(value)
    }
    val sort = key == "library_sorting_mode" || key == "animelib_sorting_mode"
    val translated = sort ||
        key == "pref_theme_mode_key" ||
        key == "pref_display_mode_library" ||
        key == "pref_display_mode_anime_library" ||
        key.startsWith("pref_filter_library_") ||
        key.startsWith("pref_filter_animelib_") ||
        key in setOf(
            "pref_theme_dark_amoled_key", "relative_time_v2", "display_category_tabs",
            "display_number_of_items", "display_download_badge", "display_unread_badge",
            "display_local_badge", "display_language_badge", "categorized_display",
        )
    if (!translated) return value
    val tokens = if (sort) value.split(',') else listOf(value)
    val rendered = mutableListOf<String>()
    for (token in tokens) {
        val label = when (token) {
            "true" -> MR.strings.on
            "false" -> MR.strings.off
            "LIGHT" -> MR.strings.theme_light
            "DARK" -> MR.strings.theme_dark
            "SYSTEM" -> MR.strings.theme_system
            "COMPACT_GRID" -> MR.strings.action_display_grid
            "COMFORTABLE_GRID" -> MR.strings.action_display_comfortable_grid
            "COVER_ONLY_GRID" -> MR.strings.action_display_cover_only_grid
            "LIST" -> MR.strings.action_display_list
            "ALPHABETICAL" -> MR.strings.action_sort_alpha
            "LAST_READ" -> MR.strings.action_sort_last_read
            "LAST_SEEN" -> AYMR.strings.action_sort_last_seen
            "LAST_MANGA_UPDATE", "LAST_ANIME_UPDATE" -> MR.strings.action_sort_last_manga_update
            "UNREAD_COUNT" -> MR.strings.action_sort_unread_count
            "UNSEEN_COUNT" -> AYMR.strings.action_sort_unseen_count
            "TOTAL_CHAPTERS" -> MR.strings.action_sort_total
            "TOTAL_EPISODES" -> AYMR.strings.action_sort_total_episodes
            "LATEST_CHAPTER" -> MR.strings.action_sort_latest_chapter
            "LATEST_EPISODE" -> AYMR.strings.action_sort_latest_episode
            "CHAPTER_FETCH_DATE" -> MR.strings.action_sort_chapter_fetch_date
            "EPISODE_FETCH_DATE" -> AYMR.strings.action_sort_episode_fetch_date
            "DATE_ADDED" -> MR.strings.action_sort_date_added
            "TRACKER_MEAN" -> MR.strings.action_sort_tracker_score
            "RANDOM" -> MR.strings.action_sort_random
            "AIRING_TIME" -> AYMR.strings.action_sort_airing_time
            "ASCENDING" -> AYMR.strings.sync_setting_ascending
            "DESCENDING" -> AYMR.strings.sync_setting_descending
            "DISABLED" -> MR.strings.disabled
            "ENABLED_IS" -> AYMR.strings.sync_setting_filter_include
            "ENABLED_NOT" -> AYMR.strings.sync_setting_filter_exclude
            else -> null
        }
        rendered += if (label == null) token else stringResource(label)
    }
    return rendered.joinToString(" · ")
}
