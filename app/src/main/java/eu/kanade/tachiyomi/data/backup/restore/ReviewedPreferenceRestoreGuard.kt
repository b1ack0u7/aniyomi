package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.isPortableBackupPreference
import eu.kanade.tachiyomi.source.sourcePreferences
import kotlinx.serialization.Serializable
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Serializable
data class ReviewedPreferenceRestoreGuard(
    val jobId: String,
    val app: Map<String, String>,
    val sources: Map<String, Map<String, String>>,
) {
    fun requireAppUnchanged(key: String, store: PreferenceStore) = requireUnchanged(key, app, store)

    fun requireSourceUnchanged(source: String, key: String, store: PreferenceStore) =
        requireUnchanged(key, sources[source].orEmpty(), store)

    private fun requireUnchanged(key: String, expected: Map<String, String>, store: PreferenceStore) {
        val revision = expected[key] ?: throw PreferenceChangedDuringRestore(key)
        if (!(store as AndroidPreferenceStore).isRestoreUnchanged(jobId, key, revision)) {
            throw PreferenceChangedDuringRestore(key)
        }
    }

    fun release(context: Context, preferenceStore: PreferenceStore = Injekt.get()) {
        var failure: Exception? = null
        fun release(action: () -> Unit) {
            try {
                action()
            } catch (error: Exception) {
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
        }
        release { (preferenceStore as AndroidPreferenceStore).releaseRestore(jobId) }
        sources.keys.forEach { source -> release { sourceStore(context, source).releaseRestore(jobId) } }
        failure?.let { throw it }
    }

    companion object {
        fun capture(
            context: Context,
            jobId: String,
            backup: Backup,
            preferenceStore: PreferenceStore = Injekt.get(),
        ): ReviewedPreferenceRestoreGuard {
            val appStore = preferenceStore as AndroidPreferenceStore
            val sourceStores = backup.backupSourcePreferences.associate { source ->
                source.sourceKey to sourceStore(context, source.sourceKey)
            }
            return try {
                val app = appStore.protectRestore(
                    jobId,
                    backup.backupPreferences.map { it.key }.filter { isPortableBackupPreference(it) }.toSet(),
                )
                val sources = backup.backupSourcePreferences.groupBy { it.sourceKey }.mapValues { (source, entries) ->
                    sourceStores.getValue(source).protectRestore(
                        jobId,
                        entries.flatMap { it.prefs }.map { it.key }.filterNot { Preference.isAppState(it) }.toSet(),
                    )
                }
                ReviewedPreferenceRestoreGuard(jobId, app, sources)
            } catch (error: Exception) {
                runCatching { appStore.releaseRestore(jobId) }.exceptionOrNull()?.let(error::addSuppressed)
                sourceStores.values.forEach { store ->
                    runCatching { store.releaseRestore(jobId) }.exceptionOrNull()?.let(error::addSuppressed)
                }
                throw error
            }
        }

        private fun sourceStore(context: Context, source: String) = AndroidPreferenceStore(
            context,
            sourcePreferences(source),
            protectCategoryReferences = false,
        )
    }
}

internal class PreferenceChangedDuringRestore(val key: String) : IllegalStateException()
