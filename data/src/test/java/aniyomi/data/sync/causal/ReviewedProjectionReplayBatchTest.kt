package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ReviewedProjectionReplayBatchTest {
    private data class Row(
        val edition: String?,
        val related: String? = null,
        val kind: String = "primary",
        val status: String = "applied",
        val source: String? = null,
        val decision: String? = null,
        val activity: String? = null,
        val collection: String = "collection",
    )

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `batch eligibility matches individual queries for fallback identity collisions and foreign scopes`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val rows = listOf(
                Row("fallback", kind = "edition-fallback"),
                Row("unrequested", related = "related", kind = "edition-fallback"),
                Row("import-a", source = "source", decision = "shared"),
                Row("import-b", source = "source", decision = "shared"),
                Row("import-global", source = "source", decision = "global"),
                Row(null, source = "source", decision = "global"),
                Row("pending-collision", source = "source", decision = "pending"),
                Row("unrequested", status = "pending", source = "source", decision = "pending"),
                Row("rejected-collision", activity = "rejected"),
                Row("unrequested", status = "rejected", activity = "rejected"),
                Row("activity-a", activity = "shared-activity"),
                Row("activity-b", activity = "shared-activity"),
                Row("single-activity", activity = "single"),
                Row("foreign-collision", source = "source", decision = "foreign"),
                Row("unrequested", source = "source", decision = "foreign", collection = "other"),
                Row("safe"),
            )
            val operations = rows.mapIndexed { index, row ->
                val repository = f.repository(SyncScope(row.collection, "epoch", "phone"))
                repository.author(DeclareEdition(EditionKey(row.collection, stack, 1, "/$index"), "Title", "Source"))
            }
            rows.zip(operations).forEach { (row, operation) ->
                when (stack) {
                    Stack.MANGA -> requireNotNull(f.manga).syncReviewProjectionQueries.putEvent(
                        row.collection, "epoch", operation.operation.operationId, row.edition, null, row.related,
                        row.kind, row.status, row.source, row.decision, row.activity, null,
                    )
                    Stack.ANIME -> requireNotNull(f.anime).syncReviewProjectionQueries.putEvent(
                        row.collection, "epoch", operation.operation.operationId, row.edition, null, row.related,
                        row.kind, row.status, row.source, row.decision, row.activity, null,
                    )
                }
            }
            val requested = rows.mapNotNull { it.edition }.filter { it != "unrequested" }.distinct() + "related"
            val individual = requested.filter { edition ->
                when (stack) {
                    Stack.MANGA -> requireNotNull(f.manga).syncReviewProjectionQueries
                        .requiresEditionReplay("collection", "epoch", edition).executeAsOne()
                    Stack.ANIME -> requireNotNull(f.anime).syncReviewProjectionQueries
                        .requiresEditionReplay("collection", "epoch", edition).executeAsOne()
                }
            }.toSet()
            individual shouldBe
                setOf("fallback", "related", "import-a", "import-b", "import-global", "activity-a", "activity-b")
            for (batchSize in listOf(1, 3, 200)) {
                val batched = requested.chunked(batchSize).flatMap { editions ->
                    when (stack) {
                        Stack.MANGA -> requireNotNull(f.manga).syncReviewProjectionQueries
                            .replayEditions("collection", "epoch", editions).executeAsList()
                            .mapNotNull { it.edition_id }
                        Stack.ANIME -> requireNotNull(f.anime).syncReviewProjectionQueries
                            .replayEditions("collection", "epoch", editions).executeAsList()
                            .mapNotNull { it.edition_id }
                    }
                }.toSet()
                batched shouldBe individual
            }
        }
    }
}
