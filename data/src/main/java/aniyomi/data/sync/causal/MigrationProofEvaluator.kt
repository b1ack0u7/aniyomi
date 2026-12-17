package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class PortableFingerprintSummary(
    val overall: String,
    val byField: Map<Field, String>,
)

internal class MigrationProofEvaluator(
    private val stack: Stack,
    private val scope: SyncScope?,
    private val topology: MigrationTopology,
    private val registerGroups: MigrationRegisterGroups,
) {
    fun currentCycle(item: MigrationContinuityItem, state: SyncState?): CycleRef {
        val (edition, child) = topology.keys(item)
        val canonical = topology.canonicalItem(child, state)
        val parent = state?.editionAliases?.get(edition.id) ?: edition.id
        val selected = requireNotNull(scope)
        val defaultEdition = ProgressCycles.editionRoot(selected.collectionId, stack, parent)
        val editionCycle = state?.editionCycles?.get(parent) ?: defaultEdition
        val defaultItem = ProgressCycles.itemRoot(editionCycle, canonical)
        val itemCycle = state?.itemCycles?.get(canonical)?.itemCycleId ?: defaultItem
        return CycleRef(editionCycle, itemCycle)
    }

    fun reviewedCycle(
        reviewedEdition: String,
        reviewedItem: String,
        canonicalEdition: String,
        canonicalItem: String,
        current: CycleRef,
        state: SyncState,
    ): CycleRef {
        val selected = requireNotNull(scope)
        var canonicalTitle = ProgressCycles.editionRoot(selected.collectionId, stack, canonicalEdition)
        var reviewedTitle = ProgressCycles.editionRoot(selected.collectionId, stack, reviewedEdition)
        var steps = 0
        while (canonicalTitle != current.editionCycleId && steps++ <= state.appliedOperationIds.size) {
            canonicalTitle =
                ProgressCycles.editionSuccessor(selected.collectionId, stack, canonicalEdition, canonicalTitle)
            reviewedTitle =
                ProgressCycles.editionSuccessor(selected.collectionId, stack, reviewedEdition, reviewedTitle)
        }
        if (canonicalTitle != current.editionCycleId) return current
        var canonicalChild = ProgressCycles.itemRoot(canonicalTitle, canonicalItem)
        var reviewedChild = ProgressCycles.itemRoot(reviewedTitle, reviewedItem)
        steps = 0
        while (canonicalChild != current.itemCycleId && steps++ <= state.appliedOperationIds.size) {
            canonicalChild = ProgressCycles.itemSuccessor(
                selected.collectionId,
                stack,
                canonicalEdition,
                canonicalItem,
                CycleRef(canonicalTitle, canonicalChild),
            )
            reviewedChild = ProgressCycles.itemSuccessor(
                selected.collectionId,
                stack,
                reviewedEdition,
                reviewedItem,
                CycleRef(reviewedTitle, reviewedChild),
            )
        }
        return if (canonicalChild == current.itemCycleId) CycleRef(reviewedTitle, reviewedChild) else current
    }

    fun relevant(
        item: MigrationContinuityItem,
        state: SyncState,
        groups: MigrationRegisterGroups = registerGroups,
    ): List<Pair<FieldRef, String>> {
        val (_, key) = topology.keys(item)
        return groups.fields(state, topology.canonicalItem(key, state)).map { (field, value) ->
            field to value.candidates.map { candidate ->
                listOf(
                    candidate.value.toString(),
                    candidate.provenance.sorted().toString(),
                    candidate.intentBranches.sorted().toString(),
                )
            }.sortedBy { it.toString() }.toString()
        }.sortedBy { it.first.toString() }
    }

    fun portableFingerprintSummary(
        item: MigrationContinuityItem,
        state: SyncState,
        groups: MigrationRegisterGroups = registerGroups,
    ): PortableFingerprintSummary {
        val (edition, child) = topology.keys(item)
        val canonical = topology.canonicalItem(child, state)
        val parent = state.editionAliases[edition.id] ?: edition.id
        val current = currentCycle(item, state)
        val normalizedCycle = reviewedCycle(edition.id, child.id, parent, canonical, current, state)
        val forwardCurrent = ProgressCycles.forwardBranch(current)
        val forwardNormalized = ProgressCycles.forwardBranch(normalizedCycle)
        fun branch(value: String): String = if (value == forwardCurrent) forwardNormalized else value
        val cycleJson = Json.encodeToString(CycleRef.serializer(), normalizedCycle)

        val entriesByKind = HashMap<Field, MutableList<Pair<String, String>>>()
        val allEntries = mutableListOf<Pair<String, String>>()
        for ((field, register) in groups.fields(state, canonical)) {
            val candidates = register.candidates.map { candidate ->
                identityHash(
                    Json.encodeToString(
                        Value.serializer(),
                        (candidate.value as? Value.PositionValue)?.let {
                            it.copy(branchId = branch(it.branchId))
                        } ?: candidate.value,
                    ),
                    identityHash(*candidate.provenance.sorted().toTypedArray()),
                    identityHash(*candidate.intentBranches.map(::branch).sorted().toTypedArray()),
                )
            }.sorted()
            val fieldJson = Json.encodeToString(
                FieldRef.serializer(),
                field.copy(
                    editionId = edition.id,
                    itemId = child.id,
                    cycle = field.cycle?.let { normalizedCycle },
                ),
            )
            val pair = fieldJson to identityHash(*candidates.toTypedArray())
            allEntries += pair
            entriesByKind.getOrPut(field.kind) { mutableListOf() }.add(pair)
        }
        allEntries.sortBy { it.first }
        val allFlat = allEntries.flatMap { listOf(it.first, it.second) }
        val overall = identityHash(
            "migration-causal-baseline-v2",
            cycleJson,
            (parent in state.blockedEditions).toString(),
            identityHash(*allFlat.toTypedArray()),
        )
        val byField = personalFields.associateWith { kind ->
            val kindEntries = entriesByKind[kind].orEmpty().sortedBy { it.first }
            val kindFlat = kindEntries.flatMap { listOf(it.first, it.second) }
            identityHash(
                "migration-source-field-v1",
                kind.name,
                if (kind == Field.COMPLETION || kind == Field.POSITION) cycleJson else "",
                identityHash(*kindFlat.toTypedArray()),
            )
        }
        return PortableFingerprintSummary(overall, byField)
    }

    fun sourceFields(item: MigrationContinuityItem, state: SyncState?): Map<Field, String> {
        if (state != null) {
            return portableFingerprintSummary(item, state).byField
        }
        return personalFields.associateWith { kind ->
            val (value, revision) = when (kind) {
                Field.COMPLETION -> item.completed.toString() to item.completionIntent
                Field.BOOKMARK -> item.bookmark.toString() to item.bookmarkIntent
                Field.POSITION -> item.position.toString() to item.positionIntent
                Field.FILLER -> item.filler.toString() to item.fillerIntent
                else -> error("Not a personal migration field")
            }
            identityHash("migration-local-source-field-v1", kind.name, value, revision.toString())
        }
    }

    fun fingerprintSummary(
        item: MigrationContinuityItem,
        state: SyncState?,
        version: Int = 1,
        anchor: MigrationLocatorAlias? = null,
    ): PortableFingerprintSummary {
        if (version == 2) {
            val s = requireNotNull(state)
            return if (anchor == null) {
                portableFingerprintSummary(item, s)
            } else {
                portableFingerprintSummary(item.copy(locator = anchor.locator), s)
            }
        }
        require(version == 1)
        val v1 = identityHash(
            "migration-personal-baseline-v1",
            item.completed.toString(),
            item.bookmark.toString(),
            item.position.toString(),
            item.filler.toString(),
            item.intentRevision.toString(),
            state?.let { relevant(item, it).toString() }.orEmpty(),
            state?.let { currentCycle(item, it).toString() }.orEmpty(),
        )
        return PortableFingerprintSummary(v1, sourceFields(item, state))
    }

    companion object {
        val HEX_64_REGEX = Regex("[0-9a-f]{64}")
        val personalFields = setOf(Field.COMPLETION, Field.BOOKMARK, Field.FILLER, Field.POSITION)
    }
}

internal data class MigrationLocatorAlias(val locator: aniyomi.domain.sync.causal.MigrationLocator)
