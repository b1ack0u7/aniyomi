package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SecondaryContentIdentity
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler

/** Explicit public decisions only; catalogue refresh and remote projection never call this writer. */
class AnimeSeasonOrganizationWriter(private val handler: AnimeDatabaseHandler) {
    data class Observation(
        val identity: SecondaryContentIdentity,
        val parentId: Long?,
        val number: Double,
        val order: Long,
    )
    data class Relation(val child: SecondaryContentIdentity, val parent: SecondaryContentIdentity?, val number: String?)

    suspend fun write(
        changes: List<Relation>,
        parent: SecondaryContentIdentity,
        order: List<SecondaryContentIdentity>,
        observed: List<Observation>,
        isCurrent: () -> Boolean,
    ) {
        handler.await(inTransaction = true) {
            check(isCurrent())
            val identities = (changes.flatMap { listOfNotNull(it.child, it.parent) } + parent + order).distinct()
            identities.forEach { identity ->
                require(identity.itemId == -1L)

                val row = requireNotNull(animeQueries.getAnimeById(identity.editionId).executeAsOneOrNull())
                require(row.source_id == identity.sourceId && row.remote_url == identity.url)
                require(syncQueries.getBindingSnapshotsForLocal("edition", identity.editionId).isEmpty()) {
                    "An enrolled season cannot use the local writer"
                }
            }
            require(order.distinct().size == order.size)
            val rows = animeQueries.getAllAnime().executeAsList().associateBy { it.id }
            val observations = observed.associateBy { it.identity }
            (changes.map { it.child } + order).distinct().forEach { identity ->
                val expected = requireNotNull(observations[identity]) { "Season decision was not observed" }
                val row = requireNotNull(rows[identity.editionId])
                require(
                    row.parent_id == expected.parentId &&
                        row.remote_season_number == expected.number &&
                        row.remote_season_source_order == expected.order,
                ) { "Season changed after observation" }
            }
            val parents = rows.mapValues { it.value.parent_id }.toMutableMap()
            changes.forEach { parents[it.child.editionId] = it.parent?.editionId }
            parents.keys.forEach { start ->
                val path = mutableSetOf<Long>()
                var next: Long? = start
                while (next != null) {
                    require(path.add(next)) { "Season relationship contains a cycle" }
                    next = parents[next]
                }
            }
            changes.forEach { change ->
                val number = change.number?.toDoubleOrNull()?.takeIf { it.isFinite() }
                require(change.number == null || number != null) { "Local seasons require a finite numeric number" }
                check(isCurrent())
                sync_seasonQueries.projectSeason(
                    change.parent?.editionId,
                    number ?: -1.0,
                    requireNotNull(rows[change.child.editionId]).remote_season_source_order,
                    change.child.editionId,
                )
            }
            order.forEachIndexed { index, child ->
                require(parents[child.editionId] == parent.editionId)
                val row = requireNotNull(animeQueries.getAnimeById(child.editionId).executeAsOneOrNull())
                check(isCurrent())
                sync_seasonQueries.projectSeason(
                    parent.editionId,
                    row.remote_season_number,
                    index.toLong(),
                    child.editionId,
                )
            }
            check(isCurrent())
        }
    }

    suspend fun presentation(identity: SecondaryContentIdentity, flag: Long, mask: Long, isCurrent: () -> Boolean) {
        handler.await(inTransaction = true) {
            val row = requireNotNull(animeQueries.getAnimeById(identity.editionId).executeAsOneOrNull())
            require(row.source_id == identity.sourceId && row.remote_url == identity.url)
            check(isCurrent())
            sync_seasonQueries.updateLocalSeasonFlags(mask = mask, flag = flag, localId = identity.editionId)
            check(isCurrent())
        }
    }
}
