package aniyomi.data.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReviewedProjectionReadinessBatchTest {
    private class Fixture(bulk: Boolean = false) {
        var migrated = true
        var pending = false
        var globalReplay = false
        val replayEditions = mutableSetOf<String>()
        var migrationReads = 0
        var pendingReads = 0
        var globalReads = 0
        var bulkReads = 0
        val editionReads = mutableListOf<String>()
        val index = ReviewedProjectionIndex(
            migration = {
                migrationReads++
                0L to migrated
            },
            unindexedEvents = { _, _ -> emptyList() },
            saveMigration = { _, _ -> },
            putEvent = { _, _, _, _, _, _ -> },
            invalidateProjection = {},
            invalidateAllProjections = {},
            requiresGlobalReplay = {
                globalReads++
                globalReplay
            },
            requiresEditionReplay = {
                editionReads += it
                it in replayEditions
            },
            hasPending = {
                pendingReads++
                pending
            },
            hasLocalRedactions = { false },
            hasForeignImportIdentities = { _, _, _ -> false },
            hasActivityIdentities = { false },
            storedEditionEvents = { emptyList() },
            readProjection = { null },
            putProjection = { _, _ -> },
            replayEditions = if (bulk) {
                { editions ->
                    bulkReads++
                    editions.filterTo(mutableSetOf()) { it in replayEditions }
                }
            } else {
                null
            },
        )
    }

    @Test
    fun `one read-only batch checks collection guards once and preserves per-edition fallback`() {
        val f = Fixture()
        val editions = (1..200).map { "title-$it" }
        f.replayEditions += setOf("title-7", "title-199")
        f.index.readyEditions(editions) shouldBe editions.toSet() - f.replayEditions
        f.migrationReads shouldBe 1
        f.pendingReads shouldBe 1
        f.globalReads shouldBe 1
        f.editionReads shouldBe editions
    }

    @Test
    fun `batch callback checks edition replay once and never falls through to individual queries`() {
        val f = Fixture(bulk = true)
        val editions = (1..200).map { "title-$it" }
        f.replayEditions += "title-7"
        f.index.readyEditions(editions + editions) shouldBe editions.toSet() - f.replayEditions
        f.bulkReads shouldBe 1
        f.editionReads shouldBe emptyList()
        f.pending = true
        f.index.readyEditions(editions) shouldBe emptySet()
        f.bulkReads shouldBe 1
    }

    @Test
    fun `empty read-only batch does not consult projection guards`() {
        val f = Fixture()
        f.index.readyEditions(emptyList()) shouldBe emptySet()
        f.migrationReads shouldBe 0
        f.pendingReads shouldBe 0
        f.globalReads shouldBe 0
        f.editionReads shouldBe emptyList()
    }

    @Test
    fun `later batches recheck pending global replay migration and per-edition guards`() {
        val f = Fixture()
        val editions = listOf("first", "second")
        f.index.readyEditions(editions) shouldBe editions.toSet()
        f.pending = true
        f.index.readyEditions(editions) shouldBe emptySet()
        f.pending = false
        f.globalReplay = true
        f.index.readyEditions(editions) shouldBe emptySet()
        f.globalReplay = false
        f.migrated = false
        f.index.readyEditions(editions) shouldBe emptySet()
        f.migrated = true
        f.replayEditions += "first"
        f.index.readyEditions(editions) shouldBe setOf("second")
        f.index.ready("first") shouldBe false
        f.index.ready("second") shouldBe true
    }
}
