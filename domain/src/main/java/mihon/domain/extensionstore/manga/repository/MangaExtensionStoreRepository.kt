package mihon.domain.extensionstore.manga.repository

import kotlinx.coroutines.flow.Flow
import mihon.domain.extensionstore.model.ExtensionStore
import mihon.domain.extensionstore.model.ExtensionStoreInsertResult

interface MangaExtensionStoreRepository {

    fun subscribeAll(): Flow<List<ExtensionStore>>

    suspend fun getAll(): List<ExtensionStore>

    suspend fun getStore(indexUrl: String): ExtensionStore?

    fun getCount(): Flow<Int>

    suspend fun insert(store: ExtensionStore): ExtensionStoreInsertResult

    suspend fun insertFromPreference(indexUrl: String, name: String)

    suspend fun upsert(store: ExtensionStore)

    suspend fun refreshAll(): Map<String, String>

    suspend fun delete(indexUrl: String)
}
