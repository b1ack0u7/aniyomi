package eu.kanade.tachiyomi.data.backup.restore.restorers

import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import mihon.domain.extensionstore.model.ExtensionStore
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class MangaExtensionStoreRestorer(
    private val mangaHandler: MangaDatabaseHandler = Injekt.get(),
) {

    suspend operator fun invoke(
        backupStore: BackupExtensionStore,
        reviewed: Boolean = false,
    ) {
        val normalized = backupStore.normalized()
        mangaHandler.await(inTransaction = true) {
            val existing = extension_storeQueries.getOne(normalized.indexUrl, ::mapExtensionStore)
                .executeAsOneOrNull()
            if (
                existing != null &&
                !ExtensionStore.signingKeysMatch(existing.signingKey, normalized.signingKey) &&
                !ExtensionStore.isPlaceholderSigningKey(existing.signingKey)
            ) {
                error("Already Exists with different signing key fingerprint")
            }
            extension_storeQueries.upsert(
                indexUrl = normalized.indexUrl,
                name = normalized.name,
                badgeLabel = normalized.badgeLabel ?: normalized.name,
                signingKey = normalized.signingKey,
                contactWebsite = normalized.contactWebsite,
                contactDiscord = normalized.contactDiscord,
                isLegacy = normalized.isLegacy ?: true,
                extensionListUrl = normalized.extensionListUrl,
                iconUrl = normalized.iconUrl,
            )
        }
    }

    private fun mapExtensionStore(
        indexUrl: String,
        name: String,
        badgeLabel: String,
        signingKey: String,
        contactWebsite: String,
        contactDiscord: String?,
        isLegacy: Boolean,
        extensionListUrl: String?,
        iconUrl: String?,
    ): ExtensionStore = ExtensionStore(
        indexUrl = indexUrl,
        name = name,
        badgeLabel = badgeLabel,
        signingKey = signingKey,
        contact = ExtensionStore.Contact(
            website = contactWebsite,
            discord = contactDiscord,
        ),
        isLegacy = isLegacy,
        extensionListUrl = extensionListUrl,
        iconUrl = iconUrl,
    )
}
