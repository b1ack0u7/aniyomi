package eu.kanade.tachiyomi.extension.anime

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Build
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.extension.anime.interactor.TrustAnimeExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionStoreCatalogState
import eu.kanade.tachiyomi.extension.ExtensionUpdatePolicy
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.anime.api.AnimeExtensionApi
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.anime.model.AnimeLoadResult
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionInstallReceiver
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionInstaller
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionLoader
import eu.kanade.tachiyomi.extension.hasSignedExtensionUpdate
import eu.kanade.tachiyomi.extension.sync.CloudExtensionCandidate
import eu.kanade.tachiyomi.extension.sync.ExtensionInstallQueue
import eu.kanade.tachiyomi.extension.sync.ExtensionSyncRegistry
import eu.kanade.tachiyomi.extension.sync.ExtensionUpdatesRegistry
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import mihon.domain.extensionstore.anime.interactor.GetAnimeExtensionStore
import mihon.domain.extensionstore.model.ExtensionStore
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The manager of anime extensions installed as another apk which extend the available sources. It handles
 * the retrieval of remotely available anime extensions as well as installing, updating and removing them.
 * To avoid malicious distribution, every anime extension must be signed and it will only be loaded if its
 * signature is trusted, otherwise the user will be prompted with a warning to trust it before being
 * loaded.
 *
 * @param context The application context.
 * @param preferences The application preferences.
 */
class AnimeExtensionManager(
    private val context: Context,
    private val preferences: SourcePreferences = Injekt.get(),
    private val trustExtension: TrustAnimeExtension = Injekt.get(),
    private val getExtensionStore: GetAnimeExtensionStore = Injekt.get(),
) {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    /**
     * API where all the available anime extensions can be found.
     */
    private val api = AnimeExtensionApi()

    /**
     * The installer which installs, updates and uninstalls the anime extensions.
     */
    private val installer by lazy { AnimeExtensionInstaller(context) }

    private val iconMap = ConcurrentHashMap<String, Drawable>()

    private val installedExtensionsMapFlow = MutableStateFlow(emptyMap<String, AnimeExtension.Installed>())
    val installedExtensionsFlow = installedExtensionsMapFlow.mapExtensions(scope)
    private data class SourceOwnership(val owners: Map<Long, Set<String>> = emptyMap(), val generation: Long = 0)

    private val sourceOwnership = MutableStateFlow(SourceOwnership())
    internal val sourceOwnershipGeneration: Long get() = sourceOwnership.value.generation
    internal val sourceOwnershipChanges: Flow<Long> = sourceOwnership.map { it.generation }

    private val availableExtensionsMapFlow = MutableStateFlow(emptyMap<String, AnimeExtension.Available>())
    val availableExtensionsFlow = availableExtensionsMapFlow.mapExtensions(scope)

    private val untrustedExtensionsMapFlow = MutableStateFlow(emptyMap<String, AnimeExtension.Untrusted>())
    val untrustedExtensionsFlow = untrustedExtensionsMapFlow.mapExtensions(scope)

    private val loadMutex = Mutex()
    private val fetchMutex = Mutex()
    private val catalogState = ExtensionStoreCatalogState<AnimeExtension.Available>(
        pkgNameOf = AnimeExtension.Available::pkgName,
        signingKeyOf = AnimeExtension.Available::repoSigningKey,
        versionCodeOf = AnimeExtension.Available::versionCode,
        libVersionOf = AnimeExtension.Available::libVersion,
        repoUrlOf = AnimeExtension.Available::repoUrl,
        withRepoUrl = { ext, url -> ext.copy(repoUrl = url) },
    )

    init {
        AnimeExtensionInstallReceiver(AnimeInstallationListener()).register(context)
        ExtensionInstallQueue.initialize(context)
        scope.launch {
            ExtensionSyncRegistry.candidates.collect {
                loadMutex.withLock { updateAvailableExtensions() }
            }
        }
        scope.launch {
            getExtensionStore.subscribeAll().collect { stores ->
                loadMutex.withLock {
                    catalogState.onStoresChanged(stores)
                    updateAvailableExtensions()
                }
            }
        }
        scope.launch {
            merge(
                flowOf(Unit),
                trustExtension.changes(),
                preferences.showNsfwSource().changes().distinctUntilChanged().map {},
            ).collect { loadExtensions() }
        }
    }

    suspend fun awaitInitialized() {
        isInitialized.first { it }
        installedExtensionsFlow.first { it == installedExtensionsMapFlow.value.values.toList() }
    }

    suspend fun getInstalledExtensions(): List<AnimeExtension.Installed> {
        awaitInitialized()
        return installedExtensionsMapFlow.value.values.toList()
    }

    private var subLanguagesEnabledOnFirstRun = preferences.enabledLanguages().isSet()

    fun getExtensionPackage(sourceId: Long): String? {
        return installedExtensionsFlow.value.find { extension ->
            extension.sources.any { it.id == sourceId }
        }
            ?.pkgName
    }

    fun getExtensionPackageAsFlow(sourceId: Long): Flow<String?> {
        return installedExtensionsFlow.map { extensions ->
            extensions.find { extension ->
                extension.sources.any { it.id == sourceId }
            }
                ?.pkgName
        }
    }

    internal fun sourceOwnersForSeasonDefaults(sourceId: Long): Set<String> =
        sourceOwnership.value.owners[sourceId].orEmpty()

    @Synchronized
    private fun publishInstalledExtensions(installed: Map<String, AnimeExtension.Installed>) {
        val owners = buildMap<Long, MutableSet<String>> {
            installed.values.forEach { extension ->
                extension.sources.forEach { source -> getOrPut(source.id, ::mutableSetOf).add(extension.pkgName) }
            }
        }
        val previous = sourceOwnership.value
        if (owners != previous.owners) {
            sourceOwnership.value = SourceOwnership(owners, previous.generation + 1)
        }
        installedExtensionsMapFlow.value = installed
    }

    fun getAppIconForSource(sourceId: Long): Drawable? {
        val pkgName = installedExtensionsMapFlow.value.values
            .find { ext ->
                ext.sources.any { it.id == sourceId }
            }
            ?.pkgName
            ?: return null

        return iconMap[pkgName] ?: iconMap.getOrPut(pkgName) {
            AnimeExtensionLoader.getAnimeExtensionPackageInfoFromPkgName(context, pkgName)!!.applicationInfo!!
                .loadIcon(context.packageManager)
        }
    }

    @Volatile
    private var availableAnimeExtensionsSourcesData: Map<Long, StubAnimeSource> = emptyMap()

    private fun setupAvailableAnimeExtensionsSourcesDataMap(extensions: List<AnimeExtension.Available>) {
        if (extensions.isEmpty()) {
            if (catalogState.configuredStores.isEmpty()) {
                availableAnimeExtensionsSourcesData = emptyMap()
            }
            return
        }
        availableAnimeExtensionsSourcesData = extensions
            .flatMap { ext -> ext.sources.map { it.toStubSource() } }
            .associateBy { it.id }
    }

    fun getSourceData(id: Long) = availableAnimeExtensionsSourcesData[id]

    /**
     * Loads and registers the installed animeextensions.
     */
    private suspend fun loadExtensions() = loadMutex.withLock {
        try {
            val extensions = AnimeExtensionLoader.loadExtensions(context, installedExtensionsMapFlow.value)
            publishInstalledExtensions(
                extensions.filterIsInstance<AnimeLoadResult.Success>()
                    .associate { it.extension.pkgName to it.extension },
            )
            untrustedExtensionsMapFlow.value = extensions
                .filterIsInstance<AnimeLoadResult.Untrusted>()
                .associate { it.extension.pkgName to it.extension }
            updateAvailableExtensions()
            ExtensionSyncRegistry.requestRefresh?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to load anime extensions" }
        } finally {
            _isInitialized.value = true
        }
    }

    private fun updateAvailableExtensions() {
        val extensions = catalogState.availableCandidates
        val shared = ExtensionSyncRegistry.candidates.value.filter { candidate ->
            Stack.ANIME in candidate.stacks &&
                candidate.minSdk <= Build.VERSION.SDK_INT &&
                (candidate.abis.isEmpty() || candidate.abis.any { it in Build.SUPPORTED_ABIS }) &&
                candidate.libVersionFor(Stack.ANIME) >= AnimeExtensionLoader.LIB_VERSION_MIN &&
                candidate.libVersionFor(Stack.ANIME) <= AnimeExtensionLoader.LIB_VERSION_MAX &&
                (preferences.showNsfwSource().get() || !candidate.isNsfw)
        }.map { candidate ->
            AnimeExtension.Available(
                name = candidate.name,
                pkgName = candidate.packageName,
                versionName = candidate.versionName,
                versionCode = candidate.versionCode,
                libVersion = candidate.libVersionFor(Stack.ANIME),
                lang = candidate.lang,
                isNsfw = candidate.isNsfw,
                isTorrent = candidate.isTorrent,
                sources = candidate.sources.map {
                    AnimeExtension.Available.AnimeSource(it.id, it.lang, it.name, it.baseUrl)
                },
                apkUrl = "",
                iconUrl = "",
                repoUrl = "",
                repoSigningKey = candidate.signatureHashes.sorted().firstOrNull().orEmpty(),
                cloudCandidate = candidate,
            )
        }
        val all = extensions + shared
        availableExtensionsMapFlow.value = all.groupBy { it.pkgName }.mapNotNull { (pkg, candidates) ->
            val installed = installedExtensionsMapFlow.value[pkg]
            val normalizedInstalledSigs = installed?.signatureHashes
                ?.mapTo(HashSet()) { ExtensionStore.normalizeSigningKey(it) }
            ExtensionUpdatePolicy.select(
                candidates,
                normalizedInstalledSigs,
                { ExtensionStore.normalizeSigningKey(it.repoSigningKey) },
                AnimeExtension.Available::versionCode,
                AnimeExtension.Available::libVersion,
                artifactHash = { it.cloudCandidate?.sha256 },
            )
                ?.let { selected ->
                    val sharedHashes = candidates.mapNotNull { candidate ->
                        candidate.cloudCandidate?.takeIf {
                            it.versionCode == selected.versionCode &&
                                it.signatureHashes.any { sig ->
                                    ExtensionStore.signingKeysMatch(sig, selected.repoSigningKey)
                                }
                        }?.sha256
                    }.distinct()
                    val resolved = if (selected.cloudCandidate == null && sharedHashes.size == 1) {
                        selected.copy(expectedCloudSha256 = sharedHashes.single())
                    } else {
                        selected
                    }
                    pkg to resolved
                }
        }.toMap()
        updatedInstalledAnimeExtensionsStatuses(availableExtensionsMapFlow.value.values.toList())
        setupAvailableAnimeExtensionsSourcesDataMap(availableExtensionsMapFlow.value.values.toList())
    }

    internal suspend fun onStoresMigrated(swaps: Map<String, String>) {
        if (swaps.isEmpty()) return
        loadMutex.withLock {
            catalogState.onStoresMigrated(swaps)
            updateAvailableExtensions()
        }
    }

    /**
     * Finds the available anime extensions in the [api] and updates [availableExtensionsMapFlow].
     */
    suspend fun findAvailableExtensions() = fetchMutex.withLock {
        val result = try {
            api.findExtensions()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            withUIContext { context.toast(MR.strings.extension_api_error) }
            return@withLock
        }

        if (result.configuredStores.isNotEmpty() && result.succeeded.isEmpty() && result.failed.isNotEmpty()) {
            withUIContext { context.toast(MR.strings.extension_api_error) }
        }

        val currentStores = try {
            getExtensionStore.getAll()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            result.configuredStores
        }

        awaitInitialized()
        val extensions = loadMutex.withLock {
            catalogState.applyFetchResult(result, currentStores = currentStores)
            updateAvailableExtensions()
            catalogState.availableCandidates
        }
        enableAdditionalSubLanguages(extensions)
    }

    /**
     * Enables the additional sub-languages in the app first run. This addresses
     * the issue where users still need to enable some specific languages even when
     * the device language is inside that major group. As an example, if a user
     * has a zh device language, the app will also enable zh-Hans and zh-Hant.
     *
     * If the user have already changed the enabledLanguages preference value once,
     * the new languages will not be added to respect the user enabled choices.
     */
    private fun enableAdditionalSubLanguages(extensions: List<AnimeExtension.Available>) {
        if (subLanguagesEnabledOnFirstRun || extensions.isEmpty()) {
            return
        }

        // Use the source lang as some aren't present on the extension level.
        val availableLanguages = extensions
            .flatMap(AnimeExtension.Available::sources)
            .distinctBy(AnimeExtension.Available.AnimeSource::lang)
            .map(AnimeExtension.Available.AnimeSource::lang)

        val deviceLanguage = Locale.getDefault().language
        val defaultLanguages = preferences.enabledLanguages().defaultValue()
        val languagesToEnable = availableLanguages.filter {
            it != deviceLanguage && it.startsWith(deviceLanguage)
        }

        preferences.enabledLanguages().set(defaultLanguages + languagesToEnable)
        subLanguagesEnabledOnFirstRun = true
    }

    /**
     * Sets the update field of the installed animeextensions with the given [availableExtensions].
     *
     * @param availableExtensions The list of animeextensions given by the [api].
     */
    private fun updatedInstalledAnimeExtensionsStatuses(
        availableExtensions: List<AnimeExtension.Available>,
    ) {
        val installedExtensionsMap = installedExtensionsMapFlow.value.toMutableMap()
        var changed = false

        for ((pkgName, extension) in installedExtensionsMap) {
            val availableExt = availableExtensions.find { it.pkgName == pkgName }
            val repository = catalogState.findMatchingCandidate(pkgName, extension.signatureHashes)
            val matchingStore = catalogState.findMatchingStore(repository, extension.signatureHashes)
            val isObsolete = catalogState.computeIsObsolete(
                previousIsObsolete = extension.isObsolete,
                signatureHashes = extension.signatureHashes,
                hasMatchingListing = repository != null,
            )
            val repoUrl = matchingStore?.indexUrl ?: repository?.repoUrl
            val storeWebsite = matchingStore?.contact?.website?.takeIf { it.isNotBlank() }

            val updated = if (availableExt == null) {
                extension.copy(
                    isObsolete = isObsolete,
                    hasUpdate = false,
                    updateFromSync = false,
                    repoUrl = repoUrl,
                    storeWebsite = storeWebsite,
                )
            } else {
                extension.copy(
                    hasUpdate = extension.updateExists(availableExt),
                    updateFromSync = availableExt.cloudCandidate != null,
                    isObsolete = isObsolete,
                    repoUrl = repoUrl,
                    storeWebsite = storeWebsite,
                )
            }
            if (updated != extension) {
                installedExtensionsMap[pkgName] = updated
                changed = true
            }
        }
        if (changed) {
            publishInstalledExtensions(installedExtensionsMap)
        }
        updatePendingUpdatesCount()
    }

    /**
     * Returns a flow of the installation process for the given anime extension. It will complete
     * once the anime extension is installed or throws an error. The process will be canceled if
     * unsubscribed before its completion.
     *
     * @param extension The anime extension to be installed.
     */
    suspend fun installFromBackup(
        file: File,
        candidate: CloudExtensionCandidate,
        eligible: () -> Boolean,
        onRequested: () -> Unit = {},
    ): InstallStep = installer.installFromBackup(file, candidate, eligible, onRequested)

    fun installExtension(extension: AnimeExtension.Available): Flow<InstallStep> {
        val requestedExtension = extension.copy(pkgName = extension.pkgName.substringBefore('-'))
        return if (requestedExtension.cloudCandidate != null) {
            installer.installFromCloud(requestedExtension)
        } else {
            installer.downloadAndInstall(api.getApkUrl(requestedExtension), requestedExtension)
        }
    }

    /**
     * Returns a flow of the installation process for the given anime extension. It will complete
     * once the anime extension is updated or throws an error. The process will be canceled if
     * unsubscribed before its completion.
     *
     * @param extension The anime extension to be updated.
     */
    fun updateExtension(extension: AnimeExtension.Installed): Flow<InstallStep> {
        val availableExt = availableExtensionsMapFlow.value[extension.pkgName] ?: return emptyFlow()
        return installExtension(availableExt)
    }

    fun cancelInstallUpdateExtension(extension: AnimeExtension) {
        val packageName = extension.pkgName.substringBefore('-')
        ExtensionInstallQueue.cancel(packageName)
        installer.cancelInstall(packageName)
    }

    /**
     * Sets to "installing" status of an anime extension installation.
     *
     * @param downloadId The id of the download.
     */
    fun setInstalling(downloadId: Long) {
        if (!ExtensionInstallQueue.updateInstallStep(downloadId, InstallStep.Installing)) {
            installer.updateInstallStep(downloadId, InstallStep.Installing)
        }
    }

    fun updateInstallStep(downloadId: Long, step: InstallStep) {
        if (!ExtensionInstallQueue.updateInstallStep(downloadId, step)) installer.updateInstallStep(downloadId, step)
    }

    /**
     * Uninstalls the anime extension that matches the given package name.
     *
     * @param extension The extension to uninstall.
     */
    fun uninstallExtension(extension: AnimeExtension) {
        installer.uninstallApk(extension.pkgName)
    }

    /**
     * Adds the given extension to the list of trusted extensions. It also loads in background the
     * now trusted extensions.
     *
     * @param extension the extension to trust
     */
    suspend fun trust(extension: AnimeExtension.Untrusted) {
        untrustedExtensionsMapFlow.value[extension.pkgName] ?: return
        trustExtension.trust(extension.pkgName, extension.versionCode, extension.signatureHash)
    }

    /**
     * Registers the given anime extension in this and the source managers.
     *
     * @param extension The anime extension to be registered.
     */
    private fun registerNewExtension(extension: AnimeExtension.Installed) {
        untrustedExtensionsMapFlow.value -= extension.pkgName
        iconMap.remove(extension.pkgName)
        publishInstalledExtensions(installedExtensionsMapFlow.value + extension)
    }

    /**
     * Registers the given updated anime extension in this and the source managers previously removing
     * the outdated ones.
     *
     * @param extension The anime extension to be registered.
     */
    private fun registerUpdatedExtension(extension: AnimeExtension.Installed) {
        untrustedExtensionsMapFlow.value -= extension.pkgName
        iconMap.remove(extension.pkgName)
        publishInstalledExtensions(installedExtensionsMapFlow.value + extension)
    }

    /**
     * Unregisters the animeextension in this and the source managers given its package name. Note this
     * method is called for every uninstalled application in the system.
     *
     * @param pkgName The package name of the uninstalled application.
     */
    private fun unregisterExtension(pkgName: String) {
        publishInstalledExtensions(installedExtensionsMapFlow.value - pkgName)
        untrustedExtensionsMapFlow.value -= pkgName
    }

    /**
     * Listener which receives events of the anime extensions being installed, updated or removed.
     */
    private inner class AnimeInstallationListener : AnimeExtensionInstallReceiver.Listener {

        override fun onExtensionInstalled(extension: AnimeExtension.Installed) {
            scope.launch {
                loadMutex.withLock {
                    registerNewExtension(extension.withUpdateCheck())
                    updatePendingUpdatesCount()

                    updateAvailableExtensions()
                    ExtensionSyncRegistry.requestRefresh?.invoke()
                }
            }
        }

        override fun onExtensionUpdated(extension: AnimeExtension.Installed) {
            scope.launch {
                loadMutex.withLock {
                    registerUpdatedExtension(extension.withUpdateCheck())
                    updatePendingUpdatesCount()

                    updateAvailableExtensions()
                    ExtensionSyncRegistry.requestRefresh?.invoke()
                }
            }
        }

        override fun onExtensionUntrusted(extension: AnimeExtension.Untrusted) {
            scope.launch {
                loadMutex.withLock {
                    publishInstalledExtensions(installedExtensionsMapFlow.value - extension.pkgName)
                    untrustedExtensionsMapFlow.value += extension
                    updatePendingUpdatesCount()

                    updateAvailableExtensions()
                    ExtensionSyncRegistry.requestRefresh?.invoke()
                }
            }
        }

        override fun onPackageUninstalled(pkgName: String) {
            scope.launch {
                loadMutex.withLock {
                    AnimeExtensionLoader.uninstallPrivateExtension(context, pkgName)
                    unregisterExtension(pkgName)
                    updatePendingUpdatesCount()

                    updateAvailableExtensions()
                    ExtensionSyncRegistry.requestRefresh?.invoke()
                }
            }
        }
    }

    /**
     * AnimeExtension method to set the update field of an installed anime extension.
     */
    private fun AnimeExtension.Installed.withUpdateCheck(): AnimeExtension.Installed {
        return if (updateExists()) {
            copy(hasUpdate = true)
        } else {
            this
        }
    }

    private fun AnimeExtension.Installed.updateExists(
        availableExtension: AnimeExtension.Available? = null,
    ): Boolean {
        val availableExt = availableExtension
            ?: availableExtensionsMapFlow.value[pkgName]
            ?: return false

        return hasSignedExtensionUpdate(
            installedVersionCode = versionCode,
            installedSignatureHashes = signatureHashes,
            availableVersionCode = availableExt.versionCode,
            availableSigningKey = availableExt.repoSigningKey,
        )
    }

    private fun updatePendingUpdatesCount() {
        val pendingPackages = installedExtensionsMapFlow.value.values.filter { it.hasUpdate }.mapTo(mutableSetOf()) {
            it.pkgName
        }
        ExtensionUpdatesRegistry.update(
            Stack.ANIME,
            installedExtensionsMapFlow.value.values.filter { it.hasUpdate }.associate { it.pkgName to it.name },
        )
        val pendingUpdateCount = pendingPackages.size
        preferences.animeExtensionUpdatesCount().set(pendingUpdateCount)
        ExtensionUpdatesRegistry.notifyIfChanged(context)
    }

    private operator fun <T : AnimeExtension> Map<String, T>.plus(extension: T) = plus(extension.pkgName to extension)

    private fun <T : AnimeExtension> StateFlow<Map<String, T>>.mapExtensions(
        scope: CoroutineScope,
    ): StateFlow<List<T>> {
        return map { it.values.toList() }.stateIn(scope, SharingStarted.Eagerly, value.values.toList())
    }
}
