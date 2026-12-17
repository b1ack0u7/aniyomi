package mihon.data.repository.anime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.WhileSubscribed
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository
import mihon.domain.extensionstore.model.ExtensionStore
import mihon.domain.extensionstore.model.ExtensionStoreInsertResult
import mihon.domain.extensionstore.service.ExtensionStoreService
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class AnimeExtensionStoreRepositoryImpl(
    private val handler: AnimeDatabaseHandler,
    private val service: ExtensionStoreService,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AnimeExtensionStoreRepository {

    private val stores = handler.subscribeToList { extension_storeQueries.getAll(::mapExtensionStore) }
        .catch {
            logcat(LogPriority.ERROR, it) { "Failed to query anime extension stores" }
            emit(emptyList())
        }
        .shareIn(
            scope = scope,
            started = SharingStarted.WhileSubscribed(
                stopTimeout = 5.seconds,
                replayExpiration = Duration.ZERO,
            ),
            replay = 1,
        )

    override fun subscribeAll(): Flow<List<ExtensionStore>> = stores

    override suspend fun getAll(): List<ExtensionStore> {
        return handler.awaitList { extension_storeQueries.getAll(::mapExtensionStore) }
    }

    override suspend fun getStore(indexUrl: String): ExtensionStore? {
        return handler.awaitOneOrNull { extension_storeQueries.getOne(indexUrl, ::mapExtensionStore) }
    }

    override fun getCount(): Flow<Int> {
        return handler.subscribeToOne { extension_storeQueries.getCount() }.map { it.toInt() }
    }

    override suspend fun insert(store: ExtensionStore): ExtensionStoreInsertResult {
        return handler.await(inTransaction = true) {
            val existing = extension_storeQueries.getOne(store.indexUrl, ::mapExtensionStore)
                .executeAsOneOrNull()
            if (existing != null) {
                return@await when {
                    ExtensionStore.isPlaceholderSigningKey(existing.signingKey) -> {
                        extension_storeQueries.upsert(
                            indexUrl = store.indexUrl,
                            name = store.name,
                            badgeLabel = store.badgeLabel,
                            signingKey = store.signingKey,
                            contactWebsite = store.contact.website,
                            contactDiscord = store.contact.discord,
                            isLegacy = store.isLegacy,
                            extensionListUrl = store.extensionListUrl,
                            iconUrl = store.iconUrl,
                        )
                        ExtensionStoreInsertResult.Inserted
                    }
                    !ExtensionStore.signingKeysMatch(existing.signingKey, store.signingKey) -> {
                        ExtensionStoreInsertResult.SigningKeyMismatch
                    }
                    else -> ExtensionStoreInsertResult.AlreadyExists
                }
            }
            extension_storeQueries.upsert(
                indexUrl = store.indexUrl,
                name = store.name,
                badgeLabel = store.badgeLabel,
                signingKey = store.signingKey,
                contactWebsite = store.contact.website,
                contactDiscord = store.contact.discord,
                isLegacy = store.isLegacy,
                extensionListUrl = store.extensionListUrl,
                iconUrl = store.iconUrl,
            )
            ExtensionStoreInsertResult.Inserted
        }
    }

    override suspend fun insertFromPreference(indexUrl: String, name: String) {
        val normalizedUrl = if (indexUrl.endsWith("/repo.json")) {
            indexUrl
        } else {
            "${indexUrl.trimEnd('/')}/repo.json"
        }
        upsert(
            ExtensionStore(
                indexUrl = normalizedUrl,
                name = name,
                badgeLabel = name,
                signingKey = ExtensionStore.NO_SIGNING_KEY,
                contact = ExtensionStore.Contact(
                    website = indexUrl,
                    discord = null,
                ),
                isLegacy = true,
                extensionListUrl = null,
                iconUrl = null,
            ),
        )
    }

    override suspend fun upsert(store: ExtensionStore) {
        handler.await {
            extension_storeQueries.upsert(
                indexUrl = store.indexUrl,
                name = store.name,
                badgeLabel = store.badgeLabel,
                signingKey = store.signingKey,
                contactWebsite = store.contact.website,
                contactDiscord = store.contact.discord,
                isLegacy = store.isLegacy,
                extensionListUrl = store.extensionListUrl,
                iconUrl = store.iconUrl,
            )
        }
    }

    override suspend fun refreshAll(): Map<String, String> {
        val currentStores = getAll()
        if (currentStores.isEmpty()) return emptyMap()

        val refreshed = supervisorScope {
            currentStores.map { store ->
                async {
                    service.fetchStore(
                        indexUrl = store.indexUrl,
                        existingSigningKey = store.signingKey,
                        allowLegacy404Fallback = store.isLegacy,
                    )
                        .onFailure {
                            logcat(LogPriority.ERROR, it) {
                                "Failed to refresh anime extension store '${store.name} (${store.indexUrl})'"
                            }
                        }
                        .getOrNull()
                        ?.let { store.indexUrl to it }
                }
            }
                .awaitAll()
                .filterNotNull()
        }
        if (refreshed.isEmpty()) return emptyMap()

        val migratedUrls = mutableMapOf<String, String>()
        handler.await(inTransaction = true) {
            refreshed.forEach { (oldIndexUrl, updatedStore) ->
                if (!extension_storeQueries.contains(oldIndexUrl).executeAsOne()) {
                    return@forEach
                }
                val existingOld = extension_storeQueries.getOne(oldIndexUrl, ::mapExtensionStore)
                    .executeAsOneOrNull()
                    ?: return@forEach

                if (
                    !ExtensionStore.isPlaceholderSigningKey(existingOld.signingKey) &&
                    !ExtensionStore.signingKeysMatch(existingOld.signingKey, updatedStore.signingKey)
                ) {
                    logcat(LogPriority.WARN) {
                        "Rejected anime extension store refresh for '$oldIndexUrl': signing key mismatch"
                    }
                    return@forEach
                }

                if (oldIndexUrl != updatedStore.indexUrl) {
                    val collidingTarget = extension_storeQueries.getOne(updatedStore.indexUrl, ::mapExtensionStore)
                        .executeAsOneOrNull()
                    if (
                        collidingTarget != null &&
                        !ExtensionStore.isPlaceholderSigningKey(collidingTarget.signingKey) &&
                        !ExtensionStore.signingKeysMatch(collidingTarget.signingKey, updatedStore.signingKey)
                    ) {
                        logcat(LogPriority.WARN) {
                            "Rejected anime extension store migration '$oldIndexUrl' -> '${updatedStore.indexUrl}': " +
                                "target URL already exists with a different signing key"
                        }
                        return@forEach
                    }
                }

                extension_storeQueries.upsert(
                    indexUrl = updatedStore.indexUrl,
                    name = updatedStore.name,
                    badgeLabel = updatedStore.badgeLabel,
                    signingKey = updatedStore.signingKey,
                    contactWebsite = updatedStore.contact.website,
                    contactDiscord = updatedStore.contact.discord,
                    isLegacy = updatedStore.isLegacy,
                    extensionListUrl = updatedStore.extensionListUrl,
                    iconUrl = updatedStore.iconUrl,
                )

                if (oldIndexUrl != updatedStore.indexUrl) {
                    extension_storeQueries.delete(oldIndexUrl)
                    migratedUrls[oldIndexUrl] = updatedStore.indexUrl
                }
            }
        }
        return migratedUrls
    }

    override suspend fun delete(indexUrl: String) {
        handler.await { extension_storeQueries.delete(indexUrl) }
    }

    private fun mapExtensionStore(
        indexUrl: String,
        name: String,
        badgeLabel: String,
        signingKey: String,
        contactWebsite: String,
        contactDiscord: String?,
        isLegacy: Boolean,
        extensionListUrl: String?,
        iconUrl: String?,
    ): ExtensionStore = ExtensionStore(
        indexUrl = indexUrl,
        name = name,
        badgeLabel = badgeLabel,
        signingKey = signingKey,
        contact = ExtensionStore.Contact(
            website = contactWebsite,
            discord = contactDiscord,
        ),
        isLegacy = isLegacy,
        extensionListUrl = extensionListUrl,
        iconUrl = iconUrl,
    )
}
