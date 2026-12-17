package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingCommit
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingPlan
import aniyomi.domain.sync.causal.TrackerIncomingResult
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class TrackerIncomingTest {
    @AfterEach
    fun reset() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `association changed and restored during response cannot adopt a prechange plan`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val (parent, child) = f.seed()
            val observation = TrackerIncomingObservation.open(f.observe(parent)) { true }
            val plan = observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0))
            f.db.execute("UPDATE ${f.trackTable} SET remote_id = 999 WHERE ${f.parentColumn} = $parent")
            f.db.execute("UPDATE ${f.trackTable} SET remote_id = 81 WHERE ${f.parentColumn} = $parent")
            shouldThrowAny { f.confirm(plan, setOf(child)) }
            f.completed(child) shouldBe "0"
            f.receipts() shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new local progress during review is retained without association update`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val (parent, child) = f.seed()
            val observation = TrackerIncomingObservation.open(f.observe(parent)) { true }
            val plan = observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0))
            f.db.execute("UPDATE ${f.db.itemTable} SET ${f.db.progressColumn} = 37 WHERE id = $child")
            shouldThrowAny { f.confirm(plan, setOf(child)) }
            f.completed(child) shouldBe "0"
            f.db.scalar("SELECT ${f.db.progressColumn} FROM ${f.db.itemTable} WHERE id = $child") shouldBe "37"
            f.receipts() shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit remote rewind preserves position and creates no activity or outgoing operation`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                val (parent, child) = f.seed(completed = true)
                val observation = TrackerIncomingObservation.open(f.observe(parent)) { true }
                val plan = observation.preview(requireNotNull(observation.local.track).copy(progress = 0.0))
                plan.differences.map { it.identity.itemId } shouldBe listOf(child)
                f.confirm(plan, setOf(child)) shouldBe TrackerIncomingResult.APPLIED
                f.completed(child) shouldBe "0"
                f.db.scalar("SELECT ${f.db.progressColumn} FROM ${f.db.itemTable} WHERE id = $child") shouldBe "19"
                f.db.scalar("SELECT count(*) FROM ${f.db.historyTable}") shouldBe "0"
                f.db.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                f.confirm(plan, setOf(child)) shouldBe TrackerIncomingResult.ALREADY_APPLIED
                f.receipts() shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failure saving association rolls completion and receipt back together`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val (parent, child) = f.seed()
            val observation = TrackerIncomingObservation.open(f.observe(parent)) { true }
            val plan = observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0))
            f.db.execute(
                "CREATE TRIGGER reject_incoming BEFORE UPDATE ON ${f.trackTable} " +
                    "BEGIN SELECT RAISE(ABORT, 'controlled association failure'); END",
            )
            shouldThrowAny { f.confirm(plan, setOf(child)) }
            f.completed(child) shouldBe "0"
            f.receipts() shouldBe "0"
            f.db.execute("DROP TRIGGER reject_incoming")
            f.confirm(plan, setOf(child)) shouldBe TrackerIncomingResult.APPLIED
            f.completed(child) shouldBe "1"
            f.receipts() shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `migration association copy requires a new incoming observation for the destination`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                val (source, _) = f.seed()
                val (destination, destinationChild) = f.db.seed("/destination", "/destination-child", 2)
                f.db.execute("UPDATE ${f.db.itemTable} SET remote_${f.numberColumn} = 1 WHERE id = $destinationChild")
                val before = TrackerIncomingObservation.open(f.observe(destination)) { true }
                val oldResponse = requireNotNull(f.observe(source).track).copy(parentId = destination, progress = 1.0)
                val stale = before.preview(oldResponse)
                val migration = f.migration()
                val snapshot = migration.observeMigration(source, destination) { true }
                val transfer = migration.planMigration(snapshot, MigrationChoices(false, associations = true)) { true }
                migration.commitMigration(transfer) { true }
                shouldThrowAny { f.confirm(stale, setOf(destinationChild)) }
                f.completed(destinationChild) shouldBe "0"
                val fresh = TrackerIncomingObservation.open(f.observe(destination)) { true }
                val plan = fresh.preview(requireNotNull(fresh.local.track).copy(progress = 1.0))
                f.confirm(plan, setOf(destinationChild)) shouldBe TrackerIncomingResult.APPLIED
                f.completed(destinationChild) shouldBe "1"
                f.db.scalar("SELECT count(*) FROM ${f.trackTable} WHERE ${f.parentColumn} = $destination") shouldBe "1"
                f.db.scalar("SELECT count(*) FROM ${f.db.historyTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped incoming completion authors import once with no new activity`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val (parent, child) = f.seed()
            val bound = f.bind(parent, child)
            val before = bound.repository.outbox().size
            val observation = TrackerIncomingObservation.open(f.observe(parent)) { true }
            val plan = observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0))
            f.confirm(plan, setOf(child)) shouldBe TrackerIncomingResult.APPLIED
            bound.repository.outbox().size shouldBe before + 1
            bound.repository.outbox().last().operation.origin shouldBe Origin.IMPORT
            (bound.repository.outbox().last().operation.payload is SetCompletion) shouldBe true
            f.completed(child) shouldBe "1"
            f.db.scalar("SELECT count(*) FROM ${f.db.historyTable}") shouldBe "0"
            f.confirm(plan, setOf(child)) shouldBe TrackerIncomingResult.ALREADY_APPLIED
            bound.repository.outbox().size shouldBe before + 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new cycle while incoming preview is open cannot receive old remote completion`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val (parent, child) = f.seed()
            val bound = f.bind(parent, child)
            val observation = TrackerIncomingObservation.open(f.observe(parent)) { true }
            val plan = observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0))
            val cycle = bound.repository.state().itemCycles.getValue(bound.item.id)
            bound.repository.author(ResetProgress(bound.edition.id, bound.item.id, cycle))
            val outbox = bound.repository.outbox()
            shouldThrowAny { f.confirm(plan, setOf(child)) }
            f.completed(child) shouldBe "0"
            bound.repository.outbox() shouldBe outbox
            f.receipts() shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-17 unrelated concurrent title change does not invalidate tracker incoming commit`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                val (parent, child) = f.seed()
                val bound = f.bind(parent, child)
                val observation = TrackerIncomingObservation.open(f.observe(parent)) { true }
                val plan = observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0))

                // Concurrent sync on a completely unrelated edition in the same collection.
                val unrelated = EditionKey("collection", stack, 99L, "/unrelated-title")
                bound.repository.author(DeclareEdition(unrelated, "Unrelated", "Source"))

                f.confirm(plan, setOf(child)) shouldBe TrackerIncomingResult.APPLIED
                f.completed(child) shouldBe "1"
                f.receipts() shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA cannot authorize a response from the older binding context`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val (parent, child) = f.seed()
            val bound = f.bind(parent, child)
            val observation = TrackerIncomingObservation.open(f.observe(parent)) { true }
            val plan = observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0))
            val provider = ContentSessions.provider
            ContentSessions.provider = null
            ContentSessions.provider = provider
            val outbox = bound.repository.outbox()
            shouldThrowAny { f.confirm(plan, setOf(child)) }
            f.completed(child) shouldBe "0"
            bound.repository.outbox() shouldBe outbox
            f.receipts() shouldBe "0"
        }
    }

    private data class Bound(
        val repository: aniyomi.domain.sync.causal.SyncPersistence,
        val edition: EditionKey,
        val item: ItemKey,
    )

    private class Fixture(val stack: Stack) : AutoCloseable {
        val db = SyncSqliteFixture(stack)
        val trackTable = if (stack == Stack.MANGA) "manga_track" else "anime_track"
        val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
        val numberColumn = if (stack == Stack.MANGA) "chapter_number" else "episode_number"
        private val trackProgress = if (stack == Stack.MANGA) "last_chapter_read" else "last_episode_seen"
        private val trackTotal = if (stack == Stack.MANGA) "total_chapters" else "total_episodes"

        suspend fun seed(completed: Boolean = false): Pair<Long, Long> {
            val pair = db.seed()
            db.execute(
                "UPDATE ${db.itemTable} SET remote_$numberColumn = 1, ${db.completionColumn} = " +
                    "${if (completed) 1 else 0}, ${db.progressColumn} = 19 WHERE id = ${pair.second}",
            )
            db.execute(
                "INSERT INTO $trackTable($parentColumn,sync_id,remote_id,library_id,title,$trackProgress," +
                    "$trackTotal,status,score,remote_url,start_date,finish_date,private) " +
                    "VALUES (${pair.first},7,81,91,'Controlled tracker',0,10,1,0,'/remote',0,0,0)",
            )
            return pair
        }

        suspend fun observe(parent: Long): TrackerIncomingLocal = when (stack) {
            Stack.MANGA -> TrackerIncomingRows.observe(requireNotNull(db.mangaHandler), parent, 7)
            Stack.ANIME -> TrackerIncomingRows.observe(requireNotNull(db.animeHandler), parent, 7)
        }

        suspend fun confirm(plan: TrackerIncomingPlan, selected: Set<Long>) =
            plan.confirm(selected) { request, current -> commit(request, current) }

        private suspend fun commit(request: TrackerIncomingCommit, current: () -> Boolean) = when (stack) {
            Stack.MANGA -> TrackerIncomingRows.commitLegacy(requireNotNull(db.mangaHandler), request, current)
            Stack.ANIME -> TrackerIncomingRows.commitLegacy(requireNotNull(db.animeHandler), request, current)
        }

        suspend fun bind(parent: Long, child: Long): Bound {
            val repository = db.repository()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repository.bindEdition(edition, parent)
            repository.bindItem(item, child)
            repository.author(DeclareEdition(edition, "Title", "Controlled source"))
            repository.author(DeclareItem(item, "Item"))
            ContentSessions.provider = ContentSyncProvider { requested, parentId, itemId ->
                require(requested == stack && parentId == parent)
                ContentSyncTarget(repository, edition, item.takeIf { itemId == child })
            }
            return Bound(repository, edition, item)
        }

        fun migration(): MigrationPersistence = when (stack) {
            Stack.MANGA -> MangaMigrationRepository(requireNotNull(db.mangaHandler))
            Stack.ANIME -> AnimeMigrationRepository(requireNotNull(db.animeHandler))
        }

        suspend fun completed(child: Long) =
            db.scalar("SELECT ${db.completionColumn} FROM ${db.itemTable} WHERE id = $child")
        suspend fun receipts() = db.scalar("SELECT count(*) FROM sync_tracker_incoming_receipt")
        override fun close() = db.close()
    }
}
