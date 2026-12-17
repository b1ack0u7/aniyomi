package eu.kanade.presentation.more.settings.screen.browse.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.coroutines.delay
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.time.Duration.Companion.seconds

@Composable
fun ExtensionStoreCreateDialog(
    onDismissRequest: () -> Unit,
    onCreate: (String) -> Unit,
    storeIndexUrls: ImmutableSet<String>,
    processing: Boolean,
    errorMessage: String?,
    onClearError: () -> Unit = {},
) {
    var indexUrl by remember { mutableStateOf("") }

    val focusRequester = remember { FocusRequester() }
    val storeAlreadyExists = remember(indexUrl, storeIndexUrls) {
        val trimmed = indexUrl.trim()
        trimmed.isNotEmpty() && storeIndexUrls.contains(trimmed)
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            TextButton(
                enabled = !processing && indexUrl.isNotBlank() && !storeAlreadyExists,
                onClick = { onCreate(indexUrl.trim()) },
            ) {
                Text(
                    text = stringResource(
                        resource = if (processing) {
                            AYMR.strings.extension_store_processing
                        } else {
                            MR.strings.action_add
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
        title = {
            Text(text = stringResource(MR.strings.action_add_repo))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = stringResource(AYMR.strings.extension_store_add_message))

                OutlinedTextField(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                    value = indexUrl,
                    onValueChange = {
                        indexUrl = it
                        if (errorMessage != null) onClearError()
                    },
                    enabled = !processing,
                    label = {
                        Text(text = stringResource(AYMR.strings.extension_store_url_label))
                    },
                    supportingText = {
                        val text = when {
                            errorMessage != null -> errorMessage
                            storeAlreadyExists -> stringResource(AYMR.strings.extension_store_already_exists)
                            else -> stringResource(MR.strings.information_required_plain)
                        }
                        Text(text = text)
                    },
                    isError = errorMessage != null || storeAlreadyExists,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                )
            }
        },
    )

    LaunchedEffect(focusRequester) {
        // TODO: https://issuetracker.google.com/issues/204502668
        delay(0.1.seconds)
        focusRequester.requestFocus()
    }
}

@Composable
fun ExtensionStoreDeleteDialog(
    onDismissRequest: () -> Unit,
    onDelete: () -> Unit,
    storeName: String,
    storeIndexUrl: String,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            TextButton(
                onClick = {
                    onDelete()
                    onDismissRequest()
                },
            ) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
        title = {
            Text(text = stringResource(AYMR.strings.extension_store_delete_title))
        },
        text = {
            Text(text = stringResource(AYMR.strings.extension_store_delete_body, storeName, storeIndexUrl))
        },
    )
}

@Composable
fun ExtensionStoreConfirmDialog(
    onDismissRequest: () -> Unit,
    onCreate: () -> Unit,
    storeIndexUrl: String,
    storeAlreadyExists: Boolean,
    processing: Boolean,
    errorMessage: String?,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(text = stringResource(MR.strings.action_add_repo))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = stringResource(AYMR.strings.extension_store_add_deeplink_body))
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = storeIndexUrl,
                    onValueChange = {},
                    readOnly = true,
                    supportingText = when {
                        storeAlreadyExists -> {
                            {
                                Text(text = stringResource(AYMR.strings.extension_store_already_exists))
                            }
                        }
                        errorMessage != null -> {
                            {
                                Text(text = errorMessage)
                            }
                        }
                        else -> null
                    },
                    isError = errorMessage != null || storeAlreadyExists,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = !storeAlreadyExists && !processing,
                onClick = onCreate,
            ) {
                Text(
                    text = stringResource(
                        resource = if (processing) {
                            AYMR.strings.extension_store_processing
                        } else {
                            MR.strings.action_add
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}
