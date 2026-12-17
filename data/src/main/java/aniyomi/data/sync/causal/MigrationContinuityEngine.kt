package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.MigrationContinuityAffected
import aniyomi.domain.sync.causal.MigrationContinuityManifest
import aniyomi.domain.sync.causal.MigrationContinuityPair
import aniyomi.domain.sync.causal.MigrationContinuityResolution
import aniyomi.domain.sync.causal.MigrationContinuityResult
import aniyomi.domain.sync.causal.MigrationContinuityStatus
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPlan
import aniyomi.domain.sync.causal.MigrationPositionReview
import aniyomi.domain.sync.causal.MigrationTransferManifest
import aniyomi.domain.sync.causal.MigrationTransferPair
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFiller
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import aniyomi.domain.sync.causal.migrationContinuityIdentity
import aniyomi.domain.sync.causal.migrationContinuityScope
import kotlinx.serialization.json.Json

internal data class MigrationContinuityItem(
    val locator: MigrationLocator,
    val editionId: Long,
    val itemId: Long,
    val title: String,
    val name: String,
    val completed: Boolean,
    val bookmark: Boolean,
    val position: Long,
    val filler: Boolean?,
    val intentRevision: Long = 0L,
    val completionIntent: Long = 0L,
    val bookmarkIntent: Long = 0L,
    val positionIntent: Long = 0L,
    val fillerIntent: Long = 0L,
)

internal interface MigrationContinuityRows {
    fun disableFollowing(migrationId: String, scopeIdentity: String)
    fun setFollowingPaused(migrationId: String, scopeIdentity: String, paused: Boolean)
    fun continuity(scopeIdentity: String): List<MigrationContinuityManifest>
    fun hasContinuity(scopeIdentity: String): Boolean = continuity(scopeIdentity).isNotEmpty()
    fun affectedContinuity(
        scopeIdentity: String,
        affected: MigrationContinuityAffected,
    ): List<MigrationContinuityManifest>
    fun saveContinuity(manifest: MigrationContinuityManifest)
    fun updateContinuity(id: String, pair: MigrationContinuityPair)
    fun continuityItem(locator: MigrationLocator): MigrationContinuityItem?
    fun applyContinuity(item: MigrationContinuityItem, source: MigrationContinuityItem)
    fun legacyContinuityAllowed(item: MigrationContinuityItem): Boolean
    fun hasPositionReview(id: String): Boolean
    fun acceptPositionReview(id: String, migrationId: String)
}

internal fun migrationContinuityStatus(pairs: List<MigrationContinuityPair>): MigrationContinuityStatus = when {
    pairs.any { it.status == MigrationContinuityStatus.NEEDS_REVIEW } -> MigrationContinuityStatus.NEEDS_REVIEW
    pairs.any { it.status == MigrationContinuityStatus.NEEDS_POSITION_REVIEW } ->
        MigrationContinuityStatus.NEEDS_POSITION_REVIEW
    pairs.any { it.status == MigrationContinuityStatus.WAITING_FOR_CATALOG } ->
        MigrationContinuityStatus.WAITING_FOR_CATALOG
    else -> MigrationContinuityStatus.WAITING_FOR_SERVER
}

internal class MigrationContinuityEngine(
    private val stack: Stack,
    private val rows: MigrationContinuityRows,
    private val scope: SyncScope? = null,
    private val engine: DurableSyncEngine? = null,
    private val store: SyncStore? = null,
    private val omitProgressForSource: (Long) -> Boolean = { false },
) {
    private val owner = migrationContinuityScope(stack, scope)
    private val registerGroups = MigrationRegisterGroups(personalFields)
    private val topology = MigrationTopology(stack, scope, rows, owner)
    private val proofEvaluator = MigrationProofEvaluator(stack, scope, topology, registerGroups)

    fun pending(): List<MigrationContinuityManifest> = rows.continuity(owner)

    private fun MigrationContinuityManifest.follows() = serverRejection == null &&
        !followingDisabled &&
        !followingPaused &&
        !serverRetired &&
        serverValidated

    private fun active() = pending().filter { it.follows() }

    fun stopFollowing(migrationId: String, isCurrent: () -> Boolean) {
        check(isCurrent()) { "Migration continuity expired" }
        require(pending().any { it.migrationId == migrationId && it.scopeIdentity == owner })
        rows.disableFollowing(migrationId, owner)
        refreshFollowingPauses()
        check(isCurrent()) { "Migration continuity expired" }
    }

    fun refreshFollowingPauses(cachedAliases: List<Payload>? = null) {
        topology.refreshFollowingPauses(pending(), cachedAliases ?: store?.identityAliases().orEmpty())
    }

    private fun locator(identity: aniyomi.domain.sync.causal.SecondaryContentIdentity) =
        MigrationLocator(identity.sourceId, identity.url, identity.itemUrl)

    fun validate(plan: MigrationPlan) {
        if (!plan.choices.replace) return
        val source = locator(plan.snapshot.source.identity)
        val destination = locator(plan.snapshot.destination.identity)
        val links = active().filter { it.replacesSource }
        require(links.filter { it.source == source }.all { it.destination == destination }) {
            "Migration source already has another replacement; review the correspondence"
        }
        val priorSourceLocators = HashSet<MigrationLocator>()
        for (link in links) {
            if (link.source == source && link.migrationId != plan.id) {
                for (pair in link.pairs) priorSourceLocators += pair.source
            }
        }
        val sourceById = plan.snapshot.source.items.associateBy { it.identity.itemId }
        for (chosen in plan.choices.pairs) {
            val item = locator(requireNotNull(sourceById[chosen.sourceItemId]).identity)
            require(item !in priorSourceLocators) { "Migration item already has a reviewed replacement" }
        }
        val linksBySource = links.groupBy { it.source }
        val resolved = resolveWithLinks(destination, linksBySource)
        require(source != resolved.destination && source !in addresses(destination, linksBySource)) {
            "Migration would create a replacement cycle"
        }
    }

    private fun addresses(
        start: MigrationLocator,
        linksBySource: Map<MigrationLocator, List<MigrationContinuityManifest>>,
    ): Set<MigrationLocator> {
        val seen = mutableSetOf<MigrationLocator>()
        var current = start
        while (seen.add(current)) {
            val targets = linksBySource[current].orEmpty().map { it.destination }.distinct()
            require(targets.size <= 1) { "Conflicting migration destinations require review" }
            current = targets.singleOrNull() ?: return seen
        }
        error("Migration replacement cycle requires review")
    }

    fun record(plan: MigrationPlan) {
        validate(plan)
        require(pending().none { it.migrationId == plan.id }) { "Migration continuity already exists" }
        val sourceLocator = locator(plan.snapshot.source.identity)
        val destinationLocator = locator(plan.snapshot.destination.identity)
        val snapshots = Snapshots()
        snapshots.capture(listOf(sourceLocator, destinationLocator))
        val sourceById = plan.snapshot.source.items.associateBy { it.identity.itemId }
        val destinationById = plan.snapshot.destination.items.associateBy { it.identity.itemId }
        val baselineVersion = if (scope == null) 1 else 2
        val pairs = plan.choices.pairs.map { pair ->
            val from = locator(requireNotNull(sourceById[pair.sourceItemId]).identity)
            val to = locator(requireNotNull(destinationById[pair.destinationItemId]).identity)
            val sourceState = snapshots[from]
            val destinationState = snapshots[to]
            val sourceRow = requireNotNull(sourceItem(from) { sourceState })
            val destinationRow = requireNotNull(rows.continuityItem(to))
            MigrationContinuityPair(
                from,
                to,
                fingerprint(sourceRow, sourceState, baselineVersion),
                fingerprint(destinationRow, destinationState, baselineVersion),
                sourceFieldBaselines = sourceFields(sourceRow, sourceState),
            )
        }.let { filterPublicPairsIfIncognito(sourceLocator, destinationLocator, it) }
        rows.saveContinuity(
            MigrationContinuityManifest(
                migrationId = plan.id,
                scopeIdentity = owner,
                source = sourceLocator,
                destination = destinationLocator,
                replacesSource = plan.choices.replace,
                pairs = pairs,
                collectionId = scope?.collectionId,
                baselineVersion = baselineVersion,
            ),
        )
        refreshFollowingPauses()
    }

    private fun filterPublicPairsIfIncognito(
        source: MigrationLocator,
        destination: MigrationLocator,
        pairs: List<MigrationContinuityPair>,
    ): List<MigrationContinuityPair> {
        if (!omitProgressForSource(source.sourceId) && !omitProgressForSource(destination.sourceId)) {
            return pairs
        }
        val selected = scope ?: return emptyList()
        val activeState = engine?.let { eng -> store?.let { eng.state(it) } } ?: return emptyList()
        val sourceEdition = EditionKey(selected.collectionId, stack, source.sourceId, source.url).id
        val destinationEdition = EditionKey(selected.collectionId, stack, destination.sourceId, destination.url).id
        return pairs.filter { pair ->
            val sourceUrl = pair.source.itemUrl ?: return@filter false
            val destinationUrl = pair.destination.itemUrl ?: return@filter false
            val sourceItem = ItemKey(sourceEdition, sourceUrl).id
            val destinationItem = ItemKey(destinationEdition, destinationUrl).id
            val canonicalSourceItem = activeState.itemAliases[sourceItem] ?: sourceItem
            val canonicalDestinationItem = activeState.itemAliases[destinationItem] ?: destinationItem
            canonicalSourceItem in activeState.items && canonicalDestinationItem in activeState.items
        }
    }

    fun resolve(original: MigrationLocator): MigrationContinuityResolution {
        val linksBySource = active().filter { it.replacesSource }.groupBy { it.source }
        return resolveWithLinks(original, linksBySource)
    }

    private fun resolveWithLinks(
        original: MigrationLocator,
        linksBySource: Map<MigrationLocator, List<MigrationContinuityManifest>>,
    ): MigrationContinuityResolution {
        val seen = mutableSetOf<MigrationLocator>()
        val applied = mutableListOf<String>()
        var current = original
        while (seen.add(current)) {
            val title = current.copy(itemUrl = null)
            val candidates = linksBySource[title].orEmpty()
            val targets = candidates.map { it.destination }.distinct()
            require(targets.size <= 1) { "Conflicting migration destinations require review" }
            if (targets.isEmpty()) return MigrationContinuityResolution(original, current, applied)
            val destination = targets.single()
            val link = candidates.last()
            applied += link.migrationId
            current = if (current.itemUrl == null) {
                destination
            } else {
                val mappings = LinkedHashSet<MigrationLocator>()
                for (candidate in candidates) {
                    for (pair in candidate.pairs) {
                        if (pair.source == current) mappings += pair.destination
                    }
                }
                require(mappings.size <= 1) { "Conflicting item correspondences require review" }
                mappings.singleOrNull() ?: return MigrationContinuityResolution(
                    original,
                    current,
                    applied,
                    unresolvedItem = true,
                )
            }
        }
        error("Migration replacement cycle requires review")
    }

    fun previewPosition(migrationId: String, sourceItemUrl: String): MigrationPositionReview {
        val link = requireNotNull(active().singleOrNull { it.migrationId == migrationId && it.replacesSource })
        val pair = requireNotNull(link.pairs.singleOrNull { it.source.itemUrl == sourceItemUrl })
        require(
            pair.status in
                setOf(MigrationContinuityStatus.NEEDS_POSITION_REVIEW, MigrationContinuityStatus.NEEDS_REVIEW),
        ) {
            "Migration review is not pending"
        }
        val snapshots = Snapshots()
        snapshots.capture(listOf(pair.source, pair.destination))
        val source =
            requireNotNull(sourceItem(pair.source) { snapshots[pair.source] }) { "Source catalogue is missing" }
        val destination =
            requireNotNull(destinationItem(pair.destination, snapshots[pair.destination])) {
                "Destination catalogue is missing"
            }
        require(
            pair.status == MigrationContinuityStatus.NEEDS_REVIEW ||
                !conflicted(source, snapshots[pair.source]) &&
                !conflicted(destination, snapshots[pair.destination]),
        ) {
            "Resolve progress conflicts first"
        }
        require(scope != null || rows.legacyContinuityAllowed(source) && rows.legacyContinuityAllowed(destination))
        return MigrationPositionReview(
            migrationId,
            pair.source,
            pair.destination,
            source.position,
            destination.position,
            fingerprint(source, snapshots[pair.source], link.baselineVersion),
            fingerprint(destination, snapshots[pair.destination], link.baselineVersion, pair.destination),
        )
    }

    fun resolvePosition(review: MigrationPositionReview, copyPosition: Boolean, isCurrent: () -> Boolean) {
        check(isCurrent()) { "Migration continuity expired" }
        val id = identityHash("migration-position-review-v1", review.toString(), copyPosition.toString())
        require(active().any { it.migrationId == review.migrationId }) { "Migration owner changed" }
        if (rows.hasPositionReview(id)) return
        require(review == previewPosition(review.migrationId, requireNotNull(review.source.itemUrl))) {
            "Migration position changed; review again"
        }
        val link = requireNotNull(active().singleOrNull { it.migrationId == review.migrationId })
        val pair = requireNotNull(link.pairs.singleOrNull { it.source == review.source })
        val snapshots = Snapshots()
        snapshots.capture(listOf(pair.source, pair.destination))
        val source = requireNotNull(sourceItem(pair.source) { snapshots[pair.source] })
        val destination = requireNotNull(destinationItem(pair.destination, snapshots[pair.destination]))
        require(!copyPosition || pair.status == MigrationContinuityStatus.NEEDS_POSITION_REVIEW) {
            "Conflicting migration state can only keep the destination"
        }
        if (copyPosition && source.position != destination.position) {
            val selected = destination.copy(position = source.position)
            if (scope == null) {
                rows.applyContinuity(destination, selected)
            } else {
                transfer(
                    review.migrationId,
                    identityHash(id, review.sourceBaseline),
                    selected,
                    destination,
                    requireNotNull(snapshots[pair.destination]),
                )
            }
        }
        check(isCurrent()) { "Migration continuity expired" }
        snapshots.refresh(listOf(pair.source, pair.destination))
        if (scope != null) {
            keepDestinationDecisions(
                link.migrationId,
                id,
                requireNotNull(destinationItem(pair.destination, snapshots[pair.destination])),
                requireNotNull(snapshots[pair.destination]),
            )
            check(isCurrent()) { "Migration continuity expired" }
            snapshots.refresh(listOf(pair.source, pair.destination))
        }
        rows.updateContinuity(
            link.migrationId,
            pair.copy(
                sourceBaseline = fingerprint(
                    requireNotNull(
                        sourceItem(pair.source) {
                            snapshots[pair.source]
                        },
                    ),
                    snapshots[pair.source],
                    link.baselineVersion,
                ),
                destinationBaseline = fingerprint(
                    requireNotNull(destinationItem(pair.destination, snapshots[pair.destination])),
                    snapshots[pair.destination],
                    link.baselineVersion,
                    pair.destination,
                ),
                status = MigrationContinuityStatus.WAITING_FOR_SERVER,
                sourceFieldBaselines = sourceFields(
                    requireNotNull(sourceItem(pair.source) { snapshots[pair.source] }),
                    snapshots[pair.source],
                ),
            ),
        )
        rows.acceptPositionReview(id, link.migrationId)
    }

    private data class ContinuityWork(
        val link: MigrationContinuityManifest,
        val ancestors: Set<String> = emptySet(),
        val expectedSource: String? = null,
    )

    private fun canonicalItem(locator: MigrationLocator, snapshot: SyncState?): String {
        val selected = scope ?: return migrationContinuityIdentity(stack, locator, null)
        val edition = EditionKey(selected.collectionId, stack, locator.sourceId, locator.url)
        val child = ItemKey(edition.id, requireNotNull(locator.itemUrl))
        return canonicalItem(child, snapshot)
    }

    private fun canonicalItem(child: ItemKey, snapshot: SyncState?): String {
        val derived = ItemKey(snapshot?.editionAliases?.get(child.editionId) ?: child.editionId, child.url).id
        return snapshot?.itemAliases?.get(child.id) ?: snapshot?.itemAliases?.get(derived) ?: derived
    }

    fun reconcile(
        affected: MigrationContinuityAffected? = null,
        isCurrent: () -> Boolean,
    ): MigrationContinuityResult {
        if (affected?.isEmpty == true || !rows.hasContinuity(owner)) return MigrationContinuityResult()
        val cachedAliases by lazy { store?.identityAliases().orEmpty() }
        if (affected?.topologyChanged == true) refreshFollowingPauses(cachedAliases)
        val selected = if (affected == null) {
            pending()
        } else {
            rows.affectedContinuity(
                owner,
                affected.withAliases(cachedAliases),
            )
        }
        if (selected.isEmpty()) return MigrationContinuityResult()
        var applied = 0
        var review = 0
        var missing = 0
        val snapshots = Snapshots()
        val queue = ArrayDeque(selected.filter { it.replacesSource && it.follows() }.map { ContinuityWork(it) })
        val visited = mutableSetOf<String>()
        while (queue.isNotEmpty()) {
            val work = queue.removeFirst()
            val link = work.link
            if (!link.follows()) continue
            if (omitProgressForSource(link.source.sourceId) || omitProgressForSource(link.destination.sourceId)) {
                continue
            }
            check(isCurrent()) { "Migration continuity expired" }
            for (pair in link.pairs) {
                if (scope != null) snapshots.capture(listOf(pair.source, pair.destination))
                val destination = destinationItem(pair.destination, snapshots[pair.destination])?.takeIf {
                    it.itemId > 0
                }
                val source = if (destination == null) null else sourceItem(pair.source) { snapshots[pair.source] }
                if (source == null || destination == null) {
                    rows.updateContinuity(
                        link.migrationId,
                        pair.copy(status = MigrationContinuityStatus.WAITING_FOR_CATALOG),
                    )
                    missing++
                    continue
                }
                val sourceState = snapshots[pair.source]
                val destinationState = snapshots[pair.destination]
                val sourceSummary = proofEvaluator.fingerprintSummary(source, sourceState, link.baselineVersion)
                val sourceNow = sourceSummary.overall
                val fieldsNow = sourceSummary.byField
                if (!visited.add("${link.migrationId}:${pair.source.itemUrl}:$sourceNow")) continue
                if (sourceNow == pair.sourceBaseline) {
                    if (pair.status == MigrationContinuityStatus.NEEDS_POSITION_REVIEW) review++
                    if (pair.status == MigrationContinuityStatus.WAITING_FOR_CATALOG ||
                        pair.sourceFieldBaselines != fieldsNow
                    ) {
                        rows.updateContinuity(
                            link.migrationId,
                            pair.copy(
                                status = if (pair.status == MigrationContinuityStatus.WAITING_FOR_CATALOG) {
                                    MigrationContinuityStatus.WAITING_FOR_SERVER
                                } else {
                                    pair.status
                                },
                                sourceFieldBaselines = fieldsNow,
                            ),
                        )
                    }
                    continue
                }
                val canonicalSource = canonicalItem(pair.source, sourceState)
                val canonicalDestination = canonicalItem(pair.destination, destinationState)
                val ancestry = if (work.expectedSource == null || work.expectedSource == canonicalSource) {
                    work.ancestors
                } else {
                    emptySet()
                }
                if (canonicalDestination == canonicalSource ||
                    canonicalDestination in ancestry ||
                    ancestry.size >= 128
                ) {
                    rows.updateContinuity(link.migrationId, pair.copy(status = MigrationContinuityStatus.NEEDS_REVIEW))
                    review++
                    continue
                }
                if (conflicted(source, sourceState) ||
                    conflicted(destination, destinationState) ||
                    scope == null &&
                    (!rows.legacyContinuityAllowed(source) || !rows.legacyContinuityAllowed(destination))
                ) {
                    rows.updateContinuity(link.migrationId, pair.copy(status = MigrationContinuityStatus.NEEDS_REVIEW))
                    review++
                    continue
                }
                val previousFields = priorSourceFields(link, pair, sourceState, isCurrent)
                if (previousFields == null) {
                    rows.updateContinuity(link.migrationId, pair.copy(status = MigrationContinuityStatus.NEEDS_REVIEW))
                    review++
                    continue
                }
                val changedFields = personalFields.filterTo(mutableSetOf()) { previousFields[it] != fieldsNow[it] }
                val coverage = keptReviewCoverage(link.migrationId, pair, changedFields, sourceState, destinationState)
                val destinationChanged =
                    fingerprint(destination, destinationState, link.baselineVersion, pair.destination) !=
                        pair.destinationBaseline ||
                        pair.status == MigrationContinuityStatus.NEEDS_REVIEW &&
                        !coverage.hasMarkers
                if (!coverage.allowed ||
                    destinationChanged &&
                    !derivedDestinationChange(link, pair, sourceState, destinationState, isCurrent)
                ) {
                    rows.updateContinuity(link.migrationId, pair.copy(status = MigrationContinuityStatus.NEEDS_REVIEW))
                    review++
                    continue
                }
                val positionReview = !source.completed &&
                    source.position > 0 &&
                    source.position != destination.position &&
                    (Field.POSITION in changedFields || pair.status == MigrationContinuityStatus.NEEDS_POSITION_REVIEW)
                val safe = source.copy(
                    completed = if (Field.COMPLETION in changedFields) source.completed else destination.completed,
                    bookmark = if (Field.BOOKMARK in changedFields) source.bookmark else destination.bookmark,
                    filler = if (Field.FILLER in changedFields) source.filler else destination.filler,
                    position = if (Field.POSITION in changedFields && source.position == 0L) {
                        0
                    } else {
                        destination.position
                    },
                )
                val changed = if (scope == null) {
                    val different = safe.completed != destination.completed ||
                        safe.bookmark != destination.bookmark ||
                        safe.position != destination.position ||
                        safe.filler != destination.filler
                    if (different) rows.applyContinuity(destination, safe)
                    different
                } else {
                    transfer(
                        link.migrationId,
                        sourceNow,
                        safe,
                        destination,
                        requireNotNull(destinationState),
                        changedFields.filterTo(mutableSetOf()) { it != Field.POSITION || source.position == 0L },
                    )
                }
                check(isCurrent()) { "Migration continuity expired" }
                if (changed) snapshots.refresh(listOf(pair.source, pair.destination))
                val sourceAfter = requireNotNull(sourceItem(pair.source) { snapshots[pair.source] })
                val destinationAfter = if (changed) {
                    requireNotNull(
                        destinationItem(pair.destination, snapshots[pair.destination]),
                    )
                } else {
                    destination
                }
                val updatedSourceSummary = proofEvaluator.fingerprintSummary(
                    sourceAfter,
                    snapshots[pair.source],
                    link.baselineVersion,
                )
                rows.updateContinuity(
                    link.migrationId,
                    pair.copy(
                        sourceBaseline = updatedSourceSummary.overall,
                        sourceFieldBaselines = updatedSourceSummary.byField,
                        destinationBaseline = fingerprint(
                            destinationAfter,
                            snapshots[pair.destination],
                            link.baselineVersion,
                            pair.destination,
                        ),
                        status = if (positionReview) {
                            MigrationContinuityStatus.NEEDS_POSITION_REVIEW
                        } else {
                            MigrationContinuityStatus.WAITING_FOR_SERVER
                        },
                    ),
                )
                if (changed) {
                    applied++
                    val target = migrationContinuityIdentity(stack, pair.destination, scope?.collectionId)
                    val followers = rows.affectedContinuity(
                        owner,
                        MigrationContinuityAffected(
                            itemIds = setOf(target),
                            observedEditionIds = scope?.let {
                                setOf(
                                    EditionKey(
                                        it.collectionId,
                                        stack,
                                        pair.destination.sourceId,
                                        pair.destination.url,
                                    ).id,
                                )
                            }.orEmpty(),
                        ).withAliases(cachedAliases),
                    )
                    followers.filter { it.follows() && it.replacesSource }.forEach { follower ->
                        val pairs = follower.pairs.filter {
                            canonicalItem(it.source, destinationState) == canonicalDestination
                        }
                        if (pairs.isNotEmpty()) {
                            queue.addLast(
                                ContinuityWork(
                                    follower.copy(pairs = pairs),
                                    ancestry + canonicalSource,
                                    canonicalDestination,
                                ),
                            )
                        }
                    }
                }
                if (positionReview) review++
            }
        }
        return MigrationContinuityResult(applied, review, missing)
    }

    private fun keepDestinationDecisions(
        migration: String,
        reviewId: String,
        destination: MigrationContinuityItem,
        observed: SyncState,
    ) {
        val (edition, child) = keys(destination)
        val parent = observed.editionAliases[edition.id] ?: edition.id
        val item = canonicalItem(child, observed)
        val cycle = currentCycle(destination, observed)
        val namespace = migrationReviewSource(migration)
        val operations = personalFields.filter { it != Field.FILLER || stack == Stack.ANIME }.map { kind ->
            val field = FieldRef(
                kind,
                parent,
                item,
                cycle = cycle.takeIf {
                    kind == Field.COMPLETION ||
                        kind == Field.POSITION
                },
            )
            val id =
                identityHash(
                    "migration-keep-destination-decision-v1",
                    reviewId,
                    field.toString(),
                    requireNotNull(scope).deviceId,
                )
            val choice = when (kind) {
                Field.COMPLETION -> Value.BooleanValue(destination.completed)
                Field.BOOKMARK -> Value.BooleanValue(destination.bookmark)
                Field.FILLER -> Value.BooleanValue(requireNotNull(destination.filler))
                Field.POSITION -> Value.PositionValue(
                    if (stack ==
                        Stack.MANGA
                    ) {
                        Position.Pages(destination.position)
                    } else {
                        Position.Milliseconds(destination.position)
                    },
                    ProgressCycles.importBranch(namespace, id),
                )
                else -> error("Not a personal migration review")
            }
            val basis = observed.registers[field]?.provenance.orEmpty()
            StableReviewedOperation(id, ImportDecision(namespace, id, basis, field, choice), basis)
        }
        writeMigrationDecisions(destination, observed, operations)
    }

    private data class KeptReviewCoverage(val hasMarkers: Boolean, val allowed: Boolean)

    private fun keptReviewCoverage(
        migration: String,
        pair: MigrationContinuityPair,
        fields: Set<Field>,
        source: SyncState?,
        destination: SyncState?,
        groups: MigrationRegisterGroups = registerGroups,
    ): KeptReviewCoverage {
        val selected = scope ?: return KeptReviewCoverage(false, true)
        val sourceState = source ?: return KeptReviewCoverage(false, false)
        val destinationState = destination ?: return KeptReviewCoverage(false, false)
        val persistence = store ?: return KeptReviewCoverage(false, false)
        fun item(locator: MigrationLocator, snapshot: SyncState): String = canonicalItem(locator, snapshot)
        val destinationFields = groups.fields(destinationState, item(pair.destination, destinationState))
            .associate { it.first.kind to it.second }
        val sourceFields = groups.fields(sourceState, item(pair.source, sourceState))
            .associate { it.first.kind to it.second }
        val targets = personalTarget(pair.source, sourceState)
        val destinationTargets = personalTarget(pair.destination, destinationState)
        fun inScope(operation: Operation) = operation.collectionId == selected.collectionId &&
            operation.dataEpoch == selected.dataEpoch &&
            operation.stack == stack
        var hasMarkers = false
        for (field in fields) {
            val provenance = destinationFields[field]?.provenance.orEmpty()
            val destinationEvents = provenance.mapNotNull(persistence::eventById)
            if (destinationEvents.size != provenance.size) return KeptReviewCoverage(true, false)
            val markers = destinationEvents.filter { event ->
                val operation = event.decoded
                val payload = operation.payload as? ImportDecision
                event.status == "applied" &&
                    inScope(operation) &&
                    destinationTargets(operation) &&
                    operation.origin == Origin.IMPORT &&
                    payload?.importSourceId == migrationReviewSource(migration) &&
                    payload.decisionId == operation.operationId &&
                    payload.field?.kind == field
            }
            if (markers.isEmpty()) continue
            hasMarkers = true
            val rootIds = sourceFields[field]?.provenance.orEmpty()
            val roots = rootIds.mapNotNull(persistence::eventById)
            if (roots.size != rootIds.size ||
                roots.isEmpty() ||
                roots.any { event ->
                    val operation = event.decoded
                    val rootField = when (val payload = operation.payload) {
                        is SetCompletion -> field == Field.COMPLETION
                        is SetBookmark -> field == Field.BOOKMARK
                        is SetFiller -> field == Field.FILLER
                        is Advance, is Reposition -> field == Field.POSITION
                        is ResetProgress -> field == Field.COMPLETION || field == Field.POSITION
                        is ResolveConflict -> payload.field.kind == field
                        else -> false
                    }
                    event.status != "applied" ||
                        !inScope(operation) ||
                        operation.origin != Origin.LOCAL_PUBLIC ||
                        !rootField ||
                        !targets(operation) ||
                        markers.any { marker ->
                            (operation.context[marker.decoded.deviceId] ?: 0L) < marker.decoded.sequence
                        }
                }
            ) {
                return KeptReviewCoverage(true, false)
            }
        }
        return KeptReviewCoverage(hasMarkers, true)
    }

    private data class MigrationProofCut(
        val sourceFingerprint: String,
        val destinationFingerprint: String,
        val source: MigrationContinuityItem,
        val destination: MigrationContinuityItem,
        val fields: Map<Field, FieldRef>,
        val bases: Map<Field, Set<String>>,
        val sourceFieldFingerprints: Map<Field, String>,
        val reviewCoverage: Map<Field, Boolean>,
        val blocked: Boolean,
    )

    private fun personalTarget(locator: MigrationLocator, snapshot: SyncState): (Operation) -> Boolean {
        val selected = scope ?: return { false }
        val edition = EditionKey(selected.collectionId, stack, locator.sourceId, locator.url)
        val child = ItemKey(edition.id, locator.itemUrl ?: return { false })
        val parent = snapshot.editionAliases[edition.id] ?: edition.id
        val item = canonicalItem(child, snapshot)
        fun matches(editionId: String?, itemId: String?) =
            editionId != null &&
                (snapshot.editionAliases[editionId] ?: editionId) == parent &&
                itemId != null &&
                (snapshot.itemAliases[itemId] ?: itemId) == item
        return { operation ->
            when (val payload = operation.payload) {
                is SetCompletion -> matches(payload.editionId, payload.itemId)
                is SetBookmark -> matches(payload.editionId, payload.itemId)
                is SetFiller -> matches(payload.editionId, payload.itemId)
                is Advance -> matches(payload.editionId, payload.itemId)
                is Reposition -> matches(payload.editionId, payload.itemId)
                is ResetProgress -> (snapshot.editionAliases[payload.editionId] ?: payload.editionId) == parent &&
                    (payload.itemId == null || matches(payload.editionId, payload.itemId))
                is ResolveConflict ->
                    payload.field.kind in personalFields &&
                        matches(payload.field.editionId, payload.field.itemId)
                is ImportDecision -> payload.field?.let {
                    it.kind in personalFields && matches(it.editionId, it.itemId)
                } == true
                else -> false
            }
        }
    }

    private fun derivedDestinationChange(
        link: MigrationContinuityManifest,
        pair: MigrationContinuityPair,
        sourceState: SyncState?,
        destinationState: SyncState?,
        isCurrent: () -> Boolean,
    ): Boolean {
        val selected = scope ?: return false
        val sourceSnapshot = sourceState ?: return false
        val destinationSnapshot = destinationState ?: return false
        val persistence = store ?: return false
        val target = personalTarget(pair.destination, destinationSnapshot)
        val sourceTarget = personalTarget(pair.source, sourceSnapshot)
        val destinationEdition =
            EditionKey(selected.collectionId, stack, pair.destination.sourceId, pair.destination.url)
        val destinationItem = ItemKey(destinationEdition.id, requireNotNull(pair.destination.itemUrl))
        val canonicalItem = canonicalItem(destinationItem, destinationSnapshot)
        val candidateIds = registerGroups.fields(destinationSnapshot, canonicalItem)
            .flatMap { it.second.provenance }.toSet()
        val candidates = candidateIds.mapNotNull(persistence::eventById).filter {
            val payload = it.decoded.payload as? ImportDecision
            payload?.importSourceId == migrationImportSource(link.migrationId) && target(it.decoded)
        }
        if (candidates.isEmpty()) return false
        val replay = requireNotNull(engine).migrationContextReplay(persistence)
        val destinationEvents = replay.events.filter { target(it.decoded) }
        if (destinationEvents.any { it.status != "applied" }) return false
        val summaries = mutableMapOf<Map<String, Long>, MigrationProofCut?>()
        fun summary(context: Map<String, Long>): MigrationProofCut? {
            check(isCurrent()) { "Migration continuity expired" }
            if (context in summaries) return summaries[context]
            if (summaries.size >= 64) return null
            val snapshot = replay.at(context)
            if (snapshot == null) {
                summaries[context.toMap()] = null
                return null
            }
            val source = sourceItem(pair.source) { snapshot } ?: return null
            val destination = sourceItem(pair.destination) { snapshot } ?: return null
            val (edition, child) = keys(destination)
            val parent = snapshot.editionAliases[edition.id] ?: edition.id
            val item = canonicalItem(child, snapshot)
            val cycle = currentCycle(destination, snapshot)
            val fields = personalFields.associateWith { kind ->
                FieldRef(
                    kind,
                    parent,
                    item,
                    cycle = cycle.takeIf {
                        kind == Field.COMPLETION || kind == Field.POSITION
                    },
                )
            }
            val groups = MigrationRegisterGroups(personalFields)
            return MigrationProofCut(
                fingerprint(source, snapshot, link.baselineVersion, pair.source, groups),
                fingerprint(destination, snapshot, link.baselineVersion, pair.destination, groups),
                source,
                destination,
                fields,
                fields.mapValues { (_, field) -> snapshot.registers[field]?.provenance.orEmpty() },
                personalFields.associateWith { portableFingerprint(pair.source, snapshot, groups, it) },
                personalFields.associateWith {
                    keptReviewCoverage(link.migrationId, pair, setOf(it), snapshot, snapshot, groups).allowed
                },
                conflicted(source, snapshot) || conflicted(destination, snapshot),
            ).also {
                check(isCurrent()) { "Migration continuity expired" }
                summaries[context.toMap()] = it
            }
        }
        val frozenFields by lazy {
            val saved = (rows as? MigrationTransportRows)?.transport(link.migrationId, owner)
            val manifest = saved?.payload?.let {
                runCatching { Json.decodeFromString<MigrationTransferManifest>(it) }.getOrNull()
            }
            val frozen = manifest?.takeIf {
                it.dataEpoch == selected.dataEpoch && it.source == link.source && it.destination == link.destination
            }?.pairs?.singleOrNull {
                it.sourceItemUrl == pair.source.itemUrl && it.destinationItemUrl == pair.destination.itemUrl
            }
            frozen?.let {
                priorSourceFields(
                    link.copy(baselineVersion = 2),
                    pair.copy(sourceBaseline = it.sourceBaseline, sourceFieldBaselines = null),
                    sourceSnapshot,
                    isCurrent,
                )
            }
        }
        val recognized = mutableMapOf<String, Boolean>()
        fun derived(event: Event): Boolean = recognized.getOrPut(event.decoded.operationId) {
            val operation = event.decoded
            val payload = operation.payload as? ImportDecision ?: return@getOrPut false
            val field = payload.field ?: return@getOrPut false
            if (operation.origin != Origin.IMPORT ||
                operation.collectionId != selected.collectionId ||
                operation.dataEpoch != selected.dataEpoch ||
                operation.stack != stack ||
                payload.importSourceId != migrationImportSource(link.migrationId) ||
                payload.decisionId != operation.operationId ||
                payload.activity != null ||
                payload.recoverHistory ||
                field.kind !in personalFields ||
                operation.basis != payload.previewBasis
            ) {
                return@getOrPut false
            }
            val before = summary(operation.context) ?: return@getOrPut false
            if (before.blocked ||
                before.fields[field.kind] != field ||
                before.bases[field.kind] != payload.previewBasis ||
                before.reviewCoverage[field.kind] != true
            ) {
                return@getOrPut false
            }
            val id = identityHash(
                "migration-continuity-decision-v2",
                link.migrationId,
                before.sourceFingerprint,
                field.toString(),
                operation.deviceId,
            )
            if (id != operation.operationId) return@getOrPut false
            val source = before.source
            val destination = before.destination
            val differs = when (field.kind) {
                Field.COMPLETION -> source.completed != destination.completed
                Field.BOOKMARK -> source.bookmark != destination.bookmark
                Field.FILLER -> source.filler != destination.filler
                Field.POSITION -> source.position != destination.position
                else -> false
            }
            if (!differs) {
                val original = frozenFields ?: return@getOrPut false
                if (original[field.kind] == before.sourceFieldFingerprints[field.kind]) return@getOrPut false
            }
            when (field.kind) {
                Field.COMPLETION -> payload.choice == Value.BooleanValue(source.completed)
                Field.BOOKMARK -> payload.choice == Value.BooleanValue(source.bookmark)
                Field.FILLER -> source.filler != null && payload.choice == Value.BooleanValue(source.filler)
                Field.POSITION ->
                    source.position == 0L &&
                        payload.choice == Value.PositionValue(
                            if (stack == Stack.MANGA) Position.Pages(0) else Position.Milliseconds(0),
                            ProgressCycles.importBranch(migrationImportSource(link.migrationId), operation.operationId),
                        )
                else -> false
            }
        }
        fun proves(context: Map<String, Long>): Boolean {
            val cut = summary(context) ?: return false
            if (cut.destinationFingerprint != pair.destinationBaseline) return false
            val changes = destinationEvents.filter {
                it.decoded.sequence > (context[it.decoded.deviceId] ?: 0L)
            }
            return changes.isNotEmpty() && changes.all(::derived)
        }
        val relevant = candidates + replay.events.asReversed().filter {
            it.status == "applied" && (sourceTarget(it.decoded) || target(it.decoded))
        }
        val cuts = relevant.distinctBy { it.decoded.operationId }.take(16).flatMap {
            val operation = it.decoded
            listOf(operation.context, operation.context + (operation.deviceId to operation.sequence))
        }.distinct()
        if (cuts.any(::proves)) return true
        for (left in cuts) {
            for (right in cuts) {
                if (summaries.size >= 64) return false
                val joined = (left.keys + right.keys).associateWith { maxOf(left[it] ?: 0L, right[it] ?: 0L) }
                if (proves(joined)) return true
            }
        }
        return false
    }

    private fun sourceItem(locator: MigrationLocator, snapshot: () -> SyncState?): MigrationContinuityItem? {
        if (scope == null) return rows.continuityItem(locator)
        val observed = snapshot() ?: return null
        val edition = EditionKey(scope.collectionId, stack, locator.sourceId, locator.url)
        val child = ItemKey(edition.id, locator.itemUrl ?: return null)
        val parent = observed.editionAliases[edition.id] ?: edition.id
        val item = canonicalItem(child, observed)
        val declaration = observed.items[item].orEmpty().firstOrNull()?.value
        val title = observed.editions[parent].orEmpty().firstOrNull()?.value
        val root = observed.editionCycles[parent] ?: ProgressCycles.editionRoot(scope.collectionId, stack, parent)
        val cycle = observed.itemCycles[item] ?: CycleRef(root, ProgressCycles.itemRoot(root, item))
        fun field(kind: Field): Value? = observed.registers[
            FieldRef(
                kind,
                parent,
                item,
                cycle = if (kind == Field.COMPLETION ||
                    kind == Field.POSITION
                ) {
                    cycle
                } else {
                    null
                },
            ),
        ]?.value
        val position = when (val value = (field(Field.POSITION) as? Value.PositionValue)?.position) {
            is Position.Pages -> value.pageIndex
            is Position.Milliseconds -> value.positionMs
            else -> 0L
        }
        return MigrationContinuityItem(
            locator, -1L, -1L, title?.name.orEmpty(), declaration?.name.orEmpty(),
            (field(Field.COMPLETION) as? Value.BooleanValue)?.value ?: false,
            (field(Field.BOOKMARK) as? Value.BooleanValue)?.value ?: false,
            position,
            if (stack == Stack.ANIME) (field(Field.FILLER) as? Value.BooleanValue)?.value ?: false else null,
        )
    }

    private inner class Snapshots {
        private val snapshots = mutableMapOf<String, SyncState>()

        fun capture(locators: Collection<MigrationLocator>) {
            val selected = scope ?: return
            val missing = locators.map {
                EditionKey(selected.collectionId, stack, it.sourceId, it.url)
            }.filterTo(mutableSetOf()) { it.id !in snapshots }
            if (missing.isNotEmpty()) {
                snapshots.putAll(requireNotNull(engine).reviewedBackupStates(requireNotNull(store), missing))
            }
        }

        operator fun get(locator: MigrationLocator): SyncState? {
            val selected = scope ?: return null
            val key = EditionKey(selected.collectionId, stack, locator.sourceId, locator.url)
            return snapshots.getValue(key.id)
        }

        fun refresh(locators: Collection<MigrationLocator>) {
            val selected = scope ?: return
            locators.forEach { snapshots.remove(EditionKey(selected.collectionId, stack, it.sourceId, it.url).id) }
            capture(locators)
        }
    }

    private fun keys(item: MigrationContinuityItem): Pair<EditionKey, ItemKey> {
        val selected = requireNotNull(scope)
        val edition = EditionKey(selected.collectionId, stack, item.locator.sourceId, item.locator.url)
        return edition to ItemKey(edition.id, requireNotNull(item.locator.itemUrl))
    }

    private fun relevant(
        item: MigrationContinuityItem,
        state: SyncState,
        groups: MigrationRegisterGroups = registerGroups,
    ): List<Pair<FieldRef, String>> = proofEvaluator.relevant(item, state, groups)

    private fun fingerprint(
        item: MigrationContinuityItem,
        state: SyncState?,
        version: Int = 1,
        anchor: MigrationLocator = item.locator,
        groups: MigrationRegisterGroups = registerGroups,
    ): String {
        if (version == 2) return portableFingerprint(anchor, requireNotNull(state), groups)
        return proofEvaluator.fingerprintSummary(item, state, version, MigrationLocatorAlias(anchor)).overall
    }

    private fun reviewedCycle(
        reviewedEdition: String,
        reviewedItem: String,
        canonicalEdition: String,
        canonicalItem: String,
        current: CycleRef,
        state: SyncState,
    ): CycleRef = proofEvaluator.reviewedCycle(
        reviewedEdition,
        reviewedItem,
        canonicalEdition,
        canonicalItem,
        current,
        state,
    )

    private fun destinationItem(locator: MigrationLocator, state: SyncState?): MigrationContinuityItem? {
        rows.continuityItem(locator)?.takeIf { it.itemId > 0 }?.let { return it }
        val selected = scope ?: return null
        val snapshot = state ?: return null
        val repository = store ?: return null
        val edition = EditionKey(selected.collectionId, stack, locator.sourceId, locator.url)
        val child = ItemKey(edition.id, locator.itemUrl ?: return null)
        val parent = snapshot.editionAliases[edition.id] ?: edition.id
        val item = canonicalItem(child, snapshot)
        val equivalents = snapshot.itemAliases.filterValues { it == item }.keys + item + child.id
        val candidates = equivalents.mapNotNull { identity ->
            val childBinding = repository.binding("item", identity) ?: return@mapNotNull null
            val childId = childBinding.localId ?: return@mapNotNull null
            val parentBinding = childBinding.parentId?.let { repository.binding("edition", it) }
                ?: return@mapNotNull null
            val parentId = parentBinding.localId ?: return@mapNotNull null
            val nativeParent = repository.edition(parentId) ?: return@mapNotNull null
            val nativeChild = repository.item(childId) ?: return@mapNotNull null
            val physicalParent = EditionKey(selected.collectionId, stack, nativeParent.source, nativeParent.url)
            val physicalChild = ItemKey(physicalParent.id, nativeChild.url)
            if (nativeChild.parent != parentId ||
                parentBinding.stableId != physicalParent.id ||
                childBinding.stableId != physicalChild.id ||
                parentBinding.sourceId != physicalParent.sourceId ||
                parentBinding.fingerprint != ItemKey("fingerprint", physicalParent.url).urlHash ||
                childBinding.fingerprint != physicalChild.urlHash ||
                (snapshot.editionAliases[physicalParent.id] ?: physicalParent.id) != parent ||
                canonicalItem(physicalChild, snapshot) != item ||
                repository.historyOwnershipConflict(parentId, childId)
            ) {
                return@mapNotNull null
            }
            val physical = MigrationLocator(physicalParent.sourceId, physicalParent.url, physicalChild.url)
            rows.continuityItem(physical)?.takeIf { it.editionId == parentId && it.itemId == childId && it.itemId > 0 }
        }.distinctBy { it.editionId to it.itemId }
        return candidates.singleOrNull()
    }

    private fun portableFingerprint(
        locator: MigrationLocator,
        state: SyncState,
        groups: MigrationRegisterGroups = registerGroups,
        kind: Field? = null,
    ): String {
        val item = requireNotNull(sourceItem(locator) { state })
        val summary = proofEvaluator.portableFingerprintSummary(item, state, groups)
        return if (kind == null) summary.overall else summary.byField.getValue(kind)
    }

    private fun sourceFields(item: MigrationContinuityItem, state: SyncState?): Map<Field, String> =
        proofEvaluator.sourceFields(item, state)

    private fun priorSourceFields(
        link: MigrationContinuityManifest,
        pair: MigrationContinuityPair,
        sourceSnapshot: SyncState?,
        isCurrent: () -> Boolean,
    ): Map<Field, String>? {
        if (!pair.sourceBaseline.matches(MigrationProofEvaluator.HEX_64_REGEX)) return null
        pair.sourceFieldBaselines?.takeIf { baselines ->
            baselines.keys == personalFields &&
                baselines.values.all { it.matches(MigrationProofEvaluator.HEX_64_REGEX) }
        }?.let { return it }
        val selected = scope ?: return null
        val snapshot = sourceSnapshot ?: return null
        val replay = requireNotNull(engine).migrationContextReplay(requireNotNull(store))
        val edition = EditionKey(selected.collectionId, stack, pair.source.sourceId, pair.source.url)
        val canonical = snapshot.editionAliases[edition.id] ?: edition.id
        val child = ItemKey(edition.id, requireNotNull(pair.source.itemUrl))
        val canonicalItem = canonicalItem(child, snapshot)
        val currentIds = registerGroups.fields(snapshot, canonicalItem).flatMap { it.second.provenance }.toSet()
        val related = replay.events.filter { event ->
            event.status == "applied" &&
                (
                    event.decoded.operationId in currentIds ||
                        aniyomi.domain.sync.causal.SyncReducer.reviewedEditionId(event.decoded.payload)?.let {
                            (snapshot.editionAliases[it] ?: it) == canonical
                        } == true
                    )
        }
        val candidates = related.asReversed().sortedByDescending { it.decoded.operationId in currentIds }.take(16)
            .flatMap { event ->
                val operation = event.decoded
                listOf(operation.context, operation.context + (operation.deviceId to operation.sequence))
            }.distinct()
        val examined = mutableSetOf<Map<String, Long>>()
        fun matching(context: Map<String, Long>): Map<Field, String>? {
            check(isCurrent()) { "Migration continuity expired" }
            if (!examined.add(context) || examined.size > 64) return null
            val cut = replay.at(context) ?: return null
            val item = sourceItem(pair.source) { cut } ?: return null
            val groups = MigrationRegisterGroups(personalFields)
            if (fingerprint(item, cut, link.baselineVersion, pair.source, groups) != pair.sourceBaseline) return null
            return personalFields.associateWith { portableFingerprint(pair.source, cut, groups, it) }
        }
        for (context in candidates) matching(context)?.let { return it }
        for (left in candidates) {
            for (right in candidates) {
                if (examined.size >= 64) return null
                val joined = (left.keys + right.keys).associateWith { maxOf(left[it] ?: 0L, right[it] ?: 0L) }
                matching(joined)?.let { return it }
            }
        }
        return null
    }

    fun export(manifest: MigrationContinuityManifest): MigrationTransferManifest {
        val selected = requireNotNull(scope)
        require(manifest.scopeIdentity == owner && manifest.collectionId == selected.collectionId)
        val snapshots = Snapshots()
        if (manifest.baselineVersion == 1) snapshots.capture(listOf(manifest.source, manifest.destination))
        fun portable(pair: MigrationContinuityPair, source: Boolean): String {
            val baseline = if (source) pair.sourceBaseline else pair.destinationBaseline
            if (manifest.baselineVersion == 2) return baseline
            val locator = if (source) pair.source else pair.destination
            val state = requireNotNull(snapshots[locator])
            val item = if (source) sourceItem(locator) { state } else rows.continuityItem(locator)
            if (item == null || fingerprint(item, state) != baseline) {
                return identityHash("migration-baseline-review-v1", manifest.migrationId, source.toString(), baseline)
            }
            return portableFingerprint(locator, state)
        }
        val exportPairs = filterPublicPairsIfIncognito(manifest.source, manifest.destination, manifest.pairs)
        return MigrationTransferManifest(
            manifest.migrationId,
            selected.dataEpoch,
            manifest.source,
            manifest.destination,
            manifest.replacesSource,
            exportPairs.sortedBy { it.source.itemUrl }.map { pair ->
                MigrationTransferPair(
                    requireNotNull(pair.source.itemUrl),
                    requireNotNull(pair.destination.itemUrl),
                    portable(pair, source = true),
                    portable(pair, source = false),
                )
            },
        )
    }

    fun import(manifest: MigrationTransferManifest) {
        val selected = requireNotNull(scope)
        require(manifest.dataEpoch == selected.dataEpoch)
        require(manifest.source.itemUrl == null && manifest.destination.itemUrl == null)
        require(manifest.source != manifest.destination)
        require(manifest.source.sourceId != 0L && manifest.destination.sourceId != 0L)
        require(manifest.pairs.size <= 16_384)
        require(manifest.pairs.map { it.sourceItemUrl }.distinct().size == manifest.pairs.size)
        require(manifest.pairs.map { it.destinationItemUrl }.distinct().size == manifest.pairs.size)
        val existing = pending()
        val same = existing.singleOrNull { it.migrationId == manifest.migrationId }
        if (same != null) {
            require(
                same.source == manifest.source &&
                    same.destination == manifest.destination &&
                    same.replacesSource == manifest.replacesSource &&
                    same.pairs.map { it.source.itemUrl to it.destination.itemUrl }.toSet() ==
                    manifest.pairs.map { it.sourceItemUrl to it.destinationItemUrl }.toSet(),
            )
            return
        }
        if (manifest.replacesSource) {
            val links = existing.filter { it.replacesSource && it.follows() && it.serverRevision != null }
            require(links.filter { it.source == manifest.source }.all { it.destination == manifest.destination })
            require(manifest.source !in addresses(manifest.destination, links.groupBy { it.source }))
            val mappings = links.filter { it.source == manifest.source }.flatMap { it.pairs }
            val existingBySource = mappings.associate { it.source.itemUrl to it.destination.itemUrl }
            require(
                manifest.pairs.none { incoming ->
                    existingBySource[incoming.sourceItemUrl]?.let { it != incoming.destinationItemUrl } == true
                },
            )
        }
        val pairs = manifest.pairs.map { pair ->
            require(pair.sourceItemUrl.isNotBlank() && pair.destinationItemUrl.isNotBlank())
            require(pair.sourceBaseline.matches(MigrationProofEvaluator.HEX_64_REGEX))
            require(pair.destinationBaseline.matches(MigrationProofEvaluator.HEX_64_REGEX))
            MigrationContinuityPair(
                manifest.source.copy(itemUrl = pair.sourceItemUrl),
                manifest.destination.copy(itemUrl = pair.destinationItemUrl),
                pair.sourceBaseline,
                pair.destinationBaseline,
            )
        }
        rows.saveContinuity(
            MigrationContinuityManifest(
                migrationId = manifest.migrationId,
                scopeIdentity = owner,
                source = manifest.source,
                destination = manifest.destination,
                replacesSource = manifest.replacesSource,
                pairs = pairs,
                collectionId = selected.collectionId,
                baselineVersion = 2,
            ),
        )
    }

    private fun conflicted(item: MigrationContinuityItem, state: SyncState?): Boolean {
        state ?: return false
        val (edition, child) = keys(item)
        val parent = state.editionAliases[edition.id] ?: edition.id
        val canonical = canonicalItem(child, state)
        return parent in state.blockedEditions ||
            registerGroups.fields(state, canonical).any { (field, value) ->
                field.kind in personalFields && value.candidates.size > 1
            }
    }

    private fun currentCycle(item: MigrationContinuityItem, state: SyncState): CycleRef {
        val (edition, child) = keys(item)
        val selected = requireNotNull(scope)
        val parent = state.editionAliases[edition.id] ?: edition.id
        val canonical = canonicalItem(child, state)
        val root = state.editionCycles[parent] ?: ProgressCycles.editionRoot(selected.collectionId, stack, parent)
        return state.itemCycles[canonical] ?: CycleRef(root, ProgressCycles.itemRoot(root, canonical))
    }

    private fun transfer(
        migration: String,
        sourceFingerprint: String,
        source: MigrationContinuityItem,
        destination: MigrationContinuityItem,
        observed: SyncState,
        authoritativeFields: Set<Field> = emptySet(),
    ): Boolean {
        val (edition, child) = keys(destination)
        val cycle = currentCycle(destination, observed)
        val parent = observed.editionAliases[edition.id] ?: edition.id
        val item = canonicalItem(child, observed)
        val fields = listOfNotNull(
            FieldRef(Field.COMPLETION, parent, item, cycle = cycle).takeIf {
                Field.COMPLETION in authoritativeFields || source.completed != destination.completed
            },
            FieldRef(Field.BOOKMARK, parent, item).takeIf {
                Field.BOOKMARK in authoritativeFields || source.bookmark != destination.bookmark
            },
            FieldRef(Field.FILLER, parent, item).takeIf {
                source.filler != null && (Field.FILLER in authoritativeFields || source.filler != destination.filler)
            },
            FieldRef(Field.POSITION, parent, item, cycle = cycle).takeIf {
                Field.POSITION in authoritativeFields || source.position != destination.position
            },
        )
        if (fields.isEmpty()) return false
        val operations = fields.map { field ->
            val basis = observed.registers[field]?.provenance.orEmpty()
            val id = identityHash(
                "migration-continuity-decision-v2",
                migration,
                sourceFingerprint,
                field.toString(),
                requireNotNull(scope).deviceId,
            )
            val value = when (field.kind) {
                Field.COMPLETION -> Value.BooleanValue(source.completed)
                Field.BOOKMARK -> Value.BooleanValue(source.bookmark)
                Field.FILLER -> Value.BooleanValue(requireNotNull(source.filler))
                Field.POSITION -> Value.PositionValue(
                    if (stack ==
                        Stack.MANGA
                    ) {
                        Position.Pages(source.position)
                    } else {
                        Position.Milliseconds(source.position)
                    },
                    ProgressCycles.importBranch(migrationImportSource(migration), id),
                )
                else -> error("Not a personal migration transfer")
            }
            StableReviewedOperation(
                id,
                ImportDecision(migrationImportSource(migration), id, basis, field, value),
                basis,
            )
        }
        return writeMigrationDecisions(destination, observed, operations)
    }

    private fun writeMigrationDecisions(
        destination: MigrationContinuityItem,
        observed: SyncState,
        operations: List<StableReviewedOperation>,
    ): Boolean {
        val author = requireNotNull(engine)
        val repository = requireNotNull(store)
        val (edition, child) = keys(destination)
        val batched = author.writeReviewedBackupBatch(repository, {}, edition, null) { batch ->
            if (edition.id !in
                batch.state.editions
            ) {
                batch.author(listOf(DeclareEdition(edition, destination.title, "")))
            }
            batch.bindEdition(edition, destination.editionId)
            if (child.id !in batch.state.items) batch.author(listOf(DeclareItem(child, destination.name)))
            batch.bindItem(child, destination.itemId)
            (batch as StableReviewedBatch).authorStable(operations)
            true
        }
        if (batched == true) return true
        repository.deferProjection = true
        if (edition.id !in observed.editions) {
            author.author(repository, DeclareEdition(edition, destination.title, ""), emptySet(), Origin.IMPORT, null)
        }
        author.bindEdition(repository, edition, destination.editionId)
        if (child.id !in observed.items) {
            author.author(repository, DeclareItem(child, destination.name), emptySet(), Origin.IMPORT, null)
        }
        author.bindItem(repository, child, destination.itemId)
        operations.forEach { operation ->
            author.author(repository, operation.payload, operation.basis, Origin.IMPORT, operation.operationId)
        }
        repository.deferProjection = false
        author.refresh(repository)
        return true
    }

    private companion object {
        val personalFields = setOf(Field.COMPLETION, Field.BOOKMARK, Field.FILLER, Field.POSITION)
    }
}

internal fun migrationImportSource(migrationId: String): String =
    if (migrationId.matches(MigrationProofEvaluator.HEX_64_REGEX)) {
        migrationId
    } else {
        identityHash("migration-continuity-import-v1", migrationId)
    }

internal fun migrationReviewSource(migrationId: String): String = identityHash(
    "migration-keep-destination-v1",
    migrationId,
)
