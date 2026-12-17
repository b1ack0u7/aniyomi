package eu.kanade.tachiyomi.ui.sync

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.CatalogAdmissionPreview
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.showIncognitoBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal enum class CatalogAdmissionBlockReason {
    INCOGNITO,
    STALE,
}

internal fun classifyCatalogAdmissionBlock(
    incognitoActive: Boolean,
    contextDrifted: Boolean,
): CatalogAdmissionBlockReason? = when {
    incognitoActive -> CatalogAdmissionBlockReason.INCOGNITO
    contextDrifted -> CatalogAdmissionBlockReason.STALE
    else -> null
}

internal val Stack.label: StringResource
    get() = when (this) {
        Stack.ANIME -> AYMR.strings.label_anime
        Stack.MANGA -> AYMR.strings.label_manga
    }

internal fun resolveCatalogSourceName(
    stack: Stack,
    sourceId: Long,
    mangaSources: MangaSourceManager = Injekt.get(),
    animeSources: AnimeSourceManager = Injekt.get(),
): String = runCatching {
    when (stack) {
        Stack.MANGA -> mangaSources.getOrStub(sourceId).name
        Stack.ANIME -> animeSources.getOrStub(sourceId).name
    }
}.getOrNull()?.takeIf(String::isNotBlank) ?: sourceId.toString()

@Composable
internal fun rememberCatalogAdmissionController(
    stack: Stack,
    privateNow: () -> Boolean,
    onAdmitted: suspend (SecondaryContentIdentity) -> Unit = {},
): CatalogAdmissionController {
    val context = LocalContext.current
    val navigator = LocalNavigator.currentOrThrow
    val scope = rememberCoroutineScope()
    val privateNowState = rememberUpdatedState(privateNow)
    val onAdmittedState = rememberUpdatedState(onAdmitted)
    return remember(context, navigator, stack, scope) {
        CatalogAdmissionController(
            context = context,
            navigator = navigator,
            stack = stack,
            privateNow = { privateNowState.value() },
            scope = scope,
            onAdmitted = { identity -> onAdmittedState.value(identity) },
        )
    }
}

@Stable
internal class CatalogAdmissionController(
    private val context: Context,
    private val navigator: Navigator,
    private val stack: Stack,
    private val privateNow: () -> Boolean,
    private val scope: CoroutineScope,
    private val onAdmitted: suspend (SecondaryContentIdentity) -> Unit,
) {
    internal sealed interface DialogState {
        data class Confirm(
            val decision: Decision,
            val sourceName: String,
            val committing: Boolean = false,
        ) : DialogState

        data object Unavailable : DialogState
    }

    internal class Decision(
        val repository: SyncPersistence,
        val preview: CatalogAdmissionPreview,
        val identity: SecondaryContentIdentity,
        val current: () -> Boolean,
        val blockReason: () -> CatalogAdmissionBlockReason?,
        val onConfirmed: suspend () -> Unit,
    )

    var dialogState by mutableStateOf<DialogState?>(null)
        private set

    private var busy by mutableStateOf(false)

    fun request(
        identity: SecondaryContentIdentity,
        isAddToLibrary: Boolean = false,
        onContinue: suspend (admitted: Boolean) -> Unit,
    ) {
        requestBatch(listOf(identity), isAddToLibrary, onContinue)
    }

    fun requestBatch(
        identities: List<SecondaryContentIdentity>,
        isAddToLibrary: Boolean = false,
        onContinue: suspend (admitted: Boolean) -> Unit,
    ) {
        if (busy || dialogState != null) return
        busy = true
        scope.launch {
            try {
                processQueue(
                    identities = identities,
                    index = 0,
                    isAddToLibrary = isAddToLibrary,
                    anyAdmitted = false,
                    onContinue = onContinue,
                )
            } finally {
                busy = false
            }
        }
    }

    fun confirm() {
        val currentDialog = dialogState as? DialogState.Confirm ?: return
        if (currentDialog.committing || busy) return
        val decision = currentDialog.decision
        if (!decision.current()) {
            dialogState = null
            reportBlockReason(decision.blockReason())
            return
        }
        dialogState = currentDialog.copy(committing = true)
        busy = true
        scope.launch {
            try {
                inSyncReview(stack) {
                    decision.repository.bindCatalog(decision.preview, decision.current)
                }
                check(decision.current())
                dialogState = null
                onAdmitted(decision.identity)
                decision.onConfirmed()
            } catch (error: CancellationException) {
                dialogState = null
                throw error
            } catch (_: Exception) {
                val reason = decision.blockReason()
                if (reason != null) {
                    dialogState = null
                    reportBlockReason(reason)
                } else if (!decision.current()) {
                    dialogState = null
                } else {
                    dialogState = DialogState.Unavailable
                }
            } finally {
                busy = false
            }
        }
    }

    fun dismiss() {
        val currentDialog = dialogState
        if (currentDialog is DialogState.Confirm && currentDialog.committing) return
        dialogState = null
    }

    fun openIncorporation() {
        dialogState = null
        navigator.navigateSync(LocalIncorporationScreen(stack))
    }

    internal fun recheckOpenDialog() {
        val currentDialog = dialogState as? DialogState.Confirm ?: return
        if (currentDialog.committing) return
        if (!currentDialog.decision.current()) {
            dialogState = null
            reportBlockReason(currentDialog.decision.blockReason())
        }
    }

    private fun reportBlockReason(reason: CatalogAdmissionBlockReason?) {
        when (reason) {
            CatalogAdmissionBlockReason.INCOGNITO -> showIncognitoBlocked(context)
            CatalogAdmissionBlockReason.STALE -> showStaleViewBlocked(context)
            null -> Unit
        }
    }

    private suspend fun processQueue(
        identities: List<SecondaryContentIdentity>,
        index: Int,
        isAddToLibrary: Boolean,
        anyAdmitted: Boolean,
        onContinue: suspend (admitted: Boolean) -> Unit,
    ) {
        var admitted = anyAdmitted
        var i = index
        while (i < identities.size) {
            val identity = identities[i]
            val itemPrivate = identity.itemId != -1L && privateNow()
            if (identity.sourceId == 0L || itemPrivate) {
                i++
                continue
            }
            val provider = ContentSessions.provider
            if (provider == null) {
                i++
                continue
            }
            val providerGeneration = ContentSessions.providerGeneration
            val privacyGeneration = ContentPrivacyBoundary.generation
            val owner = provider.historyIntentOwner(stack)
            val screen = navigator.lastItem
            fun incognitoActive(): Boolean = identity.itemId != -1L && privateNow()
            fun contextDrifted(
                expectedScope: SyncScope? = null,
                repo: SyncPersistence? = null,
            ): Boolean =
                ContentSessions.provider !== provider ||
                    ContentSessions.providerGeneration != providerGeneration ||
                    ContentPrivacyBoundary.generation != privacyGeneration ||
                    ContentPrivacyBoundary.isChanging ||
                    provider.historyIntentOwner(stack) != owner ||
                    (expectedScope != null && repo != null && repo.scope != expectedScope)
            fun blockReason(
                expectedScope: SyncScope? = null,
                repo: SyncPersistence? = null,
            ): CatalogAdmissionBlockReason? = classifyCatalogAdmissionBlock(
                incognitoActive = incognitoActive(),
                contextDrifted = contextDrifted(expectedScope, repo),
            )

            val repository: SyncPersistence?
            val missing: Boolean
            try {
                repository = provider.organizationTarget(stack)
                missing = repository != null && provider.target(stack, identity.editionId, identity.itemId) == null
                check(
                    navigator.lastItem === screen &&
                        ContentSessions.provider === provider &&
                        ContentSessions.providerGeneration == providerGeneration &&
                        ContentPrivacyBoundary.generation == privacyGeneration &&
                        !ContentPrivacyBoundary.isChanging &&
                        !incognitoActive(),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (navigator.lastItem === screen) {
                    val reason = blockReason()
                    if (reason != null) {
                        reportBlockReason(reason)
                    } else {
                        context.toast(AYMR.strings.content_session_refresh_required)
                    }
                }
                return
            }

            if (!missing) {
                i++
                continue
            }

            val targetRepo = requireNotNull(repository)
            val expectedScope = targetRepo.scope
            val scopedBlockReason = { blockReason(expectedScope, targetRepo) }
            val current = {
                navigator.lastItem === screen && scopedBlockReason() == null
            }

            if (!current()) {
                reportBlockReason(scopedBlockReason())
                return
            }

            val autoAdd = isAddToLibrary && identity.itemId == -1L
            try {
                val preview = inSyncReview(stack) {
                    check(current())
                    val result = targetRepo.previewCatalogAdmission(identity, current)
                    check(current() && result.scope == expectedScope && result.stack == stack)
                    if (!result.knownInCloud && autoAdd) {
                        targetRepo.bindCatalog(result, current)
                        check(current())
                    }
                    result
                }
                if (!preview.knownInCloud && autoAdd) {
                    onAdmitted(identity)
                    admitted = true
                    i++
                    continue
                }
                val nextIndex = i + 1
                val decision = Decision(
                    repository = targetRepo,
                    preview = preview,
                    identity = identity,
                    current = current,
                    blockReason = scopedBlockReason,
                    onConfirmed = {
                        processQueue(
                            identities = identities,
                            index = nextIndex,
                            isAddToLibrary = isAddToLibrary,
                            anyAdmitted = true,
                            onContinue = onContinue,
                        )
                    },
                )
                dialogState = DialogState.Confirm(
                    decision = decision,
                    sourceName = resolveCatalogSourceName(stack, identity.sourceId),
                )
                return
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                val reason = scopedBlockReason()
                if (reason != null) {
                    reportBlockReason(reason)
                } else if (navigator.lastItem === screen) {
                    dialogState = DialogState.Unavailable
                }
                return
            }
        }
        onContinue(admitted)
    }

    private suspend fun <T> inSyncReview(stack: Stack, block: suspend () -> T): T {
        val runtime = LibrarySyncPlatform.runtime()
        return if (runtime == null) {
            block()
        } else {
            runtime.inReview(stack, block)
        }
    }
}

@Composable
internal fun CatalogAdmissionDialog(controller: CatalogAdmissionController) {
    when (val state = controller.dialogState) {
        null -> Unit
        is CatalogAdmissionController.DialogState.Confirm -> {
            val preview = state.decision.preview
            val identity = state.decision.identity
            var showRawUrl by remember(preview.fingerprint) { mutableStateOf(false) }

            LaunchedEffect(state) {
                if (!state.committing) {
                    merge(
                        ContentSessions.providerChanges,
                        ContentPrivacyBoundary.changes,
                    ).collect {
                        controller.recheckOpenDialog()
                    }
                }
            }

            AlertDialog(
                onDismissRequest = controller::dismiss,
                modifier = responsiveDialogModifier(),
                properties = ResponsiveDialogProperties,
                title = {
                    Text(
                        stringResource(
                            if (preview.knownInCloud) {
                                AYMR.strings.sync_catalog_sheet_title_cloud
                            } else {
                                AYMR.strings.sync_catalog_sheet_title_new
                            },
                        ),
                    )
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = responsiveDialogBodyMaxHeight())
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(preview.editionName, style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = stringResource(AYMR.strings.sync_catalog_review_source, state.sourceName),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        preview.itemName?.let { name ->
                            Text(text = name, style = MaterialTheme.typography.bodyMedium)
                        }
                        Text(
                            text = stringResource(
                                if (preview.knownInCloud) {
                                    AYMR.strings.sync_catalog_sheet_body_cloud
                                } else {
                                    AYMR.strings.sync_catalog_sheet_body_new
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(
                            enabled = !state.committing,
                            onClick = { showRawUrl = !showRawUrl },
                        ) {
                            Text(
                                stringResource(
                                    if (showRawUrl) {
                                        AYMR.strings.sync_catalog_review_url_hide
                                    } else {
                                        AYMR.strings.sync_catalog_review_url_toggle
                                    },
                                ),
                            )
                        }
                        if (showRawUrl) {
                            Text(
                                text = identity.url,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            identity.itemUrl?.let { itemUrl ->
                                Text(
                                    text = itemUrl,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (state.committing) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !state.committing,
                        onClick = controller::confirm,
                    ) {
                        Text(stringResource(AYMR.strings.sync_catalog_sheet_confirm))
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !state.committing,
                        onClick = controller::dismiss,
                    ) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }
        CatalogAdmissionController.DialogState.Unavailable -> {
            AlertDialog(
                onDismissRequest = controller::dismiss,
                modifier = responsiveDialogModifier(),
                properties = ResponsiveDialogProperties,
                title = { Text(stringResource(AYMR.strings.sync_catalog_review)) },
                text = {
                    Text(
                        text = stringResource(AYMR.strings.sync_catalog_review_unavailable),
                        color = MaterialTheme.colorScheme.error,
                    )
                },
                confirmButton = {
                    Button(onClick = controller::openIncorporation) {
                        Text(stringResource(AYMR.strings.sync_incorporation_title))
                    }
                },
                dismissButton = {
                    TextButton(onClick = controller::dismiss) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }
    }
}
