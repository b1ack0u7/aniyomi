package eu.kanade.domain.sync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Process
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.preference.PreferenceManager
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.backup.cloud.SharedSettingsPolicy
import eu.kanade.tachiyomi.data.backup.models.isPortableBackupPreference
import eu.kanade.tachiyomi.sync.v3.LatteCloudBackupService
import eu.kanade.tachiyomi.sync.v3.LatteReconnectBackoff
import eu.kanade.tachiyomi.sync.v3.LatteRecoveryVolume
import eu.kanade.tachiyomi.sync.v3.LatteSyncAccount
import eu.kanade.tachiyomi.sync.v3.LatteSyncConfiguration
import eu.kanade.tachiyomi.sync.v3.LatteSyncFailure
import eu.kanade.tachiyomi.sync.v3.LatteSyncSignInActivity
import eu.kanade.tachiyomi.util.system.NetworkState
import eu.kanade.tachiyomi.util.system.activeNetworkState
import eu.kanade.tachiyomi.util.system.networkStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.domain.extensionstore.anime.interactor.GetAnimeExtensionStore
import mihon.domain.extensionstore.manga.interactor.GetMangaExtensionStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext

private const val SETTINGS_CHANGE_DEBOUNCE_MS = 500L

internal data class SyncNetworkTransition(
    val onlineChanged: Boolean,
    val networkSwitched: Boolean,
) {
    val requiresReset: Boolean get() = onlineChanged || networkSwitched
}

internal fun classifySyncNetworkTransition(
    previous: NetworkState,
    next: NetworkState,
): SyncNetworkTransition {
    val onlineChanged = previous.isOnline != next.isOnline
    val networkSwitched = !onlineChanged &&
        previous.isOnline &&
        next.isOnline &&
        previous.networkHandle != null &&
        next.networkHandle != null &&
        previous.networkHandle != next.networkHandle
    return SyncNetworkTransition(onlineChanged = onlineChanged, networkSwitched = networkSwitched)
}

private data class ReconnectTrigger(
    val foreground: Boolean,
    val online: Boolean,
    val networkSwitchGeneration: Long,
    val recoverable: Boolean,
)

internal object LibrarySyncV3Platform {
    private val config by lazy { LatteSyncConfiguration.parse(BuildConfig.LIBRARY_SYNC_V3_CONFIG) }
    val available: Boolean get() = config != null
    var account: LatteSyncAccount? = null
        private set
    private var runtime: LibrarySyncRuntime? = null
    private var volume: LatteRecoveryVolume? = null
    private var namespace: String? = null
    private val cacheCleanupStarted = AtomicBoolean(false)
    private val cacheCleanupDone = CompletableDeferred<Unit>()

    fun privateStoreName(default: String): String = namespace?.let { "$it-$default" } ?: default
    fun preferences(
        context: Context,
    ): SharedPreferences? = namespace?.let { context.getSharedPreferences(it, Context.MODE_PRIVATE) }
    val hasArchivedImport: Boolean get() = volume?.hasImport == true
    fun archivedImport(): ByteArray = requireNotNull(volume).readImport()

    suspend fun reviewRecovery(context: Context) {
        val selected = requireNotNull(account)
        val target = requireNotNull(selected.recoveryTarget)
        val active = requireNotNull(runtime)
        val currentVolume = requireNotNull(volume)
        reviewRecovery(
            ioDispatcher = Dispatchers.IO,
            hasProtectedDrafts = active::hasProtectedServerRecoveryDrafts,
            clearPendingCaches = { LatteCloudBackupService.clearPendingCaches(context) },
            archiveAndSelect = { currentVolume.archiveAndSelect(target) },
            fenceForProfileSwitch = active::fenceForProfileSwitch,
            acceptRecovery = { selected.acceptRecovery(target) },
            finishAndRestart = {
                (context as? Activity)?.finishAffinity()
                Process.killProcess(Process.myPid())
            },
        )
    }

    internal suspend fun reviewRecovery(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        hasProtectedDrafts: suspend () -> Boolean,
        clearPendingCaches: () -> Unit,
        archiveAndSelect: suspend () -> Unit,
        fenceForProfileSwitch: () -> Unit,
        acceptRecovery: () -> Unit,
        finishAndRestart: () -> Unit,
    ) {
        try {
            withContext(ioDispatcher) {
                if (hasProtectedDrafts()) throw LatteSyncFailure("protected-drafts-pending")
                clearPendingCaches()
                archiveAndSelect()
                fenceForProfileSwitch()
                acceptRecovery()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logcat(LogPriority.ERROR, error) { "Recovery review failed" }
            throw error
        }
        finishAndRestart()
    }

    fun runtime(): LibrarySyncRuntime? = runtime

    fun prepare(application: Application) {
        val configured = config ?: return
        // Recovery volume and namespace must be resolved synchronously before DI initializes database/store names.
        volume = LatteRecoveryVolume(application, configured.namespace)
        namespace = volume?.suffix?.let { "${configured.namespace}-$it" }
        account = LatteSyncAccount(application, configured)
        scheduleStartupCacheCleanup(application)
    }

    internal suspend fun awaitStartupCacheCleanup() {
        if (cacheCleanupStarted.get()) {
            cacheCleanupDone.await()
        }
    }

    private fun scheduleStartupCacheCleanup(application: Application) {
        if (!cacheCleanupStarted.compareAndSet(false, true)) return
        Dispatchers.IO.dispatch(
            EmptyCoroutineContext,
            Runnable {
                try {
                    cleanupStartupCacheDirectory(application.cacheDir)
                } finally {
                    cacheCleanupDone.complete(Unit)
                }
            },
        )
    }

    internal fun cleanupStartupCacheDirectory(cacheDir: File) {
        File(cacheDir, "latte-sync-v3-snapshots").deleteRecursively()
        cacheDir.listFiles()?.filter { it.name.startsWith("latte-backup-read-") }?.forEach { it.delete() }
    }

    fun start(application: Application, scope: CoroutineScope) {
        val selected = account ?: return
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        val initialNetwork = application.activeNetworkState()
        val online = MutableStateFlow(initialNetwork.isOnline)
        val networkSwitchGeneration = MutableStateFlow(0L)
        val directory = File(application.noBackupFilesDir, namespace ?: selected.config.namespace)
        check(directory.isDirectory || directory.mkdirs())
        val instance = LibrarySyncRuntime(
            scope,
            Injekt.get(),
            Injekt.get(),
            Injekt.get(),
            Injekt.get(),
            directory,
            isForeground = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            isOnline = { online.value },
            onRemoteMaterialized = LibrarySyncPlatform::notifyRemoteMaterialized,
        )
        runtime = instance
        val foreground = MutableStateFlow(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                foreground.value = true
                instance.onForegroundChanged(true)
            }
            override fun onStop(owner: LifecycleOwner) {
                foreground.value = false
                instance.onForegroundChanged(false)
                selected.evictIdleConnections(includeActiveConnection = false)
            }
        })
        scope.launch(Dispatchers.IO) {
            var previousNetwork = initialNetwork
            application.networkStateFlow().collect { next ->
                val transition = classifySyncNetworkTransition(previousNetwork, next)
                previousNetwork = next
                online.value = next.isOnline
                if (transition.requiresReset) {
                    selected.resetConnections(includeActiveConnection = false, cancelLongPoll = true)
                    instance.onNetworkChanged(next.isOnline, networkSwitched = transition.networkSwitched)
                    if (next.isOnline && transition.networkSwitched) {
                        networkSwitchGeneration.update { it + 1L }
                    }
                }
            }
        }
        observeLocalSettingsChanges(application, scope, instance)
        scope.launch(Dispatchers.IO) {
            selected.preload()
            val backoff = LatteReconnectBackoff()
            var wasOnline = online.value
            var lastNetworkSwitch = networkSwitchGeneration.value
            combine(
                foreground,
                online,
                networkSwitchGeneration,
                selected.connection,
                selected.status,
            ) { isFg, isNet, netSwitch, conn, _ ->
                ReconnectTrigger(isFg, isNet, netSwitch, conn == null && selected.canAutomaticallyReconnect)
            }.distinctUntilChanged().collectLatest { (isFg, isNet, netSwitch, recoverable) ->
                val switchedOnline = netSwitch != lastNetworkSwitch && isNet
                if ((!wasOnline && isNet) || switchedOnline) {
                    backoff.onNetworkOnline()
                }
                wasOnline = isNet
                lastNetworkSwitch = netSwitch
                val eligible = isFg && isNet
                if (!recoverable) {
                    backoff.canAttempt(android.os.SystemClock.elapsedRealtime(), eligible, recoverable = false)
                    return@collectLatest
                }
                if (!eligible) {
                    backoff.canAttempt(android.os.SystemClock.elapsedRealtime(), eligible = false, recoverable = true)
                    return@collectLatest
                }
                while (true) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (backoff.canAttempt(now, eligible = true, recoverable = selected.canAutomaticallyReconnect)) {
                        val result = runCatching { selected.reconnectAutomatically() }.onFailure {
                            if (it is CancellationException) throw it
                        }
                        val after = android.os.SystemClock.elapsedRealtime()
                        if (selected.connection.value != null || !selected.canAutomaticallyReconnect) {
                            backoff.canAttempt(after, eligible = true, recoverable = false)
                            break
                        }
                        backoff.attempted(
                            after,
                            (result.exceptionOrNull() as? LatteSyncFailure)?.retryAfterSeconds,
                        )
                    }
                    val waitMs = backoff.remaining(android.os.SystemClock.elapsedRealtime())
                    if (waitMs > 0L) delay(waitMs) else break
                }
            }
        }

        scope.launch { selected.connection.collect(instance::connect) }
    }

    fun openSignIn(context: Context) {
        if (!available) return
        context.startActivity(Intent(context, LatteSyncSignInActivity::class.java))
    }

    @OptIn(FlowPreview::class)
    private fun observeLocalSettingsChanges(
        application: Application,
        scope: CoroutineScope,
        instance: LibrarySyncRuntime,
    ) {
        val settingsPrefs = preferences(application) ?: PreferenceManager.getDefaultSharedPreferences(application)
        val sharedPrefChanges = callbackFlow {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key != null &&
                    !Preference.isAppState(key) &&
                    isPortableBackupPreference(key) &&
                    SharedSettingsPolicy.allows(key)
                ) {
                    trySend(Unit)
                }
            }
            settingsPrefs.registerOnSharedPreferenceChangeListener(listener)
            awaitClose { settingsPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        val mangaStoreChanges = Injekt.get<GetMangaExtensionStore>().subscribeAll().drop(1).map { Unit }
        val animeStoreChanges = Injekt.get<GetAnimeExtensionStore>().subscribeAll().drop(1).map { Unit }
        scope.launch(Dispatchers.IO) {
            merge(sharedPrefChanges, mangaStoreChanges, animeStoreChanges)
                .debounce(SETTINGS_CHANGE_DEBOUNCE_MS)
                .collect { instance.requestSettingsSync() }
        }
    }
}
