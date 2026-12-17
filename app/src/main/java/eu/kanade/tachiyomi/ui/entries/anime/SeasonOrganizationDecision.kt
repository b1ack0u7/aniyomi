package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.OrganizationSeasonChange
import aniyomi.domain.sync.causal.OrganizationSession
import aniyomi.domain.sync.causal.SecondaryContentIdentity

data class SeasonOrganizationRow(
    val identity: SecondaryContentIdentity,
    val title: String,
    val parent: SecondaryContentIdentity?,
    val number: String?,
    val applyRelationship: Boolean = false,
)

data class SeasonOrganizationDecision(
    val session: OrganizationSession,
    val parent: SecondaryContentIdentity,
    val parentTitle: String,
    val rows: List<SeasonOrganizationRow>,
    val observation: List<tachiyomi.domain.entries.anime.model.Anime>,
)

internal fun SeasonOrganizationDecision.changes(rows: List<SeasonOrganizationRow>): List<OrganizationSeasonChange> {
    require(rows.map { it.identity }.toSet() == this.rows.map { it.identity }.toSet())
    require(rows.size == this.rows.size)
    val allowedParents = this.rows.map { it.identity }.toSet() + parent
    require(rows.all { it.parent == null || it.parent in allowedParents && it.parent != it.identity })
    val parents = rows.associate { it.identity to it.parent }
    parents.keys.forEach { start ->
        val path = mutableSetOf<SecondaryContentIdentity>()
        var next: SecondaryContentIdentity? = start
        while (next != null) {
            require(path.add(next)) { "Season relationship contains a cycle" }
            next = parents[next]
        }
    }
    return rows.filter { row ->
        val initial = this.rows.single { it.identity == row.identity }
        row.applyRelationship || initial.parent != row.parent || initial.number != row.number
    }.map { OrganizationSeasonChange(it.identity, it.parent, it.number) }
}

internal fun SeasonOrganizationDecision.changedOrder(
    rows: List<SeasonOrganizationRow>,
): List<SecondaryContentIdentity>? {
    val order = rows.filter { it.parent == parent }.map { it.identity }
    val remaining = order.toSet()
    val retainedInitialOrder = this.rows.map { it.identity }.filter { it in remaining }
    return order.takeIf { it != retainedInitialOrder }
}

internal fun SeasonOrganizationDecision.validateChangedOrder(
    changes: List<OrganizationSeasonChange>,
    changedOrder: List<SecondaryContentIdentity>?,
) {
    if (session.hasScope && changedOrder != null) {
        require(
            changedOrder.all { child ->
                session.hasSeasonParent(child) ||
                    changes.any {
                        it.child == child && it.parent == parent
                    }
            },
        ) { "Season order requires an explicit relationship decision" }
    }
}
