package eu.kanade.tachiyomi.data.backup.create.creators

import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.backupExtensionStoreMapper
import mihon.domain.extensionstore.manga.interactor.GetMangaExtensionStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class MangaExtensionStoreBackupCreator(
    private val getMangaExtensionStores: GetMangaExtensionStore = Injekt.get(),
) {

    suspend operator fun invoke(): List<BackupExtensionStore> {
        return getMangaExtensionStores.getAll()
            .map(backupExtensionStoreMapper)
    }
}
