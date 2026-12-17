package eu.kanade.presentation.entries.components

import aniyomi.domain.sync.causal.ContentDecisionSnapshot
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import eu.kanade.domain.sync.ContentContinuation
import eu.kanade.domain.sync.SecondaryContentRows
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class ContentDecisionPresentation(
    val title: String,
    val sourceId: Long,
    val url: String,
    val items: List<ContentDecisionChoice>,
)

@Serializable
internal data class ContentDecisionDraft(
    val version: Int,
    val mode: String,
    val opened: Boolean,
    val sourceId: Long,
    val editionUrl: String,
    val itemUrl: String?,
    val scope: SyncScope,
    val ownerHash: String,
    val editionGeneration: Long,
    val editionCycle: String?,
    val itemGeneration: Long?,
    val itemCycle: CycleRef?,
    val reviewHash: String? = null,
    val field: FieldRef? = null,
    val value: Value? = null,
    val conflictId: String? = null,
    val resolvedCount: Int = 0,
) {
    fun encode(): String = Json.encodeToString(this)

    companion object {
        fun decode(encoded: String?): ContentDecisionDraft? = encoded?.let {
            runCatching { Json.decodeFromString<ContentDecisionDraft>(it) }.getOrNull()?.takeIf { draft ->
                draft.version == 1 &&
                    draft.mode in setOf("RESOLVE", "RESET") &&
                    (draft.field == null) == (draft.value == null) &&
                    (draft.field == null) == (draft.conflictId == null) &&
                    (draft.opened || draft.field == null) &&
                    (draft.mode != "RESET" || draft.field == null) &&
                    (!draft.opened || draft.reviewHash != null)
            }
        }
    }
}

internal data class ContentDecisionItemObservation(val generation: Long, val cycle: CycleRef?)

internal data class ContentDecisionObservation(
    val scope: SyncScope,
    val ownerHash: String,
    val sourceId: Long,
    val editionUrl: String,
    val editionGeneration: Long,
    val editionCycle: String?,
    val items: Map<String, ContentDecisionItemObservation>,
) {
    fun matches(draft: ContentDecisionDraft): Boolean {
        val item = draft.itemUrl?.let { items[it] ?: return false }
        return scope == draft.scope &&
            ownerHash == draft.ownerHash &&
            sourceId == draft.sourceId &&
            editionUrl == draft.editionUrl &&
            editionGeneration == draft.editionGeneration &&
            editionCycle == draft.editionCycle &&
            item?.generation == draft.itemGeneration &&
            item?.cycle == draft.itemCycle
    }

    fun withDecision(snapshot: ContentDecisionSnapshot): ContentDecisionObservation {
        val edition = snapshot.state.editionAliases[snapshot.edition.id] ?: snapshot.edition.id
        val cycles = items.mapValues { (url, observation) ->
            val key = ItemKey(snapshot.edition.id, url)
            val item = snapshot.state.itemAliases[key.id] ?: key.id
            observation.copy(cycle = snapshot.state.itemCycles[item])
        }
        return copy(scope = snapshot.scope, editionCycle = snapshot.state.editionCycles[edition], items = cycles)
    }

    fun draft(
        mode: String,
        itemUrl: String?,
        decision: ContentDecisionSnapshot?,
        field: FieldRef?,
        value: Value?,
        resolvedCount: Int = 0,
    ): ContentDecisionDraft? {
        val item = itemUrl?.let { items[it] ?: return null }
        val register = field?.let { decision?.state?.registers?.get(it) }
        val selected = field != null &&
            value != null &&
            register?.conflictId != null &&
            register.candidates.any { it.value == value }
        return ContentDecisionDraft(
            version = 1,
            mode = mode,
            opened = decision != null,
            sourceId = sourceId,
            editionUrl = editionUrl,
            itemUrl = itemUrl,
            scope = scope,
            ownerHash = ownerHash,
            editionGeneration = editionGeneration,
            editionCycle = editionCycle,
            itemGeneration = item?.generation,
            itemCycle = item?.cycle,
            reviewHash = decision?.let(::contentDecisionReviewHash),
            field = field.takeIf { selected },
            value = value.takeIf { selected },
            conflictId = register?.conflictId.takeIf { selected },
            resolvedCount = resolvedCount.coerceAtLeast(0),
        )
    }
}

internal suspend fun observeContentDecision(
    stack: Stack,
    editionId: Long,
    visible: ContentDecisionPresentation,
    current: () -> Boolean,
): ContentDecisionObservation {
    val snapshot = ContentContinuation.observe(stack, editionId, current)
    check(snapshot.edition.sourceId == visible.sourceId && snapshot.edition.url == visible.url)
    val identities = SecondaryContentRows.identities(
        stack,
        listOf(
            aniyomi.domain.sync.causal.SecondaryContentIdentity(editionId, visible.sourceId, visible.url),
        ) + visible.items.map {
            aniyomi.domain.sync.causal.SecondaryContentIdentity(editionId, visible.sourceId, visible.url, it.id, it.url)
        },
    )
    check(current() && identities.all { it.editionGeneration == snapshot.editionGeneration })
    val edition = snapshot.state.editionAliases[snapshot.edition.id] ?: snapshot.edition.id
    val items = identities.filter { it.itemId != -1L }.associate { identity ->
        val url = requireNotNull(identity.itemUrl)
        val key = ItemKey(snapshot.edition.id, url)
        val item = snapshot.state.itemAliases[key.id] ?: key.id
        url to ContentDecisionItemObservation(
            requireNotNull(identity.itemGeneration),
            snapshot.state.itemCycles[item],
        )
    }
    return ContentDecisionObservation(
        snapshot.scope,
        identityHash("aniyomi/content-decision-owner", requireNotNull(snapshot.owner)),
        visible.sourceId,
        visible.url,
        snapshot.editionGeneration,
        snapshot.state.editionCycles[edition],
        items,
    )
}

internal fun contentDecisionReviewHash(snapshot: ContentDecisionSnapshot): String {
    val edition = snapshot.state.editionAliases[snapshot.edition.id] ?: snapshot.edition.id
    val item = snapshot.item?.id?.let { snapshot.state.itemAliases[it] ?: it }
    val fields = snapshot.state.registers.filter { (field, register) ->
        field.editionId == edition &&
            field.itemId == item &&
            register.conflictId != null &&
            field.kind in CONTENT_DECISION_FIELDS
    }
    val fingerprints = fields.map { (field, register) ->
        val candidates = register.candidates.map {
            identityHash(
                "decision-candidate",
                Json.encodeToString(it.value),
                it.provenance.sorted().joinToString("\u0000"),
                it.intentBranches.sorted().joinToString("\u0000"),
            )
        }.sorted()
        identityHash(Json.encodeToString(field), requireNotNull(register.conflictId), *candidates.toTypedArray())
    }.sorted()
    return identityHash("aniyomi/content-decision-review", *fingerprints.toTypedArray())
}

internal fun ContentDecisionDraft.matchesReview(snapshot: ContentDecisionSnapshot): Boolean {
    if (!opened || reviewHash != contentDecisionReviewHash(snapshot)) return false
    val selected = field ?: return value == null
    val register = snapshot.state.registers[selected] ?: return false
    return register.conflictId == conflictId && register.candidates.any { it.value == value }
}
