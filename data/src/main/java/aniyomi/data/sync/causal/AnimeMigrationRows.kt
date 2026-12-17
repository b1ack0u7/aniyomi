package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.MigrationAssociation
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationContinuityAffected
import aniyomi.domain.sync.causal.MigrationContinuityManifest
import aniyomi.domain.sync.causal.MigrationContinuityPair
import aniyomi.domain.sync.causal.MigrationContinuityStatus
import aniyomi.domain.sync.causal.MigrationItem
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.MigrationPlan
import aniyomi.domain.sync.causal.MigrationResult
import aniyomi.domain.sync.causal.MigrationSnapshot
import aniyomi.domain.sync.causal.MigrationTitle
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.identityHash
import aniyomi.domain.sync.causal.migrationContinuityIdentity
import kotlinx.serialization.json.Json
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.mi.data.AnimeDatabase
import java.util.Date

internal class AnimeMigrationRows(private val db: AnimeDatabase) : MigrationRows, MigrationTransportRows {
    override fun transport(migrationId: String, scopeIdentity: String): MigrationTransportRow? =
        db.syncMigrationQueries.continuityTransport(migrationId, scopeIdentity).executeAsOneOrNull()?.let {
            MigrationTransportRow(
                it.payload,
                it.remote_revision,
                it.remote_digest,
                it.rejection_code,
                it.remote_retired == 1L,
                it.status_revision,
                it.server_validated == 1L,
            )
        }

    override fun setFollowingPaused(migrationId: String, scopeIdentity: String, paused: Boolean) =
        db.syncMigrationQueries.setContinuityFollowingPaused(if (paused) 1L else 0L, migrationId, scopeIdentity)

    override fun disableFollowing(migrationId: String, scopeIdentity: String) =
        db.syncMigrationQueries.disableContinuityFollowing(migrationId, scopeIdentity)

    override fun pendingRetirements(scopeIdentity: String, limit: Int) =
        db.syncMigrationQueries.pendingContinuityRetirements(scopeIdentity, limit.toLong()).executeAsList().map {
            MigrationTransportRow(
                it.payload,
                it.remote_revision,
                it.remote_digest,
                it.rejection_code,
                it.remote_retired == 1L,
                it.status_revision,
                it.server_validated == 1L,
            )
        }

    override fun retireTransport(migrationId: String, scopeIdentity: String, revision: Long) =
        db.syncMigrationQueries.retireContinuityTransport(
            revision = revision,
            scopeIdentity = scopeIdentity,
            migrationId = migrationId,
        )

    override fun observeTransport(migrationId: String, scopeIdentity: String, context: String) =
        db.syncMigrationQueries.observeContinuityTransport(context, migrationId, scopeIdentity)

    override fun validateObserved(scopeIdentity: String, context: String) =
        db.syncMigrationQueries.validateObservedContinuity(scopeIdentity, context)

    override fun context(scopeIdentity: String): String? =
        db.syncMigrationQueries.continuityServerContext(scopeIdentity).executeAsOneOrNull()?.server_context

    override fun resetContext(scopeIdentity: String, context: String) {
        db.syncMigrationQueries.resetContinuityServerContext(scopeIdentity, context)
        db.syncMigrationQueries.invalidateContinuityServerValidation(scopeIdentity)
    }

    override fun saveTransport(migrationId: String, scopeIdentity: String, payload: String) =
        db.syncMigrationQueries.insertContinuityTransport(migrationId, scopeIdentity, payload)

    override fun confirmTransport(migrationId: String, scopeIdentity: String, revision: Long, digest: String) =
        db.syncMigrationQueries.confirmContinuityTransport(revision, digest, migrationId, scopeIdentity)

    override fun publicationEnabled(migrationId: String, scopeIdentity: String) =
        db.syncMigrationQueries.continuityPublicationEnabled(migrationId, scopeIdentity).executeAsOne()

    override fun retryTransport(migrationId: String, scopeIdentity: String) =
        db.syncMigrationQueries.retryContinuityTransport(migrationId, scopeIdentity)

    override fun needsActivation(scopeIdentity: String) =
        db.syncMigrationQueries.continuityNeedsActivation(scopeIdentity).executeAsOne()

    override fun activateCursor(scopeIdentity: String) =
        db.syncMigrationQueries.activateContinuityCursor(scopeIdentity)

    override fun rejectTransport(migrationId: String, scopeIdentity: String, code: String) =
        db.syncMigrationQueries.rejectContinuityTransport(code, migrationId, scopeIdentity)

    override fun cursor(scopeIdentity: String): Long =
        db.syncMigrationQueries.continuityCursor(scopeIdentity).executeAsOneOrNull() ?: 0L

    override fun saveCursor(scopeIdentity: String, revision: Long) =
        db.syncMigrationQueries.saveContinuityCursor(scopeIdentity, revision)

    override fun hasContinuity(scopeIdentity: String) =
        db.syncMigrationQueries.hasContinuityLinks(scopeIdentity).executeAsOne()

    override fun continuity(scopeIdentity: String): List<MigrationContinuityManifest> =
        db.syncMigrationQueries.continuityLinks(scopeIdentity).executeAsList().map(::continuityManifest)

    override fun pendingContinuity(scopeIdentity: String, limit: Int): List<MigrationContinuityManifest> =
        db.syncMigrationQueries.pendingContinuityTransfers(scopeIdentity, limit.toLong())
            .executeAsList().map(::continuityManifest)

    private fun continuityManifest(link: dataanime.Sync_migration_link): MigrationContinuityManifest {
        val source = MigrationLocator(link.source_source_id, link.source_url)
        val destination = MigrationLocator(link.destination_source_id, link.destination_url)
        val pairs = db.syncMigrationQueries.continuityPairs(link.migration_id).executeAsList().map { pair ->
            MigrationContinuityPair(
                source.copy(itemUrl = pair.source_item_url),
                destination.copy(itemUrl = pair.destination_item_url),
                pair.source_baseline,
                pair.destination_baseline,
                MigrationContinuityStatus.valueOf(pair.status),
                sourceFieldBaselines(pair.source_field_baselines),
            )
        }
        val transport = transport(link.migration_id, link.scope_identity)
        return MigrationContinuityManifest(
            link.format_version.toInt(), link.migration_id, link.scope_identity, source, destination,
            link.replaces_source == 1L, pairs,
            if (transport?.rejection != null || transport?.validated == false || link.following_paused == 1L) {
                MigrationContinuityStatus.NEEDS_REVIEW
            } else {
                migrationContinuityStatus(pairs)
            },
            link.collection_id, link.baseline_version.toInt(), transport?.revision, transport?.rejection,
            link.following_disabled == 1L, link.following_paused == 1L,
            transport?.retired == true, transport?.validated != false,
        )
    }

    override fun affectedContinuity(
        scopeIdentity: String,
        affected: MigrationContinuityAffected,
    ): List<MigrationContinuityManifest> {
        if (affected.isEmpty) return emptyList()
        val pages = affected.itemIds.chunked(256).map { it to emptyList<String>() } +
            affected.editionIds.chunked(256).map { emptyList<String>() to it }
        return pages.flatMap { (items, editions) ->
            db.syncMigrationQueries.continuityAffected(
                scopeIdentity = scopeIdentity,
                itemIdentities = items,
                editionIdentities = editions,
            ).executeAsList()
        }.distinctBy { it.migration_id to it.source_item_url }.groupBy { it.migration_id }.values.map { rows ->
            val link = rows.first()
            val source = MigrationLocator(link.source_source_id, link.source_url)
            val destination = MigrationLocator(link.destination_source_id, link.destination_url)
            val pairs = rows.map { pair ->
                MigrationContinuityPair(
                    source.copy(itemUrl = pair.source_item_url),
                    destination.copy(itemUrl = pair.destination_item_url),
                    pair.source_baseline,
                    pair.destination_baseline,
                    MigrationContinuityStatus.valueOf(pair.status),
                    sourceFieldBaselines(pair.source_field_baselines),
                )
            }
            val transport = transport(link.migration_id, link.scope_identity)
            MigrationContinuityManifest(
                link.format_version.toInt(), link.migration_id, link.scope_identity, source, destination,
                link.replaces_source == 1L, pairs,
                if (transport?.rejection != null || transport?.validated == false || link.following_paused == 1L) {
                    MigrationContinuityStatus.NEEDS_REVIEW
                } else {
                    migrationContinuityStatus(pairs)
                },
                link.collection_id, link.baseline_version.toInt(), transport?.revision, transport?.rejection,
                link.following_disabled == 1L, link.following_paused == 1L,
                transport?.retired == true, transport?.validated != false,
            )
        }
    }

    override fun saveContinuity(manifest: MigrationContinuityManifest) {
        db.syncMigrationQueries.insertContinuityLink(
            manifest.migrationId, manifest.scopeIdentity, manifest.collectionId,
            migrationContinuityIdentity(Stack.ANIME, manifest.source, manifest.collectionId),
            migrationContinuityIdentity(Stack.ANIME, manifest.destination, manifest.collectionId),
            manifest.source.sourceId, manifest.source.url,
            manifest.destination.sourceId, manifest.destination.url, if (manifest.replacesSource) 1 else 0,
            manifest.baselineVersion.toLong(),
        )
        manifest.pairs.forEach { pair ->
            db.syncMigrationQueries.insertContinuityPair(
                manifest.migrationId,
                requireNotNull(pair.source.itemUrl),
                requireNotNull(pair.destination.itemUrl),
                migrationContinuityIdentity(Stack.ANIME, pair.source, manifest.collectionId),
                migrationContinuityIdentity(Stack.ANIME, pair.destination, manifest.collectionId),
                pair.sourceBaseline,
                pair.destinationBaseline,
                pair.sourceFieldBaselines?.let { Json.encodeToString(it) },
            )
        }
    }

    override fun updateContinuity(id: String, pair: MigrationContinuityPair) {
        db.syncMigrationQueries.updateContinuityPair(
            sourceBaseline = pair.sourceBaseline,
            destinationBaseline = pair.destinationBaseline,
            status = pair.status.name,
            sourceFieldBaselines = pair.sourceFieldBaselines?.let { Json.encodeToString(it) },
            migrationId = id,
            sourceItemUrl = requireNotNull(pair.source.itemUrl),
        )
    }

    override fun continuityItem(locator: MigrationLocator): MigrationContinuityItem? = locator.itemUrl?.let { url ->
        val native = db.syncMigrationQueries.continuityNativeItem(locator.sourceId, locator.url, url).executeAsList()
            .singleOrNull()?.let { row ->
                MigrationContinuityItem(
                    locator, row.parent_id, row.item_id, row.title_name, row.item_name,
                    row.completed, row.bookmark, row.position, row.filler, row.intent_revision,
                    row.completion_intent, row.bookmark_intent, row.position_intent, row.filler_intent,
                )
            }
        native ?: db.syncMigrationQueries.continuityArchivedItem(
            locator.sourceId,
            aniyomi.domain.sync.causal.ItemKey("fingerprint", locator.url).urlHash,
            aniyomi.domain.sync.causal.ItemKey("fingerprint", url).urlHash,
        ).executeAsOneOrNull()?.let { row ->
            MigrationContinuityItem(
                locator, -1L, -1L, "", row.item_name,
                row.completed, row.bookmark, row.position, row.filler, row.intent_revision,
                row.completion_intent, row.bookmark_intent, row.position_intent, row.filler_intent,
            )
        }
    }

    private fun sourceFieldBaselines(raw: String?): Map<Field, String>? = raw?.let {
        runCatching { Json.decodeFromString<Map<Field, String>>(it) }.getOrNull()?.takeIf { values ->
            values.keys.all { field -> field in PERSONAL_BASELINE_FIELDS } &&
                values.values.all(::isHex64)
        }
    }

    override fun hasPositionReview(id: String): Boolean =
        db.syncMigrationQueries.hasPositionReview(id).executeAsOne()

    override fun acceptPositionReview(id: String, migrationId: String) =
        db.syncMigrationQueries.acceptPositionReview(id, migrationId)

    override fun legacyContinuityAllowed(item: MigrationContinuityItem): Boolean =
        db.syncQueries.legacyHistoryDeletionBlocked(item.editionId, item.itemId).executeAsOne() == 0L &&
            db.syncQueries.legacyHistoryIdentityBlocked(
                item.locator.sourceId,
                aniyomi.domain.sync.causal.ItemKey("fingerprint", item.locator.url).urlHash,
            ).executeAsOne() == 0L

    override fun applyContinuity(item: MigrationContinuityItem, source: MigrationContinuityItem) {
        db.syncMigrationQueries.applyProgress(
            source.completed,
            source.bookmark,
            source.position,
            source.filler == true,
            item.itemId,
        )
    }

    override fun observeEditionIdentity(id: Long): SecondaryContentIdentity {
        val row = requireNotNull(db.animeQueries.getAnimeById(id).executeAsOneOrNull())
        val editionGeneration = requireNotNull(
            db.syncIncorporationQueries.generation("edition", id).executeAsOneOrNull(),
        )
        val editionBindings = db.syncQueries.getBindingSnapshotsForLocal("edition", id)
            .map { it.toString() }
            .toSet()
        return SecondaryContentIdentity(
            id,
            row.source_id,
            row.remote_url,
            -1L,
            null,
            editionGeneration,
            null,
            editionBindings,
            null,
        )
    }

    override fun observe(sourceId: Long, destinationId: Long): MigrationSnapshot {
        fun title(id: Long): Pair<MigrationTitle, dataanime.Anime> {
            val row = requireNotNull(db.animeQueries.getAnimeById(id).executeAsOneOrNull())
            val editionGeneration = requireNotNull(
                db.syncIncorporationQueries.generation("edition", id).executeAsOneOrNull(),
            )
            val editionBindings = db.syncQueries.getBindingSnapshotsForLocal("edition", id)
                .map { it.toString() }
                .toSet()
            val children = db.episodeQueries.getEpisodesByAnimeId(id).executeAsList().sortedBy { it.id }
            val itemGenerations = HashMap<Long, Long>(children.size * 2)
            val itemBindingsById = HashMap<Long, MutableSet<String>>(children.size * 2)
            for (chunk in children.map { it.id }.chunked(500)) {
                db.syncSecondaryQueries.rowGenerations("item", chunk).executeAsList().forEach {
                    itemGenerations[it.local_id] = it.generation
                }
                db.syncSecondaryQueries.rowBindingSnapshots("item", chunk).forEach { binding ->
                    val localId = binding.localId ?: return@forEach
                    itemBindingsById.getOrPut(localId) { LinkedHashSet() } += binding.toString()
                }
            }
            val histories = db.anime_historyQueries.getHistoryByAnimeId(id).executeAsList()
            val historyByChild = histories.associateBy { it.episode_id }
            val items = children.map { item ->
                MigrationItem(
                    SecondaryContentIdentity(
                        id,
                        row.source_id,
                        row.remote_url,
                        item.id,
                        item.remote_url,
                        editionGeneration,
                        requireNotNull(itemGenerations[item.id]),
                        editionBindings,
                        itemBindingsById[item.id] ?: emptySet(),
                    ),
                    item.remote_name,
                    item.remote_episode_number,
                    item.user_seen,
                    item.user_bookmark,
                    item.user_last_second_seen,
                    item.user_fillermark,
                    historyByChild[item.id]?.last_seen?.time?.takeIf { it > 0 },
                )
            }
            val tracks = db.syncMigrationQueries.allAssociations(listOf(id)).executeAsList()
            val associations = tracks.map { track ->
                MigrationAssociation(
                    track.id,
                    track.sync_id,
                    track.title,
                    identityHash(
                        track.toString(),
                        db.syncIncorporationQueries.generation("track", track.id).executeAsOneOrNull().toString(),
                    ),
                )
            }
            val members = db.syncIncorporationQueries.memberships(id).executeAsList().toSet()
            val migrationTitle = MigrationTitle(
                SecondaryContentIdentity(
                    id,
                    row.source_id,
                    row.remote_url,
                    -1L,
                    null,
                    editionGeneration,
                    null,
                    editionBindings,
                    null,
                ),
                row.remote_title,
                row.favorite,
                row.date_added,
                row.user_viewer,
                row.user_episode_flags,
                items,
                members,
                associations,
                identityHash(
                    row.toString(),
                    children.toString(),
                    histories.toString(),
                    items.toString(),
                    members.sorted().toString(),
                    associations.toString(),
                ),
            )
            return migrationTitle to row
        }
        val (old, oldRow) = title(sourceId)
        val (new, newRow) = title(destinationId)
        require(oldRow.remote_fetch_type == newRow.remote_fetch_type) { "Different anime catalog shapes" }
        require(oldRow.parent_id != destinationId && newRow.parent_id != sourceId) { "Related migration targets" }
        val categories = db.categoryQueries.getCategories().executeAsList()
        val lifetimes = db.secondaryCategoryLifetimes()
        return MigrationSnapshot(
            Stack.ANIME,
            old,
            new,
            categories.associate { it.id to it.name },
            lifetimes,
            identityHash(old.fingerprint, new.fingerprint, categories.toString(), lifetimes.toSortedMap().toString()),
        )
    }

    override fun legacyHistoryBlocked(): Boolean =
        db.syncQueries.legacyRestoreBlocked().executeAsOne() != 0L

    override fun assertLegacy(snapshot: MigrationSnapshot, history: Boolean) {
        if (history) {
            require(db.syncQueries.legacyRestoreBlocked().executeAsOne() == 0L) {
                "Legacy history transfer requires review in its owning sync scope"
            }
        }
        val titles = listOf(snapshot.source, snapshot.destination)
        db.validateSecondaryPhysicalObservation(
            titles.map { it.identity } + titles.flatMap { it.items.map { i -> i.identity } },
        )
        require(
            titles.all { title ->
                title.identity.editionBindings.orEmpty().isEmpty() &&
                    title.items.all { it.identity.itemBindings.orEmpty().isEmpty() }
            },
        ) { "Migration requires the owning sync scope" }
        val categories = snapshot.source.categories + snapshot.destination.categories
        require(categories.all { db.syncOrganizationQueries.getCategoryOwners(it).executeAsList().isEmpty() }) {
            "Migration category belongs to a sync scope"
        }
    }

    override fun refreshCatalog(
        snapshot: MigrationSnapshot,
        items: List<aniyomi.domain.sync.causal.MigrationCatalogItem>,
    ) {
        items.forEach { item ->
            db.syncMigrationQueries.insertCatalog(
                snapshot.destination.identity.editionId,
                item.url,
                item.name,
                item.number,
                item.order,
                System.currentTimeMillis(),
                item.uploadedAt,
            )
        }
    }

    override fun previous(scopeIdentity: String, source: String, destination: String) =
        db.syncMigrationQueries.previousReceipts(scopeIdentity, source, destination).executeAsList()

    override fun receipt(id: String): Pair<String, String>? =
        db.syncMigrationQueries.receipt(id).executeAsOneOrNull()?.let { it.scope_identity to it.commitment }

    override fun accept(id: String, scopeIdentity: String, commitment: String, source: String, destination: String) =
        db.syncMigrationQueries.accept(id, scopeIdentity, commitment, source, destination)

    override fun applyLegacy(plan: MigrationPlan) {
        val snapshot = plan.snapshot
        val choices = plan.choices
        val sourceById = snapshot.source.items.associateBy { it.identity.itemId }
        choices.pairs.forEach { pair ->
            val source = requireNotNull(sourceById[pair.sourceItemId])
            db.syncMigrationQueries.applyProgress(
                source.completed,
                source.bookmark,
                source.position,
                source.filler == true,
                pair.destinationItemId,
            )
            if (choices.history && source.historyUtcMs != null) {
                db.anime_historyQueries.upsert(pair.destinationItemId, Date(requireNotNull(source.historyUtcMs)))
            }
        }
        if (choices.categories) {
            db.anime_categoryQueries.deleteAnimeCategoryByAnimeId(snapshot.destination.identity.editionId)
            snapshot.source.categories.filter { it != 0L }.forEach {
                db.anime_categoryQueries.insert(snapshot.destination.identity.editionId, it)
            }
        }
        db.syncMigrationQueries.setFavorite(
            true,
            snapshot.source.dateAddedUtcMs,
            snapshot.destination.identity.editionId,
        )
    }

    override fun applyLocal(plan: MigrationPlan) {
        val snapshot = plan.snapshot
        if (plan.choices.replace && snapshot.source.favorite && snapshot.source.dateAddedUtcMs > 0) {
            db.syncMigrationQueries.preserveDateAdded(
                snapshot.source.dateAddedUtcMs,
                snapshot.destination.identity.editionId,
            )
        }
        if (plan.choices.associations) {
            db.syncMigrationQueries.copyAssociations(
                snapshot.destination.identity.editionId,
                snapshot.source.identity.editionId,
            )
        }
        if (plan.choices.localDefaults) {
            db.syncMigrationQueries.copyDefaults(
                snapshot.source.viewerFlags,
                snapshot.source.itemFlags,
                snapshot.destination.identity.editionId,
            )
        }
        if (plan.scope == null && plan.choices.replace) {
            db.syncMigrationQueries.setFavorite(
                false,
                snapshot.source.dateAddedUtcMs,
                snapshot.source.identity.editionId,
            )
        }
    }
}

class AnimeMigrationRepository(private val handler: AnimeDatabaseHandler) : MigrationPersistence {
    override suspend fun stopFollowingMigration(migrationId: String, isCurrent: () -> Boolean) =
        handler.await(inTransaction = true) {
            MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).stopFollowing(migrationId, isCurrent)
        }

    override suspend fun pendingMigrationContinuity() = handler.await(inTransaction = true) {
        MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).pendingContinuity()
    }

    override suspend fun resolveMigrationContinuity(locator: MigrationLocator) = handler.await(inTransaction = true) {
        MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).resolveContinuity(locator)
    }

    override suspend fun reconcileMigrationContinuity(isCurrent: () -> Boolean) = handler.await(inTransaction = true) {
        MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).reconcileContinuity(isCurrent)
    }

    override suspend fun previewMigrationPositionReview(migrationId: String, sourceItemUrl: String) =
        handler.await(inTransaction = true) {
            MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).previewPosition(migrationId, sourceItemUrl)
        }

    override suspend fun resolveMigrationPositionReview(
        review: aniyomi.domain.sync.causal.MigrationPositionReview,
        copyPosition: Boolean,
        isCurrent: () -> Boolean,
    ) = handler.await(inTransaction = true) {
        MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).resolvePosition(review, copyPosition, isCurrent)
    }

    override suspend fun refreshMigrationCatalog(
        snapshot: MigrationSnapshot,
        items: List<aniyomi.domain.sync.causal.MigrationCatalogItem>,
        isCurrent: () -> Boolean,
    ) = handler.await(inTransaction = true) {
        MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).refreshCatalog(snapshot, items, isCurrent)
    }

    override suspend fun observeMigration(sourceId: Long, destinationId: Long, isCurrent: () -> Boolean) =
        handler.await(inTransaction = true) {
            MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).observe(sourceId, destinationId, isCurrent)
        }
    override suspend fun planMigration(
        snapshot: MigrationSnapshot,
        choices: MigrationChoices,
        isCurrent: () -> Boolean,
    ) = handler.await(inTransaction = true) {
        MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).plan(snapshot, choices, isCurrent)
    }
    override suspend fun commitMigration(
        plan: MigrationPlan,
        recoverHistory: Set<String>,
        isCurrent: () -> Boolean,
    ): MigrationResult = handler.await(inTransaction = true) {
        MigrationEngine(Stack.ANIME, AnimeMigrationRows(this)).commit(plan, recoverHistory, isCurrent)
    }
}
