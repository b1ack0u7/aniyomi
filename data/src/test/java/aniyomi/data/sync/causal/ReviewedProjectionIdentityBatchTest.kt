package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReviewedProjectionIdentityBatchTest {
    private val edition = EditionKey("collection", Stack.MANGA, 1, "/title")

    @Test
    fun `foreign import identity in the last bounded chunk is never skipped`() {
        val sizes = mutableListOf<Int>()
        val index = index(
            foreign = { _, ids, _ ->
                sizes += ids.size
                "decision-1000" in ids
            },
        )
        index.fits(edition.id, operations(history = false)) shouldBe false
        sizes shouldBe listOf(500, 500, 1)
    }

    @Test
    fun `activity collision in the last bounded chunk keeps the global fallback`() {
        val imports = mutableListOf<Int>()
        val activities = mutableListOf<Int>()
        val index = index(
            foreign = { _, ids, _ ->
                imports += ids.size
                false
            },
            activity = { ids ->
                activities += ids.size
                "activity-1000" in ids
            },
        )
        index.fits(edition.id, operations(history = true)) shouldBe false
        imports shouldBe listOf(500, 500, 1)
        activities shouldBe listOf(500, 500, 1)
    }

    @Test
    fun `decision identity lookups retain their import source namespace`() {
        val sources = mutableListOf<String>()
        val first = "a".repeat(64)
        val second = "b".repeat(64)
        val operations = operations(history = false).take(2).mapIndexed { index, operation ->
            operation.copy(
                payload = (operation.payload as ImportDecision).copy(
                    importSourceId = if (index == 0) first else second,
                    decisionId = "same-decision",
                ),
            )
        }
        val index = index(foreign = { source, ids, _ ->
            sources += source
            source == second && "same-decision" in ids
        })
        index.fits(edition.id, operations) shouldBe false
        sources shouldBe listOf(first, second)
    }

    private fun operations(history: Boolean): List<Operation> = (0..1000).map { index ->
        val payload = if (history) {
            ImportDecision(
                "a".repeat(64),
                "decision-$index",
                emptySet(),
                activity = RecordActivity(
                    "activity-$index",
                    ItemKey(edition.id, "/item-$index"),
                    CycleRef("root", "item-root"),
                    1_000_000L + index,
                    0,
                    emptySet(),
                    "Title",
                    "Item",
                ),
            )
        } else {
            ImportDecision(
                "a".repeat(64),
                "decision-$index",
                emptySet(),
                FieldRef(Field.FAVORITE, edition.id),
                Value.BooleanValue(false),
            )
        }
        Operation("collection", Stack.MANGA, "epoch", "phone", index + 1L, "operation-$index", payload)
    }

    private fun index(
        foreign: (String, List<String>, String) -> Boolean = { _, _, _ -> false },
        activity: (List<String>) -> Boolean = { false },
    ) = ReviewedProjectionIndex(
        migration = { 0L to true },
        unindexedEvents = { _, _ -> emptyList() },
        saveMigration = { _, _ -> },
        putEvent = { _, _, _, _, _, _ -> },
        invalidateProjection = {},
        invalidateAllProjections = {},
        requiresGlobalReplay = { false },
        requiresEditionReplay = { false },
        hasPending = { false },
        hasLocalRedactions = { false },
        hasForeignImportIdentities = foreign,
        hasActivityIdentities = activity,
        storedEditionEvents = { emptyList() },
        readProjection = { null },
        putProjection = { _, _ -> },
    )
}
