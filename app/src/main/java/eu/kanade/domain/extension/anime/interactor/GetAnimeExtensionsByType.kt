package eu.kanade.domain.extension.anime.interactor

import eu.kanade.domain.extension.anime.model.AnimeExtensions
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.sync.ExtensionSyncRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

class GetAnimeExtensionsByType(
    private val preferences: SourcePreferences,
    private val extensionManager: AnimeExtensionManager,
) {

    fun subscribe(
        requiredSources: Set<Long>? = null,
        fromSyncOnly: Boolean = false,
    ): Flow<AnimeExtensions> = flow {
        extensionManager.awaitInitialized()

        emitAll(
            combine(
                combine(preferences.enabledLanguages().changes(), ExtensionSyncRegistry.candidates) {
                        languages,
                        cloud,
                    ->
                    languages to cloud.mapTo(mutableSetOf()) { it.packageName }
                },
                extensionManager.installedExtensionsFlow,
                extensionManager.untrustedExtensionsFlow,
                extensionManager.availableExtensionsFlow,
                preferences.showNsfwSource().changes(),
            ) { languageAndAccount, _installed, _untrusted, _available, showNsfwSources ->
                val (enabledLanguages, accountPackages) = languageAndAccount
                val visibleCatalog = _available.filter { showNsfwSources || !it.isNsfw }
                    .filter { !fromSyncOnly || it.pkgName in accountPackages }
                val catalogMatches = requiredSources?.let { ids ->
                    visibleCatalog.filter { extension -> extension.sources.any { it.id in ids } }
                }
                val matchingPackages = catalogMatches.orEmpty().mapTo(mutableSetOf()) { it.pkgName }
                val (updates, installed) = _installed
                    .filter { extension -> !fromSyncOnly || extension.pkgName in accountPackages }
                    .filter { extension ->
                        requiredSources == null ||
                            extension.sources.any { it.id in requiredSources } ||
                            (extension.hasUpdate && extension.pkgName in matchingPackages)
                    }
                    .sortedWith(
                        compareBy<AnimeExtension.Installed> { !it.isObsolete }
                            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
                    )
                    .partition { it.hasUpdate }

                val untrusted = _untrusted
                    .filter { !fromSyncOnly || it.pkgName in accountPackages }
                    .filter { requiredSources == null || it.pkgName in matchingPackages }
                    .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })

                val available = visibleCatalog
                    .filter { extension ->
                        _installed.none { it.pkgName == extension.pkgName } &&
                            _untrusted.none { it.pkgName == extension.pkgName }
                    }
                    .flatMap { ext ->
                        if (ext.cloudCandidate != null || (fromSyncOnly && ext.pkgName in accountPackages)) {
                            val matching = ext.sources.filter { requiredSources == null || it.id in requiredSources }
                            val include = requiredSources == null || matching.isNotEmpty()
                            return@flatMap if (include) listOf(ext.copy(sources = matching)) else emptyList()
                        }
                        if (ext.sources.isEmpty()) {
                            val includeUnindexed = requiredSources == null && ext.lang in enabledLanguages
                            return@flatMap if (includeUnindexed) listOf(ext) else emptyList()
                        }
                        ext.sources.filter { source ->
                            requiredSources?.contains(source.id) ?: (source.lang in enabledLanguages)
                        }
                            .map {
                                ext.copy(
                                    name = it.name,
                                    lang = it.lang,
                                    pkgName = "${ext.pkgName}-${it.id}",
                                    sources = listOf(it),
                                )
                            }
                    }
                    .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })

                val unavailable = requiredSources?.let { ids ->
                    val resolvedPackages = (updates.map { it.pkgName } + untrusted.map { it.pkgName }).toSet()
                    val catalogSources = catalogMatches.orEmpty()
                        .filter { it.pkgName in resolvedPackages }
                        .flatMap { it.sources.map { source -> source.id } }
                    val availableSources = available.flatMap { it.sources.map { source -> source.id } }
                    val installedSources = (updates + installed).flatMap { it.sources.map { source -> source.id } }
                    ids - (catalogSources + availableSources + installedSources).toSet()
                }.orEmpty()
                AnimeExtensions(updates, installed, available, untrusted, unavailable)
            },
        )
    }
}
