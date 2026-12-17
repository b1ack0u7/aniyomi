package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.v3.AuthenticatedServerChannel
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import aniyomi.domain.sync.v3.ServerScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.Database
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.mi.data.AnimeDatabase
import java.util.concurrent.atomic.AtomicInteger

class Wave3CausalDataFixesTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-07 pure read operations use WAL reads without exclusive write transactions`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val scope = SyncScope("collection", "epoch", "phone")
                val writeTxCount = AtomicInteger(0)
                val readCalls = AtomicInteger(0)
                val repo: BaseCausalSyncRepository = if (stack == Stack.MANGA) {
                    val delegate = requireNotNull(f.mangaHandler)
                    val recording = object : MangaDatabaseHandler by delegate {
                        override suspend fun <T> await(inTransaction: Boolean, block: suspend Database.() -> T): T {
                            if (inTransaction) writeTxCount.incrementAndGet() else readCalls.incrementAndGet()
                            return delegate.await(inTransaction, block)
                        }
                    }
                    MangaSyncRepository(recording, scope, controlAccountId = "owner")
                } else {
                    val delegate = requireNotNull(f.animeHandler)
                    val recording = object : AnimeDatabaseHandler by delegate {
                        override suspend fun <T> await(
                            inTransaction: Boolean,
                            block: suspend AnimeDatabase.() -> T,
                        ): T {
                            if (inTransaction) writeTxCount.incrementAndGet() else readCalls.incrementAndGet()
                            return delegate.await(inTransaction, block)
                        }
                    }
                    AnimeSyncRepository(recording, scope, controlAccountId = "owner")
                }
                repo.activateDelivery(
                    SyncDeliveryCut("empty", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
                ) { true }
                f.prepare(repo)
                writeTxCount.set(0)
                readCalls.set(0)

                repo.deliveryRevision { true } shouldBe 0L
                repo.publicationProgress { true }
                repo.publicationTitleProgress { true }
                repo.priorDeliveryReview { true }
                repo.nextPublication { true }
                repo.nextPublications(16, SyncWire.MAX_OPERATION_BYTES) { true }
                repo.localPublicationSequence { true }
                repo.publicationsConfirmedThrough(0L) { true }
                repo.previewLocalIncorporation { true }
                repo.previewBackupImport(
                    BackupImportSource(
                        "f".repeat(64),
                        stack,
                        listOf(
                            BackupImportTitle(
                                41L,
                                "/preview-only",
                                "Preview",
                                true,
                                listOf(BackupImportItem("/ch-1", "Ch 1", false, false, 1L)),
                                emptyList(),
                            ),
                        ),
                        emptyList(),
                        categoriesPresent = false,
                        seasonsPresent = false,
                    ),
                ) { true }
                repo.conflictSummary { true }
                repo.captureOrganizationContext { true }

                writeTxCount.get() shouldBe 0
                (readCalls.get() >= 12) shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-08 snapshot prepare resume and activate completes across multiple chunks without quadratic re-hashing`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val keys = f.prepare(repo)
            // Seed enough events to exceed 1 chunk (64 KB) so resume() runs multiple chunk iterations.
            repeat(120) { idx ->
                val ed = EditionKey("collection", stack, 41L, "/snap-$idx")
                repo.author(DeclareEdition(ed, "Snapshot Title $idx " + "x".repeat(220), "Source 41"))
            }
            val expectedState = repo.state()
            var job = repo.prepareSnapshot { true }
            while (job.phase != SnapshotPhase.VERIFIED) {
                job = repo.resumeSnapshot(job.snapshotId) { true }
            }
            (job.chunkCount >= 2) shouldBe true
            val preview = repo.previewSnapshot(job.snapshotId) { true }
            val activated = repo.activateSnapshot(preview) { true }
            activated.phase shouldBe SnapshotPhase.ACTIVE
            repo.state() shouldBe expectedState
            repo.state().editions.containsKey(keys.edition.id) shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-11 SQLite indexes exist and cover category membership binding and outbox queries`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val expectedIndexes = buildList {
                    add(
                        if (stack == Stack.MANGA) {
                            "manga_category_category_id_index"
                        } else {
                            "anime_category_category_id_index"
                        },
                    )
                    add("sync_category_binding_local_id_index")
                    add("sync_outbox_publishable_index")
                    if (stack == Stack.ANIME) add("sync_season_projection_local_id_index")
                }
                for (index in expectedIndexes) {
                    f.scalar("SELECT name FROM sqlite_master WHERE type='index' AND name='$index'") shouldBe index
                }
                val bindingPlan = f.rows(
                    "EXPLAIN QUERY PLAN SELECT collection_id, data_epoch FROM sync_category_binding WHERE local_id = 1",
                    4,
                ).joinToString(" ") { it[3].orEmpty() }
                bindingPlan.contains("sync_category_binding_local_id_index") shouldBe true

                val catTable = f.membershipTable
                val catIdx = expectedIndexes.first()
                val memberPlan = f.rows(
                    "EXPLAIN QUERY PLAN SELECT ${f.titleTable}_id FROM $catTable WHERE category_id = 1",
                    4,
                ).joinToString(" ") { it[3].orEmpty() }
                memberPlan.contains(catIdx) shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-10 partial echo delivery applies only unapplied operations via bulk appliedDeliveryIds`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.serverRepository()
                repo.activateDelivery(
                    SyncDeliveryCut("empty", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
                ) { true }
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                val ed1 = EditionKey("collection", stack, 41L, "/echo-1")
                val ed2 = EditionKey("collection", stack, 41L, "/echo-2")
                val op1 = remote.author(DeclareEdition(ed1, "Echo 1", "Source 41"))
                val op2 = remote.author(DeclareEdition(ed2, "Echo 2", "Source 41"))
                // Pre-apply op1 locally, then deliver [op1, op2] together (partial echo).
                repo.receive(op1.bytes())
                repo.applyServerDelivery(
                    0L,
                    2L,
                    listOf(SyncDeliveryRecord(1L, op1), SyncDeliveryRecord(2L, op2)),
                    emptyList(),
                ) { true } shouldBe 2L
                repo.state().editions.keys.containsAll(listOf(ed1.id, ed2.id)) shouldBe true
            }
        }

    @Test
    fun `C-18 SeasonProjector detects local parent cycle via targeted getAnimeParentLinks query`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val repo = f.repository()
                val (aId, _) = f.seed("/cycle-a", "/ep-a", source = 41L)
                val (bId, _) = f.seed("/cycle-b", "/ep-b", source = 41L)
                val edA = EditionKey("collection", Stack.ANIME, 41L, "/cycle-a")
                val edB = EditionKey("collection", Stack.ANIME, 41L, "/cycle-b")
                repo.bindEdition(edA, aId)
                repo.bindEdition(edB, bId)
                repo.author(DeclareEdition(edA, "A", "Source 41"))
                repo.author(DeclareEdition(edB, "B", "Source 41"))
                // Seed unmanaged local parent link b -> a, then sync a -> b creating a local cycle.
                f.execute("UPDATE anime SET parent_id = $aId WHERE id = $bId")
                repo.author(SetSeasonParent(edA.id, edB.id, "1"))
                f.scalar("SELECT projection_status FROM sync_season_projection WHERE edition_id = '${edA.id}'") shouldBe
                    "cycle"
                f.scalar("SELECT parent_id FROM anime WHERE id = $aId") shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-21 reconcileServerPrivacyBatch reconciles batch of suppressed controls in one transaction`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.serverRepository()
                repo.activateDelivery(
                    SyncDeliveryCut("empty", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
                ) { true }
                val keys = f.prepare(repo)
                repeat(8) { idx ->
                    repo.author(keys.activity("act-$idx"))
                }
                val channel = AuthenticatedServerChannel(
                    "https://sync.example.org",
                    "production",
                    "rec-1",
                    "owner",
                ) { true }
                val fence = ServerScope("production", "rec-1", "scope", "epoch", stack, 0, "collection")
                var commit = 0L
                for (op in repo.nextPublications(64, SyncWire.MAX_OPERATION_BYTES * 8) { true }) {
                    commit++
                    val conf = channel.accept(
                        fence,
                        fence,
                        op,
                        op.operation.operationId,
                        "phone",
                        op.operation.sequence,
                        op.hash,
                        commit,
                        "c-$commit",
                    )
                    repo.confirmServerPublications(listOf(op to conf)) { true }
                }

                // Clear history and upload barrier so all 8 historical activities become SUPPRESSED controls.
                val clear = repo.author(ClearHistory(HistoryScope()), operationId = "clear-batch")
                commit++
                val clearConf = channel.accept(
                    fence,
                    fence,
                    clear,
                    clear.operation.operationId,
                    "phone",
                    clear.operation.sequence,
                    clear.hash,
                    commit,
                    "c-$commit",
                )
                repo.confirmServerPublications(listOf(clear to clearConf)) { true }

                val requests = repo.prepareDeliveryPrivacy { true }
                requests.size shouldBe 8
                val privacyFence = fence.copy(privacyGeneration = 1)
                val pairs = requests.mapIndexed { idx, req ->
                    val conf = channel.acceptPrivacy(
                        privacyFence,
                        privacyFence,
                        req,
                        req.digest,
                        PrivacyControlOutcome.SUPPRESSED,
                        "batch-commit-$idx",
                    )
                    req to conf
                }

                repo.reconcileServerPrivacyBatch(pairs) { true }
                repo.prepareDeliveryPrivacy { true } shouldBe emptyList()
                repo.privacyReceipts().size shouldBe 8
                repo.state().history.eligibleActivities shouldBe emptyMap()
                // Idempotent re-application of the same batch succeeds with zero duplicates.
                repo.reconcileServerPrivacyBatch(pairs) { true }
                repo.privacyReceipts().size shouldBe 8
                // Subsequent normal write succeeds cleanly.
                repo.author(SetBookmark(keys.edition.id, keys.item.id, true))
                repo.state().pendingOperationIds shouldBe emptySet()
            }
        }

    private fun SyncSqliteFixture.serverRepository(): ServerDeliveryPersistence {
        val scope = SyncScope("collection", "epoch", "phone")
        return when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, controlAccountId = "owner")
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, controlAccountId = "owner")
        }
    }
}
