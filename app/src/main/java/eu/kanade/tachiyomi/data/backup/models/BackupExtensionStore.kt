package eu.kanade.tachiyomi.data.backup.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import mihon.domain.extensionstore.model.ExtensionStore

@Serializable
data class BackupExtensionStore(
    @ProtoNumber(1) val indexUrl: String,
    @ProtoNumber(2) val name: String,
    @ProtoNumber(3) val badgeLabel: String? = null,
    @ProtoNumber(4) val contactWebsite: String,
    @ProtoNumber(5) val signingKey: String,
    @ProtoNumber(6) val contactDiscord: String? = null,
    @ProtoNumber(7) val isLegacy: Boolean? = null,
    @ProtoNumber(8) val extensionListUrl: String? = null,
    @ProtoNumber(9) val iconUrl: String? = null,
) {
    fun normalized(): BackupExtensionStore {
        val normalizedIsLegacy = isLegacy ?: true
        val normalizedIndexUrl = if (isLegacy == null && !hasKnownStoreSuffix(indexUrl)) {
            "${indexUrl.trimEnd('/')}/repo.json"
        } else {
            indexUrl
        }
        val normalizedBadgeLabel = badgeLabel?.ifBlank { null } ?: name
        return copy(
            indexUrl = normalizedIndexUrl,
            badgeLabel = normalizedBadgeLabel,
            contactDiscord = contactDiscord?.ifBlank { null },
            isLegacy = normalizedIsLegacy,
            extensionListUrl = extensionListUrl?.ifBlank { null },
            iconUrl = iconUrl?.ifBlank { null },
        )
    }

    companion object {
        private val KNOWN_STORE_SUFFIXES = listOf(
            "/repo.json",
            "/index.min.json",
            "/index.json",
            "/index.pb",
        )

        private fun hasKnownStoreSuffix(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#')
            return KNOWN_STORE_SUFFIXES.any { path.endsWith(it, ignoreCase = true) }
        }
    }
}

val backupExtensionStoreMapper = { store: ExtensionStore ->
    BackupExtensionStore(
        indexUrl = store.indexUrl,
        name = store.name,
        badgeLabel = store.badgeLabel,
        contactWebsite = store.contact.website,
        signingKey = store.signingKey,
        contactDiscord = store.contact.discord?.ifBlank { null },
        isLegacy = store.isLegacy,
        extensionListUrl = store.extensionListUrl?.ifBlank { null },
        iconUrl = store.iconUrl?.ifBlank { null },
    )
}
