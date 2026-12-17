package aniyomi.domain.sync.causal

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

class CategoryReferencesInUseException : IllegalStateException("Category has local setting references")

data class OrganizationEdition(val key: EditionKey, val localId: Long)
data class OrganizationSeasonChange(
    val child: SecondaryContentIdentity,
    val parent: SecondaryContentIdentity?,
    val descriptiveNumber: String?,
)

internal data class SeasonCollectionOpening(val state: SyncState, val bindings: Map<String, Long?>)

/** Collection context is explicit; an arbitrary title or a category name never selects a collection. */
object OrganizationSessions {
    suspend fun open(
        stack: Stack,
        private: Boolean,
        isCurrent: () -> Boolean = { true },
    ): OrganizationSession {
        return openContext(stack, private, false, isCurrent)
    }

    suspend fun observeCollection(
        stack: Stack,
        private: Boolean,
        isCurrent: () -> Boolean = { true },
    ): OrganizationSession = openContext(stack, private, true, isCurrent)

    suspend fun observeSeasonCollection(
        openingParent: ContentSession?,
        private: Boolean,
        isCurrent: () -> Boolean,
    ): OrganizationSession = try {
        openContext(Stack.ANIME, private, true, isCurrent, openingParent)
    } finally {
        openingParent?.discardSeasonOpening()
    }

    private suspend fun openContext(
        stack: Stack,
        private: Boolean,
        observePublic: Boolean,
        isCurrent: () -> Boolean,
        openingParent: ContentSession? = null,
    ): OrganizationSession {
        if (!private || observePublic) {
            (ContentSessions.provider as? ContentCaptureReadiness)?.awaitCaptureReady()
        }
        val generation = ContentSessions.providerGeneration
        val privacy = ContentPrivacyBoundary.generation
        val provider = ContentSessions.provider
        fun current() = generation == ContentSessions.providerGeneration &&
            provider === ContentSessions.provider &&
            privacy == ContentPrivacyBoundary.generation &&
            !ContentPrivacyBoundary.isChanging &&
            isCurrent()
        check(current()) { "Organization context expired" }
        val repository = if (private && !observePublic) null else provider?.organizationTarget(stack)
        check(current()) { "Organization context expired" }
        check(private && !observePublic || provider == null || repository != null) {
            "Collection context is unavailable"
        }
        require(repository == null || repository.organizationStack == stack) { "Wrong collection stack" }
        val scope = repository?.scope
        val captured = openingParent?.takeUnless { private }?.takeSeasonOpening(repository)
        val context = if (captured == null) {
            (repository as? OrganizationContextPersistence)?.captureOrganizationContext(::current)
        } else {
            null
        }
        val snapshot = captured?.state ?: context?.state ?: repository?.state()
        check(current() && repository?.scope == scope) { "Organization context expired" }
        val bindings = captured?.bindings ?: context?.categoryBindings
            ?: repository?.categoryBindings().orEmpty().toMap()
        check(current() && repository?.scope == scope) { "Organization context expired" }
        return OrganizationSession(stack, private, provider, repository, scope, snapshot, bindings, ::current)
    }
}

/** One visual decision keeps its original basis. There is no persisted private token or delayed publication. */
class OrganizationSession internal constructor(
    private val stack: Stack,
    val isPrivate: Boolean,
    private val provider: ContentSyncProvider?,
    private val repository: SyncPersistence?,
    private val scope: SyncScope?,
    private val snapshot: SyncState?,
    val snapshotBindings: Map<String, Long?>,
    private val current: () -> Boolean,
) {
    private val mutex = Mutex()
    private val observed = mutableMapOf<SecondaryContentIdentity, ContentSyncTarget?>()
    private val createdCategoryId = UUID.randomUUID().toString()
    private val commands = mutableMapOf<String, SyncCommand>()
    private var deletionPreview: CategoryDeletionPreview? = null
    private var associationPreview: CategoryAssociationPreview? = null
    private var conflictPreview: OrganizationConflictPreview? = null
    private val seasonConflictPreviews = mutableMapOf<FieldRef, SeasonConflictPreview>()
    private val seasonCyclePreviews = mutableMapOf<String, SeasonCyclePreview>()

    @Volatile
    private var closed = false

    @Volatile
    var requiresConflictDecision: Boolean = false
        private set
    val scopeIdentity: SyncScope? get() = scope
    val snapshotState: SyncState? get() = snapshot
    val hasScope: Boolean get() = repository != null
    val isCurrent: Boolean get() {
        if (!current() || repository?.scope != scope) closed = true
        return !closed
    }
    val permitsLegacyWrites: Boolean get() = isCurrent && !isPrivate && provider == null && !hasScope
    fun close() {
        closed = true
    }
    fun decision(): OrganizationSession {
        checkCurrent()
        return OrganizationSession(
            stack,
            isPrivate,
            provider,
            repository,
            scope,
            snapshot,
            snapshotBindings,
        ) { isCurrent }.also { it.observed.putAll(observed) }
    }
    private fun checkCurrent() = check(isCurrent) { "Organization context expired" }

    private fun basis(vararg fields: FieldRef): Set<String> = fields.flatMap {
        val field = it.copy(editionId = it.editionId?.let { id -> snapshot?.editionAliases?.get(id) ?: id })
        snapshot?.organization?.registers?.get(field)?.provenance.orEmpty()
    }.toSet()

    private fun stable(localId: Long): String {
        require(localId > 0) { "System category is not editable" }
        val ids = snapshotBindings.filterValues { it == localId }.keys
        require(ids.isNotEmpty()) { "Category requires explicit incorporation" }
        val canonical = ids.map { snapshot?.organization?.aliases?.get(it) ?: it }.distinct().single()
        require(snapshot?.organization?.categoryConflicts?.get(canonical).isNullOrEmpty()) {
            "Category requires an explicit conflict decision"
        }
        val organization = requireNotNull(snapshot).organization
        val name = organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = canonical)]?.value
        val presence = organization.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = canonical)]?.value
        require(
            name is Value.TextValue &&
                presence is Value.BooleanValue &&
                canonical !in organization.pendingCategoryIds,
        ) { "Category requires complete incorporation" }
        require(snapshot.organization.categoryDeleted(canonical) == false) { "Category was deleted" }
        return canonical
    }

    suspend fun previewDeletion(localId: Long): CategoryDeletionPreview = mutex.withLock {
        checkCurrent()
        require(!isPrivate) { "Private mode cannot delete a public category" }
        val destination = requireNotNull(repository) { "Deletion preview requires a collection" }
        stable(localId)
        revalidate()
        destination.previewCategoryDeletion(localId) { isCurrent }.also {
            checkCurrent()
            require(it.scope == scope && it.bindings == snapshotBindings) { "Category context changed" }
            deletionPreview = it
        }
    }

    suspend fun delete(preview: CategoryDeletionPreview, canDelete: () -> Boolean): Boolean = mutex.withLock {
        checkCurrent()
        require(!isPrivate && deletionPreview === preview) { "Deletion preview expired" }
        val destination = requireNotNull(repository)
        if (!canDelete()) throw CategoryReferencesInUseException()
        val payload = DeleteCategory(preview.categoryId)
        val command = commands.getOrPut("delete:${preview.category.localId}") {
            SyncCommand(payload, preview.basis, UUID.randomUUID().toString())
        }
        require(command.payload == payload && command.basis == preview.basis) { "Decision changed after submission" }
        revalidate()
        contextual {
            destination.deleteCategoryPreview(preview, command) { isCurrent && canDelete() && isCurrent }
            deletionPreview = null
            inspectProjection(listOf(command))
            true
        }
    }

    suspend fun previewAssociation(localIds: Set<Long>): CategoryAssociationPreview = mutex.withLock {
        checkCurrent()
        require(!isPrivate) { "Association is unavailable in private mode" }
        require(localIds.size >= 2 && localIds.all { it > 0 }) { "Select at least two personal categories" }
        val destination = requireNotNull(repository) { "Association requires a collection" }
        localIds.forEach(::stable)
        revalidate()
        val preview = destination.previewCategoryAssociation(localIds) { isCurrent }
        checkCurrent()
        require(preview.scope == scope && preview.bindings == snapshotBindings) { "Category context changed" }
        associationPreview = preview
        preview
    }

    suspend fun associate(preview: CategoryAssociationPreview, canAssociate: () -> Boolean): Boolean = mutex.withLock {
        checkCurrent()
        require(!isPrivate && associationPreview === preview) { "Association preview expired" }
        val destination = requireNotNull(repository)
        if (!canAssociate()) throw CategoryReferencesInUseException()
        val payload = AssociateCategories(preview.categoryIds, preview.basis)
        val command = commands.getOrPut("association") {
            SyncCommand(payload, preview.basis, UUID.randomUUID().toString())
        }
        require(command.payload == payload && command.basis == preview.basis) { "Decision changed after submission" }
        revalidate()
        contextual {
            destination.associateCategoryPreview(preview, command) { isCurrent && canAssociate() && isCurrent }
            associationPreview = null
            inspectProjection(listOf(command))
            true
        }
    }

    suspend fun previewConflict(field: FieldRef): OrganizationConflictPreview = mutex.withLock {
        checkCurrent()
        require(!isPrivate) { "Private mode cannot resolve public conflicts" }
        val destination = requireNotNull(repository) { "Conflict resolution requires a collection" }
        val visible = requireNotNull(snapshot?.organization?.registers?.get(field))
        require(visible.conflictId != null)
        revalidate()
        val preview = destination.previewOrganizationConflict(field) { isCurrent }
        checkCurrent()
        require(
            preview.scope == scope &&
                preview.bindings == snapshotBindings &&
                preview.state.organization.registers[field] == visible,
        ) { "Conflict changed since observation" }
        conflictPreview = preview
        preview
    }

    suspend fun resolveConflict(
        preview: OrganizationConflictPreview,
        choice: Value,
        canResolve: () -> Boolean,
    ): Boolean = mutex.withLock {
        checkCurrent()
        require(!isPrivate && conflictPreview === preview && choice in preview.candidates) {
            "Conflict preview expired"
        }
        val destination = requireNotNull(repository)
        if (!canResolve()) throw CategoryReferencesInUseException()
        val payload = ResolveConflict(preview.field, preview.conflictId, choice)
        val command = commands.getOrPut("conflict:${preview.field}:${preview.conflictId}") {
            SyncCommand(payload, preview.basis, UUID.randomUUID().toString())
        }
        require(command.payload == payload && command.basis == preview.basis) { "Decision changed after submission" }
        revalidate()
        contextual {
            destination.resolveOrganizationConflict(preview, command) { isCurrent && canResolve() && isCurrent }
            conflictPreview = null
            inspectProjection(listOf(command))
            true
        }
    }

    suspend fun resolveConflictBatch(
        preview: OrganizationConflictPreview,
        resolutions: List<Pair<FieldRef, Value>>,
        canResolve: () -> Boolean,
    ): Boolean = mutex.withLock {
        checkCurrent()
        require(!isPrivate && conflictPreview === preview) { "Conflict preview expired" }
        require(resolutions.isNotEmpty()) { "Conflict batch is empty" }
        val destination = requireNotNull(repository)
        if (!canResolve()) throw CategoryReferencesInUseException()
        val seenFields = HashSet<FieldRef>(resolutions.size)
        val batchCommands = resolutions.map { (field, choice) ->
            require(seenFields.add(field)) { "Duplicate field in category conflict batch" }
            require(
                !(field.kind == Field.CATEGORY_DELETED && choice == Value.BooleanValue(true)),
            ) { "Category deletions must be resolved individually" }
            val register = requireNotNull(preview.state.organization.registers[field])
            val conflictId = requireNotNull(register.conflictId)
            require(register.candidates.any { it.value == choice })
            val payload = ResolveConflict(field, conflictId, choice)
            val command = commands.getOrPut("conflict:$field:$conflictId") {
                SyncCommand(payload, register.provenance, UUID.randomUUID().toString())
            }
            require(command.payload == payload && command.basis == register.provenance) {
                "Decision changed after submission"
            }
            command
        }
        revalidate()
        contextual {
            destination.resolveOrganizationConflictBatch(preview, batchCommands) {
                isCurrent && canResolve() && isCurrent
            }
            conflictPreview = null
            inspectProjection(batchCommands)
            true
        }
    }

    suspend fun create(name: String): Boolean = commit("create", emptyMap()) {
        CreateCategory(createdCategoryId, name) to emptySet()
    }

    suspend fun rename(localId: Long, name: String): Boolean = commit("rename:$localId", bindings(localId)) {
        val id = stable(localId)
        EditCategory(id, name) to basis(
            FieldRef(Field.CATEGORY_NAME, categoryId = id),
            FieldRef(Field.CATEGORY_DELETED, categoryId = id),
        )
    }

    suspend fun delete(localId: Long, canDelete: () -> Boolean = { true }): Boolean =
        commit("delete:$localId", bindings(localId), canDelete) {
            val id = stable(localId)
            DeleteCategory(id) to snapshot?.organization?.registers.orEmpty()
                .filterKeys { it.categoryId == id }.values.flatMap { it.provenance }.toSet()
        }

    suspend fun reorder(localIds: List<Long>): Boolean = commit("order", snapshotBindings) {
        require(localIds.distinct().size == localIds.size)
        require(snapshot?.organization?.registers?.get(FieldRef(Field.CATEGORY_ORDER))?.conflictId == null) {
            "Order requires an explicit conflict decision"
        }
        SetCategoryOrder(localIds.map(::stable)) to basis(FieldRef(Field.CATEGORY_ORDER))
    }

    suspend fun toggleHidden(localId: Long): Boolean = mutex.withLock {
        checkCurrent()
        if (isPrivate) return@withLock true
        val destination = repository ?: return@withLock false
        stable(localId)
        revalidate()
        contextual {
            destination.toggleCategoryHidden(localId, bindings(localId)) { isCurrent }
            true
        }
    }

    suspend fun validateCurrent(localIds: Set<Long> = emptySet()) = contextual {
        checkCurrent()
        val destination = repository
        if (destination != null) {
            localIds.filter { it > 0 }.forEach { stable(it) }
            revalidate()
            observed.forEach { (identity, target) ->
                require(provider?.target(stack, identity.editionId, -1L) == target) { "Season binding changed" }
                checkCurrent()
            }
            val bindings = destination.categoryBindings()
            checkCurrent()
            val observedLocals = snapshotBindings.values.filterNotNull().toSet() + localIds.filter { it > 0 }
            require(
                observedLocals.all { local ->
                    bindings.filterValues { it == local } == snapshotBindings.filterValues { it == local }
                },
            ) { "Category binding changed" }
        }
    }

    private fun bindings(localId: Long) = snapshotBindings.filterValues { it == localId }

    private suspend fun commit(
        slot: String,
        bindings: Map<String, Long?>,
        isAllowed: () -> Boolean = { true },
        payload: () -> Pair<Payload, Set<String>>,
    ): Boolean = mutex.withLock {
        checkCurrent()
        if (isPrivate) return@withLock true
        val destination = repository ?: return@withLock false
        if (!isAllowed()) throw CategoryReferencesInUseException()
        checkCurrent()
        val (value, basis) = payload()
        val command = commands.getOrPut(slot) { SyncCommand(value, basis, UUID.randomUUID().toString()) }
        require(command.payload == value && command.basis == basis) { "Decision changed after submission" }
        revalidate()
        contextual {
            destination.authorOrganizationBatch(listOf(command), bindings, emptyList()) {
                isCurrent && isAllowed() && isCurrent
            }
            inspectProjection(listOf(command))
            true
        }
    }

    private inline fun <T> contextual(block: () -> T): T = try {
        block()
    } catch (error: Throwable) {
        close()
        throw error
    }

    private suspend fun revalidate() = contextual {
        checkCurrent()
        check(provider?.organizationTarget(stack) === repository) { "Collection context changed" }
        checkCurrent()
    }

    suspend fun observeSeasons(identities: List<SecondaryContentIdentity>) = mutex.withLock {
        checkCurrent()
        require(stack == Stack.ANIME)
        if (repository == null) return@withLock
        contextual {
            identities.forEach { identity ->
                require(identity.itemId == -1L && identity.sourceId != 0L)
                val target = requireNotNull(provider?.target(stack, identity.editionId, -1L)) {
                    "Season requires explicit incorporation"
                }
                checkCurrent()
                require(
                    target.repository === repository &&
                        target.item == null &&
                        target.edition.stack == stack &&
                        target.edition.collectionId == scope?.collectionId &&
                        target.edition.sourceId == identity.sourceId &&
                        target.edition.url == identity.url &&
                        target.edition.id !in snapshot!!.blockedEditions,
                )
                val state = requireNotNull(snapshot)
                val canonical = state.editionAliases[target.edition.id] ?: target.edition.id
                require(
                    canonical !in state.blockedEditions &&
                        state.editions[canonical].orEmpty().any { it.value.key == target.edition },
                ) { "Season requires complete incorporation" }
                require(!observed.containsKey(identity) || observed[identity] == target) { "Season binding changed" }
                require(
                    observed.keys.none {
                        it.editionId == identity.editionId && it != identity
                    },
                ) { "Season identity changed" }
                observed[identity] = target
            }
            checkCurrent()
        }
    }

    fun observedSeasonKey(identity: SecondaryContentIdentity): EditionKey? {
        checkCurrent()
        return observed[identity]?.edition
    }

    suspend fun relatedSeasonDestinations(
        identity: SecondaryContentIdentity,
    ): List<OrganizationEdition> = mutex.withLock {
        checkCurrent()
        require(stack == Stack.ANIME && !isPrivate)
        val destination = requireNotNull(repository)
        val state = requireNotNull(snapshot)
        val key = requireNotNull(observed[identity]) { "Season decision was not observed" }.edition
        val root = state.editionAliases[key.id] ?: key.id
        val related = mutableSetOf(root)
        val relations = state.organization.registers.filterKeys {
            it.kind in setOf(Field.SEASON_PARENT, Field.SEASON_ORDER)
        }.map { (field, register) ->
            setOf(requireNotNull(field.editionId)) + register.candidates.flatMap {
                when (val value = it.value) {
                    is Value.SeasonParentValue -> listOfNotNull(value.parentId)
                    is Value.IdsValue -> value.ids
                    else -> emptyList()
                }
            }
        }
        do {
            val before = related.size
            relations.filter { group -> group.any { it in related } }.forEach { related.addAll(it) }
        } while (related.size != before)
        revalidate()
        contextual {
            val result = destination.seasonDestinations(related) { isCurrent }
            checkCurrent()
            require(result.all { (state.editionAliases[it.key.id] ?: it.key.id) in related })
            result
        }
    }

    suspend fun previewSeasonCycle(childId: String): SeasonCyclePreview = mutex.withLock {
        checkCurrent()
        require(stack == Stack.ANIME && !isPrivate)
        val destination = requireNotNull(repository)
        val state = requireNotNull(snapshot)
        val child = state.editionAliases[childId] ?: childId
        val members = requireNotNull(state.organization.seasonCycles.singleOrNull { child in it })
        revalidate()
        contextual {
            observed.forEach { (identity, target) ->
                require(provider?.target(stack, identity.editionId, -1L) == target) { "Season binding changed" }
                checkCurrent()
            }
            val editions = observed.map { OrganizationEdition(requireNotNull(it.value).edition, it.key.editionId) }
            val preview = destination.previewSeasonCycle(child, editions) { isCurrent }
            checkCurrent()
            require(preview.scope == scope && preview.members == members)
            require(
                members.all {
                    val field = FieldRef(Field.SEASON_PARENT, it)
                    preview.state.organization.registers[field] == state.organization.registers[field]
                },
            ) { "Season cycle changed since observation" }
            seasonCyclePreviews[child] = preview
            preview
        }
    }

    suspend fun breakSeasonCycle(preview: SeasonCyclePreview): Boolean = mutex.withLock {
        checkCurrent()
        require(stack == Stack.ANIME && !isPrivate && seasonCyclePreviews[preview.childId] === preview)
        val destination = requireNotNull(repository)
        val payload = SetSeasonParent(preview.childId, null, preview.parent.number)
        val command = commands.getOrPut("season-cycle") {
            SyncCommand(payload, preview.basis, UUID.randomUUID().toString())
        }
        require(command.payload == payload && command.basis == preview.basis) { "Decision changed after submission" }
        revalidate()
        contextual {
            observed.forEach { (identity, target) ->
                require(provider?.target(stack, identity.editionId, -1L) == target) { "Season binding changed" }
                checkCurrent()
            }
            val result = destination.breakSeasonCycle(preview, command) { isCurrent }
            seasonCyclePreviews.clear()
            checkCurrent()
            val field = FieldRef(Field.SEASON_PARENT, preview.childId)
            val register = result.state.organization.registers[field]
            requiresConflictDecision = command.operationId !in result.state.appliedOperationIds ||
                register?.value != Value.SeasonParentValue(null, preview.parent.number) ||
                command.operationId !in register?.provenance.orEmpty() ||
                preview.members.any { result.statuses[it] != "applied" } ||
                result.state.organization.seasonCycles.any { cycle -> cycle.any { it in preview.members } }
            true
        }
    }

    suspend fun previewSeasonConflict(field: FieldRef): SeasonConflictPreview = mutex.withLock {
        checkCurrent()
        require(stack == Stack.ANIME && !isPrivate)
        val destination = requireNotNull(repository) { "Season conflict requires a collection" }
        val visible = requireNotNull(snapshot?.organization?.registers?.get(field))
        require(visible.conflictId != null)
        revalidate()
        contextual {
            observed.forEach { (identity, target) ->
                require(provider?.target(stack, identity.editionId, -1L) == target) { "Season binding changed" }
                checkCurrent()
            }
            val editions = observed.map { OrganizationEdition(requireNotNull(it.value).edition, it.key.editionId) }
            val preview = destination.previewSeasonConflict(field, editions) { isCurrent }
            checkCurrent()
            require(preview.scope == scope && preview.state.organization.registers[field] == visible) {
                "Season conflict changed since observation"
            }
            seasonConflictPreviews[field] = preview
            preview
        }
    }

    suspend fun resolveSeasonConflict(preview: SeasonConflictPreview, choice: Value): Boolean = mutex.withLock {
        checkCurrent()
        require(
            stack == Stack.ANIME &&
                !isPrivate &&
                seasonConflictPreviews[preview.field] === preview &&
                choice in preview.candidates,
        )
        val destination = requireNotNull(repository)
        val payload = ResolveConflict(preview.field, preview.conflictId, choice)
        val command = commands.getOrPut("season-conflict") {
            SyncCommand(payload, preview.basis, UUID.randomUUID().toString())
        }
        require(command.payload == payload && command.basis == preview.basis) { "Decision changed after submission" }
        revalidate()
        contextual {
            observed.forEach { (identity, target) ->
                require(provider?.target(stack, identity.editionId, -1L) == target) { "Season binding changed" }
                checkCurrent()
            }
            val result = destination.resolveSeasonConflict(preview, command) { isCurrent }
            seasonConflictPreviews.clear()
            val state = result.state
            checkCurrent()
            val register = state.organization.registers[preview.field]
            val projected = when (choice) {
                is Value.SeasonParentValue -> setOf(requireNotNull(preview.field.editionId))
                is Value.IdsValue -> choice.ids.toSet()
                else -> error("Invalid season choice")
            }
            requiresConflictDecision = result.operation.operation.operationId !in state.appliedOperationIds ||
                register?.value != choice ||
                command.operationId !in register?.provenance.orEmpty() ||
                projected.any { result.statuses[it] != "applied" } ||
                state.organization.seasonCycles.any { cycle -> cycle.any { it in projected } }
            true
        }
    }

    fun descriptiveNumber(identity: SecondaryContentIdentity): String? {
        checkCurrent()
        val target = observed[identity] ?: return null
        return (
            snapshot?.organization?.registers?.get(
                FieldRef(
                    Field.SEASON_PARENT,
                    snapshot?.editionAliases?.get(target.edition.id) ?: target.edition.id,
                ),
            )
                ?.value as? Value.SeasonParentValue
            )?.number
    }

    suspend fun seasonParent(
        child: SecondaryContentIdentity,
        parent: SecondaryContentIdentity?,
        descriptiveNumber: String?,
    ): Boolean = seasons(listOf(OrganizationSeasonChange(child, parent, descriptiveNumber)))

    suspend fun seasonOrder(parent: SecondaryContentIdentity, children: List<SecondaryContentIdentity>): Boolean =
        seasons(emptyList(), parent, children)

    suspend fun seasons(
        changes: List<OrganizationSeasonChange>,
        parent: SecondaryContentIdentity? = null,
        order: List<SecondaryContentIdentity>? = null,
    ): Boolean = mutex.withLock {
        checkCurrent()
        require(stack == Stack.ANIME)
        if (isPrivate) {
            validateCurrent()
            contextual {
                observed.forEach { (identity, target) ->
                    require(provider?.target(stack, identity.editionId, -1L) == target) { "Season binding changed" }
                    checkCurrent()
                }
            }
            return@withLock true
        }
        val destination = repository ?: return@withLock false
        fun key(identity: SecondaryContentIdentity) = requireNotNull(observed[identity]) {
            "Season decision was not observed"
        }.edition
        val values = changes.map { change ->
            SetSeasonParent(key(change.child).id, change.parent?.let { key(it).id }, change.descriptiveNumber) to
                basis(FieldRef(Field.SEASON_PARENT, key(change.child).id))
        }.toMutableList<Pair<Payload, Set<String>>>()
        order?.let {
            val root = key(requireNotNull(parent)).id
            require(it.distinct().size == it.size)
            values +=
                SetSeasonOrder(root, it.map { child -> key(child).id }) to basis(FieldRef(Field.SEASON_ORDER, root))
        }
        require(values.isNotEmpty())
        values.forEach { (payload, _) ->
            val field = when (payload) {
                is SetSeasonParent -> FieldRef(Field.SEASON_PARENT, payload.editionId)
                is SetSeasonOrder -> FieldRef(Field.SEASON_ORDER, payload.parentId)
                else -> error("Unsupported season decision")
            }
            val canonical = field.copy(editionId = field.editionId?.let { snapshot?.editionAliases?.get(it) ?: it })
            require(snapshot?.organization?.registers?.get(canonical)?.conflictId == null) {
                "Season requires an explicit conflict decision"
            }
            require(snapshot?.organization?.seasonCycles.orEmpty().none { canonical.editionId in it }) {
                "Season requires an explicit cycle decision"
            }
        }
        val batch = values.mapIndexed { index, (payload, basis) ->
            commands.getOrPut("season:$index") { SyncCommand(payload, basis, UUID.randomUUID().toString()) }.also {
                require(it.payload == payload && it.basis == basis) { "Decision changed after submission" }
            }
        }
        revalidate()
        contextual {
            observed.forEach { (identity, target) ->
                require(provider?.target(stack, identity.editionId, -1L) == target) { "Season binding changed" }
                checkCurrent()
            }
            destination.authorOrganizationBatch(
                batch,
                emptyMap(),
                observed.map { OrganizationEdition(requireNotNull(it.value).edition, it.key.editionId) },
            ) { isCurrent }
            inspectProjection(batch)
            true
        }
    }

    private suspend fun inspectProjection(batch: List<SyncCommand>) {
        val destination = requireNotNull(repository)
        val scopedEditions = if (destination is IndexedReviewedStatePersistence) {
            resolveReviewedMembershipEditions(batch)
        } else {
            null
        }
        if (scopedEditions != null) {
            val scopedStates = destination.reviewedBackupStates(scopedEditions.values.toSet())
            checkCurrent()
            if (scopedEditions.keys.all { it in scopedStates }) {
                requiresConflictDecision = batch.any { command ->
                    val payload = command.payload as ResolveConflict
                    val editionId = requireNotNull(payload.field.editionId)
                    val scoped = scopedStates.getValue(editionId)
                    val canonicalField = payload.field.copy(
                        editionId = scoped.editionAliases[editionId] ?: editionId,
                        itemId = payload.field.itemId?.let { scoped.itemAliases[it] ?: it },
                        categoryId = payload.field.categoryId?.let { scoped.organization.aliases[it] ?: it },
                    )
                    val register = scoped.organization.registers[canonicalField]
                    command.operationId !in scoped.appliedOperationIds ||
                        register?.value == null ||
                        command.operationId !in register.provenance
                }
                return
            }
        }
        val state = destination.state()
        checkCurrent()
        val statuses = if (batch.any { it.payload is SetSeasonParent || it.payload is SetSeasonOrder }) {
            destination.organizationSeasonStatuses()
        } else {
            emptyMap()
        }
        val categoryBindings = if (batch.any { it.payload is AssociateCategories }) {
            destination.categoryBindings()
        } else {
            emptyMap()
        }
        checkCurrent()
        fun category(id: String) = state.organization.aliases[id] ?: id
        fun edition(id: String) = state.editionAliases[id] ?: id
        requiresConflictDecision = batch.any { command ->
            val fields = when (val payload = command.payload) {
                is CreateCategory -> listOf(
                    FieldRef(Field.CATEGORY_NAME, categoryId = category(payload.categoryId)),
                    FieldRef(Field.CATEGORY_DELETED, categoryId = category(payload.categoryId)),
                )
                is EditCategory -> listOf(
                    FieldRef(Field.CATEGORY_NAME, categoryId = category(payload.categoryId)),
                    FieldRef(Field.CATEGORY_DELETED, categoryId = category(payload.categoryId)),
                )
                is DeleteCategory -> listOf(FieldRef(Field.CATEGORY_DELETED, categoryId = category(payload.categoryId)))
                is SetCategoryOrder -> listOf(FieldRef(Field.CATEGORY_ORDER))
                is SetSeasonParent -> listOf(FieldRef(Field.SEASON_PARENT, edition(payload.editionId)))
                is SetSeasonOrder -> listOf(FieldRef(Field.SEASON_ORDER, edition(payload.parentId)))
                is ResolveConflict -> listOf(
                    payload.field.copy(
                        editionId = payload.field.editionId?.let(::edition),
                        itemId = payload.field.itemId?.let { state.itemAliases[it] ?: it },
                        categoryId = payload.field.categoryId?.let(::category),
                    ),
                )
                else -> emptyList()
            }
            val categories = when (val payload = command.payload) {
                is CreateCategory -> setOf(category(payload.categoryId))
                is EditCategory -> setOf(category(payload.categoryId))
                is DeleteCategory -> setOf(category(payload.categoryId))
                is AssociateCategories -> payload.categoryIds.map(::category).toSet()
                is SetCategoryOrder -> payload.categoryIds.map(::category).toSet()
                else -> emptySet()
            }
            val expectedPresence = when (val payload = command.payload) {
                is CreateCategory -> category(payload.categoryId) to Value.BooleanValue(false)
                is EditCategory -> category(payload.categoryId) to Value.BooleanValue(false)
                is DeleteCategory -> category(payload.categoryId) to Value.BooleanValue(true)
                else -> null
            }
            val seasonal = when (val payload = command.payload) {
                is SetSeasonParent -> setOf(edition(payload.editionId))
                is SetSeasonOrder -> payload.editionIds.map(::edition).toSet()
                else -> emptySet()
            }
            val hasCategoryConflict = categories.any { !state.organization.categoryConflicts[it].isNullOrEmpty() }
            val presenceChanged = expectedPresence?.let { (id, expected) ->
                state.organization.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = id)]?.value != expected
            } == true
            val associationPending = (command.payload as? AssociateCategories)?.let { payload ->
                val canonical = payload.categoryIds.map(::category).distinct()
                val retained = snapshotBindings[payload.categoryIds.min()]
                canonical.size != 1 ||
                    retained == null ||
                    payload.categoryIds.any { categoryBindings[it] != retained }
            } == true
            command.operationId !in state.appliedOperationIds ||
                fields.any { field ->
                    val register = state.organization.registers[field]
                    register?.value == null || command.operationId !in register.provenance
                } ||
                hasCategoryConflict ||
                presenceChanged ||
                associationPending ||
                seasonal.any { statuses[it] != "applied" }
        }
    }

    private fun resolveReviewedMembershipEditions(batch: List<SyncCommand>): Map<String, EditionKey>? {
        val observedState = snapshot ?: return null
        if (observedState.editionAliases.isNotEmpty() || observedState.organization.aliases.isNotEmpty()) return null
        if (batch.isEmpty()) return null
        val editions = LinkedHashMap<String, EditionKey>(batch.size * 2)
        for (command in batch) {
            val payload = command.payload as? ResolveConflict ?: return null
            if (payload.field.kind != Field.MEMBERSHIP) return null
            val editionId = payload.field.editionId ?: return null
            val key = observedState.editions[editionId]?.firstOrNull()?.value?.key ?: return null
            if (key.id != editionId) return null
            editions[editionId] = key
        }
        return editions
    }
}
