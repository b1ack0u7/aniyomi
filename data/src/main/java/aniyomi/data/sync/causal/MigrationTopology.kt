package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.MigrationContinuityManifest
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.migrationContinuityIdentity

internal class MigrationTopology(
    private val stack: Stack,
    private val scope: SyncScope?,
    private val rows: MigrationContinuityRows,
    private val owner: String,
) {
    fun keys(item: MigrationContinuityItem): Pair<EditionKey, ItemKey> {
        val selected = requireNotNull(scope)
        val edition = EditionKey(selected.collectionId, stack, item.locator.sourceId, item.locator.url)
        return edition to ItemKey(edition.id, requireNotNull(item.locator.itemUrl))
    }

    fun canonicalItem(item: ItemKey, state: SyncState?): String {
        val derived = ItemKey(state?.editionAliases?.get(item.editionId) ?: item.editionId, item.url).id
        return state?.itemAliases?.get(item.id) ?: state?.itemAliases?.get(derived) ?: derived
    }

    fun canonicalItem(locator: MigrationLocator, state: SyncState?): String {
        val selected = scope ?: return locator.toString()
        val edition = EditionKey(selected.collectionId, stack, locator.sourceId, locator.url)
        val item = ItemKey(edition.id, requireNotNull(locator.itemUrl))
        return canonicalItem(item, state)
    }

    fun refreshFollowingPauses(
        links: List<MigrationContinuityManifest>,
        aliases: List<Payload>,
    ) {
        val editions = HashMap<String, String>()
        val items = HashMap<String, String>()
        fun root(parents: MutableMap<String, String>, value: String): String {
            var current = value
            val path = mutableListOf<String>()
            while (parents[current] != null && parents[current] != current) {
                path += current
                current = parents.getValue(current)
            }
            for (node in path) parents[node] = current
            return current
        }
        fun join(parents: MutableMap<String, String>, left: String, right: String) {
            val a = root(parents, left)
            val b = root(parents, right)
            if (a != b) parents[maxOf(a, b)] = minOf(a, b)
        }
        for (alias in aliases) {
            when (alias) {
                is AliasEdition -> join(editions, alias.from.id, alias.to.id)
                is AliasItem -> join(
                    items,
                    ItemKey(root(editions, alias.from.editionId), alias.from.url).id,
                    ItemKey(root(editions, alias.to.editionId), alias.to.url).id,
                )
                else -> Unit
            }
        }
        fun edition(locator: MigrationLocator): String = scope?.let {
            root(editions, EditionKey(it.collectionId, stack, locator.sourceId, locator.url).id)
        } ?: migrationContinuityIdentity(stack, locator.copy(itemUrl = null), null)
        fun item(locator: MigrationLocator): String =
            root(items, ItemKey(edition(locator), requireNotNull(locator.itemUrl)).id)
        fun edges(link: MigrationContinuityManifest): List<Pair<String, String>> =
            listOf("edition:${edition(link.source)}" to "edition:${edition(link.destination)}") +
                link.pairs.map { "item:${item(it.source)}" to "item:${item(it.destination)}" }
        val graph = HashMap<String, MutableSet<String>>()
        fun add(edges: List<Pair<String, String>>) = edges.forEach { (from, to) ->
            graph.getOrPut(from) { HashSet() } += to
        }
        fun eligible(link: MigrationContinuityManifest) = link.serverRejection == null &&
            !link.followingDisabled &&
            !link.serverRetired &&
            link.serverValidated
        links.filter { it.replacesSource && it.serverRevision != null && eligible(it) }.forEach { add(edges(it)) }
        for (link in links) {
            var paused = false
            if (link.replacesSource && link.serverRevision == null && eligible(link)) {
                val proposed = edges(link)
                val additions = proposed.groupBy({ it.first }, { it.second })
                paused = proposed.any { (from, to) ->
                    val destinations = graph[from].orEmpty() + additions[from].orEmpty()
                    if (destinations.any { it != to }) {
                        true
                    } else {
                        var current: String? = to
                        val seen = hashSetOf(from)
                        var conflict = false
                        while (current != null) {
                            if (!seen.add(current)) {
                                conflict = true
                                break
                            }
                            val next = graph[current].orEmpty() + additions[current].orEmpty()
                            if (next.size > 1) {
                                conflict = true
                                break
                            }
                            current = next.singleOrNull()
                        }
                        conflict
                    }
                }
                if (!paused) add(proposed)
            }
            if (link.followingPaused != paused) rows.setFollowingPaused(link.migrationId, owner, paused)
        }
    }
}
