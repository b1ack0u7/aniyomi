package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ContentDecisionSnapshot
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetFiller
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentDecisionRecoveryMatrixTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `child reset preserves positive history marks and sibling while an observed reset advances again`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bindTwoItems()
            val repository = bound.repository
            val firstCycle = repository.state().itemCycles.getValue(bound.first.id)
            val siblingCycle = repository.state().itemCycles.getValue(bound.sibling.id)
            repository.author(bound.advance(bound.first, firstCycle, 42))
            repository.author(bound.advance(bound.sibling, siblingCycle, 27))
            repository.author(SetCompletion(bound.edition.id, bound.first.id, firstCycle, true, true))
            repository.author(SetCompletion(bound.edition.id, bound.sibling.id, siblingCycle, true, true))
            repository.author(SetFavorite(bound.edition.id, true))
            repository.author(SetBookmark(bound.edition.id, bound.first.id, true))
            if (stack == Stack.ANIME) repository.author(SetFiller(bound.edition.id, bound.first.id, true))
            repository.author(
                RecordActivity(
                    "public-history",
                    bound.first,
                    firstCycle,
                    1700000000123,
                    0,
                    emptySet(),
                    "Title",
                    "Item",
                ),
            )
            if (stack == Stack.MANGA) {
                fixture.execute("UPDATE history SET time_read = 321 WHERE chapter_id = ${bound.firstLocal}")
            }
            val history = fixture.historyRows()
            history.size shouldBe 1
            val eligible = repository.state().history.eligibleActivities

            bound.reset(bound.first, "first-reset")
            val secondCycle = repository.state().itemCycles.getValue(bound.first.id)
            (secondCycle != firstCycle) shouldBe true
            fixture.progress(bound.firstLocal) shouldBe "0"
            fixture.completion(bound.firstLocal) shouldBe "0"
            fixture.progress(bound.siblingLocal) shouldBe "27"
            fixture.completion(bound.siblingLocal) shouldBe "1"
            repository.state().itemCycles.getValue(bound.sibling.id) shouldBe siblingCycle
            fixture.historyRows() shouldBe history
            repository.state().history.eligibleActivities shouldBe eligible
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = ${bound.titleLocal}") shouldBe "1"
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id = ${bound.firstLocal}") shouldBe "1"
            if (stack == Stack.ANIME) {
                fixture.scalar("SELECT user_fillermark FROM episode WHERE id = ${bound.firstLocal}") shouldBe "1"
            }

            repository.author(bound.advance(bound.first, secondCycle, 9))
            fixture.progress(bound.firstLocal) shouldBe "9"
            bound.reset(bound.first, "observed-reset")
            val thirdCycle = repository.state().itemCycles.getValue(bound.first.id)
            (thirdCycle != secondCycle && thirdCycle != firstCycle) shouldBe true
            fixture.progress(bound.firstLocal) shouldBe "0"
            fixture.progress(bound.siblingLocal) shouldBe "27"
            fixture.historyRows() shouldBe history
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `equivalent remote reset after new cycle progress cannot reset that progress twice`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bindTwoItems()
            val repository = bound.repository
            val baseCycle = repository.state().itemCycles.getValue(bound.first.id)
            repository.author(bound.advance(bound.first, baseCycle, 42))
            val remote = bound.remote("tablet")
            val equivalent = remote.author(ResetProgress(bound.edition.id, bound.first.id, baseCycle))
            bound.reset(bound.first, "phone-reset")
            val successor = repository.state().itemCycles.getValue(bound.first.id)
            val advance = repository.author(bound.advance(bound.first, successor, 8))
            val beforeOutbox = repository.outbox()

            repository.receive(equivalent.bytes())
            repository.receive(equivalent.bytes())
            repository.state().itemCycles.getValue(bound.first.id) shouldBe successor
            fixture.progress(bound.firstLocal) shouldBe "8"
            val field = FieldRef(Field.POSITION, bound.edition.id, bound.first.id, cycle = successor)
            repository.state().registers.getValue(field).provenance shouldBe setOf(advance.operation.operationId)
            repository.outbox() shouldBe beforeOutbox
            fixture.scalar("SELECT COUNT(*) FROM sync_event WHERE operation_id = '${equivalent.operation.operationId}'")
                .shouldBe("1")
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `equivalent title resets preserve advances already authored for both children in the successor`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bindTwoItems()
            val repository = bound.repository
            val titleBase = repository.state().editionCycles.getValue(bound.edition.id)
            val remote = bound.remote("offline-title-reset")
            val equivalent = remote.author(ResetProgress(bound.edition.id, base = CycleRef(titleBase, "title")))
            bound.reset(null, "phone-title-reset")
            val firstCycle = repository.state().itemCycles.getValue(bound.first.id)
            val siblingCycle = repository.state().itemCycles.getValue(bound.sibling.id)
            repository.author(bound.advance(bound.first, firstCycle, 8))
            repository.author(bound.advance(bound.sibling, siblingCycle, 13))
            val outbox = repository.outbox()
            repository.receive(equivalent.bytes())
            repository.receive(equivalent.bytes())
            repository.state().itemCycles.getValue(bound.first.id) shouldBe firstCycle
            repository.state().itemCycles.getValue(bound.sibling.id) shouldBe siblingCycle
            fixture.progress(bound.firstLocal) shouldBe "8"
            fixture.progress(bound.siblingLocal) shouldBe "13"
            repository.outbox() shouldBe outbox
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `title reset covers future items and excludes stale child resets and advances`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bindTwoItems()
            val repository = bound.repository
            val oldCycle = repository.state().itemCycles.getValue(bound.first.id)
            repository.author(bound.advance(bound.first, oldCycle, 42))
            repository.author(SetBookmark(bound.edition.id, bound.first.id, true))
            repository.author(
                RecordActivity(
                    "history-before-title-reset",
                    bound.first,
                    oldCycle,
                    1700000000123,
                    0,
                    emptySet(),
                    "T",
                    "I",
                ),
            )
            val history = fixture.historyRows()
            val remote = bound.remote("offline")
            val staleReset = remote.author(ResetProgress(bound.edition.id, bound.first.id, oldCycle))
            val remoteCycle = remote.state.itemCycles.getValue(bound.first.id)
            val staleAdvance = remote.author(bound.advance(bound.first, remoteCycle, 900))

            bound.reset(null, "title-reset")
            val titleCycle = repository.state().editionCycles.getValue(bound.edition.id)
            val freshCycle = repository.state().itemCycles.getValue(bound.first.id)
            repository.author(bound.advance(bound.first, freshCycle, 6))
            repository.receive(staleReset.bytes())
            repository.receive(staleAdvance.bytes())
            repository.state().editionCycles.getValue(bound.edition.id) shouldBe titleCycle
            repository.state().itemCycles.getValue(bound.first.id) shouldBe freshCycle
            fixture.progress(bound.firstLocal) shouldBe "6"
            fixture.historyRows() shouldBe history
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id = ${bound.firstLocal}") shouldBe "1"

            val (_, futureLocal) = fixture.seed("/unused-future-parent", "/future-item")
            val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
            fixture.execute(
                "UPDATE ${fixture.itemTable} SET $parentColumn = ${bound.titleLocal} WHERE id = $futureLocal",
            )
            val future = ItemKey(bound.edition.id, "/future-item")
            repository.bindItem(future, futureLocal)
            repository.author(DeclareItem(future, "Future"))
            repository.state().itemCycles.getValue(future.id).editionCycleId shouldBe titleCycle
            fixture.progress(futureLocal) shouldBe "0"
            fixture.completion(futureLocal) shouldBe "0"
            fixture.historyRows() shouldBe history
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `equal offline resolutions consolidate without erasing either resolution provenance`(
        stack: Stack,
    ) = runBlocking<Unit> {
        resolutionPair(stack, sameChoice = true)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `different offline resolutions remain explicit candidates after duplicate delivery`(
        stack: Stack,
    ) = runBlocking<Unit> {
        resolutionPair(stack, sameChoice = false)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `sqlite projection abort restores reset rows event outbox sequence and checkpoint`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bindTwoItems()
            val repository = bound.repository
            val cycle = repository.state().itemCycles.getValue(bound.first.id)
            repository.author(bound.advance(bound.first, cycle, 42))
            val preview = bound.preview(bound.first)
            val command = bound.resetCommand(preview, "trigger-reset")
            val state = repository.state()
            val outbox = repository.outbox()
            val checkpoints = repository.checkpoints()
            val durable = fixture.syncRows()
            fixture.scalar("PRAGMA journal_mode") shouldBe "wal"
            fixture.execute(
                "CREATE TRIGGER reset_projection_abort BEFORE UPDATE OF ${fixture.progressColumn} " +
                    "ON ${fixture.itemTable} WHEN OLD.${fixture.progressColumn} > 0 " +
                    "AND NEW.${fixture.progressColumn} = 0 " +
                    "BEGIN SELECT RAISE(ABORT, 'reset-projection-stop'); END",
            )
            val failure = assertThrows<Exception> {
                repository.authorContentDecision(preview, command) { true }
            }
            generateSequence<Throwable>(failure) { it.cause }
                .any { it.message.orEmpty().contains("reset-projection-stop") } shouldBe true
            repository.state() shouldBe state
            repository.outbox() shouldBe outbox
            repository.checkpoints() shouldBe checkpoints
            fixture.syncRows() shouldBe durable
            fixture.progress(bound.firstLocal) shouldBe "42"
            fixture.execute("DROP TRIGGER reset_projection_abort")
            repository.authorContentDecision(preview, command) { true }
            fixture.progress(bound.firstLocal) shouldBe "0"
            repository.outbox().size shouldBe outbox.size + 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reset rejects reused child identity without authoring a new cycle`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val bound = fixture.bindTwoItems()
            val preview = bound.preview(bound.first)
            fixture.execute(
                "UPDATE ${fixture.itemTable} SET remote_url = '/replacement' WHERE id = ${bound.firstLocal}",
            )
            val before = fixture.syncRows()
            assertThrows<IllegalArgumentException> {
                bound.repository.authorContentDecision(preview, bound.resetCommand(preview, "stale-item")) { true }
            }
            fixture.syncRows() shouldBe before
            fixture.scalar("SELECT remote_url FROM ${fixture.itemTable} WHERE id = ${bound.firstLocal}") shouldBe
                "/replacement"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reset rejects removed item binding without publishing or reattaching a row`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val bound = fixture.bindTwoItems()
                val preview = bound.preview(bound.first)
                fixture.execute(
                    "UPDATE sync_binding SET local_id = NULL " +
                        "WHERE entity_kind = 'item' AND stable_id = '${bound.first.id}'",
                )
                val before = fixture.syncRows()
                assertThrows<IllegalArgumentException> {
                    bound.repository.authorContentDecision(
                        preview,
                        bound.resetCommand(preview, "unbound-item"),
                    ) { true }
                }
                fixture.syncRows() shouldBe before
                fixture.scalar(
                    "SELECT local_id FROM sync_binding WHERE entity_kind = 'item' AND stable_id = '${bound.first.id}'",
                ) shouldBe null
            }
        }

    private suspend fun resolutionPair(stack: Stack, sameChoice: Boolean) {
        val fixture = SyncSqliteFixture(stack)
        val bound = fixture.bindTwoItems()
        val repository = bound.repository
        val initial = repository.outbox()
        val first = SimulatedReplica("collection", stack, "epoch", "first").apply { initial.forEach(::receive) }
        val second = SimulatedReplica("collection", stack, "epoch", "second").apply { initial.forEach(::receive) }
        val yes = first.author(SetFavorite(bound.edition.id, true))
        val no = second.author(SetFavorite(bound.edition.id, false))
        repository.receive(yes.bytes())
        repository.receive(no.bytes())
        val preview = bound.preview(null)
        val field = FieldRef(Field.FAVORITE, bound.edition.id)
        val register = preview.state.registers.getValue(field)
        val conflictId = requireNotNull(register.conflictId)
        val other = SimulatedReplica("collection", stack, "epoch", "other-resolution")
        (initial + yes + no).forEach(other::receive)
        val remoteChoice = other.author(
            ResolveConflict(field, conflictId, Value.BooleanValue(sameChoice)),
            register.provenance,
        )
        val localChoice = repository.authorContentDecision(
            preview,
            SyncCommand(
                ResolveConflict(field, conflictId, Value.BooleanValue(true)),
                register.provenance,
                "local-choice",
            ),
        ) { true }
        val beforeOutbox = repository.outbox()
        repository.receive(remoteChoice.bytes())
        repository.receive(remoteChoice.bytes())
        repository.outbox() shouldBe beforeOutbox
        val decided = repository.state().registers.getValue(field)
        decided.provenance shouldBe setOf(localChoice.operation.operationId, remoteChoice.operation.operationId)
        if (sameChoice) {
            decided.value shouldBe Value.BooleanValue(true)
            decided.conflictId shouldBe null
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = ${bound.titleLocal}") shouldBe "1"
        } else {
            decided.candidates.map { it.value }.toSet() shouldBe
                setOf(Value.BooleanValue(true), Value.BooleanValue(false))
            (decided.conflictId != null) shouldBe true
            (bound.edition.id in repository.state().blockedEditions) shouldBe true
        }
        val expected = repository.state()
        fixture.closeConnection()
        SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
            reopened.repository().state() shouldBe expected
            reopened.repository().outbox() shouldBe beforeOutbox
        }
    }

    private suspend fun SyncSqliteFixture.bindTwoItems(): Bound {
        val (title, firstLocal) = seed()
        val (_, siblingLocal) = seed("/unused-parent", "/sibling")
        val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
        execute("UPDATE $itemTable SET $parentColumn = $title WHERE id = $siblingLocal")
        val repository = repository()
        val edition = EditionKey("collection", stack, 1, "/title")
        val first = ItemKey(edition.id, "/item")
        val sibling = ItemKey(edition.id, "/sibling")
        repository.bindEdition(edition, title)
        repository.bindItem(first, firstLocal)
        repository.bindItem(sibling, siblingLocal)
        repository.author(DeclareEdition(edition, "Title", "Source"))
        repository.author(DeclareItem(first, "First"))
        repository.author(DeclareItem(sibling, "Sibling"))
        return Bound(stack, repository, edition, first, sibling, title, firstLocal, siblingLocal)
    }

    private suspend fun SyncSqliteFixture.historyRows() = rows(
        "SELECT * FROM $historyTable ORDER BY id",
        if (stack == Stack.MANGA) 4 else 3,
    )

    private suspend fun SyncSqliteFixture.progress(local: Long) =
        scalar("SELECT $progressColumn FROM $itemTable WHERE id = $local")

    private suspend fun SyncSqliteFixture.completion(local: Long) =
        scalar("SELECT $completionColumn FROM $itemTable WHERE id = $local")

    private suspend fun SyncSqliteFixture.syncRows() = listOf(
        rows(
            "SELECT id,$progressColumn,$completionColumn,user_bookmark,version,last_modified_at " +
                "FROM $itemTable ORDER BY id",
            6,
        ),
        rows("SELECT id,favorite,version,last_modified_at FROM $titleTable ORDER BY id", 4),
        rows(
            "SELECT k.collection_id,k.data_epoch,b.entity_kind,b.stable_id,b.local_id,b.source_id," +
                "b.parent_stable_id,b.url_fingerprint FROM sync_binding AS b " +
                "JOIN sync_scope_key AS k ON k.id=b.scope_rowid ORDER BY b.entity_kind,b.stable_id",
            8,
        ),
        rows("SELECT operation_id,status,original_hash,hex(projection_bytes) FROM sync_event ORDER BY operation_id", 4),
        rows("SELECT operation_id,original_hash,hex(original_bytes) FROM sync_outbox ORDER BY operation_id", 3),
        rows("SELECT collection_id,data_epoch,device_id,next_sequence FROM sync_scope ORDER BY device_id", 4),
        rows(
            "SELECT collection_id,data_epoch,device_id,contiguous_sequence FROM sync_checkpoint ORDER BY device_id",
            4,
        ),
    )

    private data class Bound(
        val stack: Stack,
        val repository: SyncPersistence,
        val edition: EditionKey,
        val first: ItemKey,
        val sibling: ItemKey,
        val titleLocal: Long,
        val firstLocal: Long,
        val siblingLocal: Long,
    ) {
        fun advance(item: ItemKey, cycle: CycleRef, value: Long) = Advance(
            edition.id,
            item.id,
            cycle,
            if (stack == Stack.MANGA) Position.Pages(value) else Position.Milliseconds(value),
            ProgressCycles.forwardBranch(cycle),
        )

        suspend fun preview(item: ItemKey?): ContentDecisionSnapshot = repository.captureContentDecision(
            edition,
            titleLocal,
            item,
            item?.let { if (it == first) firstLocal else siblingLocal },
        ) { true }

        fun resetCommand(preview: ContentDecisionSnapshot, id: String): SyncCommand {
            val item = preview.item
            val cycle = item?.let { preview.state.itemCycles.getValue(it.id) }
                ?: CycleRef(preview.state.editionCycles.getValue(edition.id), "title")
            return SyncCommand(ResetProgress(edition.id, item?.id, cycle), emptySet(), id)
        }

        suspend fun reset(item: ItemKey?, id: String): StoredOperation {
            val preview = preview(item)
            return repository.authorContentDecision(preview, resetCommand(preview, id)) { true }
        }

        suspend fun remote(device: String) = SimulatedReplica("collection", stack, "epoch", device).also {
            repository.outbox().forEach(it::receive)
        }
    }
}
