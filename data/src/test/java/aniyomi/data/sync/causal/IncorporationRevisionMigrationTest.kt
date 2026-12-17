package aniyomi.data.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.data.migration.LibrarySchemaMigrationTest.Fixture

class IncorporationRevisionMigrationTest {
    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `sync migration initializes revision tracking for jobs and events`(stack: String) {
        Fixture(stack).use { fixture ->
            fixture.title(10, favorite = true, url = "/preserved")
            fixture.item(20, 10, read = true, bookmark = true, progress = 31)
            fixture.migrate()
            fixture.execute(
                "INSERT INTO sync_incorporation_job VALUES " +
                    "('c','e','phone','job','frozen-plan','legacy-fingerprint',1,2,'RUNNING',0)",
            )
            fixture.execute("INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES('c','e')")
            fixture.execute("INSERT INTO sync_writer_key(writer_id) VALUES('phone')")
            fixture.execute(
                "INSERT INTO sync_event VALUES(" +
                    "(SELECT id FROM sync_scope_key WHERE collection_id='c' AND data_epoch='e')," +
                    "'op',(SELECT id FROM sync_writer_key WHERE writer_id='phone'),1,'hash',X'01','pending')",
            )
            fixture.scalar(
                "SELECT plan || ':' || expected_fingerprint || ':' || completed || ':' || plan_revision " +
                    "FROM sync_incorporation_job",
            ) shouldBe "frozen-plan:legacy-fingerprint:1:1"
            fixture.scalar("SELECT hex(projection_bytes) || ':' || status FROM sync_event") shouldBe "01:pending"
            fixture.scalar("SELECT revision FROM sync_incorporation_revision") shouldBe "1"
            fixture.execute("UPDATE sync_incorporation_job SET plan='redacted-plan'")
            fixture.scalar("SELECT plan_revision FROM sync_incorporation_job") shouldBe "2"
            fixture.execute("DELETE FROM sync_event")
            fixture.scalar("SELECT revision FROM sync_incorporation_revision") shouldBe "2"
            fixture.scalar("SELECT remote_url || ':' || favorite FROM ${fixture.newTitle} WHERE id=10") shouldBe
                "/preserved:1"
            fixture.assertIntegrity()
        }
    }
}
