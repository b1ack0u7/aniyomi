package eu.kanade.presentation.more.settings.screen.browse

import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.domain.extensionstore.anime.interactor.CreateAnimeExtensionStore
import mihon.domain.extensionstore.anime.interactor.DeleteAnimeExtensionStore
import mihon.domain.extensionstore.anime.interactor.GetAnimeExtensionStore
import mihon.domain.extensionstore.anime.interactor.UpdateAnimeExtensionStore
import mihon.domain.extensionstore.model.CreateExtensionStoreResult
import tachiyomi.core.common.util.lang.launchIO
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AnimeExtensionStoresScreenModel(
    initialUrl: String? = null,
    private val getExtensionStore: GetAnimeExtensionStore = Injekt.get(),
    private val createExtensionStore: CreateAnimeExtensionStore = Injekt.get(),
    private val deleteExtensionStore: DeleteAnimeExtensionStore = Injekt.get(),
    private val updateExtensionStore: UpdateAnimeExtensionStore = Injekt.get(),
    private val extensionManager: AnimeExtensionManager = Injekt.get(),
) : StateScreenModel<ExtensionStoreScreenState>(ExtensionStoreScreenState.Loading) {

    private val dialogFlow = MutableStateFlow<ExtensionStoreDialog?>(
        initialUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { ExtensionStoreDialog.Confirm(url = it) },
    )
    private var createJob: Job? = null

    init {
        screenModelScope.launchIO {
            combine(
                getExtensionStore.subscribeAll(),
                dialogFlow,
            ) { stores, dialog ->
                ExtensionStoreScreenState.Success(
                    stores = stores.toImmutableList(),
                    dialog = dialog,
                )
            }.collect { newState ->
                mutableState.value = newState
            }
        }
    }

    fun createStore(indexUrl: String) {
        val current = dialogFlow.value
        val alreadyProcessing = when (current) {
            is ExtensionStoreDialog.Create -> current.processing
            is ExtensionStoreDialog.Confirm -> current.processing
            else -> false
        }
        if (alreadyProcessing) return

        dialogFlow.update {
            when (it) {
                is ExtensionStoreDialog.Create -> it.copy(processing = true, error = null)
                is ExtensionStoreDialog.Confirm -> it.copy(processing = true, error = null)
                else -> it
            }
        }

        lateinit var job: Job
        job = screenModelScope.launchIO {
            when (val result = createExtensionStore.await(indexUrl)) {
                is CreateExtensionStoreResult.Success -> {
                    extensionManager.scope.launch { extensionManager.findAvailableExtensions() }
                    if (createJob === job) {
                        dismissDialog()
                    }
                }
                CreateExtensionStoreResult.InvalidUrl -> {
                    if (createJob === job) setDialogError(ExtensionStoreError.InvalidUrl)
                }
                CreateExtensionStoreResult.StoreAlreadyExists -> {
                    if (createJob === job) setDialogError(ExtensionStoreError.AlreadyExists)
                }
                CreateExtensionStoreResult.SigningKeyMismatch -> {
                    if (createJob === job) setDialogError(ExtensionStoreError.SigningKeyMismatch)
                }
                is CreateExtensionStoreResult.Error -> {
                    if (createJob === job) {
                        val message = result.cause?.message?.takeIf { it.isNotBlank() }
                        setDialogError(
                            if (message != null) ExtensionStoreError.Message(message) else ExtensionStoreError.Unknown,
                        )
                    }
                }
            }
        }
        createJob = job
    }

    fun refreshStores() {
        if (state.value !is ExtensionStoreScreenState.Success) return
        screenModelScope.launchIO {
            val swaps = updateExtensionStore.awaitAll()
            if (swaps.isNotEmpty()) {
                extensionManager.onStoresMigrated(swaps)
            }
            extensionManager.scope.launch { extensionManager.findAvailableExtensions() }
        }
    }

    fun deleteStore(indexUrl: String) {
        screenModelScope.launchIO {
            deleteExtensionStore.await(indexUrl)
            extensionManager.scope.launch { extensionManager.findAvailableExtensions() }
        }
    }

    fun showDialog(dialog: ExtensionStoreDialog) {
        createJob?.cancel()
        createJob = null
        dialogFlow.value = dialog
    }

    fun clearDialogError() {
        dialogFlow.update {
            when (it) {
                is ExtensionStoreDialog.Create -> it.copy(error = null)
                is ExtensionStoreDialog.Confirm -> it.copy(error = null)
                else -> it
            }
        }
    }

    fun dismissDialog() {
        createJob?.cancel()
        createJob = null
        dialogFlow.value = null
    }

    private fun setDialogError(error: ExtensionStoreError) {
        dialogFlow.update {
            when (it) {
                is ExtensionStoreDialog.Create -> it.copy(processing = false, error = error)
                is ExtensionStoreDialog.Confirm -> it.copy(processing = false, error = error)
                else -> it
            }
        }
    }
}
