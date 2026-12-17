package mihon.domain.extensionstore.manga.interactor

import mihon.domain.extensionstore.manga.repository.MangaExtensionStoreRepository

class DeleteMangaExtensionStore(
    private val repository: MangaExtensionStoreRepository,
) {
    suspend fun await(indexUrl: String) {
        repository.delete(indexUrl)
    }
}
