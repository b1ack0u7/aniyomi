package mihon.domain.extensionstore.manga.interactor

import kotlinx.coroutines.flow.Flow
import mihon.domain.extensionstore.manga.repository.MangaExtensionStoreRepository

class GetMangaExtensionStoreCount(
    private val repository: MangaExtensionStoreRepository,
) {
    fun subscribe(): Flow<Int> = repository.getCount()
}
