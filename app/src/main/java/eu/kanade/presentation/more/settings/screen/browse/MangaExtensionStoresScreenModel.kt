package eu.kanade.presentation.more.settings.screen.browse

import androidx.compose.runtime.Immutable
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.domain.extensionstore.manga.interactor.CreateMangaExtensionStore
import mihon.domain.extensionstore.manga.interactor.DeleteMangaExtensionStore
import mihon.domain.extensionstore.manga.interactor.GetMangaExtensionStore
import mihon.domain.extensionstore.manga.interactor.UpdateMangaExtensionStore
import mihon.domain.extensionstore.model.CreateExtensionStoreResult
import mihon.domain.extensionstore.model.ExtensionStore
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class MangaExtensionStoresScreenModel(
    initialUrl: String? = null,
    private val getExtensionStore: GetMangaExtensionStore = Injekt.get(),
    private val createExtensionStore: CreateMangaExtensionStore = Injekt.get(),
    private val deleteExtensionStore: DeleteMangaExtensionStore = Injekt.get(),
    private val updateExtensionStore: UpdateMangaExtensionStore = Injekt.get(),
    private val extensionManager: MangaExtensionManager = Injekt.get(),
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

sealed interface ExtensionStoreError {
    sealed class Localized(val stringRes: StringResource) : ExtensionStoreError
    data object InvalidUrl : Localized(AYMR.strings.extension_store_invalid_url)
    data object AlreadyExists : Localized(AYMR.strings.extension_store_already_exists)
    data object SigningKeyMismatch : Localized(AYMR.strings.extension_store_unknown_error)
    data object Unknown : Localized(AYMR.strings.extension_store_unknown_error)
    data class Message(val text: String) : ExtensionStoreError
}

sealed class ExtensionStoreDialog {
    data class Create(
        val processing: Boolean = false,
        val error: ExtensionStoreError? = null,
    ) : ExtensionStoreDialog()

    data class Delete(val store: ExtensionStore) : ExtensionStoreDialog()

    data class Confirm(
        val url: String,
        val processing: Boolean = false,
        val error: ExtensionStoreError? = null,
    ) : ExtensionStoreDialog()
}

sealed class ExtensionStoreScreenState {

    @Immutable
    data object Loading : ExtensionStoreScreenState()

    @Immutable
    data class Success(
        val stores: ImmutableList<ExtensionStore>,
        val dialog: ExtensionStoreDialog? = null,
    ) : ExtensionStoreScreenState() {

        val isEmpty: Boolean
            get() = stores.isEmpty()
    }
}
