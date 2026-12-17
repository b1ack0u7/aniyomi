package mihon.core.migration.migrations

import eu.kanade.domain.source.service.SourcePreferences
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository
import mihon.domain.extensionstore.manga.repository.MangaExtensionStoreRepository
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat

class TrustExtensionRepositoryMigration : Migration {
    override val version: Float = 7f

    override suspend fun invoke(migrationContext: MigrationContext): Boolean = withIOContext {
        val sourcePreferences = migrationContext.get<SourcePreferences>() ?: return@withIOContext false

        val animeExtensionStoreRepository =
            migrationContext.get<AnimeExtensionStoreRepository>() ?: return@withIOContext false
        for ((index, source) in sourcePreferences.animeExtensionRepos().get().withIndex()) {
            try {
                animeExtensionStoreRepository.insertFromPreference(
                    indexUrl = source,
                    name = "Repo #${index + 1}",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Error Migrating Anime Extension Store with baseUrl: $source" }
            }
        }
        sourcePreferences.animeExtensionRepos().delete()

        val mangaExtensionStoreRepository =
            migrationContext.get<MangaExtensionStoreRepository>() ?: return@withIOContext false
        for ((index, source) in sourcePreferences.mangaExtensionRepos().get().withIndex()) {
            try {
                mangaExtensionStoreRepository.insertFromPreference(
                    indexUrl = source,
                    name = "Repo #${index + 1}",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) {
                    "Error Migrating Manga Extension Store with baseUrl: $source"
                }
            }
        }
        sourcePreferences.mangaExtensionRepos().delete()

        return@withIOContext true
    }
}
