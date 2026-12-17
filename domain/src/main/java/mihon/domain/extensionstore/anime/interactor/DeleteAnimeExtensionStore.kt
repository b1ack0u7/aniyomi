package mihon.domain.extensionstore.anime.interactor

import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository

class DeleteAnimeExtensionStore(
    private val repository: AnimeExtensionStoreRepository,
) {
    suspend fun await(indexUrl: String) {
        repository.delete(indexUrl)
    }
}
