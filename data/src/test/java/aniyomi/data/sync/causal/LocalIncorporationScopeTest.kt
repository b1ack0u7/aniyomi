package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

class LocalIncorporationScopeTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `another collection cannot preview or store plans from edition item or category owners`(stack: Stack) =
        runBlocking<Unit> {
            for (ownerKind in listOf("edition", "item", "category")) {
                SyncSqliteFixture(stack).use { f ->
                    val (title, item) = f.seed(source = 81)
                    f.execute("UPDATE ${f.titleTable} SET favorite=1")
                    f.seedCategory(10, "Personal")
                    val other = f.repository(SyncScope("another", "epoch", "tablet"))
                    val beforeOwnership = other.previewLocalIncorporation { true }
                    val owner = f.repository()
                    val key = EditionKey("collection", stack, 81, "/title")
                    when (ownerKind) {
                        "edition" -> owner.bindEdition(key, title)
                        "item" -> {
                            owner.bindEdition(key, title)
                            owner.bindItem(ItemKey(key.id, "/item"), item)
                            f.execute("DELETE FROM sync_binding WHERE entity_kind='edition'")
                        }
                        "category" -> owner.bindCategory(UUID.randomUUID().toString(), 10)
                    }
                    val bindings = f.rows("SELECT * FROM sync_binding", 7)
                    runCatching { other.previewLocalIncorporation { true } }.isFailure shouldBe true
                    runCatching { other.startLocalIncorporation(beforeOwnership) { true } }.isFailure shouldBe true
                    other.localIncorporationJobs() shouldBe emptyList()
                    other.outbox() shouldBe emptyList()
                    f.scalar("SELECT COUNT(*) FROM sync_incorporation_job") shouldBe "0"
                    f.rows("SELECT * FROM sync_binding", 7) shouldBe bindings
                    f.scalar("SELECT remote_title FROM ${f.titleTable} WHERE id=$title") shouldBe "Title"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `another epoch cannot preview or store plans for existing owned rows`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (title, _) = f.seed(source = 81)
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            val next = f.repository(SyncScope("collection", "next-epoch", "phone"))
            val beforeOwnership = next.previewLocalIncorporation { true }
            f.repository().bindEdition(EditionKey("collection", stack, 81, "/title"), title)
            runCatching { next.previewLocalIncorporation { true } }.isFailure shouldBe true
            runCatching { next.startLocalIncorporation(beforeOwnership) { true } }.isFailure shouldBe true
            f.scalar("SELECT COUNT(*) FROM sync_incorporation_job") shouldBe "0"
            next.outbox() shouldBe emptyList()
        }
    }
}
