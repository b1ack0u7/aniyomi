package eu.kanade.tachiyomi.sync.v3

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LibrarySyncConnection
import eu.kanade.domain.sync.LibrarySyncV3Platform
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.widget.InfoWidget
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.util.relativeTimeSpanString
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.SectionCard
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import java.time.Instant

private enum class AccountAction { DISCONNECT, REPLACE, REVOKE, RETAIN }

private data class AccountConfirmation(
    val action: AccountAction,
    val status: String,
    val connection: LibrarySyncConnection?,
    val installations: List<LatteInstallation>,
    val target: LatteRecoveryTarget?,
    val installation: LatteInstallation? = null,
)

internal suspend fun revokeInstallationAndDetach(
    account: LatteSyncAccount,
    target: LatteInstallation,
    detach: suspend () -> Unit,
) {
    withContext(Dispatchers.IO) { account.revokeInstallation(target) }
    if (target.thisDevice) detach()
}

class LatteSyncSignInActivity : BaseActivity() {
    companion object {
        const val EXTRA_FINISH_AFTER_SIGN_IN = "finish_after_sign_in"
        const val EXTRA_AUTO_LAUNCH_OAUTH = "eu.kanade.tachiyomi.sync.v3.AUTO_LAUNCH_OAUTH"
        private const val ACTION_CUSTOM_TABS_CONNECTION = "android.support.customtabs.action.CustomTabsService"
        private const val EXTRA_CUSTOM_TABS_SESSION = "android.support.customtabs.extra.SESSION"
        private const val EXTRA_CUSTOM_TABS_TITLE_VISIBILITY = "android.support.customtabs.extra.TITLE_VISIBILITY"
        private const val EXTRA_CUSTOM_TABS_SHARE_STATE = "android.support.customtabs.extra.SHARE_STATE"
        private const val CUSTOM_TABS_SHOW_TITLE = 1
        private const val CUSTOM_TABS_SHARE_STATE_OFF = 2
    }

    private var handlingCallback by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registerSecureActivity(this, alwaysSecure = true)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val account = LibrarySyncV3Platform.account ?: run {
            finish()
            return
        }
        handleCallback(intent)
        setComposeContent {
            val status by account.status.collectAsState()
            val connection by account.connection.collectAsState()
            val installations by account.installations.collectAsState()
            val pendingOutbox by produceState<Map<Stack, Long>>(emptyMap(), status, connection) {
                value = if (status == "unauthenticated") {
                    withContext(Dispatchers.IO) {
                        LibrarySyncV3Platform.runtime()?.pendingOutboxCounts().orEmpty()
                    }
                } else {
                    emptyMap()
                }
            }
            LaunchedEffect(connection) {
                if (connection != null && intent.getBooleanExtra(EXTRA_FINISH_AFTER_SIGN_IN, false)) {
                    setResult(RESULT_OK)
                    finish()
                }
            }
            var showDevices by rememberSaveable { mutableStateOf(false) }
            var autoLaunched by rememberSaveable { mutableStateOf(false) }
            var confirmation by remember { mutableStateOf<AccountConfirmation?>(null) }
            var busy by remember { mutableStateOf(false) }
            var changed by remember { mutableStateOf(false) }
            var recoveryFailed by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            val working = busy || handlingCallback || status == "reconnecting"
            val hasSavedConnection by account.hasResumableSessionState.collectAsState()
            LaunchedEffect(account, status, connection) {
                account.preload()
            }
            val activeDevices = installations.count { !it.revoked }
            val devicesKnown = connection != null || installations.isNotEmpty()
            val thisDevice = installations.singleOrNull { it.thisDevice }
            val canReplace = thisDevice != null && (!thisDevice.revoked || activeDevices < 4)
            val needsFreshAuth = status in setOf("recent-auth-required", "fresh-auth-required")

            fun reviewCurrent(review: AccountConfirmation): Boolean =
                LibrarySyncV3Platform.account === account &&
                    review.status == account.status.value &&
                    review.connection === account.connection.value &&
                    review.installations == account.installations.value &&
                    review.target == account.recoveryTarget &&
                    when (review.action) {
                        AccountAction.DISCONNECT ->
                            account.connection.value != null || account.hasResumableSessionState.value
                        AccountAction.REPLACE -> {
                            val device = account.installations.value.singleOrNull { it.thisDevice }
                            device != null &&
                                device == review.installation &&
                                (!device.revoked || account.installations.value.count { !it.revoked } < 4) &&
                                account.status.value !in setOf("recent-auth-required", "fresh-auth-required")
                        }
                        AccountAction.REVOKE -> review.installation?.let { device ->
                            !device.revoked &&
                                device in account.installations.value &&
                                account.status.value !in setOf("recent-auth-required", "fresh-auth-required")
                        } == true
                        AccountAction.RETAIN ->
                            account.status.value == "reviewed-reincorporation-required" &&
                                account.recoveryTarget != null &&
                                LibrarySyncV3Platform.runtime() != null
                    }

            fun perform(allowed: () -> Boolean = { true }, action: suspend () -> Unit) {
                if (busy || handlingCallback) return
                busy = true
                changed = false
                recoveryFailed = false
                scope.launch {
                    try {
                        if (LibrarySyncV3Platform.account !== account || !allowed()) {
                            changed = true
                            return@launch
                        }
                        action()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        this@LatteSyncSignInActivity.logcat(LogPriority.ERROR, error) { "Sync account action failed" }
                        account.actionFailed(error)
                    } finally {
                        busy = false
                    }
                }
            }

            fun review(action: AccountAction, installation: LatteInstallation? = null) {
                if (busy || handlingCallback) return
                confirmation = AccountConfirmation(
                    action,
                    account.status.value,
                    account.connection.value,
                    account.installations.value,
                    account.recoveryTarget,
                    installation,
                )
            }

            BackHandler(showDevices) { showDevices = false }
            LaunchedEffect(status) {
                if (status == "disconnected") showDevices = false
            }
            LaunchedEffect(autoLaunched, connection, hasSavedConnection, working) {
                if (!autoLaunched &&
                    intent.getBooleanExtra(EXTRA_AUTO_LAUNCH_OAUTH, false) &&
                    connection == null &&
                    !hasSavedConnection &&
                    !working
                ) {
                    autoLaunched = true
                    perform {
                        val authUri = withContext(Dispatchers.IO) { account.beginSignIn() }
                        launchOAuthCustomTab(authUri)
                    }
                }
            }
            Scaffold(
                topBar = { behavior ->
                    AppBar(
                        title = stringResource(
                            if (showDevices) {
                                AYMR.strings.sync_redesign_account_devices
                            } else {
                                AYMR.strings.sync_library_account
                            },
                        ),
                        navigateUp = { if (showDevices) showDevices = false else finish() },
                        actions = {
                            if (showDevices) {
                                IconButton(
                                    enabled = !working && (connection != null || installations.isNotEmpty()),
                                    onClick = { perform { account.refreshInstallations() } },
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Refresh,
                                        contentDescription = stringResource(AYMR.strings.sync_incorporation_refresh),
                                    )
                                }
                            }
                        },
                        scrollBehavior = behavior,
                    )
                },
            ) { padding ->
                LazyColumn(
                    modifier = Modifier.padding(padding),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (working) {
                        item {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                CircularProgressIndicator()
                                Text(stringResource(AYMR.strings.sync_redesign_account_working))
                            }
                        }
                    }
                    if (changed) {
                        item {
                            SectionCard {
                                Text(stringResource(AYMR.strings.sync_redesign_account_review_changed))
                            }
                        }
                    }
                    if (recoveryFailed) {
                        item {
                            SectionCard {
                                Text(stringResource(MR.strings.create_backup_file_error))
                            }
                        }
                    }
                    val message = when {
                        status == "recovery-review-required" -> AYMR.strings.sync_v3_server_review_required
                        status in setOf("reviewed-reincorporation-required", "generation-changed", "epoch-changed") ->
                            AYMR.strings.sync_v3_reincorporation_required
                        status == "installation-replacement-required" -> AYMR.strings.sync_v3_replacement_required
                        status == "protected-drafts-pending" -> AYMR.strings.sync_v3_protected_drafts_pending
                        status in setOf("recent-auth-required", "fresh-auth-required") ->
                            AYMR.strings.sync_v3_recent_auth_required
                        status == "installation-limit" -> AYMR.strings.sync_redesign_account_capacity
                        status == "connection-temporarily-unavailable" ->
                            AYMR.strings.sync_v3_connection_temporarily_unavailable
                        status == "unauthenticated" -> AYMR.strings.sync_v3_session_expired
                        status == "oauth-configuration-error" -> AYMR.strings.sync_v3_oauth_config_error
                        status == "forbidden" -> AYMR.strings.sync_v3_account_forbidden
                        status !in setOf(
                            "",
                            "connected",
                            "disconnected",
                            "reconnecting",
                        ) -> AYMR.strings.sync_v3_connection_failed
                        else -> null
                    }
                    if (message != null) {
                        item {
                            SectionCard {
                                Text(stringResource(message))
                                if (status == "unauthenticated" && pendingOutbox.isNotEmpty()) {
                                    listOf(Stack.MANGA, Stack.ANIME).forEach { stack ->
                                        val count = pendingOutbox[stack] ?: 0L
                                        if (count > 0L) {
                                            val stackLabel = stringResource(
                                                if (stack == Stack.MANGA) {
                                                    AYMR.strings.label_manga
                                                } else {
                                                    AYMR.strings.label_anime
                                                },
                                            )
                                            Text(
                                                text = "$stackLabel: ${
                                                    stringResource(AYMR.strings.sync_status_pending_changes, count)
                                                }",
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                    }
                                }
                                if (status == "installation-limit" && !showDevices) {
                                    OutlinedButton(
                                        enabled = !working,
                                        onClick = { showDevices = true },
                                    ) {
                                        Text(stringResource(AYMR.strings.sync_v3_manage_devices))
                                    }
                                }
                                if (needsFreshAuth && showDevices) {
                                    OutlinedButton(
                                        enabled = !working,
                                        onClick = {
                                            perform {
                                                val authUri = withContext(Dispatchers.IO) { account.beginSignIn() }
                                                launchOAuthCustomTab(authUri)
                                            }
                                        },
                                    ) {
                                        Text(stringResource(AYMR.strings.sync_v3_reauth_now))
                                    }
                                }
                            }
                        }
                    }
                    if (!showDevices) {
                        item {
                            TextPreferenceWidget(
                                title =
                                stringResource(
                                    when {
                                        connection != null -> AYMR.strings.sync_overhaul_account_linked
                                        hasSavedConnection -> AYMR.strings.sync_redesign_account_saved
                                        else -> AYMR.strings.sync_redesign_account_unlinked
                                    },
                                ),
                                subtitle = stringResource(AYMR.strings.sync_redesign_account_connection_summary),
                            )
                        }
                        if (account.canAutomaticallyReconnect) {
                            item {
                                InfoWidget(stringResource(AYMR.strings.sync_account_reconnecting))
                            }
                        }
                        if (account.canAutomaticallyReconnect) {
                            item {
                                TextPreferenceWidget(
                                    title = stringResource(AYMR.strings.sync_v3_retry_connection),
                                    subtitle = stringResource(AYMR.strings.sync_redesign_account_retry_summary),
                                    onPreferenceClick = if (working) {
                                        null
                                    } else {
                                        { perform { account.reconnectAutomatically() } }
                                    },
                                )
                            }
                        }
                        item {
                            TextPreferenceWidget(
                                title = stringResource(
                                    if (connection != null || hasSavedConnection) {
                                        AYMR.strings.sync_account_sign_in_again
                                    } else {
                                        AYMR.strings.sync_manage_sign_in
                                    },
                                ),
                                subtitle = stringResource(AYMR.strings.sync_redesign_account_browser_summary),
                                onPreferenceClick = if (working) {
                                    null
                                } else {
                                    {
                                        perform {
                                            val authUri = withContext(Dispatchers.IO) { account.beginSignIn() }
                                            launchOAuthCustomTab(authUri)
                                        }
                                    }
                                },
                            )
                        }
                        if (status == "reviewed-reincorporation-required") {
                            item {
                                SectionCard {
                                    Text(stringResource(AYMR.strings.sync_v3_recovery_review_summary))
                                    OutlinedButton(enabled = !working, onClick = { review(AccountAction.RETAIN) }) {
                                        Text(stringResource(AYMR.strings.sync_v3_review_recovery))
                                    }
                                }
                            }
                        }
                        if (connection != null || hasSavedConnection || installations.isNotEmpty()) {
                            item {
                                TextPreferenceWidget(
                                    title = stringResource(AYMR.strings.sync_redesign_account_devices),
                                    subtitle = if (devicesKnown) {
                                        stringResource(AYMR.strings.sync_redesign_account_device_count, activeDevices)
                                    } else {
                                        stringResource(AYMR.strings.sync_redesign_account_devices_empty)
                                    },
                                    onPreferenceClick = if (working) {
                                        null
                                    } else {
                                        { showDevices = true }
                                    },
                                )
                            }
                        }
                        if (connection != null || hasSavedConnection) {
                            item {
                                TextPreferenceWidget(
                                    title = stringResource(AYMR.strings.sync_v3_disconnect),
                                    subtitle = stringResource(AYMR.strings.sync_redesign_account_disconnect_summary),
                                    onPreferenceClick = if (working) {
                                        null
                                    } else {
                                        { review(AccountAction.DISCONNECT) }
                                    },
                                )
                            }
                        }
                    } else {
                        item {
                            PreferenceGroupHeader(
                                if (devicesKnown) {
                                    stringResource(AYMR.strings.sync_redesign_account_device_count, activeDevices)
                                } else {
                                    stringResource(AYMR.strings.sync_redesign_account_devices)
                                },
                            )
                            InfoWidget(stringResource(AYMR.strings.sync_v3_devices_summary))
                        }
                        if (installations.isEmpty()) {
                            item { InfoWidget(stringResource(AYMR.strings.sync_redesign_account_devices_empty)) }
                        }
                        items(installations, key = { it.id }) { installation ->
                            val deviceTitle = installation.deviceLabel?.takeIf { it.isNotBlank() }
                                ?: if (installation.thisDevice) {
                                    currentDeviceLabel()
                                } else {
                                    null
                                        ?: stringResource(
                                            AYMR.strings.sync_v3_device_id_short,
                                            installation.id.takeLast(6),
                                        )
                                }
                            val lastSeenMillis = remember(installation.lastSeenAt) {
                                parseIsoTimestampMillis(installation.lastSeenAt)
                            }
                            Column {
                                PreferenceGroupHeader(
                                    stringResource(
                                        if (installation.thisDevice) {
                                            AYMR.strings.sync_v3_current_device
                                        } else {
                                            AYMR.strings.sync_v3_other_device
                                        },
                                    ),
                                )
                                TextPreferenceWidget(
                                    title = deviceTitle,
                                    subtitle = lastSeenMillis?.let {
                                        stringResource(
                                            AYMR.strings.sync_v3_device_last_seen,
                                            relativeTimeSpanString(it),
                                        )
                                    },
                                )
                                if (installation.revoked) {
                                    InfoWidget(
                                        stringResource(AYMR.strings.sync_v3_revoked_device),
                                    )
                                }
                                var identifierVisible by remember(installation.id) { mutableStateOf(false) }
                                TextPreferenceWidget(
                                    title =
                                    stringResource(
                                        if (identifierVisible) {
                                            AYMR.strings.sync_redesign_account_identifier_hide
                                        } else {
                                            AYMR.strings.sync_redesign_account_identifier_action
                                        },
                                    ),
                                    onPreferenceClick = if (working) {
                                        null
                                    } else {
                                        (
                                            {
                                                identifierVisible = !identifierVisible
                                            }
                                            )
                                    },
                                )
                                if (identifierVisible) {
                                    InfoWidget(
                                        stringResource(AYMR.strings.sync_redesign_account_identifier, installation.id),
                                    )
                                }
                                if (!installation.revoked) {
                                    TextPreferenceWidget(
                                        title = stringResource(AYMR.strings.sync_v3_revoke_device),
                                        onPreferenceClick = if (working || needsFreshAuth) {
                                            null
                                        } else {
                                            { review(AccountAction.REVOKE, installation) }
                                        },
                                    )
                                }
                            }
                        }
                        if (thisDevice != null) {
                            item {
                                TextPreferenceWidget(
                                    title = stringResource(AYMR.strings.sync_v3_replace_device),
                                    subtitle = stringResource(AYMR.strings.sync_redesign_account_replace_summary),
                                    onPreferenceClick = if (working || needsFreshAuth || !canReplace) {
                                        null
                                    } else {
                                        { review(AccountAction.REPLACE, thisDevice) }
                                    },
                                )
                                if (!canReplace) InfoWidget(stringResource(AYMR.strings.sync_redesign_account_capacity))
                            }
                        }
                    }
                }
            }
            confirmation?.let { decision ->
                val valid = reviewCurrent(decision)
                val action = when (decision.action) {
                    AccountAction.DISCONNECT -> AYMR.strings.sync_v3_disconnect
                    AccountAction.REPLACE -> AYMR.strings.sync_v3_replace_device
                    AccountAction.REVOKE -> AYMR.strings.sync_v3_revoke_device
                    AccountAction.RETAIN -> AYMR.strings.sync_v3_review_recovery
                }
                AlertDialog(
                    onDismissRequest = { if (!working) confirmation = null },
                    title = { Text(stringResource(action)) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                stringResource(
                                    if (!valid) {
                                        AYMR.strings.sync_redesign_account_review_changed
                                    } else {
                                        when (decision.action) {
                                            AccountAction.DISCONNECT ->
                                                AYMR.strings.sync_redesign_account_disconnect_summary
                                            AccountAction.REPLACE -> AYMR.strings.sync_redesign_account_replace_summary
                                            AccountAction.REVOKE -> AYMR.strings.sync_v3_revoke_summary
                                            AccountAction.RETAIN -> AYMR.strings.sync_v3_recovery_review_summary
                                        }
                                    },
                                ),
                            )
                            if (valid && decision.action == AccountAction.RETAIN) {
                                Text(stringResource(AYMR.strings.sync_v3_recovery_restart_notice))
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = valid && !working,
                            onClick = {
                                if (!reviewCurrent(decision) || busy || handlingCallback) return@TextButton
                                confirmation = null
                                perform(allowed = { reviewCurrent(decision) }) {
                                    when (decision.action) {
                                        AccountAction.DISCONNECT -> {
                                            LibrarySyncV3Platform.runtime()?.detach()?.join()
                                            withContext(Dispatchers.IO) { account.disconnect() }
                                        }
                                        AccountAction.REPLACE -> account.replaceInstallation()
                                        AccountAction.REVOKE -> {
                                            revokeInstallationAndDetach(
                                                account = account,
                                                target = requireNotNull(decision.installation),
                                                detach = { LibrarySyncV3Platform.runtime()?.detach()?.join() },
                                            )
                                        }
                                        AccountAction.RETAIN -> try {
                                            LibrarySyncV3Platform.reviewRecovery(this@LatteSyncSignInActivity)
                                        } catch (error: CancellationException) {
                                            throw error
                                        } catch (error: LatteSyncFailure) {
                                            throw error
                                        } catch (error: Exception) {
                                            this@LatteSyncSignInActivity.logcat(LogPriority.ERROR, error) {
                                                "Recovery review failed"
                                            }
                                            recoveryFailed = true
                                        }
                                    }
                                }
                            },
                        ) { Text(stringResource(action)) }
                    },
                    dismissButton = {
                        TextButton(enabled = !working, onClick = { confirmation = null }) {
                            Text(stringResource(if (valid) MR.strings.action_cancel else MR.strings.action_close))
                        }
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleCallback(intent)
    }

    private fun launchOAuthCustomTab(uri: Uri) {
        val customTabIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            val extras = Bundle().apply { putBinder(EXTRA_CUSTOM_TABS_SESSION, null) }
            putExtras(extras)
            putExtra(EXTRA_CUSTOM_TABS_TITLE_VISIBILITY, CUSTOM_TABS_SHOW_TITLE)
            putExtra(EXTRA_CUSTOM_TABS_SHARE_STATE, CUSTOM_TABS_SHARE_STATE_OFF)
            resolveCustomTabsPackage(uri)?.let(::setPackage)
        }
        try {
            startActivity(customTabIntent)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        }
    }

    private fun resolveCustomTabsPackage(uri: Uri): String? {
        val defaultBrowser = packageManager
            .resolveActivity(Intent(Intent.ACTION_VIEW, uri), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo
            ?.packageName
        val serviceIntent = Intent(ACTION_CUSTOM_TABS_CONNECTION)
        val providers = packageManager.queryIntentServices(serviceIntent, 0)
            .mapNotNull { it.serviceInfo?.packageName }
        return when {
            defaultBrowser != null && defaultBrowser in providers -> defaultBrowser
            else -> providers.firstOrNull()
        }
    }

    private fun handleCallback(intent: Intent) {
        val callback = intent.data ?: return
        intent.data = null
        val account = LibrarySyncV3Platform.account ?: return
        handlingCallback = true
        lifecycleScope.launch {
            try {
                runCatching { account.finishSignIn(callback) }.onFailure(account::actionFailed)
            } finally {
                handlingCallback = false
            }
        }
    }
}

private fun parseIsoTimestampMillis(value: String?): Long? =
    value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
