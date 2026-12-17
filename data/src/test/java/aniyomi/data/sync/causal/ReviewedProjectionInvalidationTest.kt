package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReviewedProjectionInvalidationTest {
    @Test
    fun `coalesced invalidation never reuses a projection saved later in the same transaction`() {
        val projections = mutableMapOf<String, String>()
        var titleDeletes = 0
        var globalDeletes = 0
        val index = ReviewedProjectionIndex(
            migration = { 0L to true },
            unindexedEvents = { _, _ -> emptyList() },
            saveMigration = { _, _ -> },
            putEvent = { _, _, _, _, _, _ -> },
            invalidateProjection = {
                titleDeletes++
                projections.remove(it)
            },
            invalidateAllProjections = {
                globalDeletes++
                projections.clear()
            },
            requiresGlobalReplay = { false },
            requiresEditionReplay = { false },
            hasPending = { false },
            hasLocalRedactions = { false },
            hasForeignImportIdentities = { _, _, _ -> false },
            hasActivityIdentities = { false },
            storedEditionEvents = { emptyList() },
            readProjection = projections::get,
            putProjection = { edition, encoded -> projections[edition] = encoded },
        )
        val state = SyncReducer.reduce(emptyList())
        fun record(sequence: Long, payload: Payload) {
            index.record(
                Operation("collection", Stack.MANGA, "epoch", "phone", sequence, "op-$sequence", payload),
                "applied",
            )
        }
        index.saveProjection("title", state)
        record(1, SetFavorite("title", true))
        index.projection("title") shouldBe null
        record(2, SetFavorite("title", false))
        titleDeletes shouldBe 1

        index.saveProjection("title", state)
        index.projection("title") shouldBe state
        record(3, SetFavorite("title", true))
        index.projection("title") shouldBe null
        titleDeletes shouldBe 2

        index.saveProjection("title", state)
        record(4, CreateCategory("category", "Reading"))
        record(5, CreateCategory("other-category", "Completed"))
        globalDeletes shouldBe 1
        index.projection("title") shouldBe null

        index.saveProjection("title", state)
        record(6, SetFavorite("title", false))
        index.projection("title") shouldBe null
        titleDeletes shouldBe 3
        index.saveProjection("title", state)
        record(7, CreateCategory("third-category", "Planned"))
        globalDeletes shouldBe 2
        index.projection("title") shouldBe null
    }
}
