package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetFiller
import aniyomi.domain.sync.causal.SnapshotAdmission
import aniyomi.domain.sync.causal.SnapshotAdmissionVerifier
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SnapshotProjectedHistoryTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `first incorporation must not manufacture another activity from known snapshot history`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { source ->
                val sender = source.repository()
                val keys = source.prepare(sender)
                val original = sender.author(
                    keys.activity("original-shared-activity"),
                    operationId = "original-history",
                )
                val extra = EditionKey("collection", stack, 1, "/unbound-snapshot-title")
                sender.author(DeclareEdition(extra, "Unbound title", "Controlled source"))
                val extraItem = ItemKey(extra.id, "/unbound-child")
                sender.author(DeclareItem(extraItem, "Unbound item"))
                val (sourceExtraTitle, sourceExtraChild) = source.seed(extra.url, extraItem.url)
                sender.bindEdition(extra, sourceExtraTitle)
                sender.bindItem(extraItem, sourceExtraChild)
                val extraEditionCycle = ProgressCycles.editionRoot("collection", stack, extra.id)
                val extraCycle = CycleRef(extraEditionCycle, ProgressCycles.itemRoot(extraEditionCycle, extraItem.id))
                sender.author(SetFavorite(extra.id, false))
                sender.author(SetCompletion(extra.id, extraItem.id, extraCycle, false, true))
                sender.author(SetBookmark(extra.id, extraItem.id, false))
                sender.author(
                    Advance(
                        extra.id,
                        extraItem.id,
                        extraCycle,
                        if (stack == Stack.MANGA) Position.Pages(0) else Position.Milliseconds(0),
                        ProgressCycles.forwardBranch(extraCycle),
                    ),
                )
                if (stack == Stack.ANIME) sender.author(SetFiller(extra.id, extraItem.id, false))
                val cut = sender.prepareSnapshot { true }
                repeat(64) {
                    if (sender.snapshots().single().phase != SnapshotPhase.VERIFIED) {
                        sender.resumeSnapshot(cut.snapshotId) { true }
                    }
                }
                sender.snapshots().single().phase shouldBe SnapshotPhase.VERIFIED
                val artifact = sender.exportSnapshot(cut.snapshotId) { true }
                val target = SyncSqliteFixture(stack)
                val receiver = target.snapshotReceiver()
                val (title, child) = target.seed()
                receiver.bindEdition(keys.edition, title)
                receiver.bindItem(keys.item, child)
                sender.outbox().filter { it.operation.operationId.startsWith("declare-") }
                    .forEach { receiver.receive(it.bytes()) }
                val pending = receiver.author(
                    SetBookmark(keys.edition.id, keys.item.id, true),
                    operationId = "pending-local-bookmark",
                )
                receiver.importSnapshot(artifact, SnapshotAdmission("controlled-fixture", "admitted")) { true }
                receiver.activateSnapshot(receiver.previewSnapshot(cut.snapshotId) { true }) { true }
                    .requiresIncorporation shouldBe true
                receiver.state().history.eligibleActivities.keys shouldBe setOf("original-shared-activity")
                val originalActivity = receiver.state().history.eligibleActivities.getValue("original-shared-activity")
                val receipts = target.rows(SOURCE_RECEIPTS, 4)
                receiver.incorporate()
                receiver.state().history.eligibleActivities.keys shouldBe setOf("original-shared-activity")
                receiver.state().history.eligibleActivities.getValue("original-shared-activity") shouldBe
                    originalActivity
                target.rows(SOURCE_RECEIPTS, 4) shouldBe receipts
                receiver.outbox().none {
                    it.operation.payload is RecordActivity ||
                        (it.operation.payload as? ImportDecision)?.activity != null
                } shouldBe true
                receiver.outbox().single { it.operation.operationId == "pending-local-bookmark" }
                    .bytes().toList() shouldBe pending.bytes().toList()
                target.scalar("SELECT count(*) FROM ${target.historyTable}") shouldBe "1"
                target.scalar("SELECT count(*) FROM ${target.titleTable}") shouldBe "2"
                val wire = receiver.outbox().map { it.bytes().toList() }
                val state = receiver.state()
                val directory = target.directory
                target.closeConnection()
                SyncSqliteFixture(stack, directory, create = false).use { reopened ->
                    val restored = reopened.snapshotReceiver()
                    restored.state() shouldBe state
                    restored.incorporate()
                    restored.state() shouldBe state
                    restored.outbox().map { it.bytes().toList() } shouldBe wire
                    reopened.rows(SOURCE_RECEIPTS, 4) shouldBe receipts
                    reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                }
                originalActivity.provenance shouldBe setOf(original.operation.operationId)
                originalActivity.importSources shouldBe emptySet()
                originalActivity.occurredAtUtcMs shouldBe (original.operation.payload as RecordActivity).occurredAtUtcMs
            }
        }

    private suspend fun SyncPersistence.incorporate() {
        var job = startLocalIncorporation(previewLocalIncorporation { true }) { true }
        repeat(64) {
            if (job.status == LocalIncorporationStatus.COMPLETE) return
            job = resumeLocalIncorporation(job.jobId, isCurrent = { true })
        }
        error("Controlled incorporation did not complete")
    }

    private fun SyncSqliteFixture.snapshotReceiver(): SyncPersistence = if (stack == Stack.MANGA) {
        MangaSyncRepository(
            requireNotNull(mangaHandler),
            SyncScope("collection", "epoch", "tablet"),
            snapshotAdmissionVerifier = SnapshotAdmissionVerifier { _, _, _ -> true },
        )
    } else {
        AnimeSyncRepository(
            requireNotNull(animeHandler),
            SyncScope("collection", "epoch", "tablet"),
            snapshotAdmissionVerifier = SnapshotAdmissionVerifier { _, _, _ -> true },
        )
    }

    private companion object {
        const val SOURCE_RECEIPTS = "SELECT e.operation_id,e.original_hash,hex(e.projection_bytes),e.status " +
            "FROM sync_event AS e JOIN sync_writer_key AS w ON w.id=e.writer_rowid " +
            "WHERE w.writer_id='phone' ORDER BY e.operation_id"
    }
}
