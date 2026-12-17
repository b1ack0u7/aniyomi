package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReviewedLocalHistoryTargetsTest {
    private val key = EditionKey("collection", Stack.MANGA, 1, "/manga")
    private val empty = SyncReducer.reduce(emptyList())

    @Test
    fun `hidden local history stays hidden without replacing an admitted date`() {
        val history = mapOf("/visible" to 100L)

        reviewedLocalHistoryTargets(empty, key, history, setOf("/hidden", "/visible")) shouldBe
            mapOf("/visible" to 100L, "/hidden" to 0L)
        empty.history.eligibleActivities shouldBe emptyMap()
    }

    @Test
    fun `history barriers suppress only the local history targets they cover`() {
        val hidden = ItemKey(key.id, "/hidden").id
        val other = EditionKey("collection", Stack.MANGA, 2, "/other").id
        val scopes = listOf(
            HistoryScope() to emptyMap(),
            HistoryScope(key.id) to emptyMap(),
            HistoryScope(key.id, hidden) to emptyMap(),
            HistoryScope(other) to mapOf("/hidden" to 0L),
            HistoryScope(key.id, ItemKey(key.id, "/other").id) to mapOf("/hidden" to 0L),
        )

        for ((scope, expected) in scopes) {
            val state = empty.copy(history = empty.history.copy(barriers = mapOf("barrier" to scope)))
            reviewedLocalHistoryTargets(state, key, emptyMap(), setOf("/hidden")) shouldBe expected
        }
    }

    @Test
    fun `aliased identities cannot bypass a hidden history barrier`() {
        val canonical = EditionKey("collection", Stack.MANGA, 2, "/canonical")
        val item = ItemKey(key.id, "/hidden")
        val canonicalItem = ItemKey(canonical.id, "/canonical-item")
        val state = empty.copy(
            editionAliases = mapOf(key.id to canonical.id),
            itemAliases = mapOf(item.id to canonicalItem.id),
            history = empty.history.copy(barriers = mapOf("barrier" to HistoryScope(canonical.id, canonicalItem.id))),
        )

        reviewedLocalHistoryTargets(state, key, emptyMap(), setOf("/hidden")) shouldBe emptyMap()
    }

    @Test
    fun `blocked title identity does not admit local history metadata`() {
        val history = mapOf("/visible" to 100L)
        val state = empty.copy(blockedEditions = setOf(key.id))

        reviewedLocalHistoryTargets(state, key, history, setOf("/hidden")) shouldBe history
    }
}
