package eu.kanade.tachiyomi.extension

import mihon.domain.extensionstore.model.ExtensionStore

internal data class StoreListings<T>(
    val store: ExtensionStore,
    val extensions: List<T>,
)

internal data class ExtensionFetchResult<T>(
    val configuredStores: List<ExtensionStore>,
    val succeeded: Map<String, StoreListings<T>>,
    val failed: List<ExtensionStore>,
)
