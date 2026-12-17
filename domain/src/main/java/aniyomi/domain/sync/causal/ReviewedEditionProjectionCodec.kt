package aniyomi.domain.sync.causal

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Local materialization of the alias-free title projection at a checkpoint verified by the store. */
object ReviewedEditionProjectionCodec {
    private const val VERSION = 6
    private const val ENVELOPE_PREFIX = "reviewed/1 "
    private const val SHA256_HEX_LENGTH = 64

    @Serializable
    private data class ProjectedRegister(val field: FieldRef, val register: RegisterState<Value>)

    @Serializable
    private data class Projection(
        val version: Int,
        val editionId: String,
        val registers: List<ProjectedRegister>,
        val organizationRegisters: List<ProjectedRegister>,
        val editionCycleId: String?,
        val itemCycles: Map<String, CycleRef>,
        val blocked: Boolean,
        val editionDeclarations: List<Candidate<DeclareEdition>>?,
        val items: Map<String, List<Candidate<DeclareItem>>>,
        val appliedOperationIds: Set<String>,
        val categoryAliases: Map<String, String>,
        val categoryConflicts: Map<String, Set<String>>,
        val pendingCategoryIds: Set<String>,
        val history: HistoryState,
        val membershipSelectionHeads: Set<String> = emptySet(),
    )

    fun encode(editionId: String, state: SyncState): String {
        require(state.pendingOperationIds.isEmpty() && state.rejected.isEmpty())
        require(state.editionAliases.isEmpty() && state.itemAliases.isEmpty())
        require(state.editions.keys.all { it == editionId } && state.editionCycles.keys.all { it == editionId })
        require(state.blockedEditions.all { it == editionId })
        val organizationRegisters = state.organization.registers.map { (field, register) ->
            ProjectedRegister(field, register)
        }
        val registers = state.registers.filterKeys { it.kind !in ORGANIZATION_FIELDS }
        require(registers.keys.all { it.editionId == editionId })
        require(state.registers.filterKeys { it.kind in ORGANIZATION_FIELDS } == state.organization.registers)
        require(state.organization.seasonCycles.isEmpty() && state.organization.pendingSeasonParents.isEmpty())
        require(state.organization.membershipSelectionHeads.keys.all { it == editionId })
        require(organizationRegisters.all { isScopedOrganizationRegister(editionId, it) })
        val history = state.history
        require(
            history.eligibleActivities.values.all { it.item.editionId == editionId } &&
                history.suppressedOperationIds.all { it in history.redactedOperationIds },
        )
        val payload = Json.encodeToString(
            Projection.serializer(),
            Projection(
                version = VERSION,
                editionId = editionId,
                registers = registers.map { (field, register) -> ProjectedRegister(field, register) },
                organizationRegisters = organizationRegisters,
                editionCycleId = state.editionCycles[editionId],
                itemCycles = state.itemCycles,
                blocked = editionId in state.blockedEditions,
                editionDeclarations = state.editions[editionId],
                items = state.items,
                appliedOperationIds = state.appliedOperationIds,
                categoryAliases = state.organization.aliases,
                categoryConflicts = state.organization.categoryConflicts,
                pendingCategoryIds = state.organization.pendingCategoryIds,
                history = history,
                membershipSelectionHeads = state.organization.membershipSelectionHeads[editionId].orEmpty(),
            ),
        )
        return ENVELOPE_PREFIX + sha256(payload.encodeToByteArray()) + '\n' + payload
    }

    fun decode(editionId: String, encoded: String): SyncState? {
        val headerEnd = ENVELOPE_PREFIX.length + SHA256_HEX_LENGTH
        if (!encoded.startsWith(ENVELOPE_PREFIX) || encoded.getOrNull(headerEnd) != '\n') return null
        val payload = encoded.substring(headerEnd + 1)
        if (sha256(payload.encodeToByteArray()) != encoded.substring(ENVELOPE_PREFIX.length, headerEnd)) return null
        val projection = try {
            Json.decodeFromString<Projection>(payload)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (projection.version != VERSION || projection.editionId != editionId) return null
        if (projection.registers.any { it.field.editionId != editionId || it.field.kind in ORGANIZATION_FIELDS }) {
            return null
        }
        val registers = projection.registers.associate { it.field to it.register }
        if (registers.size != projection.registers.size) return null
        if (projection.organizationRegisters.any { !isScopedOrganizationRegister(editionId, it) }) return null
        if (
            projection.history.eligibleActivities.values.any { it.item.editionId != editionId } ||
            projection.history.suppressedOperationIds.any { it !in projection.history.redactedOperationIds }
        ) {
            return null
        }
        val organizationRegisters = projection.organizationRegisters.associate { it.field to it.register }
        if (organizationRegisters.size != projection.organizationRegisters.size) return null
        return SyncState(
            registers = registers + organizationRegisters,
            editionCycles = projection.editionCycleId?.let { mapOf(editionId to it) }.orEmpty(),
            itemCycles = projection.itemCycles,
            blockedEditions = if (projection.blocked) setOf(editionId) else emptySet(),
            editionAliases = emptyMap(),
            itemAliases = emptyMap(),
            appliedOperationIds = projection.appliedOperationIds,
            pendingOperationIds = emptySet(),
            rejected = emptyMap(),
            organization = emptyOrganization.copy(
                registers = organizationRegisters,
                aliases = projection.categoryAliases,
                categoryConflicts = projection.categoryConflicts,
                pendingCategoryIds = projection.pendingCategoryIds,
                membershipSelectionHeads = projection.membershipSelectionHeads
                    .takeIf { it.isNotEmpty() }
                    ?.let { mapOf(editionId to it) }
                    .orEmpty(),
            ),
            history = projection.history,
            editions = projection.editionDeclarations?.let { mapOf(editionId to it) }.orEmpty(),
            items = projection.items,
        )
    }

    private fun isScopedOrganizationRegister(editionId: String, entry: ProjectedRegister): Boolean =
        when (entry.field.kind) {
            Field.CATEGORY_NAME, Field.CATEGORY_DELETED, Field.CATEGORY_ORDER -> entry.field.editionId == null
            Field.MEMBERSHIP -> entry.field.editionId == editionId
            Field.SEASON_PARENT -> entry.field == FieldRef(Field.SEASON_PARENT, editionId) &&
                entry.register.candidates.all {
                    (it.value as? Value.SeasonParentValue)?.let { value -> value.parentId == null } == true
                }
            else -> false
        }

    private val emptyOrganization = OrganizationState(
        registers = emptyMap(),
        aliases = emptyMap(),
        categoryConflicts = emptyMap(),
        seasonCycles = emptySet(),
        pendingCategoryIds = emptySet(),
        pendingSeasonParents = emptySet(),
    )
}
