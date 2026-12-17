package mihon.domain.extensionstore.anime.interactor

import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository
import mihon.domain.extensionstore.model.CreateExtensionStoreResult
import mihon.domain.extensionstore.model.ExtensionStoreInsertResult
import mihon.domain.extensionstore.service.ExtensionStoreService

class CreateAnimeExtensionStore(
    private val repository: AnimeExtensionStoreRepository,
    private val service: ExtensionStoreService,
) {
    suspend fun await(indexUrl: String): CreateExtensionStoreResult {
        if (!ExtensionStoreService.isValidStoreUrl(indexUrl)) {
            return CreateExtensionStoreResult.InvalidUrl
        }

        val store = service.fetchStore(indexUrl).getOrElse { error ->
            return CreateExtensionStoreResult.Error(error)
        }

        return when (repository.insert(store)) {
            ExtensionStoreInsertResult.Inserted -> CreateExtensionStoreResult.Success(store)
            ExtensionStoreInsertResult.AlreadyExists -> CreateExtensionStoreResult.StoreAlreadyExists
            ExtensionStoreInsertResult.SigningKeyMismatch -> CreateExtensionStoreResult.SigningKeyMismatch
        }
    }
}
