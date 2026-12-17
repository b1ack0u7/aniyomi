package eu.kanade.domain.source.anime.interactor

import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

class GetAnimeIncognitoState(
    private val basePreferences: BasePreferences,
    private val sourcePreferences: SourcePreferences,
    private val extensionManager: AnimeExtensionManager,
) {
    internal val sourceOwnershipGeneration get() = extensionManager.sourceOwnershipGeneration
    internal val sourceOwnershipChanges get() = extensionManager.sourceOwnershipChanges

    internal fun permitsSeasonDefaults(sourceId: Long): Boolean = true

    fun await(sourceId: Long?): Boolean {
        if (basePreferences.incognitoMode().get()) return true
        if (sourceId == null || sourceId == 0L) return false
        val privateExtensions = sourcePreferences.incognitoAnimeExtensions().get()
        // An unresolved package can be a load failure or startup, not evidence of a public source.
        val extensionPackage = extensionManager.getExtensionPackage(sourceId) ?: return privateExtensions.isNotEmpty()
        return extensionPackage in privateExtensions
    }

    fun subscribe(sourceId: Long?): Flow<Boolean> {
        if (sourceId == null || sourceId == 0L) return basePreferences.incognitoMode().changes()
        return combine(
            basePreferences.incognitoMode().changes(),
            sourcePreferences.incognitoAnimeExtensions().changes(),
            extensionManager.getExtensionPackageAsFlow(sourceId),
        ) { incognito, incognitoExtensions, extensionPackage ->
            incognito ||
                if (extensionPackage == null) {
                    incognitoExtensions.isNotEmpty()
                } else {
                    extensionPackage in incognitoExtensions
                }
        }
            .distinctUntilChanged()
    }
}
