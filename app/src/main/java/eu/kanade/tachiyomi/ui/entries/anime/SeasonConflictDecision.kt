package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationSession
import aniyomi.domain.sync.causal.SeasonConflictPreview
import aniyomi.domain.sync.causal.SeasonCyclePreview
import aniyomi.domain.sync.causal.Value
import java.util.concurrent.atomic.AtomicLong

internal class SeasonConflictGuard {
    private val generation = AtomicLong()

    fun begin(): Token = Token(
        generation.incrementAndGet(),
        ContentSessions.providerGeneration,
        ContentPrivacyBoundary.generation,
    )

    fun invalidate() {
        generation.incrementAndGet()
    }

    fun current(token: Token): Boolean = generation.get() == token.generation &&
        ContentSessions.providerGeneration == token.providerGeneration &&
        ContentPrivacyBoundary.generation == token.privacyGeneration &&
        !ContentPrivacyBoundary.isChanging

    data class Token(val generation: Long, val providerGeneration: Long, val privacyGeneration: Long)
}

data class SeasonConflictCard(
    val field: FieldRef,
    val subject: String,
    val candidates: List<Value>,
    val preview: SeasonConflictPreview?,
)

data class SeasonConflictDecision(
    val session: OrganizationSession,
    val cards: List<SeasonConflictCard>,
    val names: Map<String, String>,
    val hasCycle: Boolean,
    val cycles: List<SeasonCycleCard> = emptyList(),
    val resolvedCount: Int = 0,
)

data class SeasonCycleCard(
    val childId: String,
    val parentId: String,
    val preview: SeasonCyclePreview?,
)

internal fun SeasonCycleCard.hasVisibleEdge(names: Map<String, String>): Boolean {
    if (preview == null) return false
    val child = names[childId] ?: return false
    val parent = names[parentId] ?: return false
    return names.values.count { it == child } == 1 && names.values.count { it == parent } == 1
}

internal fun SeasonConflictCard.hasVisibleChoices(names: Map<String, String>): Boolean {
    if (preview == null) return false
    val choices = candidates.map { candidate ->
        when (candidate) {
            is Value.SeasonParentValue -> {
                val parent = candidate.parentId?.let { names[it] ?: return false }
                "parent" to (parent to candidate.number)
            }
            is Value.IdsValue -> "order" to candidate.ids.map { names[it] ?: return false }
            else -> return false
        }
    }
    return choices.distinct().size == choices.size
}

internal fun buildSeasonCycleLoopChain(
    cycles: List<SeasonCycleCard>,
    names: Map<String, String>,
): String? {
    if (cycles.isEmpty()) return null
    val parentOf = cycles.associate { it.childId to it.parentId }
    val start = cycles.first().childId
    val visited = LinkedHashSet<String>()
    val chain = mutableListOf<String>()
    var current: String? = start
    while (current != null && current !in visited && chain.size <= cycles.size + 1) {
        visited.add(current)
        chain.add(names[current] ?: current)
        current = parentOf[current]
    }
    if (current != null) {
        chain.add(names[current] ?: current)
    }
    return chain.takeIf { it.size >= 2 }?.joinToString(" → ")
}
