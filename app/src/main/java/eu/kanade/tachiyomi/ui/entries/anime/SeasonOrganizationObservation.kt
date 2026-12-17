package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationSession
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Value
import tachiyomi.domain.entries.anime.model.Anime

internal fun Anime.seasonObservation() = listOf(seasonIdentity(), parentId, seasonNumber, seasonSourceOrder)

internal fun OrganizationSession.hasSeasonParent(identity: SecondaryContentIdentity): Boolean {
    val state = snapshotState ?: return false
    val key = observedSeasonKey(identity) ?: return false
    val id = state.editionAliases[key.id] ?: key.id
    return FieldRef(Field.SEASON_PARENT, id) in state.organization.registers
}

internal fun OrganizationSession.matchesSeasonObservation(parent: Anime, children: List<Anime>): Boolean {
    if (!isCurrent) return false
    val state = snapshotState ?: return true
    val organization = state.organization
    val rootKey = observedSeasonKey(parent.seasonIdentity()) ?: return false
    val root = state.editionAliases[rootKey.id] ?: rootKey.id
    val order = organization.registers[FieldRef(Field.SEASON_ORDER, root)]
    if (order?.conflictId != null) return false
    val ids = (order?.value as? Value.IdsValue)?.ids
    return children.all { child ->
        val key = observedSeasonKey(child.seasonIdentity()) ?: return@all false
        val id = state.editionAliases[key.id] ?: key.id
        val register = organization.registers[FieldRef(Field.SEASON_PARENT, id)] ?: return@all true
        val relation = register.value as? Value.SeasonParentValue ?: return@all false
        val parentId = relation.parentId?.let { state.editionAliases[it] ?: it }
        if (register.conflictId != null ||
            id in organization.seasonCycles.flatten() ||
            parentId in organization.pendingSeasonParents ||
            parentId != root ||
            child.parentId != parent.id
        ) {
            return@all false
        }
        val numeric = relation.number?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: -1.0
        val index = ids?.indexOf(id)?.takeIf { it >= 0 }?.toLong() ?: 0L
        child.seasonNumber == numeric && child.seasonSourceOrder == index
    }
}

internal fun SeasonOrganizationDecision.matchesSeasonPresentation(parent: Anime, children: List<Anime>): Boolean =
    this.parent == parent.seasonIdentity() &&
        parentTitle == parent.title &&
        observation.map { it.title to it.seasonObservation() } ==
        children.sortedBy { it.seasonSourceOrder }.map { it.title to it.seasonObservation() }
