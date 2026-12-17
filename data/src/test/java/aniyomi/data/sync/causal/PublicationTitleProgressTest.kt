package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetSeasonOrder
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPublicationTitleProgress
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class PublicationTitleProgressTest {
    @Test
    fun `season relations and imported organization wait for every affected title`() {
        val parent = Value.SeasonParentValue("parent", "1")
        val cases = listOf(
            SetSeasonParent("first", "parent") to 1L,
            SetSeasonOrder("parent", listOf("first", "second")) to 0L,
            ImportDecision(
                "a".repeat(64),
                "import-season-parent",
                emptySet(),
                FieldRef(Field.SEASON_PARENT, editionId = "first"),
                parent,
            ) to 1L,
            ImportDecision(
                "a".repeat(64),
                "import-season-order",
                emptySet(),
                FieldRef(Field.SEASON_ORDER, editionId = "parent"),
                Value.IdsValue(listOf("first", "second")),
            ) to 0L,
            ResolveConflict(FieldRef(Field.SEASON_PARENT, editionId = "first"), "season-conflict", parent) to 1L,
            ClearHistory(HistoryScope(editionId = "first")) to 2L,
        )
        for ((payload, confirmed) in cases) {
            val event = event(Stack.ANIME, 11, payload)
            publicationTitleProgress(TITLES, 10, {}) { after, _ ->
                listOf(event).filter { it.sequence > after }
            } shouldBe SyncPublicationTitleProgress(3, confirmed)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `non primary pagination reaches a late history barrier without adding category titles`(stack: Stack) {
        val events = (1L..257L).map { event(stack, it, CreateCategory("category-$it", "Category")) } +
            event(stack, 258, ClearHistory(HistoryScope()))
        val pages = mutableListOf<Int>()
        val result = publicationTitleProgress(TITLES, 257, {}) { after, size ->
            size shouldBe 128L
            events.filter { it.sequence > after }.take(size.toInt()).also { pages += it.size }
        }
        pages shouldBe listOf(128, 128, 2)
        result shouldBe SyncPublicationTitleProgress(3, 0)
        publicationTitleProgress(TITLES, 258, {}) { after, size ->
            events.filter { it.sequence > after }.take(size.toInt())
        } shouldBe SyncPublicationTitleProgress(3, 3)
    }

    private fun event(stack: Stack, sequence: Long, payload: Payload): PublicationTitleEvent {
        val stored = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "epoch",
                "writer",
                sequence,
                "event-$sequence",
                payload,
                context = mapOf("writer" to sequence - 1),
                basis = if (payload is ResolveConflict) setOf("conflict-basis") else emptySet(),
                origin = if (payload is ImportDecision) Origin.IMPORT else Origin.LOCAL_PUBLIC,
            ),
        )
        return PublicationTitleEvent(sequence, stored.bytes())
    }

    private companion object {
        val TITLES = listOf("first" to 1L, "second" to 2L, "parent" to 3L)
    }
}
