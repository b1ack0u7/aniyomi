package eu.kanade.domain.sync

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

internal object LibrarySyncPlatform {
    private val mutableRemoteMaterializations = MutableSharedFlow<Stack>(extraBufferCapacity = 16)
    val remoteMaterializations: SharedFlow<Stack> = mutableRemoteMaterializations.asSharedFlow()

    val available: Boolean get() = LibrarySyncV3Platform.available
    fun runtime(): LibrarySyncRuntime? = LibrarySyncV3Platform.runtime()
    fun cloudBackup(): CloudBackupService? = runtime()?.cloudBackup()
    val cloudBackupConfigured: Boolean get() = LibrarySyncV3Platform.available
    fun prepare(application: Application) = LibrarySyncV3Platform.prepare(application)
    fun start(application: Application, scope: CoroutineScope) = LibrarySyncV3Platform.start(application, scope)
    fun openSignIn(context: Context) = LibrarySyncV3Platform.openSignIn(context)
    fun databaseName(default: String): String = LibrarySyncV3Platform.privateStoreName(default)
    fun privateStoreName(default: String): String = LibrarySyncV3Platform.privateStoreName(default)
    fun preferences(context: Context): SharedPreferences? = LibrarySyncV3Platform.preferences(context)
    val hasArchivedEpochImport: Boolean get() = LibrarySyncV3Platform.hasArchivedImport
    suspend fun archivedEpochImport(): ByteArray = LibrarySyncV3Platform.archivedImport()

    internal fun notifyRemoteMaterialized(stack: Stack) {
        mutableRemoteMaterializations.tryEmit(stack)
    }
}
