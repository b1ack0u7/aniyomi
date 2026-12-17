package eu.kanade.tachiyomi.ui.browse.anime.extension

import android.app.Application
import androidx.compose.runtime.Immutable
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.extension.anime.interactor.GetAnimeExtensionsByType
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.presentation.components.SEARCH_DEBOUNCE_MILLIS
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.sync.ExtensionInstallQueue
import eu.kanade.tachiyomi.util.system.LocaleHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.domain.extensionstore.anime.interactor.GetAnimeExtensionStoreCount
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class AnimeExtensionsScreenModel(
    preferences: SourcePreferences = Injekt.get(),
    basePreferences: BasePreferences = Injekt.get(),
    private val extensionManager: AnimeExtensionManager = Injekt.get(),
    private val getExtensions: GetAnimeExtensionsByType = Injekt.get(),
    requiredSources: Set<Long>? = null,
    fromSyncOnly: Boolean = false,
    context: Application = Injekt.get(),
    getExtensionStoreCount: GetAnimeExtensionStoreCount = Injekt.get(),
) : StateScreenModel<AnimeExtensionsScreenModel.State>(State(fromSyncOnly = fromSyncOnly)) {

    private val currentDownloads = MutableStateFlow<Map<String, InstallStep>>(hashMapOf())
    private val repoRefreshEpoch = MutableStateFlow(0L)
    private val appliedRepoRefreshEpoch = MutableStateFlow(0L)

    @Volatile
    private var activeRepoFetchJob: Job? = null

    @Volatile
    private var installAllJob: Job? = null

    init {
        val extensionMapper: (Map<String, InstallStep>) -> ((AnimeExtension) -> AnimeExtensionUiModel.Item) = { map ->
            {
                AnimeExtensionUiModel.Item(
                    it,
                    map[it.pkgName]?.takeUnless { step -> step == InstallStep.Installed } ?: InstallStep.Idle,
                )
            }
        }
        val queryFilter: (String) -> ((AnimeExtension) -> Boolean) = { query ->
            filter@{ extension ->
                if (query.isEmpty()) return@filter true
                query.split(",").any { _input ->
                    val input = _input.trim()
                    if (input.isEmpty()) return@any false
                    when (extension) {
                        is AnimeExtension.Available -> {
                            extension.sources.any {
                                it.name.contains(input, ignoreCase = true) ||
                                    it.baseUrl.contains(input, ignoreCase = true) ||
                                    it.id == input.toLongOrNull()
                            } ||
                                extension.name.contains(input, ignoreCase = true)
                        }
                        is AnimeExtension.Installed -> {
                            extension.sources.any {
                                it.name.contains(input, ignoreCase = true) ||
                                    it.id == input.toLongOrNull() ||
                                    if (it is AnimeHttpSource) {
                                        it.baseUrl.contains(
                                            input,
                                            ignoreCase = true,
                                        )
                                    } else {
                                        false
                                    }
                            } ||
                                extension.name.contains(input, ignoreCase = true)
                        }
                        is AnimeExtension.Untrusted -> extension.name.contains(
                            input,
                            ignoreCase = true,
                        )
                    }
                }
            }
        }

        screenModelScope.launchIO {
            combine(
                state.map { it.searchQuery }.distinctUntilChanged().debounce(SEARCH_DEBOUNCE_MILLIS),
                combine(currentDownloads, ExtensionInstallQueue.state) { local, shared -> shared + local },
                combine(
                    state.map { it.fromSyncOnly }.distinctUntilChanged(),
                    repoRefreshEpoch,
                ) { fromSync, epoch -> fromSync to epoch }
                    .flatMapLatest { (fromSync, epoch) ->
                        getExtensions.subscribe(requiredSources, fromSync).map { Triple(fromSync, it, epoch) }
                    },
            ) { query, downloads, (fromSyncOnly, extensions, epoch) ->
                val (_updates, _installed, _available, _untrusted, unavailableSources) = extensions
                val searchQuery = query ?: ""

                val itemsGroups: ItemGroups = mutableMapOf()

                val updates = _updates.filter(queryFilter(searchQuery)).map(
                    extensionMapper(downloads),
                )
                if (updates.isNotEmpty()) {
                    itemsGroups[AnimeExtensionUiModel.Header.Resource(MR.strings.ext_updates_pending)] = updates
                }

                val installed = _installed.filter(queryFilter(searchQuery)).map(
                    extensionMapper(downloads),
                )
                val untrusted = _untrusted.filter(queryFilter(searchQuery)).map(
                    extensionMapper(downloads),
                )
                if (installed.isNotEmpty() || untrusted.isNotEmpty()) {
                    itemsGroups[AnimeExtensionUiModel.Header.Resource(MR.strings.ext_installed)] = installed + untrusted
                }

                val (syncedAvailable, otherAvailable) = _available.partition {
                    fromSyncOnly || it.cloudCandidate != null
                }
                val accountExtensions = syncedAvailable.filter(queryFilter(searchQuery))
                if (accountExtensions.isNotEmpty()) {
                    itemsGroups[
                        AnimeExtensionUiModel.Header.Resource(
                            AYMR.strings.sync_extensions_available_in_account,
                        ),
                    ] =
                        accountExtensions.map(extensionMapper(downloads))
                }
                val languagesWithExtensions = otherAvailable
                    .filter(queryFilter(searchQuery))
                    .groupBy { it.lang }
                    .toSortedMap(LocaleHelper.comparator)
                    .map { (lang, exts) ->
                        AnimeExtensionUiModel.Header.Text(
                            LocaleHelper.getSourceDisplayName(lang, context),
                        ) to exts.map(extensionMapper(downloads))
                    }

                if (languagesWithExtensions.isNotEmpty()) {
                    itemsGroups.putAll(languagesWithExtensions)
                }

                Triple(itemsGroups, unavailableSources, epoch)
            }
                .collectLatest { (items, unavailableSources, epoch) ->
                    mutableState.update { state ->
                        state.copy(
                            isLoading = false,
                            items = items,
                            unavailableSources = unavailableSources,
                        )
                    }
                    appliedRepoRefreshEpoch.value = epoch
                }
        }

        refreshAvailableExtensions(minDuration = Duration.ZERO)

        var previousRepoCount: Int? = null
        getExtensionStoreCount.subscribe()
            .distinctUntilChanged()
            .onEach { count ->
                mutableState.update { state -> state.copy(repoCount = count) }
                val previous = previousRepoCount
                if (previous != null && count > previous) {
                    refreshAvailableExtensions(minDuration = Duration.ZERO, force = true)
                }
                previousRepoCount = count
            }
            .launchIn(screenModelScope)

        preferences.animeExtensionUpdatesCount().changes()
            .onEach { mutableState.update { state -> state.copy(updates = it) } }
            .launchIn(screenModelScope)

        basePreferences.extensionInstaller().changes()
            .onEach { mutableState.update { state -> state.copy(installer = it) } }
            .launchIn(screenModelScope)
    }

    fun toggleAccountFilter() {
        mutableState.update { it.copy(fromSyncOnly = !it.fromSyncOnly) }
    }

    fun search(query: String?) {
        mutableState.update {
            it.copy(searchQuery = query)
        }
    }

    fun updateAllExtensions() {
        screenModelScope.launchIO {
            state.value.items.values.flatten()
                .map { it.extension }
                .filterIsInstance<AnimeExtension.Installed>()
                .filter { it.hasUpdate }
                .forEach(::updateExtension)
        }
    }

    fun installAllSyncedExtensions() {
        if (installAllJob?.isActive == true) return
        val pendingRefresh = activeRepoFetchJob?.takeIf { it.isActive }
        val targetEpoch = repoRefreshEpoch.value
        if (pendingRefresh == null && appliedRepoRefreshEpoch.value >= targetEpoch) {
            enqueueInstallableSyncedExtensions()
            return
        }
        installAllJob = screenModelScope.launchIO {
            // Wait for any in-flight repo fetch and its state projection so newer repo versions win over cloud APKs.
            val refresh = activeRepoFetchJob
            if (refresh != null && refresh.isActive) {
                refresh.join()
            }
            val latestEpoch = repoRefreshEpoch.value
            appliedRepoRefreshEpoch.first { it >= latestEpoch }
            enqueueInstallableSyncedExtensions()
        }
    }

    private fun enqueueInstallableSyncedExtensions() {
        val syncedItems = state.value.items[
            AnimeExtensionUiModel.Header.Resource(AYMR.strings.sync_extensions_available_in_account),
        ].orEmpty()
        val activeDownloads = ExtensionInstallQueue.state.value + currentDownloads.value
        selectInstallableSyncedExtensions(syncedItems, activeDownloads).forEach { extension ->
            addDownloadState(extension, InstallStep.Pending)
            installExtension(extension)
        }
    }

    fun installExtension(extension: AnimeExtension.Available) {
        screenModelScope.launchIO {
            try {
                extensionManager.installExtension(extension).collectToInstallUpdate(extension)
            } catch (e: CancellationException) {
                removeDownloadState(extension)
                throw e
            } catch (_: Exception) {
                removeDownloadState(extension)
            }
        }
    }

    fun updateExtension(extension: AnimeExtension.Installed) {
        screenModelScope.launchIO {
            extensionManager.updateExtension(extension).collectToInstallUpdate(extension)
        }
    }

    fun cancelInstallUpdateExtension(extension: AnimeExtension) {
        extensionManager.cancelInstallUpdateExtension(extension)
    }

    private fun addDownloadState(extension: AnimeExtension, installStep: InstallStep) {
        currentDownloads.update { it + Pair(extension.pkgName, installStep) }
    }

    private fun removeDownloadState(extension: AnimeExtension) {
        currentDownloads.update { it - extension.pkgName }
    }

    private suspend fun Flow<InstallStep>.collectToInstallUpdate(extension: AnimeExtension) =
        this
            .onEach { installStep -> addDownloadState(extension, installStep) }
            .onCompletion { removeDownloadState(extension) }
            .collect()

    fun uninstallExtension(extension: AnimeExtension) {
        extensionManager.uninstallExtension(extension)
    }

    fun findAvailableExtensions() {
        refreshAvailableExtensions(minDuration = 1.seconds)
    }

    private fun refreshAvailableExtensions(
        minDuration: Duration,
        force: Boolean = false,
    ) {
        val previousJob = activeRepoFetchJob
        if (!force && previousJob?.isActive == true) return
        mutableState.update { it.copy(isRefreshing = true) }
        val fetchJob = screenModelScope.launchIO {
            try {
                if (previousJob?.isActive == true) {
                    previousJob.join()
                }
                extensionManager.findAvailableExtensions()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep existing catalog entries if repository refresh fails
            } finally {
                repoRefreshEpoch.update { it + 1 }
            }
        }
        activeRepoFetchJob = fetchJob
        screenModelScope.launchIO {
            try {
                fetchJob.join()
                val targetEpoch = repoRefreshEpoch.value
                appliedRepoRefreshEpoch.first { it >= targetEpoch }
                if (minDuration > Duration.ZERO) {
                    // Fake slower refresh so manual pull-to-refresh doesn't flicker
                    delay(minDuration)
                }
            } finally {
                if (activeRepoFetchJob === fetchJob) {
                    mutableState.update { it.copy(isRefreshing = false) }
                }
            }
        }
    }

    fun trustExtension(extension: AnimeExtension.Untrusted) {
        screenModelScope.launch {
            extensionManager.trust(extension)
        }
    }

    @Immutable
    data class State(
        val fromSyncOnly: Boolean = false,
        val isLoading: Boolean = true,
        val isRefreshing: Boolean = false,
        val repoCount: Int? = null,
        val items: ItemGroups = mutableMapOf(),
        val updates: Int = 0,
        val installer: BasePreferences.ExtensionInstaller? = null,
        val searchQuery: String? = null,
        val unavailableSources: Set<Long> = emptySet(),
    ) {
        val isEmpty = items.isEmpty()

        val hasInstallableSyncedExtensions: Boolean
            get() = items[
                AnimeExtensionUiModel.Header.Resource(AYMR.strings.sync_extensions_available_in_account),
            ].orEmpty().any { it.isInstallableSyncedExtension() }

        val showNoExtensionReposHint: Boolean
            get() = fromSyncOnly && !isRefreshing && repoCount == 0
    }
}

typealias ItemGroups = MutableMap<AnimeExtensionUiModel.Header, List<AnimeExtensionUiModel.Item>>

object AnimeExtensionUiModel {
    sealed interface Header {
        data class Resource(val textRes: StringResource) : Header
        data class Text(val text: String) : Header
    }

    enum class InstallSource(val labelRes: StringResource) {
        Repository(AYMR.strings.ext_sync_source_repo),
        Account(AYMR.strings.ext_sync_source_account),
    }

    data class Item(
        val extension: AnimeExtension,
        val installStep: InstallStep,
    ) {
        val syncedInstallSource: InstallSource?
            get() = when {
                extension !is AnimeExtension.Available -> null
                extension.cloudCandidate != null -> InstallSource.Account
                extension.apkUrl.isNotBlank() -> InstallSource.Repository
                else -> null
            }
    }
}

internal fun AnimeExtensionUiModel.Item.isInstallableSyncedExtension(): Boolean =
    syncedInstallSource != null &&
        (installStep == InstallStep.Idle || installStep == InstallStep.Error)

internal fun selectInstallableSyncedExtensions(
    items: List<AnimeExtensionUiModel.Item>,
    activeDownloads: Map<String, InstallStep> = emptyMap(),
): List<AnimeExtension.Available> = items
    .filter { item ->
        if (!item.isInstallableSyncedExtension()) return@filter false
        val basePkgName = item.extension.pkgName.substringBefore('-')
        val liveStep = activeDownloads[item.extension.pkgName] ?: activeDownloads[basePkgName]
        liveStep == null || liveStep.isCompleted()
    }
    .map { it.extension as AnimeExtension.Available }
    .distinctBy { it.pkgName.substringBefore('-') }
