package aniyomi.domain.sync.causal

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.domain.category.model.Category
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Identity observed by a secondary view; local IDs never become wire identities. */
data class SecondaryContentIdentity(
    val editionId: Long,
    val sourceId: Long,
    val url: String,
    val itemId: Long = -1,
    val itemUrl: String? = null,
    val editionGeneration: Long? = null,
    val itemGeneration: Long? = null,
    val editionBindings: Set<String>? = null,
    val itemBindings: Set<String>? = null,
)

data class SecondaryContentMutation(
    val identity: SecondaryContentIdentity,
    val completion: Boolean? = null,
    val bookmark: Boolean? = null,
    val filler: Boolean? = null,
    val favorite: Boolean? = null,
    val memberships: Set<Long>? = null,
    val favoriteAddedAtUtcMs: Long? = null,
    val localMembershipSnapshot: LocalMembershipSnapshot? = null,
    val observedCategoryLifetimes: Map<Long, String>? = null,
    val observedCategories: List<Category>? = null,
    val observedMemberships: Set<Long>? = null,
    val observedNotificationSelection: List<SecondaryContentIdentity>? = null,
)

/** SQLite revisions and category ownership captured before a library selection can be used. */
data class SecondaryContentWitness(
    val scope: SyncScope,
    val nativeRevision: Long,
    val syncRevision: Long,
    val categoryBindings: Map<String, Long?>,
)

data class SecondaryContentSnapshots(
    val scope: SyncScope,
    val states: Map<String, SyncState>,
    val categoryBindings: Map<String, Long?>,
    val fullState: SyncState? = null,
)

/** Captures the public basis when data first reaches a view, independently of subsequent emissions. */
class SecondaryContentSession(private val stack: Stack) {
    private val generation = ContentSessions.providerGeneration
    private val privacyGeneration = ContentPrivacyBoundary.generation
    private val provider = ContentSessions.provider
    private val historyOwner = provider?.historyIntentOwner(stack)
    private val mutex = Mutex()
    private val identities = mutableMapOf<Pair<Long, Long>, SecondaryContentIdentity>()
    private val targets = mutableMapOf<Pair<Long, Long>, ContentSyncTarget?>()
    private val snapshots = mutableMapOf<Pair<SyncPersistence, String>, SyncState>()
    private val fullSnapshots = mutableMapOf<SyncPersistence, SyncState>()
    private val scopes = ConcurrentHashMap<SyncPersistence, SyncScope>()
    private val witnesses = mutableMapOf<SyncPersistence, SecondaryContentWitness>()
    private val bindings = mutableMapOf<SyncPersistence, Map<String, Long?>>()
    private val categoryOrganizations = mutableMapOf<SyncPersistence, OrganizationState>()
    private val ownBasis = mutableMapOf<Pair<SyncPersistence, FieldRef>, Set<String>>()
    private val ownMembershipSelectionHeads = mutableMapOf<Pair<SyncPersistence, String>, Set<String>>()
    private var organizationObserved = false
    private var organizationRepository: SyncPersistence? = null

    @Volatile
    private var closed = false

    val isCurrent: Boolean
        get() = try {
            checkOpen()
            true
        } catch (_: IllegalStateException) {
            false
        }

    fun close() {
        closed = true
    }

    private fun checkOpen() {
        if (
            closed ||
            generation != ContentSessions.providerGeneration ||
            provider !== ContentSessions.provider ||
            historyOwner != provider?.historyIntentOwner(stack) ||
            privacyGeneration != ContentPrivacyBoundary.generation ||
            ContentPrivacyBoundary.isChanging ||
            scopes.any { (repository, scope) -> repository.scope != scope }
        ) {
            close()
            error("Secondary view has expired")
        }
    }

    private suspend fun checkOrganization() {
        checkOpen()
        val current = provider?.organizationTarget(stack)
        if (!organizationObserved) {
            organizationObserved = true
            organizationRepository = current
            current?.let { scopes.putIfAbsent(it, it.scope) }
        } else if (current !== organizationRepository) {
            close()
            error("Secondary collection context changed")
        }
        checkOpen()
    }

    suspend fun observe(
        values: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean = { true },
        onObserved: () -> Unit = {},
    ) = observe(values, isCurrent, deferContent = false, onObserved = onObserved)

    suspend fun observe(
        values: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean = { true },
        deferContent: Boolean,
        captureSnapshots: (SecondaryContentIdentity) -> Boolean = { true },
        onObserved: () -> Unit = {},
    ) = mutex.withLock {
        fun checkCurrent() {
            check(isCurrent()) { "Secondary observation expired" }
            checkOpen()
        }
        checkCurrent()
        val organization = provider?.organizationTarget(stack)
        checkCurrent()
        if (organizationObserved && organization !== organizationRepository) {
            close()
            error("Secondary collection context changed")
        }
        val witness = organization?.takeIf { deferContent || it in witnesses }?.secondaryContentWitness {
            isCurrent() && this.isCurrent
        }
        checkCurrent()
        if (organization != null && organization in witnesses && witnesses[organization] != witness) {
            close()
            error("Library observation changed")
        }
        val nextIdentities = mutableMapOf<Pair<Long, Long>, SecondaryContentIdentity>()
        val nextTargets = mutableMapOf<Pair<Long, Long>, ContentSyncTarget?>()
        val nextSnapshots = mutableMapOf<Pair<SyncPersistence, String>, SyncState>()
        val nextFullSnapshots = mutableMapOf<SyncPersistence, SyncState>()
        val nextScopes = mutableMapOf<SyncPersistence, SyncScope>()
        val nextBindings = mutableMapOf<SyncPersistence, Map<String, Long?>>()
        val nextCategoryOrganizations = mutableMapOf<SyncPersistence, OrganizationState>()
        organization?.let { nextScopes[it] = scopes[it] ?: it.scope }
        val unseen = mutableListOf<SecondaryContentIdentity>()
        values.forEach { identity ->
            checkCurrent()
            val key = identity.editionId to identity.itemId
            val old = nextIdentities[key] ?: identities[key]
            if (old != null && old != identity) {
                close()
                error("Secondary identity changed")
            }
            if (key !in identities && key !in nextIdentities) {
                unseen += identity
            }
            nextIdentities[key] = identity
        }
        val observedTargets = if (unseen.isEmpty()) {
            emptyList()
        } else {
            provider?.targets(stack, unseen) { isCurrent() && this.isCurrent } ?: List(unseen.size) { null }
        }
        checkCurrent()
        check(observedTargets.size == unseen.size) { "Incomplete secondary targets" }
        unseen.forEachIndexed { index, identity ->
            checkCurrent()
            val key = identity.editionId to identity.itemId
            val target = observedTargets[index]
            target?.let {
                require(it.edition.stack == stack && it.edition.sourceId == identity.sourceId)
                require(it.edition.url == identity.url)
                require(if (identity.itemId == -1L) it.item == null else it.item?.url == identity.itemUrl)
                require(it.item == null || it.item.editionId == it.edition.id)
                nextScopes.putIfAbsent(it.repository, scopes[it.repository] ?: it.repository.scope)
            }
            nextTargets[key] = target
        }
        nextIdentities.entries
            .mapNotNull { (key, identity) ->
                (if (key in nextTargets) nextTargets[key] else targets[key])?.let { identity to it }
            }
            .groupBy { (_, target) -> target.repository }
            .forEach { (repository, entries) ->
                val expectedScope = nextScopes[repository] ?: scopes.getValue(repository)
                val editionsNeedingSnapshot = entries
                    .filter { (identity, _) -> captureSnapshots(identity) }
                    .map { (_, target) -> target.edition }
                    .toSet()
                    .filterTo(mutableSetOf()) {
                        (repository to it.id) !in snapshots && repository !in fullSnapshots
                    }
                if (witness != null && repository === organization) {
                    check(witness.scope == expectedScope) { "Library collection changed" }
                    nextBindings[repository] = witness.categoryBindings
                } else if (editionsNeedingSnapshot.isNotEmpty()) {
                    fun currentCapture() =
                        isCurrent() && this.isCurrent && nextScopes.all { (source, scope) -> source.scope == scope }
                    val captured = provider?.captureSecondary(
                        stack,
                        repository,
                        editionsNeedingSnapshot,
                        ::currentCapture,
                    ) ?: run {
                        val state = repository.state()
                        checkCurrent()
                        SecondaryContentSnapshots(
                            repository.scope,
                            editionsNeedingSnapshot.associate { it.id to state },
                            repository.categoryBindings(),
                            state,
                        )
                    }
                    checkCurrent()
                    check(captured.scope == expectedScope) { "Secondary scope changed" }
                    check(captured.states.keys.containsAll(editionsNeedingSnapshot.map { it.id })) {
                        "Incomplete secondary snapshot"
                    }
                    editionsNeedingSnapshot.forEach { edition ->
                        nextSnapshots[repository to edition.id] = captured.states.getValue(edition.id)
                    }
                    captured.fullState?.let { nextFullSnapshots[repository] = it }
                    val capturedBindings = captured.categoryBindings.toMap()
                    val existingBindings = bindings[repository]
                    if (existingBindings == null) {
                        nextBindings[repository] = capturedBindings
                    } else {
                        check(capturedBindings == existingBindings) { "Secondary category binding changed" }
                    }
                    if (repository !in categoryOrganizations) {
                        nextCategoryOrganizations[repository] = captured.states.values.first().organization
                    }
                } else if (witness == null && repository !in bindings) {
                    nextBindings[repository] = repository.categoryBindings().toMap()
                    checkCurrent()
                }
            }
        checkCurrent()
        check(nextScopes.all { (repository, scope) -> repository.scope == scope }) { "Secondary scope changed" }
        if (organization != null && witness != null) {
            check(organization.secondaryContentWitness { isCurrent() && this.isCurrent } == witness) {
                "Library changed during observation"
            }
            checkCurrent()
            witnesses[organization] = witness
        }
        onObserved()
        organizationObserved = true
        organizationRepository = organization
        scopes.putAll(nextScopes)
        snapshots.putAll(nextSnapshots)
        fullSnapshots.putAll(nextFullSnapshots)
        bindings.putAll(nextBindings)
        categoryOrganizations.putAll(nextCategoryOrganizations)
        identities.putAll(nextIdentities)
        targets.putAll(nextTargets)
        checkOpen()
    }

    private fun snapshot(target: ContentSyncTarget): SyncState =
        requireNotNull(snapshots[target.repository to target.edition.id] ?: fullSnapshots[target.repository])

    suspend fun validate(
        values: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean = { true },
    ): Boolean = mutex.withLock {
        check(isCurrent()) { "Secondary validation expired" }
        checkOrganization()
        check(isCurrent()) { "Secondary validation expired" }
        bindings.forEach { (repository, observed) ->
            check(repository.categoryBindings() == observed) { "Secondary category binding changed" }
            check(isCurrent()) { "Secondary validation expired" }
        }
        values.forEach { identity ->
            val key = identity.editionId to identity.itemId
            check(identities[key] == identity) { "Secondary identity changed" }
        }
        val currentTargets = if (values.isEmpty()) {
            emptyList()
        } else {
            provider?.targets(stack, values) { isCurrent() && this.isCurrent } ?: List(values.size) { null }
        }
        check(isCurrent()) { "Secondary validation expired" }
        check(currentTargets.size == values.size) { "Incomplete secondary targets" }
        values.forEachIndexed { index, identity ->
            val key = identity.editionId to identity.itemId
            check(currentTargets[index] == targets[key]) { "Secondary binding changed" }
        }
        checkOpen()
        isCurrent()
    }

    suspend fun prepare(
        values: List<SecondaryContentMutation>,
        isCurrent: () -> Boolean = { true },
    ): SecondaryContentBatch = mutex.withLock {
        checkOrganization()
        require(values.groupBy { it.identity.editionId to it.identity.itemId }.values.all { it.distinct().size == 1 }) {
            "Conflicting duplicate secondary decision"
        }
        val mutations = values.map { it.copy(memberships = it.memberships?.toSet()) }
            .distinctBy { it.identity.editionId to it.identity.itemId }
        val selected = mutations.map { mutation ->
            val key = mutation.identity.editionId to mutation.identity.itemId
            require(identities[key] == mutation.identity) { "Decision was not observed by this view" }
            targets[key]
        }
        require(selected.all { it == null } || selected.all { it != null }) { "Mixed enrolled and legacy selection" }
        require(
            selected.any { it != null } ||
                organizationRepository == null ||
                mutations.all {
                    provider?.permitsLocalContent(stack, it.identity.editionId, it.identity.itemId) == true
                },
        ) {
            "An active collection requires explicit incorporation before a public secondary decision"
        }
        val repositories = selected.filterNotNull().map { it.repository }.distinct()
        require(repositories.size <= 1) { "A selection cannot span sync scopes" }
        val repository = repositories.singleOrNull()
        val witness = witnesses[repository]
        val hydrated = if (repository != null && witness != null) {
            repository.captureWitnessedSecondaryContent(selected.filterNotNull().map { it.edition }.toSet(), witness) {
                isCurrent() && this.isCurrent
            }.also {
                checkOpen()
                check(isCurrent() && it.scope == witness.scope && it.categoryBindings == witness.categoryBindings) {
                    "Library selection changed"
                }
            }
        } else {
            null
        }
        fun observedState(target: ContentSyncTarget) = hydrated?.states?.getValue(target.edition.id) ?: snapshot(target)
        selected.filterNotNull().forEach { target ->
            val observed = observedState(target)
            require((observed.editionAliases[target.edition.id] ?: target.edition.id) !in observed.blockedEditions) {
                "Content requires an explicit conflict decision"
            }
        }
        val commands = mutableListOf<SyncCommand>()
        val updates = mutableMapOf<FieldRef, Set<String>>()
        val selectionHeadUpdates = mutableMapOf<String, Set<String>>()
        val effectFields = mutableMapOf<SecondaryContentIdentity, MutableSet<FieldRef>>()
        val commandIds = mutableMapOf<SecondaryContentIdentity, MutableSet<String>>()
        val categoryIdsByLocal = if (repository != null && mutations.any { it.memberships != null }) {
            HashMap<Long, MutableList<String>>().apply {
                bindings[repository].orEmpty().forEach { (stableId, localId) ->
                    if (localId != null) getOrPut(localId) { mutableListOf() }.add(stableId)
                }
            }
        } else {
            emptyMap()
        }
        val ownMembershipFieldsByEdition = if (repository != null && mutations.any { it.memberships != null }) {
            HashMap<String, MutableList<FieldRef>>().apply {
                ownBasis.keys.forEach { (repo, field) ->
                    if (repo === repository && field.kind == Field.MEMBERSHIP) {
                        field.editionId?.let { editionId -> getOrPut(editionId) { mutableListOf() }.add(field) }
                    }
                }
            }
        } else {
            emptyMap()
        }
        mutations.zip(selected).forEach { (mutation, target) ->
            if (target == null) return@forEach
            val requiredFields = effectFields.getOrPut(mutation.identity) { mutableSetOf() }
            val authoredIds = commandIds.getOrPut(mutation.identity) { mutableSetOf() }
            val snapshot = observedState(target)
            val edition = target.edition.id
            val item = target.item?.id
            val cycle = target.item?.let { key ->
                val canonicalEdition = snapshot.editionAliases[edition] ?: edition
                snapshot.itemCycles[snapshot.canonicalContentItem(key)] ?: (
                    snapshot.editionCycles[canonicalEdition] ?: ProgressCycles.editionRoot(
                        target.edition.collectionId,
                        stack,
                        canonicalEdition,
                    )
                    ).let { root -> CycleRef(root, ProgressCycles.itemRoot(root, snapshot.admittedContentItem(key))) }
            }
            fun basis(field: FieldRef) = updates[field]
                ?: ownBasis[target.repository to field]
                ?: snapshot.registers[snapshot.canonicalContentField(field)]?.provenance.orEmpty()
            fun add(payload: Payload, field: FieldRef, commandBasis: Set<String> = basis(field)): String {
                val id = UUID.randomUUID().toString()
                commands += SyncCommand(payload, commandBasis, id)
                updates[field] = updates[field].orEmpty() + id
                requiredFields += field
                authoredIds += id
                return id
            }
            mutation.completion?.let { value ->
                val activeItem = requireNotNull(item)
                val activeCycle = requireNotNull(cycle)
                add(
                    SetCompletion(edition, activeItem, activeCycle, value, true),
                    FieldRef(Field.COMPLETION, edition, activeItem, cycle = activeCycle),
                )
                if (!value) {
                    val continuation = FieldRef(
                        Field.CONTINUE,
                        edition,
                        cycle = CycleRef(activeCycle.editionCycleId, "continue"),
                    )
                    val id = UUID.randomUUID().toString()
                    val position = if (stack == Stack.MANGA) Position.Pages(0) else Position.Milliseconds(0)
                    val field = FieldRef(Field.POSITION, edition, activeItem, cycle = activeCycle)
                    commands += SyncCommand(
                        Reposition(edition, activeItem, activeCycle, position, id, basis(continuation)),
                        basis(field),
                        id,
                    )
                    updates[field] = updates[field].orEmpty() + id
                    updates[continuation] = updates[continuation].orEmpty() + id
                    requiredFields += field
                    requiredFields += continuation
                    authoredIds += id
                }
            }
            mutation.bookmark?.let {
                add(SetBookmark(edition, requireNotNull(item), it), FieldRef(Field.BOOKMARK, edition, item))
            }
            mutation.filler?.let {
                require(stack == Stack.ANIME)
                add(SetFiller(edition, requireNotNull(item), it), FieldRef(Field.FILLER, edition, item))
            }
            mutation.favorite?.let { add(SetFavorite(edition, it), FieldRef(Field.FAVORITE, edition)) }
            mutation.memberships?.let { localIds ->
                val categoryIds = localIds.filter { it != 0L }.map { local ->
                    val ids = categoryIdsByLocal[local].orEmpty()
                    require(ids.isNotEmpty()) { "Unbound personal category" }
                    val organization = hydrated?.states?.getValue(target.edition.id)?.organization
                        ?: requireNotNull(categoryOrganizations[target.repository])
                    val canonical = ids.map { organization.aliases[it] ?: it }.distinct().single()
                    require(
                        organization.categoryConflicts[canonical].isNullOrEmpty() &&
                            canonical !in organization.pendingCategoryIds &&
                            organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = canonical)]?.value
                                is Value.TextValue &&
                            organization.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = canonical)]?.value ==
                            Value.BooleanValue(false),
                    ) { "Category requires complete incorporation or an explicit conflict decision" }
                    canonical
                }.toSet()
                val canonicalEdition = snapshot.editionAliases[edition] ?: edition
                val membershipFields = buildList {
                    for (field in snapshot.registers.keys) {
                        if (field.kind == Field.MEMBERSHIP &&
                            (field.editionId == edition || field.editionId == canonicalEdition)
                        ) {
                            add(field)
                        }
                    }
                    ownMembershipFieldsByEdition[edition]?.let(::addAll)
                    if (canonicalEdition != edition) {
                        ownMembershipFieldsByEdition[canonicalEdition]?.let(::addAll)
                    }
                }.distinct()
                val selectionHeads = selectionHeadUpdates[canonicalEdition]
                    ?: ownMembershipSelectionHeads[target.repository to canonicalEdition]
                    ?: snapshot.organization.membershipSelectionHeads[canonicalEdition].orEmpty()
                val operationBasis = (membershipFields.flatMap { basis(it) } + selectionHeads).toSet()
                val id = UUID.randomUUID().toString()
                commands += SyncCommand(SetMemberships(edition, categoryIds), operationBasis, id)
                selectionHeadUpdates[canonicalEdition] = setOf(id)
                authoredIds += id
                (categoryIds + membershipFields.mapNotNull { it.categoryId }).forEach {
                    val field = FieldRef(Field.MEMBERSHIP, edition, categoryId = it)
                    updates[field] = updates[field].orEmpty() + id
                    requiredFields += field
                }
            }
        }
        val batchScopes = scopes.toMap()
        SecondaryContentBatch(selected.all { it == null }, mutations, {
            !closed &&
                generation == ContentSessions.providerGeneration &&
                provider === ContentSessions.provider &&
                privacyGeneration == ContentPrivacyBoundary.generation &&
                !ContentPrivacyBoundary.isChanging &&
                batchScopes.all { (repository, scope) -> repository.scope == scope } &&
                isCurrent()
        }) {
            mutex.withLock {
                checkOrganization()
                check(isCurrent()) { "Secondary view has expired" }
                val mutationIdentities = mutations.map { it.identity }
                val currentTargets = if (mutationIdentities.isEmpty()) {
                    emptyList()
                } else {
                    provider?.targets(stack, mutationIdentities) { isCurrent() && this.isCurrent }
                        ?: List(mutationIdentities.size) { null }
                }
                check(isCurrent()) { "Secondary view has expired" }
                require(currentTargets.size == selected.size) { "Secondary binding changed" }
                currentTargets.zip(selected).forEach { (actual, target) ->
                    require(actual == target) { "Secondary binding changed" }
                }
                checkOpen()
                check(isCurrent()) { "Secondary view has expired" }
                repositories.singleOrNull()?.let { repository ->
                    if (mutations.any {
                            it.observedCategoryLifetimes != null || it.observedNotificationSelection != null
                        }
                    ) {
                        repository.authorObservedSecondaryBatch(
                            commands,
                            mutations,
                            requireNotNull(bindings[repository]),
                            mutations.zip(selected).mapNotNull { (mutation, target) ->
                                target?.let { OrganizationEdition(it.edition, mutation.identity.editionId) }
                            }.distinct(),
                            isCurrent,
                        )
                    } else {
                        val catalog = selected.mapNotNull { it?.catalogObservation }.distinct()
                        if (catalog.isEmpty()) {
                            repository.authorBatch(commands)
                        } else {
                            repository.authorCatalogContentBatch(catalog, commands)
                        }
                    }
                    updates.forEach { (field, ids) -> ownBasis[repository to field] = ids }
                    selectionHeadUpdates.forEach { (ed, ids) -> ownMembershipSelectionHeads[repository to ed] = ids }
                    val affectedEditions = selected.mapNotNull { it?.edition }.toSet()
                    val projectedByEdition = if (affectedEditions.isEmpty()) {
                        emptyMap()
                    } else if (repository is IndexedReviewedStatePersistence) {
                        repository.reviewedBackupStates(affectedEditions)
                    } else {
                        val full = repository.state()
                        affectedEditions.associate { it.id to full }
                    }
                    val targetByIdentity = mutations.zip(selected).associate { (mutation, target) ->
                        mutation.identity to target
                    }
                    val conflictedProvenanceByEdition = projectedByEdition.mapValues { (_, projected) ->
                        val conflicted = HashSet<String>()
                        for (register in projected.registers.values) {
                            if (register.value == null) {
                                conflicted.addAll(register.provenance)
                            }
                        }
                        conflicted
                    }
                    mutations.filter { mutation ->
                        val target = targetByIdentity[mutation.identity] ?: return@filter true
                        val projected = projectedByEdition[target.edition.id] ?: return@filter false
                        val ids = commandIds[mutation.identity].orEmpty()
                        val conflictedProvenance = conflictedProvenanceByEdition[target.edition.id].orEmpty()
                        ids.all { it in projected.appliedOperationIds } &&
                            effectFields[mutation.identity].orEmpty().all { field ->
                                val expectedIds = if (field.itemId == null) {
                                    updates[field].orEmpty()
                                } else {
                                    updates[field].orEmpty().intersect(ids)
                                }
                                projected.acceptsContentProjection(field, expectedIds)
                            } &&
                            ids.none { it in conflictedProvenance }
                    }.map { it.identity }.toSet()
                }.orEmpty()
            }
        }
    }
}

class SecondaryContentBatch internal constructor(
    val isLegacy: Boolean,
    val mutations: List<SecondaryContentMutation>,
    private val isCurrent: () -> Boolean,
    private val commitScoped: suspend () -> Set<SecondaryContentIdentity>,
) {
    val identities: List<SecondaryContentIdentity> get() = mutations.map { it.identity }
    private val mutex = Mutex()

    @Volatile
    private var committed = false

    @Volatile
    private var acceptedEffects = emptySet<SecondaryContentIdentity>()
    val isCurrentContext: Boolean get() = isCurrent()
    val permitsEffects: Boolean get() = committed && isCurrent() && identities.all { it in acceptedEffects }

    fun permitsEffects(identity: SecondaryContentIdentity): Boolean =
        committed && isCurrent() && identity in acceptedEffects

    /** Retries reuse the exact commands; a successful duplicate never repeats postcommit effects. */
    suspend fun commit(legacy: suspend () -> Unit = {}): Boolean = mutex.withLock {
        if (committed) return@withLock false
        val accepted = commitScoped()
        if (isLegacy) legacy()
        acceptedEffects = if (isLegacy) identities.toSet() else accepted
        committed = true
        true
    }
}
