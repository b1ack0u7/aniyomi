package aniyomi.domain.sync.causal

import kotlinx.serialization.Serializable

@Serializable
data class MigrationTransferPair(
    val sourceItemUrl: String,
    val destinationItemUrl: String,
    val sourceBaseline: String,
    val destinationBaseline: String,
)

@Serializable
data class MigrationTransferManifest(
    val migrationId: String,
    val dataEpoch: String,
    val source: MigrationLocator,
    val destination: MigrationLocator,
    val replacesSource: Boolean,
    val pairs: List<MigrationTransferPair>,
)

data class ConfirmedMigrationTransfer(
    val manifest: MigrationTransferManifest,
    val revision: Long,
    val digest: String,
    val retired: Boolean = false,
    val commitRevision: Long = revision,
    val statusRevision: Long = revision,
)

/** Separate from the event cursor: remote identity links are committed atomically after all pages arrive. */
interface MigrationTransferPersistence {
    suspend fun prepareMigrationTransferContext(context: String, isCurrent: () -> Boolean) = Unit
    suspend fun completeMigrationTransferContext(isCurrent: () -> Boolean) = Unit
    suspend fun retryRejectedMigrationTransfer(migrationId: String, isCurrent: () -> Boolean): Unit =
        error("Migration publication retry is unavailable")
    suspend fun pendingMigrationRetirements(
        limit: Int,
        isCurrent: () -> Boolean,
    ): List<ConfirmedMigrationTransfer> = emptyList()
    suspend fun confirmMigrationRetirement(confirmed: ConfirmedMigrationTransfer, isCurrent: () -> Boolean) = Unit
    suspend fun isMigrationTransferPublicationEnabled(migrationId: String, isCurrent: () -> Boolean): Boolean = true
    suspend fun pendingMigrationTransfers(limit: Int, isCurrent: () -> Boolean): List<MigrationTransferManifest>
    suspend fun confirmMigrationTransfer(confirmed: ConfirmedMigrationTransfer, isCurrent: () -> Boolean)
    suspend fun rejectMigrationTransfer(migrationId: String, code: String, isCurrent: () -> Boolean)
    suspend fun migrationTransferRevision(isCurrent: () -> Boolean): Long
    suspend fun applyMigrationTransfers(
        expectedRevision: Long,
        throughRevision: Long,
        transfers: List<ConfirmedMigrationTransfer>,
        isCurrent: () -> Boolean,
    )
}
