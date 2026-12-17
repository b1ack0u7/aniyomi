package eu.kanade.tachiyomi.extension.manga.api

import android.content.Context
import eu.kanade.tachiyomi.extension.ExtensionFetchResult
import eu.kanade.tachiyomi.extension.StoreListings
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionLoader
import eu.kanade.tachiyomi.extension.sync.ExtensionUpdatesRegistry
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.domain.extensionstore.manga.interactor.GetMangaExtensionStore
import mihon.domain.extensionstore.manga.interactor.UpdateMangaExtensionStore
import mihon.domain.extensionstore.model.ExtensionStore
import mihon.domain.extensionstore.service.ExtensionStoreContentWarningDto
import mihon.domain.extensionstore.service.ExtensionStoreExtensionDto
import mihon.domain.extensionstore.service.ExtensionStoreService
import mihon.domain.extensionstore.service.ExtensionStoreSourceDto
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.time.Instant
import kotlin.time.Duration.Companion.days

internal class MangaExtensionApi(
    private val networkServiceProvider: () -> NetworkHelper = { Injekt.get() },
    private val preferenceStoreProvider: () -> PreferenceStore = { Injekt.get() },
    private val getExtensionStoreProvider: () -> GetMangaExtensionStore = { Injekt.get() },
    private val updateExtensionStoreProvider: () -> UpdateMangaExtensionStore = { Injekt.get() },
    private val extensionStoreServiceProvider: () -> ExtensionStoreService = { Injekt.get() },
    private val jsonProvider: () -> Json = { Injekt.get() },
) {

    private val networkService: NetworkHelper by lazy(networkServiceProvider)
    private val preferenceStore: PreferenceStore by lazy(preferenceStoreProvider)
    private val getExtensionStore: GetMangaExtensionStore by lazy(getExtensionStoreProvider)
    private val updateExtensionStore: UpdateMangaExtensionStore by lazy(updateExtensionStoreProvider)
    private val extensionStoreService: ExtensionStoreService by lazy(extensionStoreServiceProvider)
    private val extensionManager: MangaExtensionManager by injectLazy()
    private val json: Json by lazy(jsonProvider)

    private val lastExtCheck: Preference<Long> by lazy {
        preferenceStore.getLong(Preference.appStateKey("last_ext_check"), 0)
    }

    suspend fun findExtensions(): ExtensionFetchResult<MangaExtension.Available> {
        return withIOContext {
            val stores = getExtensionStore.getAll()
            val results = stores.map { store ->
                async {
                    try {
                        store to Result.success(getExtensions(store))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logcat(LogPriority.ERROR, e) { "Failed to get extensions from ${store.indexUrl}" }
                        store to Result.failure<List<MangaExtension.Available>>(e)
                    }
                }
            }.awaitAll()

            val succeeded = linkedMapOf<String, StoreListings<MangaExtension.Available>>()
            val failed = mutableListOf<ExtensionStore>()
            for ((store, result) in results) {
                result.fold(
                    onSuccess = { extensions ->
                        succeeded[store.indexUrl] = StoreListings(store = store, extensions = extensions)
                    },
                    onFailure = {
                        failed.add(store)
                    },
                )
            }
            ExtensionFetchResult(
                configuredStores = stores,
                succeeded = succeeded,
                failed = failed,
            )
        }
    }

    internal suspend fun getExtensions(store: ExtensionStore): List<MangaExtension.Available> {
        return if (!store.isLegacy) {
            extensionStoreService.fetchMangaExtensions(store).toAvailableExtensions(store)
        } else {
            getLegacyExtensions(store)
        }
    }

    private suspend fun getLegacyExtensions(store: ExtensionStore): List<MangaExtension.Available> {
        val storeBaseUrl = store.indexUrl.removeSuffix("/repo.json").trimEnd('/')
        val response = networkService.client
            .newCall(GET("$storeBaseUrl/index.min.json"))
            .awaitSuccess()

        return with(json) {
            response
                .parseAs<List<ExtensionJsonObject>>()
                .toExtensions(storeBaseUrl, store.indexUrl, store.signingKey)
        }
    }

    suspend fun checkForUpdates(
        context: Context,
        fromAvailableExtensionList: Boolean = false,
    ): List<MangaExtension.Installed>? {
        // Limit checks to once a day at most
        if (fromAvailableExtensionList &&
            Instant.now().toEpochMilli() < lastExtCheck.get() + 1.days.inWholeMilliseconds
        ) {
            return null
        }

        // Update extension store metadata
        val swaps = updateExtensionStore.awaitAll()
        if (swaps.isNotEmpty()) {
            extensionManager.onStoresMigrated(swaps)
        }

        if (!fromAvailableExtensionList) {
            extensionManager.findAvailableExtensions()
            lastExtCheck.set(Instant.now().toEpochMilli())
        }
        val extensionsWithUpdate = extensionManager.getInstalledExtensions().filter { it.hasUpdate }

        ExtensionUpdatesRegistry.notifyIfChanged(context)

        return extensionsWithUpdate
    }

    private fun List<ExtensionStoreExtensionDto>.toAvailableExtensions(
        store: ExtensionStore,
    ): List<MangaExtension.Available> {
        return this
            .filter { it.packageName.isNotBlank() && it.resources.apkUrl.isNotBlank() }
            .filter { it.extractLibVersion() in MangaExtensionLoader.SUPPORTED_LIB_VERSIONS }
            .map {
                val langs = it.sources.map(ExtensionStoreSourceDto::language).toSet()
                MangaExtension.Available(
                    name = it.name.substringAfter("Tachiyomi: "),
                    pkgName = it.packageName,
                    versionName = it.versionName,
                    versionCode = it.versionCode,
                    libVersion = it.extractLibVersion(),
                    lang = langs.singleOrNull() ?: "all",
                    isNsfw = it.contentWarning >= ExtensionStoreContentWarningDto.MIXED,
                    sources = it.sources.map(storeSourceMapper),
                    apkUrl = it.resources.apkUrl,
                    iconUrl = it.resources.iconUrl,
                    repoUrl = store.indexUrl,
                    repoSigningKey = store.signingKey,
                )
            }
    }

    private fun List<ExtensionJsonObject>.toExtensions(
        storeBaseUrl: String,
        storeIndexUrl: String,
        signingKey: String,
    ): List<MangaExtension.Available> {
        return this
            .filter { it.extractLibVersion() in MangaExtensionLoader.SUPPORTED_LIB_VERSIONS }
            .map {
                MangaExtension.Available(
                    name = it.name.substringAfter("Tachiyomi: "),
                    pkgName = it.pkg,
                    versionName = it.version,
                    versionCode = it.code,
                    libVersion = it.extractLibVersion(),
                    lang = it.lang,
                    isNsfw = it.nsfw == 1,
                    sources = it.sources?.map(extensionSourceMapper).orEmpty(),
                    apkUrl = "$storeBaseUrl/apk/${it.apk}",
                    iconUrl = "$storeBaseUrl/icon/${it.pkg}.png",
                    repoUrl = storeIndexUrl,
                    repoSigningKey = signingKey,
                )
            }
    }

    fun getApkUrl(extension: MangaExtension.Available): String {
        return extension.apkUrl
    }

    private fun ExtensionJsonObject.extractLibVersion(): Double {
        return version.substringBeforeLast('.').toDoubleOrNull() ?: 0.0
    }

    private fun ExtensionStoreExtensionDto.extractLibVersion(): Double {
        return extensionLib.toDoubleOrNull()
            ?: versionName.substringBeforeLast('.').toDoubleOrNull()
            ?: 0.0
    }
}

@Serializable
private data class ExtensionJsonObject(
    val name: String,
    val pkg: String,
    val apk: String,
    val lang: String,
    val code: Long,
    val version: String,
    val nsfw: Int,
    val sources: List<ExtensionSourceJsonObject>?,
)

@Serializable
private data class ExtensionSourceJsonObject(
    val id: Long,
    val lang: String,
    val name: String,
    val baseUrl: String,
)

private val storeSourceMapper: (ExtensionStoreSourceDto) -> MangaExtension.Available.MangaSource = {
    MangaExtension.Available.MangaSource(
        id = it.id,
        lang = it.language,
        name = it.name,
        baseUrl = it.homeUrl,
    )
}

private val extensionSourceMapper: (ExtensionSourceJsonObject) -> MangaExtension.Available.MangaSource = {
    MangaExtension.Available.MangaSource(
        id = it.id,
        lang = it.lang,
        name = it.name,
        baseUrl = it.baseUrl,
    )
}
