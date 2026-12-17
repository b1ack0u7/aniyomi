package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Stack
import app.cash.sqldelight.db.QueryResult
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import tachiyomi.data.entries.anime.AnimeRepositoryImpl
import tachiyomi.domain.entries.anime.model.Anime

class SeasonCatalogueTransactionTest {
    @Test
    fun `guarded catalogue insert rolls back when origin expires after the actual SQL write`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repository = AnimeRepositoryImpl(requireNotNull(f.animeHandler))
            val incoming = Anime.create().copy(source = 1, url = "/catalogue", title = "Public")
            var sawInsertedRow = false
            shouldThrowAny {
                repository.insertAnime(incoming) {
                    val count = f.driver.executeQuery(null, "SELECT COUNT(*) FROM anime", { cursor ->
                        cursor.next()
                        QueryResult.Value(requireNotNull(cursor.getLong(0)))
                    }, 0).value
                    if (count != 0L) sawInsertedRow = true
                    count == 0L
                }
            }
            sawInsertedRow shouldBe true
            f.scalar("SELECT COUNT(*) FROM anime") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }

    @Test
    fun `guarded public catalogue insert preserves local behavior without sync metadata`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { f ->
            val repository = AnimeRepositoryImpl(requireNotNull(f.animeHandler))
            val incoming = Anime.create().copy(source = 1, url = "/catalogue", title = "Public")
            val id = repository.insertAnime(incoming) { true }
            (id != null) shouldBe true
            f.scalar("SELECT remote_title FROM anime WHERE id=$id") shouldBe "Public"
            f.scalar("SELECT COUNT(*) FROM sync_scope") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }
}
