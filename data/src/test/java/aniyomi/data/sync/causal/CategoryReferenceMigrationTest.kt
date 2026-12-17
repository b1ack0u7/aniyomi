package aniyomi.data.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.migration.LibrarySchemaMigrationTest.Fixture

class CategoryReferenceMigrationTest {
    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `sync migration initializes category identities and preserves presentation`(stack: String) {
        Fixture(stack).use { f ->
            f.title(10, favorite = true, url = "/preserved")
            f.item(20, 10, read = true, bookmark = true, progress = 31)
            f.seed("categories", mapOf("_id" to 4, "name" to "Personal", "sort" to 0, "flags" to 77, "hidden" to 1))
            f.migrate()
            f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id=4") shouldBe "Personal:77:1"
            f.scalar("SELECT COUNT(*) FROM sync_category_reference_boundary") shouldBe "0"
            f.execute("INSERT INTO sync_category_binding VALUES ('c','e','category',4)")
            f.execute("DELETE FROM sync_category_reference_boundary")
            f.scalar("SELECT length(identity) FROM sync_category_local_identity WHERE local_id=4") shouldBe "32"
            val before = f.scalar("SELECT identity FROM sync_category_local_identity WHERE local_id=4")
            f.execute("UPDATE category SET hidden=0,flags=91,sort=7,name='Renamed' WHERE id=4")
            f.scalar("SELECT identity FROM sync_category_local_identity WHERE local_id=4") shouldBe before
            f.execute("UPDATE sync_category_binding SET local_id=NULL WHERE stable_id='category'")
            f.scalar("SELECT identity != '$before' FROM sync_category_local_identity WHERE local_id=4") shouldBe "1"
            f.scalar("SELECT previous_identity FROM sync_category_reference_boundary WHERE local_id=4") shouldBe before
            f.assertIntegrity()
        }
    }
}
