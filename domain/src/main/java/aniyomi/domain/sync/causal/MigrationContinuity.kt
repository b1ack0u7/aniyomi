package aniyomi.domain.sync.causal

import kotlinx.serialization.Serializable

@Serializable
data class MigrationLocator(val sourceId: Long, val url: String, val itemUrl: String? = null)

@Serializable
enum class MigrationContinuityStatus { WAITING_FOR_SERVER, NEEDS_REVIEW, NEEDS_POSITION_REVIEW, WAITING_FOR_CATALOG }

@Serializable
data class MigrationContinuityPair(
    val source: MigrationLocator,
    val destination: MigrationLocator,
    val sourceBaseline: String,
    val destinationBaseline: String,
    val status: MigrationContinuityStatus = MigrationContinuityStatus.WAITING_FOR_SERVER,
    val sourceFieldBaselines: Map<Field, String>? = null,
)

/** A reviewed identity link, independent of the immutable v1 operation journal. */
@Serializable
data class MigrationContinuityManifest(
    val version: Int = 1,
    val migrationId: String,
    val scopeIdentity: String,
    val source: MigrationLocator,
    val destination: MigrationLocator,
    val replacesSource: Boolean,
    val pairs: List<MigrationContinuityPair>,
    val status: MigrationContinuityStatus = MigrationContinuityStatus.WAITING_FOR_SERVER,
    val collectionId: String? = null,
    val baselineVersion: Int = 1,
    val serverRevision: Long? = null,
    val serverRejection: String? = null,
    val followingDisabled: Boolean = false,
    val followingPaused: Boolean = false,
    val serverRetired: Boolean = false,
    val serverValidated: Boolean = true,
)

data class MigrationContinuityResolution(
    val original: MigrationLocator,
    val destination: MigrationLocator,
    val migrations: List<String>,
    val unresolvedItem: Boolean = false,
)

data class MigrationContinuityResult(val applied: Int = 0, val needsReview: Int = 0, val missingCatalog: Int = 0)

fun migrationContinuityScope(stack: Stack, scope: SyncScope?): String = scope?.let {
    identityHash("migration-continuity-v1", it.collectionId, it.dataEpoch, stack.name)
} ?: "legacy:${stack.name}"

data class MigrationPositionReview(
    val migrationId: String,
    val source: MigrationLocator,
    val destination: MigrationLocator,
    val sourcePosition: Long,
    val destinationPosition: Long,
    val sourceBaseline: String,
    val destinationBaseline: String,
)

data class MigrationContinuityAffected(
    val itemIds: Set<String> = emptySet(),
    val editionIds: Set<String> = emptySet(),
    val observedEditionIds: Set<String> = emptySet(),
    val topologyChanged: Boolean = false,
) {
    val isEmpty: Boolean get() = itemIds.isEmpty() && editionIds.isEmpty()
}

fun migrationContinuityIdentity(stack: Stack, locator: MigrationLocator, collectionId: String?): String {
    if (collectionId == null) {
        return identityHash(
            "migration-local-locator-v1",
            stack.name,
            locator.sourceId.toString(),
            locator.url,
            locator.itemUrl.orEmpty(),
        )
    }
    val edition = EditionKey(collectionId, stack, locator.sourceId, locator.url)
    return locator.itemUrl?.let { ItemKey(edition.id, it).id } ?: edition.id
}
