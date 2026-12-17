package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HistoryClearPersistenceTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `guarded clear retries exact operation after checkpoint advances and reopen`(stack: Stack) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        val repository = fixture.clearRepository()
        val (title, child) = fixture.seed()
        val edition = EditionKey("clear-collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        repository.bindEdition(edition, title)
        repository.bindItem(item, child)
        repository.author(DeclareEdition(edition, "Catalog title", ""))
        repository.author(DeclareItem(item, "Catalog child"))
        val preview = repository.previewHistoryClear(title, child) { true }
        preview.target shouldBe HistoryScope(edition.id, item.id)
        repository.committedHistoryClear(preview, "clear-id") { true } shouldBe null
        val clear = repository.clearHistory(preview, "clear-id") { true }
        repository.author(ClearHistory(HistoryScope()), operationId = "later-barrier")
        fixture.execute("UPDATE ${fixture.itemTable} SET remote_url='/changed-after-commit' WHERE id=$child")
        repository.committedHistoryClear(preview, "clear-id") { true } shouldBe clear
        repository.clearHistory(preview, "clear-id") { true } shouldBe clear
        fixture.closeConnection()
        SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
            reopened.clearRepository().committedHistoryClear(preview, "clear-id") { true } shouldBe clear
            reopened.clearRepository().clearHistory(preview, "clear-id") { true } shouldBe clear
            reopened.scalar("SELECT count(*) FROM sync_event WHERE operation_id='clear-id'") shouldBe "1"
            reopened.scalar("SELECT count(*) FROM sync_outbox WHERE operation_id='clear-id'") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `clear rejects stale context bindings scope and expired privacy`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.clearRepository()
            val (title, child) = fixture.seed()
            val edition = EditionKey("clear-collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repository.bindEdition(edition, title)
            repository.bindItem(item, child)
            repository.author(DeclareEdition(edition, "Title", ""))
            repository.author(DeclareItem(item, "Child"))
            val preview = repository.previewHistoryClear(title, child) { true }
            runCatching { repository.clearHistory(preview, "expired") { false } }.isFailure shouldBe true
            runCatching {
                repository.clearHistory(preview.copy(scope = preview.scope.copy(dataEpoch = "other")), "scope") { true }
            }.isFailure shouldBe true
            fixture.execute("UPDATE ${fixture.itemTable} SET remote_url='/reused' WHERE id=$child")
            runCatching { repository.clearHistory(preview, "binding") { true } }.isFailure shouldBe true
            fixture.execute("UPDATE ${fixture.itemTable} SET remote_url='/item' WHERE id=$child")
            repository.author(ClearHistory(HistoryScope()), operationId = "concurrent-local")
            runCatching { repository.clearHistory(preview, "stale") { true } }.isFailure shouldBe true
            fixture.scalar(
                "SELECT count(*) FROM sync_event WHERE operation_id IN ('expired','scope','binding','stale')",
            ) shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `clear erases held payload retaining immutable technical receipt and rollback is atomic`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                var failure: PersistencePoint? = null
                val repository = fixture.clearRepository { if (it == failure) error("clear-fail") }
                val (title, child) = fixture.seed()
                val edition = EditionKey("clear-collection", stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                repository.bindEdition(edition, title)
                repository.bindItem(item, child)
                repository.author(DeclareEdition(edition, "Catalog title", ""))
                repository.author(DeclareItem(item, "Catalog child"))
                val titleCycle = ProgressCycles.editionRoot("clear-collection", stack, edition.id)
                val cycle = CycleRef(titleCycle, ProgressCycles.itemRoot(titleCycle, item.id))
                val activity = repository.author(
                    RecordActivity(
                        "erased-session",
                        item,
                        cycle,
                        765432198L,
                        0,
                        emptySet(),
                        "erased-name",
                        "erased-child",
                    ),
                    operationId = "erased-operation",
                )
                val preview = repository.previewHistoryClear(null, null) { true }
                for (point in listOf(
                    PersistencePoint.EVENT,
                    PersistencePoint.SEQUENCE,
                    PersistencePoint.PROJECTION,
                    PersistencePoint.OUTBOX,
                    PersistencePoint.CHECKPOINT,
                )) {
                    failure = point
                    runCatching { repository.clearHistory(preview, "clear-rollback") { true } }.isFailure shouldBe true
                    fixture.scalar("SELECT count(*) FROM sync_event WHERE operation_id='clear-rollback'") shouldBe "0"
                    repository.state().history.eligibleActivities.size shouldBe 1
                }
                failure = null
                repository.clearHistory(preview, "clear-rollback") { true }
                fixture.scalar(
                    "SELECT length(original_bytes) FROM sync_outbox WHERE operation_id='erased-operation'",
                ) shouldBe "0"
                fixture.scalar(
                    "SELECT original_hash FROM sync_outbox WHERE operation_id='erased-operation'",
                ) shouldBe activity.hash
                repository.privacyHeld().single().hash shouldBe activity.hash
                fixture.scalar(
                    "SELECT count(*) FROM sync_event WHERE CAST(projection_bytes AS TEXT) LIKE '%erased-name%'",
                ) shouldBe "0"
                runCatching {
                    fixture.execute("UPDATE sync_outbox SET original_bytes=X'01' WHERE operation_id='erased-operation'")
                }.isFailure shouldBe true
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `foreign child ownership rejects a current title clear even without a current child binding`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.clearRepository()
                val (title, child) = fixture.seed()
                val edition = EditionKey("clear-collection", stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                repository.bindEdition(edition, title)
                repository.bindItem(item, child)
                repository.author(DeclareEdition(edition, "Title", ""))
                repository.author(DeclareItem(item, "Child"))
                val retiredScope = fixture.scopeRowId("clear-collection", "retired-epoch")
                fixture.execute(
                    "UPDATE sync_binding SET scope_rowid=$retiredScope WHERE entity_kind='item'",
                )
                if (stack == Stack.MANGA) {
                    fixture.execute("INSERT INTO history(chapter_id,last_read,time_read) VALUES($child,99887766,0)")
                } else {
                    fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($child,99887766)")
                }
                for (target in listOf(title, null)) {
                    runCatching { repository.previewHistoryClear(target, null) { true } }.isFailure shouldBe true
                }
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                fixture.scalar("SELECT count(*) FROM sync_event") shouldBe "2"
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `deferred barrier invalidates sibling observations until commit or rollback finishes`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                var checkProjection = false
                var abort = false
                var inspected = false
                lateinit var repository: SyncPersistence
                lateinit var sibling: SyncPersistence
                repository = fixture.clearRepository { point ->
                    if (checkProjection && point == PersistencePoint.PROJECTION) {
                        repository.historyBarrierGeneration shouldBe -1L
                        sibling.historyBarrierGeneration shouldBe -1L
                        inspected = true
                        if (abort) error("rollback-deferred-barrier")
                    }
                }
                sibling = fixture.clearRepository("different-local-device")
                val (title, child) = fixture.seed()
                val edition = EditionKey("clear-collection", stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                repository.bindEdition(edition, title)
                repository.bindItem(item, child)
                repository.author(DeclareEdition(edition, "Title", ""))
                repository.author(DeclareItem(item, "Child"))
                val remote = SimulatedReplica("clear-collection", stack, "clear-epoch", "deferred-device")
                repository.outbox().forEach(remote::receive)
                val predecessor = remote.author(SetFavorite(edition.id, true))
                val barrier = remote.author(ClearHistory(HistoryScope()))
                repository.receive(barrier.bytes())
                repository.state().history.barriers shouldBe emptyMap()
                val observation = sibling.historyBarrierGeneration
                checkProjection = true
                abort = true
                runCatching { repository.receive(predecessor.bytes()) }.isFailure shouldBe true
                inspected shouldBe true
                repository.state().history.barriers shouldBe emptyMap()
                (sibling.historyBarrierGeneration >= 0L) shouldBe true
                (sibling.historyBarrierGeneration != observation) shouldBe true
                inspected = false
                abort = false
                repository.receive(predecessor.bytes())
                inspected shouldBe true
                repository.state().history.barriers.keys shouldBe setOf(barrier.operation.operationId)
                (sibling.historyBarrierGeneration >= 0L) shouldBe true
                sibling.historyBarrierGeneration shouldBe repository.historyBarrierGeneration
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `full clear rejects visible foreign history while foreign metadata alone remains isolated`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.clearRepository()
                val (title, child) = fixture.seed()
                val edition = EditionKey("clear-collection", stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                repository.bindEdition(edition, title)
                repository.bindItem(item, child)
                repository.author(DeclareEdition(edition, "Title", ""))
                repository.author(DeclareItem(item, "Child"))
                val (foreignTitle, foreignChild) = fixture.seed("/foreign", "/foreign-child", 82)
                val foreignScope = SyncScope("foreign-collection", "other-epoch", "other-device")
                val foreign: SyncPersistence = if (stack == Stack.MANGA) {
                    MangaSyncRepository(requireNotNull(fixture.mangaHandler), foreignScope)
                } else {
                    AnimeSyncRepository(requireNotNull(fixture.animeHandler), foreignScope)
                }
                val foreignEdition = EditionKey(foreignScope.collectionId, stack, 82, "/foreign")
                foreign.bindEdition(foreignEdition, foreignTitle)
                foreign.bindItem(ItemKey(foreignEdition.id, "/foreign-child"), foreignChild)
                val beforeForeignHistory = repository.previewHistoryClear(null, null) { true }
                if (stack == Stack.MANGA) {
                    fixture.execute(
                        "INSERT INTO history(chapter_id,last_read,time_read) VALUES($foreignChild,99887766,0)",
                    )
                } else {
                    fixture.execute("INSERT INTO anime_history(episode_id,last_seen) VALUES($foreignChild,99887766)")
                }
                runCatching { repository.previewHistoryClear(null, null) { true } }.isFailure shouldBe true
                runCatching {
                    repository.clearHistory(beforeForeignHistory, "full-foreign-history") { true }
                }.isFailure shouldBe true
                repository.previewHistoryClear(title, child) { true }.target.itemId shouldBe item.id
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                fixture.scalar("SELECT count(*) FROM sync_event WHERE operation_id='full-foreign-history'") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy deletion guard rejects any persisted binding independently of scope or history presence`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                val (otherTitle, otherChild) = fixture.seed("/other", "/other-child")
                suspend fun blocked(editionId: Long?, itemId: Long?): Boolean = if (stack == Stack.MANGA) {
                    requireNotNull(fixture.mangaHandler).await {
                        syncQueries.legacyHistoryDeletionBlocked(editionId, itemId).executeAsOne() > 0L
                    }
                } else {
                    requireNotNull(fixture.animeHandler).await {
                        syncQueries.legacyHistoryDeletionBlocked(editionId, itemId).executeAsOne() > 0L
                    }
                }
                blocked(null, null) shouldBe false
                val repository = fixture.clearRepository()
                val edition = EditionKey("clear-collection", stack, 1, "/title")
                repository.bindEdition(edition, title)
                blocked(null, null) shouldBe true
                blocked(title, null) shouldBe true
                blocked(title, child) shouldBe true
                blocked(otherTitle, null) shouldBe false
                blocked(otherTitle, otherChild) shouldBe false
                repository.bindItem(ItemKey(edition.id, "/item"), child)
                fixture.execute("DELETE FROM sync_binding WHERE entity_kind='edition'")
                val retiredScope = fixture.scopeRowId("clear-collection", "retired-epoch")
                fixture.execute("UPDATE sync_binding SET scope_rowid=$retiredScope")
                blocked(title, null) shouldBe true
                blocked(title, child) shouldBe true
                fixture.execute("DELETE FROM ${fixture.itemTable} WHERE id=$child")
                blocked(null, null) shouldBe true
                blocked(title, child) shouldBe true
                fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy restore guard recognizes durable sync footprints and binding free barriers`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                suspend fun blocked(): Boolean = if (stack == Stack.MANGA) {
                    requireNotNull(fixture.mangaHandler).await {
                        syncQueries.legacyRestoreBlocked().executeAsOne() != 0L
                    }
                } else {
                    requireNotNull(fixture.animeHandler).await {
                        syncQueries.legacyRestoreBlocked().executeAsOne() != 0L
                    }
                }
                blocked() shouldBe false
                val repository = fixture.clearRepository()
                repository.author(ClearHistory(HistoryScope()), operationId = "binding-free-deletion")
                fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
                blocked() shouldBe true
                fixture.execute("DELETE FROM sync_outbox")
                fixture.execute("DELETE FROM sync_event")
                fixture.execute("DELETE FROM sync_checkpoint")
                fixture.execute("DELETE FROM sync_scope")
                blocked() shouldBe false
                fixture.execute("INSERT INTO sync_scope VALUES('other-collection','other-epoch','other-device',1)")
                blocked() shouldBe true
                fixture.execute("DELETE FROM sync_scope")
                val otherScope = fixture.scopeRowId("other-collection", "other-epoch")
                val otherWriter = fixture.writerRowId("other-device")
                fixture.execute(
                    "INSERT INTO sync_binding VALUES(" +
                        "$otherScope,'edition'," +
                        "'binding-without-local-row',NULL,81,NULL,'fingerprint')",
                )
                blocked() shouldBe true
                fixture.execute("DELETE FROM sync_binding")
                fixture.execute(
                    "INSERT INTO sync_event VALUES(" +
                        "$otherScope,'technical-receipt',$otherWriter,1,'hash',X'00','pending')",
                )
                blocked() shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy identity guard survives retired scopes and absent local bindings without blocking other identities`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, _) = fixture.seed()
            val repository = fixture.clearRepository()
            val edition = EditionKey("clear-collection", stack, 1, "/title")
            val fingerprint = ItemKey("fingerprint", "/title").urlHash
            suspend fun blocked(source: Long, hash: String): Boolean = if (stack == Stack.MANGA) {
                requireNotNull(fixture.mangaHandler).await {
                    syncQueries.legacyHistoryIdentityBlocked(source, hash).executeAsOne() != 0L
                }
            } else {
                requireNotNull(fixture.animeHandler).await {
                    syncQueries.legacyHistoryIdentityBlocked(source, hash).executeAsOne() != 0L
                }
            }
            blocked(1, fingerprint) shouldBe false
            repository.bindEdition(edition, title)
            blocked(1, fingerprint) shouldBe true
            blocked(2, fingerprint) shouldBe false
            blocked(1, ItemKey("fingerprint", "/other-title").urlHash) shouldBe false
            val retiredScope = fixture.scopeRowId("retired-collection", "retired-epoch")
            fixture.execute(
                "UPDATE sync_binding SET scope_rowid=$retiredScope,local_id=NULL",
            )
            fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id=$title")
            fixture.seed("/title", "/new-child")
            blocked(1, fingerprint) shouldBe true
            blocked(2, fingerprint) shouldBe false
            fixture.scalar("SELECT local_id FROM sync_binding") shouldBe null
        }
    }

    private fun SyncSqliteFixture.clearRepository(
        device: String = "clear-phone",
        failpoint: (PersistencePoint) -> Unit = {},
    ): SyncPersistence {
        val scope = SyncScope("clear-collection", "clear-epoch", device)
        return if (stack == Stack.MANGA) {
            MangaSyncRepository(requireNotNull(mangaHandler), scope, failpoint)
        } else {
            AnimeSyncRepository(requireNotNull(animeHandler), scope, failpoint)
        }
    }
}
