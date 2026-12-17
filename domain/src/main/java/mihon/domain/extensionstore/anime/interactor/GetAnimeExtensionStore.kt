package mihon.domain.extensionstore.anime.interactor

import kotlinx.coroutines.flow.Flow
import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository
import mihon.domain.extensionstore.model.ExtensionStore

class GetAnimeExtensionStore(
    private val repository: AnimeExtensionStoreRepository,
) {
    fun subscribeAll(): Flow<List<ExtensionStore>> = repository.subscribeAll()

    suspend fun getAll(): List<ExtensionStore> = repository.getAll()

    suspend fun get(indexUrl: String): ExtensionStore? = repository.getStore(indexUrl)
}
