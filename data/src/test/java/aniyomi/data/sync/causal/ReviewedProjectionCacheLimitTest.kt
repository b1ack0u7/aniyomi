package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.ReviewedBackupBatchMode
import aniyomi.domain.sync.causal.ReviewedBackupBatchStats
import aniyomi.domain.sync.causal.ReviewedEditionProjectionCodec
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ReviewedProjectionCacheLimitTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `oversized existing UTF8 cache is filtered before reading and large titles keep scoped replay`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.prepareReviewedBackupProjection(128) {} shouldBe true
            val edition = EditionKey("collection", stack, 1, "/large-title")
            val stats = mutableListOf<ReviewedBackupBatchStats>()
            val name = "界".repeat(900)
            repository.writeReviewedBackupBatch({}, edition, observer = { stats += it }) { batch ->
                batch.author(
                    listOf(DeclareEdition(edition, "Large title", "Source")) + (0 until 400).map {
                        DeclareItem(ItemKey(edition.id, "/item-$it"), name)
                    },
                )
                true
            } shouldBe true
            stats.single().mode shouldBe ReviewedBackupBatchMode.INDEXED
            stats.single().replayCount shouldBe 0
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"

            val oversized = "界".repeat(800_000)
            suspend fun putOversized(key: EditionKey) = withContext(fixture.dispatcher) {
                when (stack) {
                    Stack.MANGA -> requireNotNull(fixture.manga).syncReviewProjectionQueries.putProjection(
                        "collection",
                        "epoch",
                        key.id,
                        oversized,
                    )
                    Stack.ANIME -> requireNotNull(fixture.anime).syncReviewProjectionQueries.putProjection(
                        "collection",
                        "epoch",
                        key.id,
                        oversized,
                    )
                }
            }
            putOversized(edition)
            val bounded = when (stack) {
                Stack.MANGA -> requireNotNull(fixture.manga).syncReviewProjectionQueries.projection(
                    "collection",
                    "epoch",
                    edition.id,
                    ReviewedProjectionIndex.MAX_PROJECTION_BYTES,
                ).executeAsOneOrNull()
                Stack.ANIME -> requireNotNull(fixture.anime).syncReviewProjectionQueries.projection(
                    "collection",
                    "epoch",
                    edition.id,
                    ReviewedProjectionIndex.MAX_PROJECTION_BYTES,
                ).executeAsOneOrNull()
            }
            (bounded == null) shouldBe true
            val cold = fixture.repository().reviewedBackupStates(setOf(edition)).getValue(edition.id)
            cold.items.size shouldBe 400
            cold.appliedOperationIds.size shouldBe 401
            val encoded = ReviewedEditionProjectionCodec.encode(edition.id, cold)
            (encoded.length < ReviewedProjectionIndex.MAX_PROJECTION_BYTES) shouldBe true
            (encoded.toByteArray(Charsets.UTF_8).size > ReviewedProjectionIndex.MAX_PROJECTION_BYTES) shouldBe true
            fixture.scalar("SELECT count(*) FROM sync_review_projection_state") shouldBe "0"
            cold shouldBe SyncReducer.reduce(repository.outbox().map { it.operation })

            val empty = EditionKey("collection", stack, 1, "/empty-title")
            putOversized(empty)
            val regenerated = fixture.repository().reviewedBackupStates(setOf(empty)).getValue(empty.id)
            regenerated.items shouldBe emptyMap()
            regenerated.appliedOperationIds shouldBe emptySet()
            val size = requireNotNull(
                fixture.scalar("SELECT length(CAST(projection AS BLOB)) FROM sync_review_projection_state"),
            ).toLong()
            (size in 1..ReviewedProjectionIndex.MAX_PROJECTION_BYTES) shouldBe true
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }
}
