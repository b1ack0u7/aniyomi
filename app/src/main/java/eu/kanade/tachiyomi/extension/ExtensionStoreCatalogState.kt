package eu.kanade.tachiyomi.extension

import mihon.domain.extensionstore.model.ExtensionStore

/**
 * Thread-confined state machine for extension store listings and scoped `isObsolete` evaluation.
 * Callers must hold `loadMutex` for every read or mutation.
 */
internal class ExtensionStoreCatalogState<A>(
    private val pkgNameOf: (A) -> String,
    private val signingKeyOf: (A) -> String,
    private val versionCodeOf: (A) -> Long,
    private val libVersionOf: (A) -> Double,
    private val repoUrlOf: (A) -> String,
    private val withRepoUrl: (A, String) -> A,
) {
    private val cachedListingsByStore: MutableMap<String, StoreListings<A>> = linkedMapOf()
    private val verifiedStoreUrls: MutableSet<String> = linkedSetOf()
    private val failedStoreUrls: MutableSet<String> = linkedSetOf()
    private var lastConfiguredStores: List<ExtensionStore> = emptyList()
    private var hasObservedStores: Boolean = false

    var availableCandidates: List<A> = emptyList()
        private set

    val configuredStores: List<ExtensionStore>
        get() = lastConfiguredStores

    fun onStoresMigrated(swaps: Map<String, String>) {
        if (swaps.isEmpty()) return
        for ((oldUrl, newUrl) in swaps) {
            if (oldUrl == newUrl) continue
            carryForwardStoreState(oldUrl, newUrl, newStore = null)
        }
        rebuildAvailableCandidates()
    }

    fun onStoresChanged(stores: List<ExtensionStore>) {
        hasObservedStores = true
        reconcileConfiguredStores(stores)
        rebuildAvailableCandidates()
    }

    fun applyFetchResult(
        result: ExtensionFetchResult<A>,
        currentStores: List<ExtensionStore>? = null,
    ) {
        val activeStores = currentStores
            ?: if (hasObservedStores) lastConfiguredStores else result.configuredStores
        reconcileConfiguredStores(activeStores)

        val activeUrls = activeStores.mapTo(HashSet()) { it.indexUrl }
        for ((url, listings) in result.succeeded) {
            if (url in activeUrls) {
                cachedListingsByStore[url] = listings
                verifiedStoreUrls.add(url)
                failedStoreUrls.remove(url)
            }
        }
        for (failedStore in result.failed) {
            if (failedStore.indexUrl in activeUrls) {
                failedStoreUrls.add(failedStore.indexUrl)
            }
        }
        rebuildAvailableCandidates()
    }

    fun computeIsObsolete(
        previousIsObsolete: Boolean,
        signatureHashes: Set<String>,
        hasMatchingListing: Boolean,
    ): Boolean {
        if (lastConfiguredStores.isEmpty() || verifiedStoreUrls.isEmpty()) {
            return false
        }
        if (hasMatchingListing) {
            return false
        }
        val normalizedHashes = signatureHashes.mapTo(HashSet()) { ExtensionStore.normalizeSigningKey(it) }
        val relevantStores = lastConfiguredStores.filter { store ->
            ExtensionStore.normalizeSigningKey(store.signingKey) in normalizedHashes
        }.ifEmpty { lastConfiguredStores }

        val anyUnverifiedOrFailed = relevantStores.any { store ->
            store.indexUrl !in verifiedStoreUrls || store.indexUrl in failedStoreUrls
        }
        return if (anyUnverifiedOrFailed) previousIsObsolete else true
    }

    fun findMatchingCandidate(pkgName: String, signatureHashes: Set<String>): A? {
        if (signatureHashes.isEmpty()) return null
        return availableCandidates.firstOrNull { candidate ->
            pkgNameOf(candidate) == pkgName &&
                signingKeyOf(candidate).isNotBlank() &&
                signatureHashes.any { sig -> ExtensionStore.signingKeysMatch(sig, signingKeyOf(candidate)) }
        }
    }

    fun findMatchingStore(
        matchingCandidate: A?,
        signatureHashes: Set<String>,
    ): ExtensionStore? {
        if (matchingCandidate != null) {
            val url = repoUrlOf(matchingCandidate)
            lastConfiguredStores.firstOrNull { it.indexUrl == url }?.let { return it }
        }
        if (signatureHashes.isEmpty()) return null
        return lastConfiguredStores.firstOrNull { store ->
            !ExtensionStore.isPlaceholderSigningKey(store.signingKey) &&
                signatureHashes.any { sig -> ExtensionStore.signingKeysMatch(sig, store.signingKey) }
        }
    }

    private fun reconcileConfiguredStores(stores: List<ExtensionStore>) {
        val newByUrl = stores.associateBy { it.indexUrl }
        val oldByUrl = lastConfiguredStores.associateBy { it.indexUrl }

        val removedStores = oldByUrl.values.filter { it.indexUrl !in newByUrl }
        val addedStores = newByUrl.values.filter { it.indexUrl !in oldByUrl }

        for (added in addedStores) {
            if (added.indexUrl in cachedListingsByStore) continue
            if (ExtensionStore.isPlaceholderSigningKey(added.signingKey)) continue
            val matchingOld = removedStores.firstOrNull { old ->
                !ExtensionStore.isPlaceholderSigningKey(old.signingKey) &&
                    ExtensionStore.signingKeysMatch(old.signingKey, added.signingKey) &&
                    (old.indexUrl in cachedListingsByStore || old.indexUrl in verifiedStoreUrls)
            } ?: continue
            carryForwardStoreState(matchingOld.indexUrl, added.indexUrl, newStore = added)
        }

        val activeUrls = newByUrl.keys
        cachedListingsByStore.keys.retainAll(activeUrls)
        verifiedStoreUrls.retainAll(activeUrls)
        failedStoreUrls.retainAll(activeUrls)

        for ((url, store) in newByUrl) {
            val existing = cachedListingsByStore[url]
            if (existing != null && existing.store != store) {
                cachedListingsByStore[url] = existing.copy(store = store)
            }
        }

        lastConfiguredStores = stores
    }

    private fun carryForwardStoreState(
        oldUrl: String,
        newUrl: String,
        newStore: ExtensionStore?,
    ) {
        val oldListings = cachedListingsByStore.remove(oldUrl)
        if (oldListings != null && newUrl !in cachedListingsByStore) {
            val updatedStore = newStore ?: oldListings.store.copy(indexUrl = newUrl)
            cachedListingsByStore[newUrl] = StoreListings(
                store = updatedStore,
                extensions = oldListings.extensions.map { withRepoUrl(it, newUrl) },
            )
        }
        if (verifiedStoreUrls.remove(oldUrl)) {
            verifiedStoreUrls.add(newUrl)
        }
        if (failedStoreUrls.remove(oldUrl)) {
            failedStoreUrls.add(newUrl)
        }
    }

    private fun rebuildAvailableCandidates() {
        availableCandidates = cachedListingsByStore.values
            .flatMap { it.extensions }
            .groupBy { pkgNameOf(it) to ExtensionStore.normalizeSigningKey(signingKeyOf(it)) }
            .values
            .mapNotNull { group ->
                group.maxWithOrNull(compareBy(versionCodeOf).thenBy(libVersionOf))
            }
    }
}

internal fun hasSignedExtensionUpdate(
    installedVersionCode: Long,
    installedSignatureHashes: Set<String>,
    availableVersionCode: Long,
    availableSigningKey: String,
): Boolean = availableVersionCode > installedVersionCode &&
    availableSigningKey.isNotBlank() &&
    installedSignatureHashes.any { ExtensionStore.signingKeysMatch(it, availableSigningKey) }
