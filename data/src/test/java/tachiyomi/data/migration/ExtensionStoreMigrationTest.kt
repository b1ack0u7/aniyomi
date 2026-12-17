package tachiyomi.data.migration

import app.cash.sqldelight.db.QueryResult
import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.Database
import tachiyomi.mi.data.AnimeDatabase

class ExtensionStoreMigrationTest {

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `extension_repos migrates to extension_store with trailing-slash dedup and blank short_name fallback`(
        stack: String,
    ) {
        LibrarySchemaMigrationTest.Fixture(stack).use { f ->
            val preStoreVersion = if (f.anime) 141L else 39L
            val targetVersion = if (f.anime) AnimeDatabase.Schema.version else Database.Schema.version
            targetVersion shouldBe preStoreVersion + 1L

            f.execute("BEGIN EXCLUSIVE")
            try {
                if (f.anime) {
                    AnimeDatabase.Schema.migrate(f.driver, f.oldVersion, preStoreVersion)
                } else {
                    Database.Schema.migrate(
                        f.driver,
                        f.oldVersion,
                        preStoreVersion,
                        MangaLibraryMigration.mergeMemos,
                    )
                }
                f.execute("COMMIT")
            } catch (error: Throwable) {
                f.execute("ROLLBACK")
                throw error
            }

            f.seed(
                "extension_repos",
                mapOf(
                    "base_url" to "https://keiyoushi.test/repo",
                    "name" to "Keiyoushi",
                    "short_name" to "Keiyoushi",
                    "website" to "https://keiyoushi.test",
                    "signing_key_fingerprint" to "fp1",
                ),
            )
            f.seed(
                "extension_repos",
                mapOf(
                    "base_url" to "https://keiyoushi.test/repo/",
                    "name" to "Keiyoushi Slash Duplicate",
                    "short_name" to "Dup",
                    "website" to "https://dup.test",
                    "signing_key_fingerprint" to "fp2",
                ),
            )
            f.seed(
                "extension_repos",
                mapOf(
                    "base_url" to "https://blank-short.test/repo/",
                    "name" to "Blank Short",
                    "short_name" to "   ",
                    "website" to "https://blank.test",
                    "signing_key_fingerprint" to "fp3",
                ),
            )
            f.seed(
                "extension_repos",
                mapOf(
                    "base_url" to "https://null-short.test",
                    "name" to "Null Short",
                    "short_name" to null,
                    "website" to "https://null.test",
                    "signing_key_fingerprint" to "fp4",
                ),
            )

            f.execute("BEGIN EXCLUSIVE")
            try {
                if (f.anime) {
                    AnimeDatabase.Schema.migrate(f.driver, preStoreVersion, targetVersion)
                } else {
                    Database.Schema.migrate(f.driver, preStoreVersion, targetVersion)
                }
                f.execute("PRAGMA user_version = $targetVersion")
                f.execute("COMMIT")
            } catch (error: Throwable) {
                f.execute("ROLLBACK")
                throw error
            }

            f.scalar("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'extension_repos'") shouldBe
                "0"

            val rows = f.driver.executeQuery(
                null,
                "SELECT index_url, name, badge_label, signing_key, contact_website, " +
                    "contact_discord, is_legacy, extension_list_url, icon_url " +
                    "FROM extension_store ORDER BY index_url",
                { cursor ->
                    val list = mutableListOf<List<String?>>()
                    while (cursor.next().value) {
                        list += (0 until 9).map { cursor.getString(it) }
                    }
                    QueryResult.Value(list)
                },
                0,
            ).value

            rows shouldBe listOf(
                listOf(
                    "https://blank-short.test/repo/repo.json",
                    "Blank Short",
                    "Blank Short",
                    "fp3",
                    "https://blank.test",
                    null,
                    "1",
                    null,
                    null,
                ),
                listOf(
                    "https://keiyoushi.test/repo/repo.json",
                    "Keiyoushi",
                    "Keiyoushi",
                    "fp1",
                    "https://keiyoushi.test",
                    null,
                    "1",
                    null,
                    null,
                ),
                listOf(
                    "https://null-short.test/repo.json",
                    "Null Short",
                    "Null Short",
                    "fp4",
                    "https://null.test",
                    null,
                    "1",
                    null,
                    null,
                ),
            )
            f.assertIntegrity()
        }
    }
}
