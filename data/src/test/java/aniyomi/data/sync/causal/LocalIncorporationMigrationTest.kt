package aniyomi.data.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.migration.LibrarySchemaMigrationTest.Fixture

class LocalIncorporationMigrationTest {
    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `incorporation migration preserves legacy rows and assigns durable row lifetimes`(stack: String) {
        Fixture(stack).use { f ->
            f.title(10, favorite = true, url = "/preserved")
            f.item(20, 10, read = true, bookmark = true, progress = 31)
            f.history(30, 20, 123456, 78)
            f.seed("categories", mapOf("_id" to 4, "name" to "Personal", "sort" to 0, "flags" to 77, "hidden" to 1))
            f.migrate()
            f.scalar("SELECT remote_url || ':' || favorite FROM ${f.newTitle} WHERE id=10") shouldBe "/preserved:1"
            f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id=4") shouldBe "Personal:77:1"
            f.scalar("SELECT COUNT(*) FROM ${f.newHistory}") shouldBe "1"
            f.scalar("SELECT revision FROM sync_incorporation_clock") shouldBe "0"
            f.scalar("SELECT generation FROM sync_incorporation_row WHERE entity_kind='item' AND local_id=20") shouldBe
                "0"
            f.execute("CREATE TEMP TABLE same_item AS SELECT * FROM ${f.newItem} WHERE id=20")
            f.execute("DELETE FROM ${f.newItem} WHERE id=20")
            f.execute("INSERT INTO ${f.newItem} SELECT * FROM same_item")
            f.execute("DROP TABLE same_item")
            f.scalar(
                "SELECT generation > 0 FROM sync_incorporation_row WHERE entity_kind='item' AND local_id=20",
            ) shouldBe
                "1"
            f.scalar("SELECT COUNT(*) FROM sync_incorporation_job") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_incorporation_receipt") shouldBe "0"
            f.assertIntegrity()
        }
    }
}
