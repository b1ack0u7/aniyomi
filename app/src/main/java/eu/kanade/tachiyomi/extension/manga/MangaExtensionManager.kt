package eu.kanade.tachiyomi.extension.manga

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Build
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.extension.manga.interactor.TrustMangaExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionStoreCatalogState
import eu.kanade.tachiyomi.extension.ExtensionUpdatePolicy
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.hasSignedExtensionUpdate
import eu.kanade.tachiyomi.extension.manga.api.MangaExtensionApi
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.extension.manga.model.MangaLoadResult
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionInstallReceiver
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionInstaller
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionLoader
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
import mihon.domain.extensionstore.manga.interactor.GetMangaExtensionStore
import mihon.domain.extensionstore.model.ExtensionStore
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.manga.model.StubMangaSource
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The manager of extensions installed as another apk which extend the available sources. It handles
 * the retrieval of remotely available extensions as well as installing, updating and removing them.
 * To avoid malicious distribution, every extension must be signed and it will only be loaded if its
 * signature is trusted, otherwise the user will be prompted with a warning to trust it before being
 * loaded.
 */
class MangaExtensionManager(
    private val context: Context,
    private val preferences: SourcePreferences = Injekt.get(),
    private val trustExtension: TrustMangaExtension = Injekt.get(),
    private val getExtensionStore: GetMangaExtensionStore = Injekt.get(),
) {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    /**
     * API where all the available extensions can be found.
     */
    private val api = MangaExtensionApi()

    /**
     * The installer which installs, updates and uninstalls the extensions.
     */
    private val installer by lazy { MangaExtensionInstaller(context) }

    private val iconMap = ConcurrentHashMap<String, Drawable>()

    private val installedExtensionsMapFlow = MutableStateFlow(emptyMap<String, MangaExtension.Installed>())
    val installedExtensionsFlow = installedExtensionsMapFlow.mapExtensions(scope)

    private val availableExtensionsMapFlow = MutableStateFlow(emptyMap<String, MangaExtension.Available>())
    val availableExtensionsFlow = availableExtensionsMapFlow.mapExtensions(scope)

    private val untrustedExtensionsMapFlow = MutableStateFlow(emptyMap<String, MangaExtension.Untrusted>())
    val untrustedExtensionsFlow = untrustedExtensionsMapFlow.mapExtensions(scope)

    private val loadMutex = Mutex()
    private val fetchMutex = Mutex()
    private val catalogState = ExtensionStoreCatalogState<MangaExtension.Available>(
        pkgNameOf = MangaExtension.Available::pkgName,
        signingKeyOf = MangaExtension.Available::repoSigningKey,
        versionCodeOf = MangaExtension.Available::versionCode,
        libVersionOf = MangaExtension.Available::libVersion,
        repoUrlOf = MangaExtension.Available::repoUrl,
        withRepoUrl = { ext, url -> ext.copy(repoUrl = url) },
    )

    init {
        MangaExtensionInstallReceiver(InstallationListener()).register(context)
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

    suspend fun getInstalledExtensions(): List<MangaExtension.Installed> {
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

    fun getAppIconForSource(sourceId: Long): Drawable? {
        val pkgName = installedExtensionsMapFlow.value.values
            .find { ext ->
                ext.sources.any { it.id == sourceId }
            }
            ?.pkgName
            ?: return null

        return iconMap[pkgName] ?: iconMap.getOrPut(pkgName) {
            MangaExtensionLoader.getMangaExtensionPackageInfoFromPkgName(context, pkgName)!!.applicationInfo!!
                .loadIcon(context.packageManager)
        }
    }

    @Volatile
    private var availableExtensionsSourcesData: Map<Long, StubMangaSource> = emptyMap()

    private fun setupAvailableExtensionsSourcesDataMap(extensions: List<MangaExtension.Available>) {
        if (extensions.isEmpty()) {
            if (catalogState.configuredStores.isEmpty()) {
                availableExtensionsSourcesData = emptyMap()
            }
            return
        }
        availableExtensionsSourcesData = extensions
            .flatMap { ext -> ext.sources.map { it.toStubSource() } }
            .associateBy { it.id }
    }

    fun getSourceData(id: Long) = availableExtensionsSourcesData[id]

    /**
     * Loads and registers the installed extensions.
     */
    private suspend fun loadExtensions() = loadMutex.withLock {
        try {
            val extensions = MangaExtensionLoader.loadMangaExtensions(context, installedExtensionsMapFlow.value)
            installedExtensionsMapFlow.value = extensions
                .filterIsInstance<MangaLoadResult.Success>()
                .associate { it.extension.pkgName to it.extension }
            untrustedExtensionsMapFlow.value = extensions
                .filterIsInstance<MangaLoadResult.Untrusted>()
                .associate { it.extension.pkgName to it.extension }
            updateAvailableExtensions()
            ExtensionSyncRegistry.requestRefresh?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to load manga extensions" }
        } finally {
            _isInitialized.value = true
        }
    }

    private fun updateAvailableExtensions() {
        val extensions = catalogState.availableCandidates
        val shared = ExtensionSyncRegistry.candidates.value.filter { candidate ->
            Stack.MANGA in candidate.stacks &&
                candidate.minSdk <= Build.VERSION.SDK_INT &&
                (candidate.abis.isEmpty() || candidate.abis.any { it in Build.SUPPORTED_ABIS }) &&
                candidate.libVersionFor(Stack.MANGA) in MangaExtensionLoader.SUPPORTED_LIB_VERSIONS &&
                (preferences.showNsfwSource().get() || !candidate.isNsfw)
        }.map { candidate ->
            MangaExtension.Available(
                name = candidate.name,
                pkgName = candidate.packageName,
                versionName = candidate.versionName,
                versionCode = candidate.versionCode,
                libVersion = candidate.libVersionFor(Stack.MANGA),
                lang = candidate.lang,
                isNsfw = candidate.isNsfw,
                sources = candidate.sources.map {
                    MangaExtension.Available.MangaSource(it.id, it.lang, it.name, it.baseUrl)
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
                MangaExtension.Available::versionCode,
                MangaExtension.Available::libVersion,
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
        updatedInstalledExtensionsStatuses(availableExtensionsMapFlow.value.values.toList())
        setupAvailableExtensionsSourcesDataMap(availableExtensionsMapFlow.value.values.toList())
    }

    internal suspend fun onStoresMigrated(swaps: Map<String, String>) {
        if (swaps.isEmpty()) return
        loadMutex.withLock {
            catalogState.onStoresMigrated(swaps)
            updateAvailableExtensions()
        }
    }

    /**
     * Finds the available extensions in the [api] and updates [availableExtensionsMapFlow].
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
    private fun enableAdditionalSubLanguages(extensions: List<MangaExtension.Available>) {
        if (subLanguagesEnabledOnFirstRun || extensions.isEmpty()) {
            return
        }

        // Use the source lang as some aren't present on the extension level.
        val availableLanguages = extensions
            .flatMap(MangaExtension.Available::sources)
            .distinctBy(MangaExtension.Available.MangaSource::lang)
            .map(MangaExtension.Available.MangaSource::lang)

        val deviceLanguage = Locale.getDefault().language
        val defaultLanguages = preferences.enabledLanguages().defaultValue()
        val languagesToEnable = availableLanguages.filter {
            it != deviceLanguage && it.startsWith(deviceLanguage)
        }

        preferences.enabledLanguages().set(defaultLanguages + languagesToEnable)
        subLanguagesEnabledOnFirstRun = true
    }

    /**
     * Sets the update field of the installed extensions with the given [availableExtensions].
     *
     * @param availableExtensions The list of extensions given by the [api].
     */
    private fun updatedInstalledExtensionsStatuses(
        availableExtensions: List<MangaExtension.Available>,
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
            installedExtensionsMapFlow.value = installedExtensionsMap
        }
        updatePendingUpdatesCount()
    }

    /**
     * Returns a flow of the installation process for the given extension. It will complete
     * once the extension is installed or throws an error. The process will be canceled if
     * unsubscribed before its completion.
     *
     * @param extension The extension to be installed.
     */
    suspend fun installFromBackup(
        file: File,
        candidate: CloudExtensionCandidate,
        eligible: () -> Boolean,
        onRequested: () -> Unit = {},
    ): InstallStep = installer.installFromBackup(file, candidate, eligible, onRequested)

    fun installExtension(extension: MangaExtension.Available): Flow<InstallStep> {
        val requestedExtension = extension.copy(pkgName = extension.pkgName.substringBefore('-'))
        return if (requestedExtension.cloudCandidate != null) {
            installer.installFromCloud(requestedExtension)
        } else {
            installer.downloadAndInstall(api.getApkUrl(requestedExtension), requestedExtension)
        }
    }

    /**
     * Returns a flow of the installation process for the given extension. It will complete
     * once the extension is updated or throws an error. The process will be canceled if
     * unsubscribed before its completion.
     *
     * @param extension The extension to be updated.
     */
    fun updateExtension(extension: MangaExtension.Installed): Flow<InstallStep> {
        val availableExt = availableExtensionsMapFlow.value[extension.pkgName] ?: return emptyFlow()
        return installExtension(availableExt)
    }

    fun cancelInstallUpdateExtension(extension: MangaExtension) {
        val packageName = extension.pkgName.substringBefore('-')
        ExtensionInstallQueue.cancel(packageName)
        installer.cancelInstall(packageName)
    }

    /**
     * Sets to "installing" status of an extension installation.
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
     * Uninstalls the extension that matches the given package name.
     *
     * @param extension The extension to uninstall.
     */
    fun uninstallExtension(extension: MangaExtension) {
        installer.uninstallApk(extension.pkgName)
    }

    /**
     * Adds the given extension to the list of trusted extensions. It also loads in background the
     * now trusted extensions.
     *
     * @param extension the extension to trust
     */
    suspend fun trust(extension: MangaExtension.Untrusted) {
        untrustedExtensionsMapFlow.value[extension.pkgName] ?: return
        trustExtension.trust(extension.pkgName, extension.versionCode, extension.signatureHash)
    }

    /**
     * Registers the given extension in this and the source managers.
     *
     * @param extension The extension to be registered.
     */
    private fun registerNewExtension(extension: MangaExtension.Installed) {
        untrustedExtensionsMapFlow.value -= extension.pkgName
        iconMap.remove(extension.pkgName)
        installedExtensionsMapFlow.value += extension
    }

    /**
     * Registers the given updated extension in this and the source managers previously removing
     * the outdated ones.
     *
     * @param extension The extension to be registered.
     */
    private fun registerUpdatedExtension(extension: MangaExtension.Installed) {
        untrustedExtensionsMapFlow.value -= extension.pkgName
        iconMap.remove(extension.pkgName)
        installedExtensionsMapFlow.value += extension
    }

    /**
     * Unregisters the extension in this and the source managers given its package name. Note this
     * method is called for every uninstalled application in the system.
     *
     * @param pkgName The package name of the uninstalled application.
     */
    private fun unregisterExtension(pkgName: String) {
        installedExtensionsMapFlow.value -= pkgName
        untrustedExtensionsMapFlow.value -= pkgName
    }

    /**
     * Listener which receives events of the extensions being installed, updated or removed.
     */
    private inner class InstallationListener : MangaExtensionInstallReceiver.Listener {

        override fun onExtensionInstalled(extension: MangaExtension.Installed) {
            scope.launch {
                loadMutex.withLock {
                    registerNewExtension(extension.withUpdateCheck())
                    updatePendingUpdatesCount()

                    updateAvailableExtensions()
                    ExtensionSyncRegistry.requestRefresh?.invoke()
                }
            }
        }

        override fun onExtensionUpdated(extension: MangaExtension.Installed) {
            scope.launch {
                loadMutex.withLock {
                    registerUpdatedExtension(extension.withUpdateCheck())
                    updatePendingUpdatesCount()

                    updateAvailableExtensions()
                    ExtensionSyncRegistry.requestRefresh?.invoke()
                }
            }
        }

        override fun onExtensionUntrusted(extension: MangaExtension.Untrusted) {
            scope.launch {
                loadMutex.withLock {
                    installedExtensionsMapFlow.value -= extension.pkgName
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
                    MangaExtensionLoader.uninstallPrivateExtension(context, pkgName)
                    unregisterExtension(pkgName)
                    updatePendingUpdatesCount()

                    updateAvailableExtensions()
                    ExtensionSyncRegistry.requestRefresh?.invoke()
                }
            }
        }
    }

    /**
     * Extension method to set the update field of an installed extension.
     */
    private fun MangaExtension.Installed.withUpdateCheck(): MangaExtension.Installed {
        return if (updateExists()) {
            copy(hasUpdate = true)
        } else {
            this
        }
    }

    private fun MangaExtension.Installed.updateExists(
        availableExtension: MangaExtension.Available? = null,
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
            Stack.MANGA,
            installedExtensionsMapFlow.value.values.filter { it.hasUpdate }.associate { it.pkgName to it.name },
        )
        val pendingUpdateCount = pendingPackages.size
        preferences.mangaExtensionUpdatesCount().set(pendingUpdateCount)
        ExtensionUpdatesRegistry.notifyIfChanged(context)
    }

    private operator fun <T : MangaExtension> Map<String, T>.plus(extension: T) = plus(extension.pkgName to extension)

    private fun <T : MangaExtension> StateFlow<Map<String, T>>.mapExtensions(
        scope: CoroutineScope,
    ): StateFlow<List<T>> {
        return map { it.values.toList() }.stateIn(scope, SharingStarted.Eagerly, value.values.toList())
    }
}
