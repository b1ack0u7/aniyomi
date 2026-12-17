package aniyomi.data.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.migration.LibrarySchemaMigrationTest.Fixture

class BackupImportMigrationTest {
    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `sync migration preserves catalog and initializes empty backup import journals`(stack: String) {
        Fixture(stack).use { f ->
            f.title(10, favorite = true, url = "/preserved")
            f.item(20, 10, read = true, bookmark = true, progress = 31)
            f.history(30, 20, 123456, 78)
            f.seed("categories", mapOf("_id" to 4, "name" to "Personal", "sort" to 0, "flags" to 77, "hidden" to 1))
            f.migrate()
            f.scalar("SELECT remote_url || ':' || favorite FROM ${f.newTitle} WHERE id=10") shouldBe "/preserved:1"
            f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id=4") shouldBe "Personal:77:1"
            f.scalar("SELECT COUNT(*) FROM ${f.newHistory}") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM sync_backup_import_job") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_backup_import_manifest") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_backup_import_observation") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_backup_import_projection") shouldBe "0"
            f.assertIntegrity()
        }
    }
}
