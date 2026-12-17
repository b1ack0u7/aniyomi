package eu.kanade.presentation.more.settings.screen.browse

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.more.settings.screen.browse.components.ExtensionStoreConfirmDialog
import eu.kanade.presentation.more.settings.screen.browse.components.ExtensionStoreCreateDialog
import eu.kanade.presentation.more.settings.screen.browse.components.ExtensionStoreDeleteDialog
import eu.kanade.presentation.more.settings.screen.browse.components.ExtensionStoresScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.util.system.openInBrowser
import kotlinx.collections.immutable.toImmutableSet
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen

class MangaExtensionStoresScreen(
    private val url: String? = null,
) : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow

        val screenModel = rememberScreenModel(tag = url) {
            MangaExtensionStoresScreenModel(initialUrl = url)
        }
        val state by screenModel.state.collectAsState()

        if (state is ExtensionStoreScreenState.Loading) {
            LoadingScreen()
            return
        }

        val successState = state as ExtensionStoreScreenState.Success

        ExtensionStoresScreen(
            state = successState,
            onClickCreate = { screenModel.showDialog(ExtensionStoreDialog.Create()) },
            onOpenWebsite = { store ->
                store.contact.website.takeIf { it.isNotBlank() }?.let(context::openInBrowser)
            },
            onOpenDiscord = { store ->
                store.contact.discord?.takeIf { it.isNotBlank() }?.let(context::openInBrowser)
            },
            onClickDelete = { screenModel.showDialog(ExtensionStoreDialog.Delete(it)) },
            onClickRefresh = { screenModel.refreshStores() },
            navigateUp = navigator::pop,
        )

        when (val dialog = successState.dialog) {
            null -> {}
            is ExtensionStoreDialog.Create -> {
                ExtensionStoreCreateDialog(
                    onDismissRequest = screenModel::dismissDialog,
                    onCreate = { screenModel.createStore(it) },
                    storeIndexUrls = successState.stores.map { it.indexUrl }.toImmutableSet(),
                    processing = dialog.processing,
                    errorMessage = dialog.error?.resolveErrorMessage(),
                    onClearError = screenModel::clearDialogError,
                )
            }
            is ExtensionStoreDialog.Delete -> {
                ExtensionStoreDeleteDialog(
                    onDismissRequest = screenModel::dismissDialog,
                    onDelete = { screenModel.deleteStore(dialog.store.indexUrl) },
                    storeName = dialog.store.name,
                    storeIndexUrl = dialog.store.indexUrl,
                )
            }
            is ExtensionStoreDialog.Confirm -> {
                val alreadyExists = successState.stores.any { it.indexUrl == dialog.url }
                ExtensionStoreConfirmDialog(
                    onDismissRequest = screenModel::dismissDialog,
                    onCreate = { screenModel.createStore(dialog.url) },
                    storeIndexUrl = dialog.url,
                    storeAlreadyExists = alreadyExists,
                    processing = dialog.processing,
                    errorMessage = dialog.error?.resolveErrorMessage(),
                )
            }
        }
    }
}

@Composable
internal fun ExtensionStoreError.resolveErrorMessage(): String = when (this) {
    is ExtensionStoreError.Localized -> stringResource(stringRes)
    is ExtensionStoreError.Message -> text
}
