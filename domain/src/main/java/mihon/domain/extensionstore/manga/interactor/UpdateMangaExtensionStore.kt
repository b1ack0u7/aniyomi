package mihon.domain.extensionstore.manga.interactor

import mihon.domain.extensionstore.manga.repository.MangaExtensionStoreRepository

class UpdateMangaExtensionStore(
    private val repository: MangaExtensionStoreRepository,
) {
    suspend fun awaitAll(): Map<String, String> = repository.refreshAll()
}
