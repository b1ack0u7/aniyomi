package mihon.domain.extensionstore.anime.interactor

import kotlinx.coroutines.flow.Flow
import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository

class GetAnimeExtensionStoreCount(
    private val repository: AnimeExtensionStoreRepository,
) {
    fun subscribe(): Flow<Int> = repository.getCount()
}
