package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingResult
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MigrationTrackerRetryTest {
    @AfterEach
    fun reset() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `committed association transfer survives failed incoming commit and both retries remain idempotent`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (source, _) = f.seed("/source", "/source-child", 31)
            val (destination, child) = f.seed("/target", "/target-child", 32)
            val trackTable = if (stack == Stack.MANGA) "manga_track" else "anime_track"
            val parentColumn = "${f.titleTable}_id"
            val progress = if (stack == Stack.MANGA) "last_chapter_read" else "last_episode_seen"
            val total = if (stack == Stack.MANGA) "total_chapters" else "total_episodes"
            val number = if (stack == Stack.MANGA) "remote_chapter_number" else "remote_episode_number"
            f.execute("UPDATE ${f.itemTable} SET $number=1 WHERE id=$child")
            f.execute(
                "INSERT INTO $trackTable($parentColumn,sync_id,remote_id,library_id,title,$progress," +
                    "$total,status,score,remote_url,start_date,finish_date,private) " +
                    "VALUES($source,7,81,91,'Controlled association',1,10,1,0,'/remote',0,0,0)",
            )
            val migration: MigrationPersistence = when (stack) {
                Stack.MANGA -> MangaMigrationRepository(requireNotNull(f.mangaHandler))
                Stack.ANIME -> AnimeMigrationRepository(requireNotNull(f.animeHandler))
            }
            val observed = migration.observeMigration(source, destination) { true }
            val transfer = migration.planMigration(observed, MigrationChoices(false, associations = true)) { true }
            migration.commitMigration(transfer) { true }.complete shouldBe true
            val local = when (stack) {
                Stack.MANGA -> TrackerIncomingRows.observe(requireNotNull(f.mangaHandler), destination, 7)
                Stack.ANIME -> TrackerIncomingRows.observe(requireNotNull(f.animeHandler), destination, 7)
            }
            val incoming = TrackerIncomingObservation.open(local) { true }
            val plan = incoming.preview(requireNotNull(local.track))
            suspend fun confirm() = plan.confirm(setOf(child)) { request, current ->
                when (stack) {
                    Stack.MANGA -> TrackerIncomingRows.commitLegacy(requireNotNull(f.mangaHandler), request, current)
                    Stack.ANIME -> TrackerIncomingRows.commitLegacy(requireNotNull(f.animeHandler), request, current)
                }
            }
            f.execute(
                "CREATE TRIGGER reject_incoming BEFORE INSERT ON sync_tracker_incoming_receipt " +
                    "BEGIN SELECT RAISE(ABORT, 'controlled import after transfer failure'); END",
            )
            shouldThrowAny { confirm() }
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$child") shouldBe "0"
            f.scalar("SELECT count(*) FROM $trackTable WHERE $parentColumn=$destination") shouldBe "1"
            f.scalar("SELECT count(*) FROM sync_tracker_incoming_receipt") shouldBe "0"
            migration.commitMigration(transfer) { true }.replayed shouldBe true
            f.execute("DROP TRIGGER reject_incoming")
            confirm() shouldBe TrackerIncomingResult.APPLIED
            confirm() shouldBe TrackerIncomingResult.ALREADY_APPLIED
            migration.commitMigration(transfer) { true }.replayed shouldBe true
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$child") shouldBe "1"
            f.scalar("SELECT count(*) FROM $trackTable WHERE $parentColumn=$destination") shouldBe "1"
            f.scalar("SELECT count(*) FROM sync_migration_receipt") shouldBe "1"
            f.scalar("SELECT count(*) FROM sync_tracker_incoming_receipt") shouldBe "1"
            f.scalar("SELECT count(*) FROM ${f.historyTable}") shouldBe "0"
            f.scalar("SELECT count(*) FROM sync_outbox") shouldBe "0"
        }
    }
}
