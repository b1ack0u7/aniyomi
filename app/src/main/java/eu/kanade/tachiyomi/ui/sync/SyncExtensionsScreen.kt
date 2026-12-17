package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.IncognitoBadge
import eu.kanade.presentation.more.settings.widget.InfoWidget
import eu.kanade.presentation.more.settings.widget.SwitchPreferenceWidget
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.LibraryExtensionsScreen
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal fun isIncognitoExtensionSyncError(error: Throwable, incognitoActive: Boolean): Boolean =
    error is IllegalStateException && incognitoActive

internal class SyncExtensionsScreen : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val service = LibrarySyncPlatform.runtime()?.extensions()
        val state = service?.state?.collectAsStateWithLifecycle()?.value
        val context = LocalContext.current
        val sourcePreferences = remember { Injekt.get<SourcePreferences>() }
        val incognitoMangaExtensions by sourcePreferences.incognitoMangaExtensions().collectAsState()
        val incognitoAnimeExtensions by sourcePreferences.incognitoAnimeExtensions().collectAsState()
        val incognitoPackages = remember(incognitoMangaExtensions, incognitoAnimeExtensions) {
            incognitoMangaExtensions + incognitoAnimeExtensions
        }
        val scope = rememberCoroutineScope()
        var changing by remember { mutableStateOf(false) }
        var confirmRevoke by remember { mutableStateOf(false) }
        var manageShared by remember { mutableStateOf(false) }
        var retirePackage by remember { mutableStateOf<eu.kanade.tachiyomi.sync.v3.SharedExtensionPackage?>(null) }
        val failure = stringResource(AYMR.strings.sync_extensions_failed)
        fun action(block: suspend () -> Unit) {
            if (changing) return
            scope.launch {
                changing = true
                try {
                    block()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    context.toast(failure)
                } finally {
                    changing = false
                }
            }
        }
        val selectedPackage = retirePackage
        if (selectedPackage != null && service != null) {
            AlertDialog(
                onDismissRequest = { retirePackage = null },
                title = { Text(selectedPackage.name) },
                text = {
                    Text(
                        stringResource(
                            if (selectedPackage.retired) {
                                AYMR.strings.sync_extensions_reshare_summary
                            } else {
                                AYMR.strings.sync_extensions_retire_summary
                            },
                        ),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        retirePackage = null
                        action { service.retire(selectedPackage.packageName, !selectedPackage.retired) }
                    }) {
                        Text(
                            stringResource(
                                if (selectedPackage.retired) {
                                    AYMR.strings.sync_extensions_reshare
                                } else {
                                    MR.strings.action_remove
                                },
                            ),
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { retirePackage = null }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
        if (confirmRevoke && service != null) {
            AlertDialog(
                onDismissRequest = { confirmRevoke = false },
                title = { Text(stringResource(AYMR.strings.backup_sync_revoke_apks)) },
                text = { Text(stringResource(AYMR.strings.sync_extensions_revoke_summary)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmRevoke = false
                        action { service.revoke() }
                    }) { Text(stringResource(MR.strings.action_remove)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmRevoke = false }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
        Scaffold(topBar = {
            AppBar(
                title = stringResource(MR.strings.label_extensions),
                navigateUp = navigator::pop,
                scrollBehavior = it,
            )
        }) { padding ->
            LazyColumn(contentPadding = padding) {
                item { InfoWidget(stringResource(AYMR.strings.sync_extensions_explained)) }
                if (service == null || state?.supported != true) {
                    item { InfoWidget(stringResource(AYMR.strings.sync_extensions_unavailable_server)) }
                } else {
                    item {
                        SwitchPreferenceWidget(
                            title = stringResource(AYMR.strings.sync_extensions_publish),
                            subtitle = stringResource(AYMR.strings.sync_extensions_publish_summary),
                            checked = state.publishing,
                            onCheckedChanged = { value ->
                                action { service.setPublishing(value) }
                            },
                        )
                    }
                    item {
                        TextPreferenceWidget(
                            title = stringResource(AYMR.strings.sync_extensions_refresh),
                            subtitle = stringResource(
                                when {
                                    state.failed -> AYMR.strings.sync_extensions_failed
                                    state.busy || changing -> AYMR.strings.sync_extensions_working
                                    state.enabled -> AYMR.strings.sync_extensions_shared
                                    else -> AYMR.strings.sync_extensions_sharing_off
                                },
                            ),
                            onPreferenceClick = service::refresh,
                        )
                    }
                    listOf(Stack.ANIME, Stack.MANGA).forEach { stack ->
                        item {
                            TextPreferenceWidget(
                                title = stringResource(
                                    if (stack == Stack.ANIME) {
                                        AYMR.strings.sync_extensions_review_anime
                                    } else {
                                        AYMR.strings.sync_extensions_review_manga
                                    },
                                ),
                                subtitle = stringResource(AYMR.strings.sync_extensions_open_browse),
                                onPreferenceClick = {
                                    navigator.push(LibraryExtensionsScreen(stack, fromSyncOnly = true))
                                },
                            )
                        }
                    }
                    if (state.enabled) {
                        item {
                            TextPreferenceWidget(
                                title = stringResource(AYMR.strings.sync_extensions_manage_shared),
                                subtitle = stringResource(AYMR.strings.sync_extensions_manage_shared_summary),
                                onPreferenceClick = { manageShared = !manageShared },
                            )
                        }
                        if (manageShared) {
                            if (state.packages.isEmpty()) {
                                item { InfoWidget(stringResource(AYMR.strings.sync_extensions_manage_shared_empty)) }
                            } else {
                                items(state.packages, key = { it.packageName }) { shared ->
                                    val isIncognito = shared.packageName in incognitoPackages
                                    TextPreferenceWidget(
                                        title = shared.name,
                                        subtitle = stringResource(
                                            if (shared.retired) {
                                                AYMR.strings.sync_extensions_reshare
                                            } else {
                                                AYMR.strings.sync_extensions_retire
                                            },
                                        ),
                                        widget = if (isIncognito) {
                                            { IncognitoBadge() }
                                        } else {
                                            null
                                        },
                                        onPreferenceClick = { if (!changing) retirePackage = shared },
                                    )
                                }
                            }
                        }
                        item {
                            TextPreferenceWidget(
                                title = stringResource(AYMR.strings.backup_sync_revoke_apks),
                                subtitle = stringResource(AYMR.strings.sync_extensions_revoke_summary),
                                onPreferenceClick = { if (!changing) confirmRevoke = true },
                            )
                        }
                    }
                }
            }
        }
    }
}
