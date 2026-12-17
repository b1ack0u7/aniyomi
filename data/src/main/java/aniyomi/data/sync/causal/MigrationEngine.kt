package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportHistory
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPlan
import aniyomi.domain.sync.causal.MigrationResult
import aniyomi.domain.sync.causal.MigrationSnapshot
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import aniyomi.domain.sync.causal.validate

internal interface MigrationRows : MigrationContinuityRows {
    fun observe(sourceId: Long, destinationId: Long): MigrationSnapshot
    fun observeEditionIdentity(id: Long): aniyomi.domain.sync.causal.SecondaryContentIdentity
    fun legacyHistoryBlocked(): Boolean = false
    fun assertLegacy(snapshot: MigrationSnapshot, history: Boolean = false)
    fun receipt(id: String): Pair<String, String>?
    fun previous(scopeIdentity: String, source: String, destination: String): List<String>
    fun refreshCatalog(snapshot: MigrationSnapshot, items: List<aniyomi.domain.sync.causal.MigrationCatalogItem>)
    fun accept(id: String, scopeIdentity: String, commitment: String, source: String, destination: String)
    fun applyLegacy(plan: MigrationPlan)
    fun applyLocal(plan: MigrationPlan)
}

/** All personal steps and their receipt share one stack's SQL transaction; no external sink is invoked. */
internal class MigrationEngine(
    private val stack: Stack,
    private val rows: MigrationRows,
    private val scope: SyncScope? = null,
    private val engine: DurableSyncEngine? = null,
    private val importer: BackupImportEngine? = null,
    private val store: SyncStore? = null,
    private val local: IncorporationStore? = null,
    private val imports: BackupImportStore? = null,
    private val omitProgressForSource: (Long) -> Boolean = { false },
) {
    private val scopeIdentity = scope?.let { identityHash(it.collectionId, it.dataEpoch, it.deviceId, stack.name) }
        ?: "legacy:${stack.name}"

    private fun continuity() = MigrationContinuityEngine(stack, rows, scope, engine, store, omitProgressForSource)

    private fun transfers() = MigrationTransferEngine(
        stack,
        requireNotNull(scope),
        rows,
        requireNotNull(engine),
        requireNotNull(store),
        omitProgressForSource,
    )

    fun stopFollowing(migrationId: String, isCurrent: () -> Boolean) =
        continuity().stopFollowing(migrationId, isCurrent)

    fun completeTransferContext(isCurrent: () -> Boolean) = transfers().completeContext(isCurrent)

    fun prepareTransferContext(context: String, isCurrent: () -> Boolean) =
        transfers().prepareContext(context, isCurrent)

    fun transferPublicationEnabled(migrationId: String, isCurrent: () -> Boolean) =
        transfers().publicationEnabled(migrationId, isCurrent)

    fun retryTransfer(migrationId: String, isCurrent: () -> Boolean) = transfers().retry(migrationId, isCurrent)

    fun pendingRetirements(limit: Int, isCurrent: () -> Boolean) = transfers().retirements(limit, isCurrent)

    fun retireTransfer(confirmed: aniyomi.domain.sync.causal.ConfirmedMigrationTransfer, isCurrent: () -> Boolean) =
        transfers().retire(confirmed, isCurrent)

    fun pendingTransfers(limit: Int, isCurrent: () -> Boolean) = transfers().pending(limit, isCurrent)

    fun confirmTransfer(confirmed: aniyomi.domain.sync.causal.ConfirmedMigrationTransfer, isCurrent: () -> Boolean) =
        transfers().confirm(confirmed, isCurrent)

    fun rejectTransfer(migrationId: String, code: String, isCurrent: () -> Boolean) =
        transfers().reject(migrationId, code, isCurrent)

    fun transferRevision(isCurrent: () -> Boolean) = transfers().revision(isCurrent)

    fun applyTransfers(
        expectedRevision: Long,
        throughRevision: Long,
        transfers: List<aniyomi.domain.sync.causal.ConfirmedMigrationTransfer>,
        isCurrent: () -> Boolean,
    ) = transfers().apply(expectedRevision, throughRevision, transfers, isCurrent)

    fun pendingContinuity() = continuity().pending()

    fun resolveContinuity(locator: aniyomi.domain.sync.causal.MigrationLocator) = continuity().resolve(locator)

    fun reconcileContinuity(
        isCurrent: () -> Boolean,
        affected: aniyomi.domain.sync.causal.MigrationContinuityAffected? = null,
    ) = continuity().reconcile(affected, isCurrent)

    fun previewPosition(migrationId: String, sourceItemUrl: String) = continuity().previewPosition(
        migrationId,
        sourceItemUrl,
    )

    fun resolvePosition(
        review: aniyomi.domain.sync.causal.MigrationPositionReview,
        copyPosition: Boolean,
        isCurrent: () -> Boolean,
    ) = continuity().resolvePosition(review, copyPosition, isCurrent)

    fun refreshCatalog(
        snapshot: MigrationSnapshot,
        items: List<aniyomi.domain.sync.causal.MigrationCatalogItem>,
        isCurrent: () -> Boolean,
    ) {
        current(snapshot, isCurrent)
        require(items.map { it.url }.distinct().size == items.size && items.all { it.url.isNotBlank() })
        rows.refreshCatalog(snapshot, items)
        check(isCurrent()) { "Migration context expired" }
    }

    fun observe(sourceId: Long, destinationId: Long, isCurrent: () -> Boolean): MigrationSnapshot {
        check(isCurrent()) { "Migration context expired" }
        require(sourceId != destinationId)
        val snapshot = rows.observe(sourceId, destinationId)
        require(snapshot.stack == stack)
        require(snapshot.source.identity.sourceId != 0L && snapshot.destination.identity.sourceId != 0L) {
            "Local editions are outside migration sync"
        }
        if (scope == null) rows.assertLegacy(snapshot) else requireNotNull(local).assertScopeOwnership()
        check(isCurrent()) { "Migration context expired" }
        return snapshot.copy(
            previousReceipts = rows.previous(
                scopeIdentity,
                lifetime(snapshot.source.identity),
                lifetime(snapshot.destination.identity),
            ),
            legacyHistoryBlocked = scope == null && rows.legacyHistoryBlocked(),
        )
    }

    private fun lifetime(identity: aniyomi.domain.sync.causal.SecondaryContentIdentity) = identityHash(
        identity.editionId.toString(),
        identity.sourceId.toString(),
        identity.url,
        identity.editionGeneration.toString(),
    )

    private fun current(snapshot: MigrationSnapshot, isCurrent: () -> Boolean) {
        val observed = observe(snapshot.source.identity.editionId, snapshot.destination.identity.editionId, isCurrent)
        require(snapshot == observed) {
            "Migration preview changed; review again"
        }
    }

    private fun selectedLocal(snapshot: MigrationSnapshot): IncorporationStore {
        val original = requireNotNull(local)
        val activeScope = requireNotNull(scope)
        val parents = setOf(snapshot.source.identity.editionId, snapshot.destination.identity.editionId)
        val categories = snapshot.source.categories + snapshot.destination.categories
        val scopedEditions = setOf(
            EditionKey(
                activeScope.collectionId,
                stack,
                snapshot.source.identity.sourceId,
                snapshot.source.identity.url,
            ).id,
            EditionKey(
                activeScope.collectionId,
                stack,
                snapshot.destination.identity.sourceId,
                snapshot.destination.identity.url,
            ).id,
        )
        val sanitize: (IncorporationLocalTitle) -> IncorporationLocalTitle = { title ->
            if (omitProgressForSource(title.source)) title.copy(items = emptyList()) else title
        }
        return object : IncorporationStore by original {
            override fun titles() = original.titlesByIds(parents).map(sanitize)
            override fun titlesByIds(ids: Collection<Long>) =
                original.titlesByIds(ids.filter { it in parents }).map(sanitize)
            override fun title(id: Long) = if (id in parents) original.title(id)?.let(sanitize) else null
            override fun categories() = original.categories().filter { it.id in categories }
            override fun includeCategoryOrder() = false
            override fun scopedEditionIds() = scopedEditions
        }
    }

    private fun source(snapshot: MigrationSnapshot, choices: MigrationChoices): BackupImportSource {
        val old = snapshot.source
        val target = snapshot.destination
        val omitProgress = omitProgressForSource(old.identity.sourceId) ||
            omitProgressForSource(target.identity.sourceId)
        val oldById = old.items.associateBy { it.identity.itemId }
        val targetById = target.items.associateBy { it.identity.itemId }
        val items = if (omitProgress) {
            emptyList()
        } else {
            choices.pairs.map { pair ->
                val from = requireNotNull(oldById[pair.sourceItemId])
                val to = requireNotNull(targetById[pair.destinationItemId])
                BackupImportItem(
                    requireNotNull(to.identity.itemUrl),
                    to.name,
                    from.completed,
                    from.bookmark,
                    from.position,
                    from.filler,
                    if (choices.history) listOfNotNull(from.historyUtcMs) else emptyList(),
                )
            }
        }
        return BackupImportSource(
            identityHash(
                "migration-source-v1",
                stack.name,
                old.fingerprint,
                target.identity.toString(),
                choices.toString(),
            ),
            stack,
            listOf(
                BackupImportTitle(
                    target.identity.sourceId,
                    target.identity.url,
                    target.name,
                    true,
                    items,
                    emptyList(),
                    includeSeason = false,
                    includeCategories = false,
                ),
            ),
            emptyList(),
            categoriesPresent = false,
            seasonsPresent = false,
        )
    }

    private fun sourceHistoryRecovery(
        snapshot: MigrationSnapshot,
        choices: MigrationChoices,
        destinationRecovery: List<BackupImportHistory>,
    ): List<BackupImportHistory> {
        if (scope == null ||
            !choices.history ||
            omitProgressForSource(snapshot.source.identity.sourceId) ||
            omitProgressForSource(snapshot.destination.identity.sourceId)
        ) {
            return emptyList()
        }
        val state = requireNotNull(engine).state(requireNotNull(store))
        if (state.history.barriers.isEmpty()) return emptyList()
        val edition = EditionKey(
            scope.collectionId,
            stack,
            snapshot.source.identity.sourceId,
            snapshot.source.identity.url,
        ).id
        val canonicalEdition = state.editionAliases[edition] ?: edition
        val editionWideBarriers = HashSet<String>()
        val itemBarriers = HashMap<String, MutableSet<String>>()
        for ((barrierId, barrier) in state.history.barriers) {
            val matchesEdition = barrier.editionId == null ||
                (state.editionAliases[barrier.editionId] ?: barrier.editionId) == canonicalEdition
            if (!matchesEdition) continue
            val barrierItemId = barrier.itemId
            if (barrierItemId == null) {
                editionWideBarriers += barrierId
            } else {
                val canonicalBarrierItem = state.itemAliases[barrierItemId] ?: barrierItemId
                itemBarriers.getOrPut(canonicalBarrierItem) { HashSet() } += barrierId
            }
        }
        if (editionWideBarriers.isEmpty() && itemBarriers.isEmpty()) return emptyList()
        val eligibleByKey = HashMap<Pair<String, Long>, MutableList<Set<String>>>()
        for (activity in state.history.eligibleActivities.values) {
            if ((state.editionAliases[activity.item.editionId] ?: activity.item.editionId) != canonicalEdition) continue
            val canonicalActivityItem = state.itemAliases[activity.item.id] ?: activity.item.id
            eligibleByKey.getOrPut(canonicalActivityItem to activity.occurredAtUtcMs) { mutableListOf() } +=
                activity.observedBarriers
        }
        val destRecoveryByKey = HashMap<Pair<String?, Long>, MutableList<Set<String>>>()
        for (record in destinationRecovery) {
            if (record.sourceId == snapshot.destination.identity.sourceId &&
                record.titleUrl == snapshot.destination.identity.url
            ) {
                destRecoveryByKey.getOrPut(record.itemUrl to record.occurredAtUtcMs) { mutableListOf() } +=
                    record.barriers
            }
        }
        val sourceById = snapshot.source.items.associateBy { it.identity.itemId }
        val destinationById = snapshot.destination.items.associateBy { it.identity.itemId }
        return choices.pairs.mapNotNull { pair ->
            val child = requireNotNull(sourceById[pair.sourceItemId])
            val utc = child.historyUtcMs ?: return@mapNotNull null
            val item = ItemKey(edition, requireNotNull(child.identity.itemUrl)).id
            val canonicalItem = state.itemAliases[item] ?: item
            val specificBarriers = itemBarriers[canonicalItem]
            val barriers = when {
                specificBarriers == null -> editionWideBarriers
                editionWideBarriers.isEmpty() -> specificBarriers
                else -> HashSet<String>(editionWideBarriers.size + specificBarriers.size).apply {
                    addAll(editionWideBarriers)
                    addAll(specificBarriers)
                }
            }
            if (barriers.isEmpty()) return@mapNotNull null
            val eligible = eligibleByKey[canonicalItem to utc]?.any { it.containsAll(barriers) } == true
            if (eligible) return@mapNotNull null
            val target = requireNotNull(destinationById[pair.destinationItemId])
            val alreadyInDest = destRecoveryByKey[target.identity.itemUrl to utc]
                ?.any { it.containsAll(barriers) } == true
            if (alreadyInDest) return@mapNotNull null
            BackupImportHistory(
                identityHash(
                    "migration-source-history",
                    edition,
                    item,
                    utc.toString(),
                    barriers.sorted().toString(),
                ),
                snapshot.source.name,
                child.name,
                utc,
                barriers,
                snapshot.source.identity.sourceId,
                snapshot.source.identity.url,
                requireNotNull(child.identity.itemUrl),
            )
        }.distinctBy { it.id }
    }

    fun plan(snapshot: MigrationSnapshot, choices: MigrationChoices, isCurrent: () -> Boolean): MigrationPlan {
        current(snapshot, isCurrent)
        choices.validate(snapshot)
        if (scope == null) rows.assertLegacy(snapshot, choices.history)
        val preview = if (scope != null) {
            requireNotNull(importer).preview(
                requireNotNull(store),
                selectedLocal(snapshot),
                requireNotNull(imports),
                source(snapshot, choices),
                isCurrent,
            )
        } else {
            null
        }
        val sourceRecovery = sourceHistoryRecovery(snapshot, choices, preview?.recoverableHistory.orEmpty())
        val id = identityHash(
            "migration-plan-v1",
            scope.toString(),
            snapshot.toString(),
            choices.toString(),
            preview?.fingerprint.orEmpty(),
            sourceRecovery.toString(),
        )
        check(isCurrent()) { "Migration context expired" }
        return MigrationPlan(id, snapshot, choices, scope, preview, sourceRecovery).also(continuity()::validate)
    }

    fun commit(plan: MigrationPlan, recovery: Set<String>, isCurrent: () -> Boolean): MigrationResult {
        check(isCurrent()) { "Migration context expired" }
        require(plan.scope == scope && plan.snapshot.stack == stack)
        plan.choices.validate(plan.snapshot)
        require(
            plan.id == identityHash(
                "migration-plan-v1",
                scope.toString(),
                plan.snapshot.toString(),
                plan.choices.toString(),
                plan.importPreview?.fingerprint.orEmpty(),
                plan.sourceRecoverableHistory.toString(),
            ),
        ) { "Migration plan changed" }
        val commitment = identityHash(plan.toString(), recovery.sorted().toString())
        rows.receipt(plan.id)?.let {
            require(it == scopeIdentity to commitment) { "Migration retry changed" }
            return MigrationResult(plan.id, complete = true, replayed = true)
        }
        current(plan.snapshot, isCurrent)
        continuity().validate(plan)
        if (scope == null) {
            require(plan.importPreview == null && recovery.isEmpty())
            rows.assertLegacy(plan.snapshot, plan.choices.history)
            rows.applyLegacy(plan)
        } else {
            val repository = requireNotNull(store)
            val author = requireNotNull(engine)
            val importer = requireNotNull(importer)
            val imports = requireNotNull(imports)
            val local = selectedLocal(plan.snapshot)
            val preview = requireNotNull(plan.importPreview)
            require(preview.source == source(plan.snapshot, plan.choices))
            val sourceRecovery = sourceHistoryRecovery(plan.snapshot, plan.choices, preview.recoverableHistory)
            require(plan.sourceRecoverableHistory == sourceRecovery) {
                "Source history barriers changed; review migration again"
            }
            val sourceRecoveries = plan.sourceRecoverableHistory.map { it.id }.toSet()
            val destinationRecoveries = preview.recoverableHistory.map { it.id }.toSet()
            require(recovery.all { it in sourceRecoveries || it in destinationRecoveries }) {
                "Recovery was not observed"
            }
            require(sourceRecoveries.all { it in recovery }) { "Source history requires explicit recovery" }
            var job = importer.start(
                repository,
                local,
                imports,
                preview,
                recovery.intersect(destinationRecoveries),
                isCurrent,
            )
            if (job.status == LocalIncorporationStatus.RUNNING) {
                job = importer.resumeAll(repository, local, imports, job.jobId, isCurrent)
            }
            check(job.status == LocalIncorporationStatus.COMPLETE) { "Migration incorporation requires review" }
            val target = EditionKey(
                scope.collectionId,
                stack,
                plan.snapshot.destination.identity.sourceId,
                plan.snapshot.destination.identity.url,
            ).id
            val source = EditionKey(
                scope.collectionId,
                stack,
                plan.snapshot.source.identity.sourceId,
                plan.snapshot.source.identity.url,
            ).id
            fun requireAccepted() {
                val state = author.state(repository)
                check(target !in state.blockedEditions && (!plan.choices.replace || source !in state.blockedEditions)) {
                    "Migration has unresolved discrepancies; original is preserved"
                }
            }
            requireAccepted()
            if (plan.choices.categories) {
                val categories = repository.categoryBindings()
                val state = author.state(repository)
                val chosen = plan.snapshot.source.categories.filter { it != 0L }.map { localId ->
                    val canonical = categories.filterValues { it == localId }.keys
                        .map { state.organization.aliases[it] ?: it }.toSet()
                    requireNotNull(canonical.singleOrNull()) {
                        "Migration category requires explicit association"
                    }
                }.toSet()
                val canonicalTarget = state.editionAliases[target] ?: target
                val basis = (
                    state.organization.registers.filterKeys {
                        it.kind == Field.MEMBERSHIP && it.editionId == canonicalTarget
                    }.values.flatMap { it.provenance } +
                        state.organization.membershipSelectionHeads[canonicalTarget].orEmpty()
                    ).toSet()
                author.author(
                    repository,
                    SetMemberships(target, chosen),
                    basis,
                    Origin.IMPORT,
                    "${plan.id}:memberships",
                )
            }
            requireAccepted()
            val favorite = author.state(repository).registers[FieldRef(Field.FAVORITE, target)]
            check(favorite?.candidates?.singleOrNull()?.value == Value.BooleanValue(true)) {
                "Destination favorite was not confirmed"
            }
            val sourceKey = EditionKey(
                scope.collectionId,
                stack,
                plan.snapshot.source.identity.sourceId,
                plan.snapshot.source.identity.url,
            )
            val preCommitState = author.state(repository)
            val canonicalSource = preCommitState.editionAliases[source] ?: source
            if (canonicalSource !in preCommitState.editions) {
                author.author(
                    repository,
                    DeclareEdition(sourceKey, plan.snapshot.source.name, ""),
                    emptySet(),
                    Origin.IMPORT,
                    "${plan.id}:declare-source",
                )
            }
            if (repository.binding("edition", source) == null) {
                author.bindEdition(repository, sourceKey, plan.snapshot.source.identity.editionId)
            }
            if (plan.choices.replace && plan.snapshot.source.favorite) {
                val basis = author.state(repository).registers[FieldRef(Field.FAVORITE, source)]?.provenance.orEmpty()
                author.author(repository, SetFavorite(source, false), basis, Origin.LOCAL_PUBLIC, "${plan.id}:retire")
            }
            requireAccepted()
        }
        check(isCurrent()) { "Migration context expired" }
        rows.applyLocal(plan)
        continuity().record(plan)
        check(isCurrent()) { "Migration context expired" }
        val destination = rows.observeEditionIdentity(plan.snapshot.destination.identity.editionId)
        rows.accept(
            plan.id,
            scopeIdentity,
            commitment,
            lifetime(plan.snapshot.source.identity),
            lifetime(plan.snapshot.destination.identity),
        )
        check(isCurrent()) { "Migration context expired" }
        return MigrationResult(plan.id, complete = true, destination = destination)
    }
}
