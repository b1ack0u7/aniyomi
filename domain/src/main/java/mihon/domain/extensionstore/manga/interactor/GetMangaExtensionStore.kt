package mihon.domain.extensionstore.manga.interactor

import kotlinx.coroutines.flow.Flow
import mihon.domain.extensionstore.manga.repository.MangaExtensionStoreRepository
import mihon.domain.extensionstore.model.ExtensionStore

class GetMangaExtensionStore(
    private val repository: MangaExtensionStoreRepository,
) {
    fun subscribeAll(): Flow<List<ExtensionStore>> = repository.subscribeAll()

    suspend fun getAll(): List<ExtensionStore> = repository.getAll()

    suspend fun get(indexUrl: String): ExtensionStore? = repository.getStore(indexUrl)
}
