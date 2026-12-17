package aniyomi.domain.sync.causal

/** A correspondence is an explicit transfer choice, never an alias between editions. */
data class MigrationPair(val sourceItemId: Long, val destinationItemId: Long)

data class MigrationItem(
    val identity: SecondaryContentIdentity,
    val name: String,
    val number: Double,
    val completed: Boolean,
    val bookmark: Boolean,
    val position: Long,
    val filler: Boolean?,
    val historyUtcMs: Long?,
)

data class MigrationAssociation(val localId: Long, val serviceId: Long, val label: String, val fingerprint: String)

data class MigrationTitle(
    val identity: SecondaryContentIdentity,
    val name: String,
    val favorite: Boolean,
    val dateAddedUtcMs: Long,
    val viewerFlags: Long,
    val itemFlags: Long,
    val items: List<MigrationItem>,
    val categories: Set<Long>,
    val associations: List<MigrationAssociation>,
    val fingerprint: String,
)

data class MigrationSnapshot(
    val stack: Stack,
    val source: MigrationTitle,
    val destination: MigrationTitle,
    val categoryNames: Map<Long, String>,
    val categoryLifetimes: Map<Long, String>,
    val fingerprint: String,
    val previousReceipts: List<String> = emptyList(),
    val legacyHistoryBlocked: Boolean = false,
) {
    fun proposals(): List<MigrationPair> {
        val destinationByNumber = destination.items
            .filter { it.number >= 0 && it.number.isFinite() }
            .groupBy { it.number }
        return source.items
            .filter { it.number >= 0 && it.number.isFinite() }
            .flatMap { old ->
                destinationByNumber[old.number].orEmpty()
                    .map { MigrationPair(old.identity.itemId, it.identity.itemId) }
            }
    }
}

data class MigrationChoices(
    val replace: Boolean,
    val pairs: List<MigrationPair> = emptyList(),
    val categories: Boolean = false,
    val associations: Boolean = false,
    val localDefaults: Boolean = false,
    val history: Boolean = false,
)

data class MigrationPlan(
    val id: String,
    val snapshot: MigrationSnapshot,
    val choices: MigrationChoices,
    val scope: SyncScope?,
    val importPreview: BackupImportPreview?,
    val sourceRecoverableHistory: List<BackupImportHistory> = emptyList(),
)

data class MigrationResult(
    val planId: String,
    val complete: Boolean,
    val replayed: Boolean = false,
    val destination: SecondaryContentIdentity? = null,
)

data class MigrationCatalogItem(
    val url: String,
    val name: String,
    val number: Double,
    val order: Long,
    val uploadedAt: Long,
)

interface MigrationPersistence {
    suspend fun stopFollowingMigration(migrationId: String, isCurrent: () -> Boolean): Unit =
        error("Migration lifecycle is unavailable")

    suspend fun pendingMigrationContinuity(): List<MigrationContinuityManifest> =
        error("Migration continuity is unavailable")

    suspend fun resolveMigrationContinuity(locator: MigrationLocator): MigrationContinuityResolution =
        error("Migration continuity is unavailable")

    suspend fun reconcileMigrationContinuity(isCurrent: () -> Boolean): MigrationContinuityResult =
        error("Migration continuity is unavailable")

    suspend fun previewMigrationPositionReview(migrationId: String, sourceItemUrl: String): MigrationPositionReview =
        error("Migration position review is unavailable")

    suspend fun resolveMigrationPositionReview(
        review: MigrationPositionReview,
        copyPosition: Boolean,
        isCurrent: () -> Boolean,
    ): Unit = error("Migration position review is unavailable")

    suspend fun refreshMigrationCatalog(
        snapshot: MigrationSnapshot,
        items: List<MigrationCatalogItem>,
        isCurrent: () -> Boolean,
    ): Unit = error("Migration catalog refresh is unavailable")

    suspend fun observeMigration(sourceId: Long, destinationId: Long, isCurrent: () -> Boolean): MigrationSnapshot =
        error("Migration observation is unavailable")
    suspend fun planMigration(
        snapshot: MigrationSnapshot,
        choices: MigrationChoices,
        isCurrent: () -> Boolean,
    ): MigrationPlan = error("Migration planning is unavailable")
    suspend fun commitMigration(
        plan: MigrationPlan,
        recoverHistory: Set<String> = emptySet(),
        isCurrent: () -> Boolean,
    ): MigrationResult = error("Migration commit is unavailable")
}

fun MigrationChoices.validate(snapshot: MigrationSnapshot) {
    require(snapshot.source.identity.editionId != snapshot.destination.identity.editionId)
    require(snapshot.source.identity.sourceId != 0L && snapshot.destination.identity.sourceId != 0L) {
        "Local editions are outside migration sync"
    }
    val seenSources = HashSet<Long>(pairs.size * 2)
    val seenDestinations = HashSet<Long>(pairs.size * 2)
    for (pair in pairs) {
        require(seenSources.add(pair.sourceItemId) && seenDestinations.add(pair.destinationItemId)) {
            "Ambiguous correspondence"
        }
    }
    val sourceIds = snapshot.source.items.mapTo(HashSet(snapshot.source.items.size * 2)) { it.identity.itemId }
    val destinationIds =
        snapshot.destination.items.mapTo(HashSet(snapshot.destination.items.size * 2)) { it.identity.itemId }
    for (pair in pairs) {
        require(pair.sourceItemId in sourceIds && pair.destinationItemId in destinationIds) {
            "Correspondence was not observed"
        }
    }
    require(!history || pairs.isNotEmpty()) { "History requires an explicit item correspondence" }
    if (associations) {
        val destinationServices = snapshot.destination.associations.mapTo(HashSet()) { it.serviceId }
        require(snapshot.source.associations.none { it.serviceId in destinationServices }) {
            "Destination already has a tracker association; review it separately"
        }
    }
}
