package mihon.domain.extensionstore.service

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.protobuf.ProtoNumber
import mihon.domain.extensionstore.model.ExtensionStore

/**
 * Shared envelope metadata for v2 extension stores (`index.pb` / `index.json`).
 *
 * Intentionally omits tag 101 (`extensionList`) so metadata fetches succeed for both
 * Manga and Anime stores despite their divergent tag 8/9 wire types inside `Extension`.
 */
@Serializable
data class ExtensionStoreMetadataDto(
    @ProtoNumber(1) val name: String = "",
    @ProtoNumber(2) val badgeLabel: String = "",
    @ProtoNumber(3) val signingKey: String = "",
    @ProtoNumber(4) val contact: ExtensionStoreContactDto? = null,
    @ProtoNumber(5) val iconUrl: String? = null,
    @ProtoNumber(102) val extensionListUrl: String? = null,
) {
    fun toExtensionStore(indexUrl: String): ExtensionStore {
        val trimmedName = name.trim()
        val trimmedBadge = badgeLabel.trim().ifEmpty { trimmedName }
        return ExtensionStore(
            indexUrl = indexUrl,
            name = trimmedName,
            badgeLabel = trimmedBadge,
            signingKey = signingKey.trim(),
            contact = ExtensionStore.Contact(
                website = contact?.website?.trim().orEmpty(),
                discord = contact?.discord?.trim()?.takeIf { it.isNotEmpty() },
            ),
            isLegacy = false,
            extensionListUrl = extensionListUrl?.trim()?.takeIf { it.isNotEmpty() },
            iconUrl = iconUrl?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}

@Serializable
data class ExtensionStoreDto(
    @ProtoNumber(1) val name: String = "",
    @ProtoNumber(2) val badgeLabel: String = "",
    @ProtoNumber(3) val signingKey: String = "",
    @ProtoNumber(4) val contact: ExtensionStoreContactDto? = null,
    @ProtoNumber(5) val iconUrl: String? = null,
    @ProtoNumber(101) val extensionList: ExtensionStoreListDto? = null,
    @ProtoNumber(102) val extensionListUrl: String? = null,
)

@Serializable
data class AnimeExtensionStoreDto(
    @ProtoNumber(1) val name: String = "",
    @ProtoNumber(2) val badgeLabel: String = "",
    @ProtoNumber(3) val signingKey: String = "",
    @ProtoNumber(4) val contact: ExtensionStoreContactDto? = null,
    @ProtoNumber(5) val iconUrl: String? = null,
    @ProtoNumber(101) val extensionList: AnimeExtensionStoreListDto? = null,
    @ProtoNumber(102) val extensionListUrl: String? = null,
)

@Serializable
data class ExtensionStoreContactDto(
    @ProtoNumber(1) val website: String = "",
    @ProtoNumber(2) val discord: String? = null,
)

@Serializable
data class ExtensionStoreListDto(
    @ProtoNumber(1) val extensions: List<ExtensionStoreExtensionDto> = emptyList(),
)

@Serializable
data class ExtensionStoreExtensionDto(
    @ProtoNumber(1) val name: String = "",
    @ProtoNumber(2) val packageName: String = "",
    @ProtoNumber(3) val resources: ExtensionStoreResourcesDto = ExtensionStoreResourcesDto(),
    @ProtoNumber(4) val extensionLib: String = "",
    @ProtoNumber(5) val versionCode: Long = 0,
    @ProtoNumber(6) val versionName: String = "",
    @ProtoNumber(7) val contentWarning: ExtensionStoreContentWarningDto = ExtensionStoreContentWarningDto.UNSPECIFIED,
    @ProtoNumber(8) val sources: List<ExtensionStoreSourceDto> = emptyList(),
)

@Serializable
data class AnimeExtensionStoreListDto(
    @ProtoNumber(1) val extensions: List<AnimeExtensionStoreExtensionDto> = emptyList(),
)

/**
 * Anime v2 extension wire schema (live-verified against Yuzono and Secozzi):
 * tag 8 is `isTorrent` (varint bool) and tag 9 is `sources`.
 */
@Serializable
data class AnimeExtensionStoreExtensionDto(
    @ProtoNumber(1) val name: String = "",
    @ProtoNumber(2) val packageName: String = "",
    @ProtoNumber(3) val resources: ExtensionStoreResourcesDto = ExtensionStoreResourcesDto(),
    @ProtoNumber(4) val extensionLib: String = "",
    @ProtoNumber(5) val versionCode: Long = 0,
    @ProtoNumber(6) val versionName: String = "",
    @ProtoNumber(7) val contentWarning: ExtensionStoreContentWarningDto = ExtensionStoreContentWarningDto.UNSPECIFIED,
    @ProtoNumber(8) val isTorrent: Boolean = false,
    @ProtoNumber(9) val sources: List<ExtensionStoreSourceDto> = emptyList(),
)

@Serializable
data class ExtensionStoreResourcesDto(
    @ProtoNumber(1) val apkUrl: String = "",
    @ProtoNumber(2) val iconUrl: String = "",
)

@Serializable
data class ExtensionStoreSourceDto(
    @ProtoNumber(1) val id: Long = 0,
    @ProtoNumber(2) val name: String = "",
    @ProtoNumber(3) val language: String = "",
    @ProtoNumber(4) val homeUrl: String = "",
    @ProtoNumber(5) val mirrorUrls: List<String> = emptyList(),
    @ProtoNumber(7) val message: String? = null,
)

@Serializable
enum class ExtensionStoreContentWarningDto {
    @ProtoNumber(0)
    @JsonNames("CONTENT_WARNING_UNSPECIFIED")
    UNSPECIFIED,

    @ProtoNumber(1)
    @JsonNames("CONTENT_WARNING_SAFE")
    SAFE,

    @ProtoNumber(2)
    @JsonNames("CONTENT_WARNING_MIXED")
    MIXED,

    @ProtoNumber(3)
    @JsonNames("CONTENT_WARNING_NSFW")
    NSFW,
}

/**
 * Legacy `repo.json` envelope. `meta`, `meta.name`, and `meta.signingKeyFingerprint` have no
 * defaults so v2 `index.json` documents cannot decode as legacy repos.
 */
@Serializable
data class NetworkLegacyExtensionRepo(
    @SerialName("index_v2")
    val indexV2: String? = null,
    val meta: Meta,
) {
    @Serializable
    data class Meta(
        val name: String,
        val shortName: String? = null,
        val website: String = "",
        val signingKeyFingerprint: String,
    )

    fun toExtensionStore(indexUrl: String): ExtensionStore {
        val trimmedName = meta.name.trim()
        val trimmedBadge = meta.shortName?.trim()?.takeIf { it.isNotEmpty() } ?: trimmedName
        return ExtensionStore(
            indexUrl = indexUrl,
            name = trimmedName,
            badgeLabel = trimmedBadge,
            signingKey = meta.signingKeyFingerprint.trim(),
            contact = ExtensionStore.Contact(
                website = meta.website.trim(),
                discord = null,
            ),
            isLegacy = true,
            extensionListUrl = null,
            iconUrl = null,
        )
    }
}
