package aniyomi.domain.sync.causal

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal data class AuthoredFavoriteBasis(
    val repository: SyncPersistence,
    val scope: SyncScope,
    val edition: EditionKey,
    val operationIds: Set<String>,
    val sequence: Long,
)

internal class MembershipOpening private constructor(
    val localEditionId: Long,
    val editionId: String?,
    val editionDeclared: Boolean,
    val bindings: Map<String, Long?>,
    val categoryAliases: Map<String, String>,
    val availableCategories: Set<String>,
    val basis: Map<FieldRef, Set<String>>,
    val membershipSelectionHeads: Set<String> = emptySet(),
) {
    companion object {
        fun capture(
            localEditionId: Long,
            edition: EditionKey?,
            state: SyncState,
            bindings: Map<String, Long?>,
        ): MembershipOpening {
            val canonical = edition?.let { state.editionAliases[it.id] ?: it.id }
            val organization = state.organization
            val available = bindings.keys.map { organization.aliases[it] ?: it }.filterTo(mutableSetOf()) { category ->
                organization.categoryConflicts[category].isNullOrEmpty() &&
                    category !in organization.pendingCategoryIds &&
                    organization.registers[FieldRef(Field.CATEGORY_NAME, categoryId = category)]?.value is
                        Value.TextValue &&
                    organization.registers[FieldRef(Field.CATEGORY_DELETED, categoryId = category)]?.value ==
                    Value.BooleanValue(false)
            }
            val basis = state.registers.filterKeys {
                it.editionId == canonical && (it.kind == Field.MEMBERSHIP || it.kind == Field.FAVORITE)
            }.mapValues { it.value.provenance }
            val membershipSelectionHeads = canonical?.let { organization.membershipSelectionHeads[it] }.orEmpty()
            return MembershipOpening(
                localEditionId,
                canonical,
                canonical != null &&
                    canonical !in state.blockedEditions &&
                    state.editions[canonical].orEmpty().any { it.value.key == edition },
                bindings.toMap(),
                organization.aliases.toMap(),
                available,
                basis,
                membershipSelectionHeads,
            )
        }
    }
}

/** A callback owns the parent, category identities and basis observed before its dialog was shown. */
class CategoryMembershipDecision(
    private val stack: Stack,
    val identity: SecondaryContentIdentity,
    val isPrivate: Boolean,
    private val targetCurrent: (ContentSyncTarget?) -> Boolean = { true },
    private val current: () -> Boolean,
) {
    private val generation = ContentSessions.providerGeneration
    private val privacyGeneration = ContentPrivacyBoundary.generation
    private val provider = ContentSessions.provider
    private val mutex = Mutex()
    private var target: ContentSyncTarget? = null
    private var repository: SyncPersistence? = null
    private var organizationRepository: SyncPersistence? = null
    private var scope: SyncScope? = null
    private var opening: MembershipOpening? = null
    private var bindings = emptyMap<String, Long?>()
    private var ownBasis = mutableMapOf<FieldRef, Set<String>>()
    private var ownMembershipSelectionHeads = mutableSetOf<String>()
    private var ownFavoriteSequences = mutableMapOf<FieldRef, Long>()
    private var capturedOwnBasis = emptyMap<FieldRef, Set<String>>()
    private var capturedOwnMembershipSelectionHeads = emptySet<String>()
    private var observed = false
    private var committed = false
    private var submitted: Pair<Set<Long>, Boolean?>? = null
    private var commands: List<SyncCommand>? = null

    @Volatile
    private var favoriteBasis: AuthoredFavoriteBasis? = null
    private var addedAtUtcMs: Long? = null
    private var legacyWriter: SecondaryContentWriter? = null
    private var parentObserver: SecondaryContentWriter? = null
    private var localSnapshot: LocalMembershipSnapshot? = null
    private var allowsLocalContent = false

    @Volatile
    private var closed = false

    @Volatile
    private var acceptedFavorite = false

    @Volatile
    var requiresConflictDecision: Boolean = false
        private set

    val hasScope: Boolean get() = repository != null
    val permitsFavoriteEffects: Boolean get() = !isPrivate && isCurrent && acceptedFavorite

    val isCurrent: Boolean get() {
        if (!current() ||
            generation != ContentSessions.providerGeneration ||
            provider !== ContentSessions.provider ||
            privacyGeneration != ContentPrivacyBoundary.generation ||
            ContentPrivacyBoundary.isChanging ||
            (observed && repository?.scope != scope)
        ) {
            closed = true
        }
        return !closed
    }

    fun close() {
        closed = true
    }

    fun decision(additionalCurrent: () -> Boolean = { true }): CategoryMembershipDecision {
        checkCurrent()
        check(observed)
        return CategoryMembershipDecision(stack, identity, isPrivate, targetCurrent) {
            isCurrent && additionalCurrent()
        }.also {
            it.target = target
            it.repository = repository
            it.organizationRepository = organizationRepository
            it.scope = scope
            it.opening = opening
            it.bindings = bindings
            it.ownBasis = ownBasis
            it.ownMembershipSelectionHeads = ownMembershipSelectionHeads
            it.ownFavoriteSequences = ownFavoriteSequences
            it.capturedOwnBasis = synchronized(ownBasis) { ownBasis.toMap() }
            it.capturedOwnMembershipSelectionHeads = synchronized(ownBasis) { ownMembershipSelectionHeads.toSet() }
            it.parentObserver = parentObserver
            it.legacyWriter = legacyWriter
            it.localSnapshot = localSnapshot
            it.allowsLocalContent = allowsLocalContent
            it.observed = true
        }
    }

    fun synchronizeFavoriteBasis(session: ContentSession?) {
        checkCurrent()
        val proof = session?.authoredFavoriteBasis() ?: return
        if (proof.repository === repository && proof.scope == scope && proof.edition == target?.edition) {
            val canonical = opening?.editionId ?: proof.edition.id
            val field = FieldRef(Field.FAVORITE, canonical)
            synchronized(ownBasis) {
                ownBasis[field] = ownBasis[field].orEmpty() + proof.operationIds
                ownFavoriteSequences[field] = maxOf(ownFavoriteSequences[field] ?: -1, proof.sequence)
            }
        }
    }

    internal fun authoredFavoriteBasis(): AuthoredFavoriteBasis? = favoriteBasis.takeIf { isCurrent }

    private fun checkCurrent() = check(isCurrent) { "Category membership context expired" }

    suspend fun observe(
        writer: SecondaryContentWriter? = null,
        openingParent: ContentSession? = null,
    ) = mutex.withLock {
        try {
            checkCurrent()
            check(!observed)
            parentObserver = writer
            require(identity.itemId == -1L)
            target = provider?.target(stack, identity.editionId, -1L)
            checkCurrent()
            require(targetCurrent(target)) { "Parent content scope changed" }
            target?.let {
                require(identity.sourceId != 0L)
                require(
                    it.edition.stack == stack &&
                        it.edition.sourceId == identity.sourceId &&
                        it.edition.url == identity.url &&
                        it.item == null,
                )
            }
            organizationRepository = provider?.organizationTarget(stack)
            checkCurrent()
            val allowsLocal = target == null &&
                organizationRepository != null &&
                identity.sourceId == 0L &&
                provider?.permitsLocalContent(stack, identity.editionId, -1L) == true
            checkCurrent()
            allowsLocalContent = allowsLocal
            repository = target?.repository
            require(target != null || organizationRepository == null || allowsLocal) {
                "Edition requires explicit incorporation"
            }
            require(organizationRepository == null || target == null || organizationRepository === target?.repository)
            require(repository == null || repository?.organizationStack == stack) { "Wrong collection stack" }
            scope = repository?.scope
            target?.let { require(it.edition.collectionId == scope?.collectionId) }
            opening = openingParent?.membershipOpening(identity.editionId, target) ?: repository?.let { source ->
                val destination = target?.edition
                val captured = destination?.let { source.captureSecondaryContent(setOf(it)) { isCurrent } }
                require(captured == null || captured.scope == scope) { "Category membership scope changed" }
                val state = captured?.states?.getValue(requireNotNull(destination).id) ?: source.state()
                checkCurrent()
                MembershipOpening.capture(
                    identity.editionId,
                    destination,
                    state,
                    captured?.categoryBindings ?: source.categoryBindings(),
                )
            }
            checkCurrent()
            require(target == null || opening?.editionDeclared == true) { "Edition requires complete incorporation" }
            bindings = opening?.bindings.orEmpty()
            if (repository == null) {
                legacyWriter = writer
                localSnapshot = writer?.observeMemberships(identity) { isCurrent }?.let {
                    require(it.identity == identity)
                    it.copy(boundCategoryIds = it.boundCategoryIds.toSet(), categoryIds = it.categoryIds.toSet())
                }
                checkCurrent()
            }
            observed = true
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    private suspend fun validateParentContext() {
        checkCurrent()
        check(observed)
        check(provider?.target(stack, identity.editionId, -1L) == target) { "Edition binding changed" }
        checkCurrent()
        check(targetCurrent(target)) { "Parent content scope changed" }
        check(provider?.organizationTarget(stack) === organizationRepository) { "Collection context changed" }
        checkCurrent()
        if (allowsLocalContent) {
            check(provider?.permitsLocalContent(stack, identity.editionId, -1L) == true) {
                "Local content permission changed"
            }
            checkCurrent()
        }
        check(repository?.scope == scope)
    }

    suspend fun validateFavoriteContext(): Boolean = try {
        validateParentContext()
        val expected = if (repository == null) {
            val observed = requireNotNull(localSnapshot) { "Local category observation is missing" }
            require(!observed.parentPreviouslyBound) { "An observed enrolled parent cannot use legacy membership" }
            null
        } else {
            val capturedScope = requireNotNull(scope)
            LocalMembershipParentBinding(
                capturedScope.collectionId,
                capturedScope.dataEpoch,
                requireNotNull(target).edition.id,
            )
        }
        requireNotNull(parentObserver) {
            "Parent observation is missing"
        }.validateMembershipParent(identity, expected) {
            isCurrent
        }
        validateParentContext()
        checkCurrent()
        true
    } catch (error: Throwable) {
        close()
        throw error
    }

    suspend fun validate(): Boolean = try {
        validateParentContext()
        if (repository != null) {
            check(repository?.categoryBindings() == bindings) { "Category binding changed" }
        } else {
            val observed = requireNotNull(localSnapshot) { "Local category observation is missing" }
            require(!observed.parentPreviouslyBound) { "An observed enrolled parent cannot use legacy membership" }
            val current = requireNotNull(legacyWriter).observeMemberships(identity) { isCurrent }
            require(!current.parentPreviouslyBound) { "Parent binding changed" }
            check(current.boundCategoryIds == observed.boundCategoryIds) { "Observed category ownership changed" }
        }
        checkCurrent()
        true
    } catch (error: Throwable) {
        close()
        throw error
    }

    private fun stableCategory(local: Long): String {
        val observed = requireNotNull(opening)
        val ids = bindings.filterValues { it == local }.keys
        require(ids.isNotEmpty()) { "Category requires explicit incorporation" }
        val canonical = ids.map { observed.categoryAliases[it] ?: it }.distinct().single()
        require(canonical in observed.availableCategories) {
            "Category requires complete incorporation or an explicit conflict decision"
        }
        return canonical
    }

    suspend fun commit(
        localIds: Set<Long>,
        writer: SecondaryContentWriter,
        favorite: Boolean? = null,
    ): Boolean = mutex.withLock {
        validate()
        val selection = localIds.filter { it != 0L }.toSet()
        require(selection.all { it > 0 })
        val submission = selection to favorite
        require(submitted == null || submitted == submission) { "Category decision changed after submission" }
        submitted = submission
        if (committed) return@withLock false
        if (repository == null) {
            val observed = requireNotNull(localSnapshot) { "Local category observation is missing" }
            require(
                !observed.parentPreviouslyBound &&
                    selection.all {
                        it in observed.categoryIds && (identity.sourceId == 0L || it !in observed.boundCategoryIds)
                    },
            ) {
                "An observed enrolled or unknown destination cannot use legacy membership"
            }
        }
        val destination = repository
        if (destination == null) {
            if (favorite == true && addedAtUtcMs == null) addedAtUtcMs = System.currentTimeMillis()
            writer.write(
                listOf(
                    SecondaryContentMutation(
                        identity,
                        favorite = favorite,
                        memberships = selection,
                        favoriteAddedAtUtcMs = addedAtUtcMs,
                        localMembershipSnapshot = localSnapshot,
                    ),
                ),
            ) { isCurrent }
            committed = true
            acceptedFavorite = favorite == true
            return@withLock true
        }
        val parent = requireNotNull(target).edition
        val observed = requireNotNull(opening)
        val editionId = requireNotNull(observed.editionId)
        require(observed.editionDeclared) { "Edition requires explicit conflict decision" }
        val stableIds = selection.map(::stableCategory).toSet()
        val fieldKeys = (observed.basis.keys + capturedOwnBasis.keys)
            .filter { it.kind == Field.MEMBERSHIP && it.editionId == editionId }
        fun basis(field: FieldRef) = observed.basis[field].orEmpty() + capturedOwnBasis[field].orEmpty()
        val membershipBasis = (
            fieldKeys.flatMap { basis(it) } +
                observed.membershipSelectionHeads +
                capturedOwnMembershipSelectionHeads
            ).toSet()
        val batch = commands ?: buildList {
            add(SyncCommand(SetMemberships(parent.id, stableIds), membershipBasis, id()))
            favorite?.let {
                add(SyncCommand(SetFavorite(parent.id, it), basis(FieldRef(Field.FAVORITE, editionId)), id()))
            }
        }.also { commands = it }
        validate()
        val authored = destination.authorOrganizationBatch(
            batch,
            bindings,
            listOf(OrganizationEdition(parent, identity.editionId)),
        ) { isCurrent }
        require(authored.map { it.operation.operationId } == batch.map { it.operationId })
        val affected = stableIds + fieldKeys.mapNotNull { it.categoryId }
        synchronized(ownBasis) {
            affected.forEach {
                val field = FieldRef(Field.MEMBERSHIP, editionId, categoryId = it)
                ownBasis[field] = ownBasis[field].orEmpty() + batch.first().operationId
            }
            ownMembershipSelectionHeads.removeAll(membershipBasis)
            ownMembershipSelectionHeads += batch.first().operationId
            favorite?.let {
                val field = FieldRef(Field.FAVORITE, editionId)
                val sequence = authored.last().operation.sequence
                ownBasis[field] = ownBasis[field].orEmpty() + batch.last().operationId
                ownFavoriteSequences[field] = maxOf(ownFavoriteSequences[field] ?: -1, sequence)
            }
        }
        favorite?.let {
            val operation = authored.last().operation
            require(
                operation.origin == Origin.LOCAL_PUBLIC &&
                    operation.deviceId == scope?.deviceId &&
                    operation.payload == SetFavorite(parent.id, it),
            )
            val field = FieldRef(Field.FAVORITE, editionId)
            favoriteBasis = synchronized(ownBasis) {
                AuthoredFavoriteBasis(
                    destination,
                    requireNotNull(scope),
                    parent,
                    ownBasis[field].orEmpty().toSet(),
                    ownFavoriteSequences[field] ?: operation.sequence,
                )
            }
        }
        val projected = if (destination is IndexedReviewedStatePersistence) {
            destination.reviewedBackupStates(setOf(parent))[editionId] ?: destination.state()
        } else {
            destination.state()
        }
        checkCurrent()
        committed = true
        val membershipAccepted = batch.first().operationId in projected.appliedOperationIds &&
            affected.all {
                projected.acceptsContentProjection(
                    FieldRef(Field.MEMBERSHIP, editionId, categoryId = it),
                    setOf(batch.first().operationId),
                )
            }
        val favoriteAccepted =
            favorite == null ||
                projected.acceptsContentProjection(
                    FieldRef(Field.FAVORITE, editionId),
                    setOf(batch.last().operationId),
                )
        acceptedFavorite = favorite == true && favoriteAccepted
        requiresConflictDecision = !membershipAccepted || !favoriteAccepted
        true
    }

    private fun id() = UUID.randomUUID().toString()
}
