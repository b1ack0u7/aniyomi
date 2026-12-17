package eu.kanade.tachiyomi.data.backup.restore.restorers

import android.content.Context
import android.util.Log
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.TrackerIncomingAccounts
import eu.kanade.tachiyomi.data.backup.cloud.SharedSettingsPolicy
import eu.kanade.tachiyomi.data.backup.create.BackupCreateJob
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.FloatPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.LongPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.PreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.isPortableBackupPreference
import eu.kanade.tachiyomi.data.backup.restore.PreferenceChangedDuringRestore
import eu.kanade.tachiyomi.data.backup.restore.ReviewedPreferenceRestoreGuard
import eu.kanade.tachiyomi.data.backup.restore.ReviewedUnitChanged
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
import eu.kanade.tachiyomi.source.sourcePreferences
import kotlinx.coroutines.CancellationException
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.plusAssign
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class PreferenceRestorer(
    private val context: Context,
    private val getMangaCategories: GetMangaCategories = Injekt.get(),
    private val getAnimeCategories: GetAnimeCategories = Injekt.get(),
    private val preferenceStore: PreferenceStore = Injekt.get(),
) {
    suspend fun restoreApp(
        preferences: List<BackupPreference>,
        backupMangaCategories: List<BackupCategory>?,
        backupAnimeCategories: List<BackupCategory>?,
        beforeWrite: ((BackupPreference?) -> Unit)? = null,
        scheduleTasks: Boolean = true,
        protection: ReviewedPreferenceRestoreGuard? = null,
    ): List<String> {
        val errors = mutableListOf<String>()
        val portablePreferences = preferences.filter { isPortableBackupPreference(it.key) }
        val mangaMapping = backupMangaCategories?.let {
            recover(errors, "App settings: Failed to map manga categories") {
                categoryMapping(it, getMangaCategories.await())
            }
        }
        val animeMapping = backupAnimeCategories?.let {
            recover(errors, "App settings: Failed to map anime categories") {
                categoryMapping(it, getAnimeCategories.await())
            }
        }
        val categoryMappings =
            (LibraryPreferences.mangaCategoryPreferenceKeys + DownloadPreferences.mangaCategoryPreferenceKeys)
                .associateWith { mangaMapping } +
                (LibraryPreferences.animeCategoryPreferenceKeys + DownloadPreferences.animeCategoryPreferenceKeys)
                    .associateWith { animeMapping }
        errors += TrackerIncomingAccounts.restoreStrings(
            portablePreferences.filter { it.value is StringPreferenceValue }.map { it.key },
        ) {
            restorePreferences(
                portablePreferences,
                preferenceStore,
                "App settings",
                categoryMappings,
                protectTrackerAccounts = true,
                beforeWrite = beforeWrite,
                protectWrite = protection?.let { guard -> { key, store -> guard.requireAppUnchanged(key, store) } },
            )
        }

        if (scheduleTasks) errors += scheduleTasks()
        return errors
    }

    internal fun scheduleTasks(): List<String> {
        val errors = mutableListOf<String>()
        recover(errors, "App settings: Failed to schedule anime library updates") {
            AnimeLibraryUpdateJob.setupTask(context)
        }
        recover(errors, "App settings: Failed to schedule manga library updates") {
            MangaLibraryUpdateJob.setupTask(context)
        }
        recover(errors, "App settings: Failed to schedule backups") {
            BackupCreateJob.setupTask(context)
        }
        return errors
    }

    suspend fun restoreSource(
        preferences: List<BackupSourcePreferences>,
        protection: ReviewedPreferenceRestoreGuard? = null,
        beforeWrite: ((BackupPreference?) -> Unit)? = null,
    ): List<String> {
        val errors = mutableListOf<String>()
        preferences.forEachIndexed { index, source ->
            val scope = "Source settings #${index + 1}"
            recover(errors, "$scope: Failed to open preferences") {
                val sourcePrefs =
                    AndroidPreferenceStore(
                        context,
                        sourcePreferences(source.sourceKey),
                        protectCategoryReferences = false,
                    )
                errors += restorePreferences(
                    source.prefs,
                    sourcePrefs,
                    scope,
                    beforeWrite = beforeWrite,
                    protectWrite = protection?.let { guard ->
                        { key, store -> guard.requireSourceUnchanged(source.sourceKey, key, store) }
                    },
                )
            }
        }
        return errors
    }

    internal fun captureSourceForReview(scopes: List<BackupSourcePreferences>): List<BackupSourcePreferences> {
        return scopes.map { scope ->
            val current = sourcePreferences(scope.sourceKey).all
            scope.copy(
                prefs = scope.prefs.distinctBy { it.key }.mapNotNull { requested ->
                    preferenceSnapshot(requested.key, current[requested.key])
                },
            )
        }
    }

    private suspend fun restorePreferences(
        toRestore: List<BackupPreference>,
        preferenceStore: PreferenceStore,
        scope: String,
        categoryMappings: Map<String, Map<String, String>?> = emptyMap(),
        protectTrackerAccounts: Boolean = false,
        beforeWrite: ((BackupPreference?) -> Unit)? = null,
        protectWrite: ((String, PreferenceStore) -> Unit)? = null,
    ): List<String> {
        if (toRestore.isEmpty()) return emptyList()
        val errors = mutableListOf<String>()
        val legacySnapshot = if (beforeWrite == null) {
            recover(errors, "$scope: Failed to read existing preferences") { preferenceStore.getAll() } ?: return errors
        } else {
            null
        }
        toRestore.forEachIndexed { index, (key, value) ->
            if (Preference.isAppState(key)) return@forEachIndexed
            recover(errors, "$scope: Failed to restore preference #${index + 1}") {
                synchronized(CategoryPreferenceWitness.lock) {
                    protectWrite?.invoke(key, preferenceStore)
                    val current = (legacySnapshot ?: preferenceStore.getAll())[key]
                    beforeWrite?.invoke(preferenceSnapshot(key, current))
                    val write = {
                        restorePreference(
                            preferenceStore,
                            key,
                            value,
                            current,
                            categoryMappings,
                            protectTrackerAccounts,
                        )
                    }
                    if (protectWrite == null) {
                        write()
                    } else {
                        (preferenceStore as AndroidPreferenceStore).restoring(write)
                    }
                }
            }
        }
        return errors
    }

    private fun restorePreference(
        preferenceStore: PreferenceStore,
        key: String,
        value: PreferenceValue,
        current: Any?,
        categoryMappings: Map<String, Map<String, String>?>,
        protectTrackerAccounts: Boolean,
    ) {
        if (key in categoryMappings) {
            val default = key == LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY ||
                key == LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY
            require(if (default) value is IntPreferenceValue else value is StringSetPreferenceValue)
        }
        when (value) {
            is IntPreferenceValue -> {
                if (current is Int?) {
                    val newValue = if (key in categoryMappings) {
                        categoryMappings[key]?.let { mapping ->
                            if (value.value == -1) -1 else mapping[value.value.toString()]?.toIntOrNull()
                        }
                    } else {
                        value.value
                    }

                    newValue?.let {
                        CategoryPreferenceWitness.untrusted { preferenceStore.getInt(key).set(it) }
                    }
                }
            }
            is LongPreferenceValue -> {
                if (current is Long?) {
                    preferenceStore.getLong(key).set(value.value)
                }
            }
            is FloatPreferenceValue -> {
                if (current is Float?) {
                    preferenceStore.getFloat(key).set(value.value)
                }
            }
            is StringPreferenceValue -> {
                if (current is String?) {
                    if (protectTrackerAccounts) {
                        TrackerIncomingAccounts.restoreString(key) {
                            preferenceStore.getString(key).set(value.value)
                        }
                    } else {
                        preferenceStore.getString(key).set(value.value)
                    }
                }
            }
            is BooleanPreferenceValue -> {
                if (current is Boolean?) {
                    preferenceStore.getBoolean(key).set(value.value)
                }
            }
            is StringSetPreferenceValue -> {
                if (current is Set<*>?) {
                    if (key in categoryMappings) {
                        val ids = value.value.mapNotNull { categoryMappings[key]?.get(it) }
                        if (ids.isNotEmpty()) {
                            CategoryPreferenceWitness.untrusted { preferenceStore.getStringSet(key) += ids }
                        }
                    } else if (preferenceStore === this.preferenceStore && key in INCOGNITO_EXTENSION_KEYS) {
                        val currentSet = (current as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty()
                        val write = { preferenceStore.getStringSet(key).set(value.value) }
                        if (currentSet != value.value) {
                            ContentPrivacyBoundary.change(write)
                        } else {
                            write()
                        }
                    } else {
                        preferenceStore.getStringSet(key).set(value.value)
                    }
                }
            }
        }
    }

    private fun preferenceSnapshot(key: String, stored: Any?): BackupPreference? {
        val value = when (stored) {
            is Int -> IntPreferenceValue(stored)
            is Long -> LongPreferenceValue(stored)
            is Float -> FloatPreferenceValue(stored)
            is String -> StringPreferenceValue(stored)
            is Boolean -> BooleanPreferenceValue(stored)
            is Set<*> -> StringSetPreferenceValue(stored.filterIsInstance<String>().toSet())
            else -> return null
        }
        return BackupPreference(key, value)
    }

    internal fun syncPublicSetting(
        key: String,
        expected: BackupPreference?,
        incoming: BackupPreference?,
        isCurrent: () -> Boolean,
    ): Boolean = synchronized(CategoryPreferenceWitness.lock) {
        if (!SharedSettingsPolicy.allows(key)) return@synchronized false
        require(isPortableBackupPreference(key) && !Preference.isPrivate(key))
        val stored = preferenceStore.getAll()[key]
        if (!isCurrent() || preferenceSnapshot(key, stored) != expected) return@synchronized false
        require(incoming == null || incoming.key == key)
        if (incoming != null && expected != null && expected.value::class != incoming.value::class) {
            return@synchronized false
        }
        val value = when (val selected = incoming?.value) {
            is IntPreferenceValue -> selected.value
            is LongPreferenceValue -> selected.value
            is FloatPreferenceValue -> selected.value
            is StringPreferenceValue -> selected.value
            is BooleanPreferenceValue -> selected.value
            is StringSetPreferenceValue -> selected.value
            null -> null
        }
        val store = preferenceStore as AndroidPreferenceStore
        if (key in INCOGNITO_EXTENSION_KEYS) {
            val currentSet = (stored as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty()
            val nextSet = (value as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty()
            if (currentSet != nextSet) {
                return@synchronized ContentPrivacyBoundary.change {
                    store.commitReviewedValue(key, stored, value) { true }
                }
            }
        }
        store.commitReviewedValue(key, stored, value, isCurrent)
    }

    private inline fun <T> recover(errors: MutableList<String>, message: String, block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: ReviewedUnitChanged) {
        throw e
    } catch (e: PreferenceChangedDuringRestore) {
        throw e
    } catch (_: Exception) {
        errors += message
        Log.e("PreferenceRestorer", message)
        null
    }

    private fun categoryMapping(
        backupCategories: List<BackupCategory>,
        categories: List<Category>,
    ): Map<String, String> {
        val categoriesByName = categories.associateBy { it.name }
        return backupCategories.mapNotNull { backup ->
            categoriesByName[backup.name]?.let { backup.id.toString() to it.id.toString() }
        }.toMap() + (Category.UNCATEGORIZED_ID.toString() to Category.UNCATEGORIZED_ID.toString())
    }

    private companion object {
        val INCOGNITO_EXTENSION_KEYS = setOf(
            SourcePreferences.INCOGNITO_ANIME_EXTENSIONS,
            SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
        )
    }
}
