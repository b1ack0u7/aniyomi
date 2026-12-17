package mihon.domain.extensionstore.anime.interactor

import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository

class UpdateAnimeExtensionStore(
    private val repository: AnimeExtensionStoreRepository,
) {
    suspend fun awaitAll(): Map<String, String> = repository.refreshAll()
}
