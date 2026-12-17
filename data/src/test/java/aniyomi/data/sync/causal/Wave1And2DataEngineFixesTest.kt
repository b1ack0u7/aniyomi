package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ContentDecision
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCategoryOrder
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

class Wave1And2DataEngineFixesTest {
    @AfterEach
    fun tearDown() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `bulk item projection above 16 uses chunked ByIds without dropping items or leaking unscoped edition`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val observedSql = mutableListOf<String>()
        SyncSqliteFixture(stack, observeQuery = { observedSql += it }).use { f ->
            val repo = f.repository()
            val (titleId, firstItemId) = f.seed(url = "/bulk", itemUrl = "/bulk/0")
            val parentCol = if (stack == Stack.MANGA) "manga_id" else "anime_id"
            val extraItemIds = (1..24).map { idx ->
                val (_, childId) = f.seed(url = "/tmp-$idx", itemUrl = "/bulk/$idx")
                f.execute("UPDATE ${f.itemTable} SET $parentCol = $titleId WHERE id = $childId")
                childId
            }
            val allItemIds = listOf(firstItemId) + extraItemIds
            val edition = EditionKey("collection", stack, 1L, "/bulk")
            repo.bindEdition(edition, titleId)
            repo.author(DeclareEdition(edition, "Bulk Title", "Source"))
            val itemKeys = allItemIds.mapIndexed { idx, localId ->
                val key = ItemKey(edition.id, "/bulk/$idx")
                repo.bindItem(key, localId)
                repo.author(DeclareItem(key, "Ch $idx"))
                key
            }
            // Prepare reviewed projection index so tryAuthorContentBatch runs indexed with includeEdition == false.
            repo.prepareReviewedBackupProjection(2048) {}

            // Mutate DB favorite behind sync's back: if edition binding leaked into item-only rebuild,
            // it would overwrite favorite back to 0!
            f.execute("UPDATE ${f.titleTable} SET favorite = 1 WHERE id = $titleId")
            observedSql.clear()

            val commands = itemKeys.map { key ->
                SyncCommand(SetBookmark(edition.id, key.id, true), emptySet(), UUID.randomUUID().toString())
            }
            repo.authorBatch(commands)

            allItemIds.forEach { localId ->
                f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id = $localId") shouldBe "1"
            }
            // Unscoped edition was NOT leaked into returned projection bindings.
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = $titleId") shouldBe "1"
            // Zero full valid*BindingCandidates scans (without stable_id IN).
            observedSql.none {
                it.contains("FROM sync_binding B") &&
                    it.contains("entity_kind = 'item'") &&
                    !it.contains("B.stable_id IN")
            } shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `chunked ByIds and itemParentsByLocalIds handle over 900 ids and empty inputs`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val scope = SyncScope("collection", "epoch", "phone")
                val (titleId, itemId) = f.seed(url = "/big", itemUrl = "/big/1")
                val repo = f.repository(scope)
                val edition = EditionKey("collection", stack, 1L, "/big")
                val item = ItemKey(edition.id, "/big/1")
                repo.bindEdition(edition, titleId)
                repo.bindItem(item, itemId)

                val session = if (stack == Stack.MANGA) {
                    MangaDatabaseSession(requireNotNull(f.manga))
                } else {
                    AnimeDatabaseSession(requireNotNull(f.anime))
                }
                val engine = DurableSyncEngine(scope, stack, {})
                val store = CausalSyncStore(session, scope, BackupImportEngine(scope, stack, engine))

                store.validEditionBindingsByIds(emptyList()) shouldBe emptyList()
                store.validItemBindingsByIds(emptyList()) shouldBe emptyList()
                store.itemParentsByLocalIds(emptyList()) shouldBe emptyMap()

                val bigStableIds = (1..1_050).map { "missing-$it" } + edition.id
                store.validEditionBindingsByIds(bigStableIds).map { it.binding.stableId } shouldBe listOf(edition.id)

                val bigItemStableIds = (1..1_050).map { "missing-item-$it" } + item.id
                store.validItemBindingsByIds(bigItemStableIds).map { it.binding.stableId } shouldBe listOf(item.id)

                val bigLocalIds = (100_000L..101_050L).toList() + itemId
                store.itemParentsByLocalIds(bigLocalIds)[itemId] shouldBe titleId
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `previewHistoryClear avoids full validBindings scan`(stack: Stack) = runBlocking<Unit> {
        val observedSql = mutableListOf<String>()
        SyncSqliteFixture(stack, observeQuery = { observedSql += it }).use { f ->
            val repo = f.repository()
            val (titleId, itemId) = f.seed(url = "/hist", itemUrl = "/hist/1")
            val edition = EditionKey("collection", stack, 1L, "/hist")
            val item = ItemKey(edition.id, "/hist/1")
            repo.bindEdition(edition, titleId)
            repo.bindItem(item, itemId)
            repo.author(DeclareEdition(edition, "Hist", "Source"))
            repo.author(DeclareItem(item, "Ch 1"))
            observedSql.clear()

            val preview = repo.previewHistoryClear(titleId, itemId) { true }
            preview.target shouldBe HistoryScope(edition.id, item.id)
            observedSql.none {
                it.contains("JOIN ${f.titleTable} T ON T.id = B.local_id") &&
                    !it.contains("B.stable_id IN")
            } shouldBe true
            observedSql.none {
                it.contains("JOIN ${f.itemTable} I ON I.id = B.local_id") &&
                    !it.contains("B.stable_id IN")
            } shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `LocalIncorporationPlanner represented does not return stale cache for mutated SyncState`(stack: Stack) {
        val scope = SyncScope("collection", "epoch", "phone")
        val engine = DurableSyncEngine(scope, stack, {})
        val planner = LocalIncorporationPlanner(scope, stack, engine)
        val edition = EditionKey("collection", stack, 1L, "/cache-test")
        val field = FieldRef(Field.FAVORITE, edition.id)
        val importOp = StoredOperation.create(
            Operation(
                collectionId = scope.collectionId,
                stack = stack,
                dataEpoch = scope.dataEpoch,
                deviceId = scope.deviceId,
                sequence = 1L,
                operationId = "imp-fav-1",
                payload = ImportDecision(
                    importSourceId = "a".repeat(64),
                    decisionId = "d-1",
                    previewBasis = emptySet(),
                    field = field,
                    choice = Value.BooleanValue(true),
                ),
                origin = Origin.IMPORT,
            ),
        )
        val events = listOf(Event(importOp, importOp.hash, "applied"))
        val stateWithoutApplied = SyncReducer.reduce(emptyList())
        val stateWithApplied = stateWithoutApplied.copy(appliedOperationIds = setOf("imp-fav-1"))

        planner.represented(stateWithoutApplied, field, Value.BooleanValue(true), events) shouldBe false
        planner.represented(stateWithApplied, field, Value.BooleanValue(true), events) shouldBe true
        planner.represented(stateWithoutApplied, field, Value.BooleanValue(true), events) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `openingEventPayloads getEvents getOutbox and syncReviewProjection queries avoid temp B-tree and full scans`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val scopeRow = f.scopeRowId("collection", "epoch")
            val writerA = f.writerRowId("writer-b")
            val writerB = f.writerRowId("writer-a")
            // Seed events across multiple writers out of lexicographical writer_id order.
            val repo = f.repository(SyncScope("collection", "epoch", "writer-b"))
            val ed = EditionKey("collection", stack, 1L, "/order")
            val (titleId, _) = f.seed(url = "/order", itemUrl = "/order/1")
            repo.bindEdition(ed, titleId)
            repo.author(DeclareEdition(ed, "Order", "Source"))
            repo.author(SetFavorite(ed.id, true))
            val remoteOp1 = StoredOperation.create(
                Operation("collection", stack, "epoch", "writer-a", 1L, "rem-1", DeclareEdition(ed, "Order", "Source")),
            )
            val remoteOp2 = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "writer-a",
                    2L,
                    "rem-2",
                    SetFavorite(ed.id, false),
                    mapOf("writer-a" to 1L),
                ),
            )
            repo.receive(remoteOp1.bytes())
            repo.receive(remoteOp2.bytes())
            repo.prepareReviewedBackupProjection(2048) {}

            // Verify EXPLAIN QUERY PLAN for openingEventPayloads, getEvents, getOutbox: zero USE TEMP B-TREE.
            val openingPlan = f.rows(
                "EXPLAIN QUERY PLAN SELECT projection_bytes, status FROM sync_event " +
                    "WHERE scope_rowid = $scopeRow ORDER BY writer_rowid, sequence",
                4,
            ).joinToString("\n") { it[3].orEmpty() }
            openingPlan shouldNotContain "USE TEMP B-TREE"

            val eventsPlan = f.rows(
                "EXPLAIN QUERY PLAN SELECT * FROM sync_event " +
                    "WHERE scope_rowid = $scopeRow ORDER BY writer_rowid, sequence",
                4,
            ).joinToString("\n") { it[3].orEmpty() }
            eventsPlan shouldNotContain "USE TEMP B-TREE"

            val outboxPlan = f.rows(
                "EXPLAIN QUERY PLAN SELECT outbox.operation_id, writer.writer_id AS device_id, outbox.original_bytes " +
                    "FROM sync_outbox AS outbox JOIN sync_writer_key AS writer ON writer.id = outbox.writer_rowid " +
                    "WHERE outbox.scope_rowid = $scopeRow AND outbox.suppressed = 0 " +
                    "ORDER BY outbox.writer_rowid, outbox.sequence",
                4,
            ).joinToString("\n") { it[3].orEmpty() }
            outboxPlan shouldNotContain "USE TEMP B-TREE"
            outboxPlan.contains("sync_outbox_publishable_index") shouldBe true

            // Verify per-writer ascending sequence order preserved for PrivacyPreparation.Cut.
            val sequencesByWriter = LinkedHashMap<Long, MutableList<Long>>()
            f.rows(
                "SELECT writer_rowid, sequence FROM sync_event " +
                    "WHERE scope_rowid = $scopeRow ORDER BY writer_rowid, sequence",
                2,
            ).forEach { row ->
                val w = requireNotNull(row[0]).toLong()
                val s = requireNotNull(row[1]).toLong()
                sequencesByWriter.getOrPut(w) { mutableListOf() }.add(s)
            }
            sequencesByWriter.keys shouldContain writerA
            sequencesByWriter.keys shouldContain writerB
            sequencesByWriter.values.forEach { seqs -> seqs shouldBe seqs.sorted() }

            // Verify Wave 1 #4 partial index usage on editionEvents Branch 3 and hasPeerMembershipForCategory.
            val branch3Plan = f.rows(
                "EXPLAIN QUERY PLAN " +
                    "SELECT m.operation_id FROM sync_review_projection_event AS m " +
                    "WHERE m.scope_rowid = $scopeRow " +
                    "AND m.event_status = 'applied' AND m.projection_kind = 'primary' " +
                    "AND m.category_id IS NOT NULL AND m.edition_id <> '${ed.id}' " +
                    "AND (" +
                    "EXISTS (SELECT 1 FROM sync_review_projection_event AS other " +
                    "WHERE other.scope_rowid = m.scope_rowid AND other.edition_id = m.edition_id " +
                    "AND other.category_id = m.category_id AND other.category_id IS NOT NULL " +
                    "AND other.event_status = 'applied' " +
                    "AND other.operation_id <> m.operation_id) " +
                    "OR EXISTS (SELECT 1 FROM sync_review_projection_event AS other " +
                    "WHERE other.scope_rowid = m.scope_rowid AND other.edition_id = m.edition_id " +
                    "AND other.event_status = 'applied' AND other.projection_kind = 'other' " +
                    "AND other.operation_id <> m.operation_id))",
                4,
            ).joinToString("\n") { it[3].orEmpty() }
            branch3Plan.contains("sync_review_projection_primary_category") shouldBe true
            branch3Plan.contains("sync_review_projection_edition") shouldBe true
            branch3Plan shouldNotContain "SCAN sync_review_projection_event"
            branch3Plan shouldNotContain "USE TEMP B-TREE"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `CatalogAdmissionEngine on unadmitted title avoids full events and bindings scans when indexed`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val observedSql = mutableListOf<String>()
        SyncSqliteFixture(stack, observeQuery = { observedSql += it }).use { f ->
            val repo = f.repository()
            val emptyPreview = repo.previewLocalIncorporation { true }
            repo.startLocalIncorporation(emptyPreview) { true }.status shouldBe LocalIncorporationStatus.COMPLETE
            val (localTitleId, _) = f.seed(url = "/unadmitted", itemUrl = "/unadmitted/1")
            repo.prepareReviewedBackupProjection(2048) {}

            observedSql.clear()
            val identity = SecondaryContentIdentity(localTitleId, 1L, "/unadmitted", -1L, null)
            val preview = repo.previewCatalogAdmission(identity) { true }
            preview.knownInCloud shouldBe false
            repo.bindCatalog(preview) { true }

            observedSql.none { it.contains("FROM sync_event") && it.contains("ORDER BY writer_rowid") } shouldBe true
            observedSql.none {
                it.contains("FROM sync_scope_key AS scope") &&
                    it.contains("ORDER BY B.entity_kind, B.stable_id")
            } shouldBe true
            val edition = EditionKey("collection", stack, 1L, "/unadmitted")
            repo.state().editions[edition.id]?.isNotEmpty() shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `STALE incorporation strips snapshots preserving automaticRestore and pre-existing STALE jobs still scrub`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val (titleId, itemId) = f.seed(url = "/stale-hist", itemUrl = "/stale-hist/1")
            f.execute("UPDATE ${f.titleTable} SET favorite = 1 WHERE id = $titleId")
            val tsCol = if (stack == Stack.MANGA) "last_read" else "last_seen"
            val fkCol = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
            if (stack == Stack.MANGA) {
                f.execute("INSERT INTO history ($fkCol, $tsCol, time_read) VALUES ($itemId, 55555, 0)")
            } else {
                f.execute("INSERT INTO anime_history ($fkCol, $tsCol) VALUES ($itemId, 55555)")
            }

            val preview = repo.previewLocalIncorporation { true }
            val running = repo.startLocalIncorporation(preview) { true }
            running.status shouldBe LocalIncorporationStatus.RUNNING

            // Mark automaticRestore = true on the running job plan and mutate DB so resume transitions to STALE.
            val rawPlan = requireNotNull(
                f.scalar("SELECT plan FROM sync_incorporation_job WHERE job_id = '${running.jobId}'"),
            )
            val autoPlan = Json.decodeFromString<IncorporationPlan>(rawPlan).copy(automaticRestore = true)
            val escapedAuto = Json.encodeToString(autoPlan).replace("'", "''")
            f.execute("UPDATE sync_incorporation_job SET plan = '$escapedAuto' WHERE job_id = '${running.jobId}'")
            f.execute("UPDATE ${f.titleTable} SET favorite = 0 WHERE id = $titleId")

            val stale = repo.resumeLocalIncorporation(running.jobId, 1) { true }
            stale.status shouldBe LocalIncorporationStatus.STALE
            stale.automaticRestore shouldBe true
            val stalePlanJson = requireNotNull(
                f.scalar("SELECT plan FROM sync_incorporation_job WHERE job_id = '${running.jobId}'"),
            )
            stalePlanJson shouldNotContain "55555"
            val decodedStale = Json.decodeFromString<IncorporationPlan>(stalePlanJson)
            decodedStale.snapshots.flatMap { it.title.items }.all { it.history == null } shouldBe true
            decodedStale.automaticRestore shouldBe true

            // Superseding STALE job via start() still works cleanly.
            val nextPreview = repo.previewLocalIncorporation { true }
            repo.startLocalIncorporation(nextPreview) { true }

            // Pre-existing un-stripped STALE job (upgrade from older app) is STILL scrubbed by ClearHistory.
            f.execute(
                "INSERT INTO sync_incorporation_job(collection_id, data_epoch, device_id, job_id, plan, " +
                    "expected_fingerprint, completed, total, status) VALUES (" +
                    "'collection', 'epoch', 'phone', 'legacy-stale-job', '$escapedAuto', 'fp', 0, 1, 'STALE')",
            )
            val legacyPlanBefore = requireNotNull(
                f.scalar("SELECT plan FROM sync_incorporation_job WHERE job_id = 'legacy-stale-job'"),
            )
            legacyPlanBefore.contains("55555") shouldBe true

            repo.author(ClearHistory(HistoryScope()))
            val scrubbedLegacy = requireNotNull(
                f.scalar("SELECT plan FROM sync_incorporation_job WHERE job_id = 'legacy-stale-job'"),
            )
            scrubbedLegacy shouldNotContain "55555"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `HistoryBarrierState gates scrub without thrashing across editions and stays rollback-safe and alias-aware`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val observedSql = mutableListOf<String>()
        SyncSqliteFixture(stack, observeQuery = { observedSql += it }).use { f ->
            var failOnCheckpoint = false
            val repo = f.repository(
                failpoint = { if (failOnCheckpoint && it == PersistencePoint.CHECKPOINT) error("boom") },
            )
            val (titleA, itemA) = f.seed(url = "/ed-a", itemUrl = "/ed-a/1")
            val (titleB, itemB) = f.seed(url = "/ed-b", itemUrl = "/ed-b/1")
            val edA = EditionKey("collection", stack, 1L, "/ed-a")
            val edB = EditionKey("collection", stack, 1L, "/ed-b")
            val itA = ItemKey(edA.id, "/ed-a/1")
            val itB = ItemKey(edB.id, "/ed-b/1")
            repo.bindEdition(edA, titleA)
            repo.bindItem(itA, itemA)
            repo.bindEdition(edB, titleB)
            repo.bindItem(itB, itemB)
            repo.author(DeclareEdition(edA, "Title A", "Source"))
            repo.author(DeclareItem(itA, "Ch A1"))
            repo.author(DeclareEdition(edB, "Title B", "Source"))
            repo.author(DeclareItem(itB, "Ch B1"))

            // Rollback TX containing ClearHistory must NOT poison HistoryBarrierState.
            failOnCheckpoint = true
            assertThrows<IllegalStateException> {
                repo.author(ClearHistory(HistoryScope(edA.id)), operationId = "clear-a")
            }
            failOnCheckpoint = false

            // Now commit the same barrier -> MUST scrub.
            observedSql.clear()
            repo.author(ClearHistory(HistoryScope(edA.id)), operationId = "clear-a")
            val scrubQueriesOnFirstCommit = observedSql.count { it.contains("FROM sync_incorporation_job") }
            (scrubQueriesOnFirstCommit > 0) shouldBe true

            // Commit barrier for Edition B -> scrubs B once.
            repo.author(ClearHistory(HistoryScope(edB.id)), operationId = "clear-b")
            repo.prepareReviewedBackupProjection(2048) {}

            // Prime each edition's indexed barrier once, then alternating indexed edits must NOT thrash scrubs!
            repo.author(SetBookmark(edA.id, itA.id, true))
            repo.author(SetBookmark(edB.id, itB.id, true))
            observedSql.clear()
            repo.author(SetBookmark(edA.id, itA.id, false))
            repo.author(SetBookmark(edB.id, itB.id, false))
            repo.author(SetBookmark(edA.id, itA.id, true))
            repo.author(SetBookmark(edB.id, itB.id, true))
            observedSql.count { it.contains("SELECT device_id, job_id, length(CAST(plan AS BLOB))") } shouldBe 0

            // New AliasEdition changes aliasKey and MUST trigger scrub!
            val edC = EditionKey("collection", stack, 1L, "/ed-c")
            repo.author(DeclareEdition(edC, "Title C", "Source"))
            observedSql.clear()
            repo.author(AliasEdition(edC, edA, "evidence"))
            val aliasScrubQueries = observedSql.count {
                it.contains("SELECT device_id, job_id, length(CAST(plan AS BLOB))")
            }
            (aliasScrubQueries > 0) shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scrubBackupImportPlan preserves approved recovery while barriers match and scrubs on new barrier`(
        stack: Stack,
    ) {
        val scope = SyncScope("collection", "epoch", "phone")
        val edition = EditionKey(scope.collectionId, stack, 1L, "/backup-title")
        val item = ItemKey(edition.id, "/backup-title/1")
        val utc = 123_456L
        val historyId = identityHash("backup-history", edition.id, item.id, utc.toString())
        val declareOp = Operation(
            scope.collectionId,
            stack,
            scope.dataEpoch,
            "phone",
            1L,
            "decl-ed",
            DeclareEdition(edition, "Backup", "Source"),
        )
        val barrierOp1 = Operation(
            scope.collectionId,
            stack,
            scope.dataEpoch,
            "phone",
            2L,
            "barrier-1",
            ClearHistory(HistoryScope(edition.id)),
            mapOf("phone" to 1L),
        )
        val barrierOp2 = Operation(
            scope.collectionId,
            stack,
            scope.dataEpoch,
            "phone",
            3L,
            "barrier-2",
            ClearHistory(HistoryScope(edition.id)),
            mapOf("phone" to 2L),
        )
        val stateWithOne = SyncReducer.reduce(listOf(declareOp, barrierOp1))
        val stateWithTwo = SyncReducer.reduce(listOf(declareOp, barrierOp1, barrierOp2))
        stateWithOne.history.barriers.keys shouldBe setOf("barrier-1")
        stateWithTwo.history.barriers.keys shouldBe setOf("barrier-1", "barrier-2")
        val plan = BackupImportPlan(
            source = BackupImportSource(
                importSourceId = "a".repeat(64),
                stack = stack,
                titles = listOf(
                    BackupImportTitle(
                        sourceId = 1L,
                        url = "/backup-title",
                        name = "Backup",
                        favorite = true,
                        items = listOf(
                            BackupImportItem(
                                url = "/backup-title/1",
                                name = "Ch 1",
                                completed = false,
                                bookmark = false,
                                position = 0L,
                                historyUtcMs = listOf(utc),
                            ),
                        ),
                        categories = emptyList(),
                    ),
                ),
                categories = emptyList(),
            ),
            units = emptyList(),
            recover = setOf(historyId),
            barriers = mapOf(historyId to setOf("barrier-1")),
            localJob = "",
        )
        val encoded = Json.encodeToString(plan)
        val kept = scrubBackupImportPlan(encoded, stateWithOne, scope, stack)
        Json.decodeFromString<BackupImportPlan>(kept).source.titles.single().items.single().historyUtcMs shouldBe
            listOf(utc)

        val scrubbed = scrubBackupImportPlan(encoded, stateWithTwo, scope, stack)
        Json.decodeFromString<BackupImportPlan>(scrubbed).source.titles.single().items.single().historyUtcMs shouldBe
            emptyList()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `historical rejected event does not permanently disable delivery batch fast path`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { sender ->
                SyncSqliteFixture(stack).use { receiver ->
                    val source = sender.repository()
                    val target = receiver.delivery()
                    target.activateDelivery(emptyCut()) { true }
                    val (titleId, itemId) = sender.seed(url = "/deliv", itemUrl = "/deliv/1")
                    val (rTitleId, rItemId) = receiver.seed(url = "/deliv", itemUrl = "/deliv/1")
                    val edition = EditionKey("collection", stack, 1L, "/deliv")
                    val item = ItemKey(edition.id, "/deliv/1")
                    source.bindEdition(edition, titleId)
                    source.bindItem(item, itemId)
                    target.bindEdition(edition, rTitleId)
                    target.bindItem(item, rItemId)

                    val setup = listOf(
                        source.author(DeclareEdition(edition, "Deliv", "Source")),
                        source.author(DeclareItem(item, "Ch 1")),
                    )
                    target.applyDelivery(
                        0L,
                        2L,
                        setup.mapIndexed { i, op -> SyncDeliveryRecord(i + 1L, op) },
                    ) { true }

                    // Insert a historical rejected event into receiver sync_event.
                    val scopeRow = receiver.scopeRowId("collection", "epoch")
                    val writerRow = receiver.writerRowId("rejected-peer")
                    val bogusOp = StoredOperation.create(
                        Operation(
                            "collection",
                            stack,
                            "epoch",
                            "rejected-peer",
                            1L,
                            "historical-rejected",
                            SetFavorite(edition.id, true),
                        ),
                    )
                    val hexBytes = bogusOp.bytes().joinToString("") { "%02x".format(it) }
                    receiver.execute(
                        "INSERT INTO sync_event(scope_rowid, operation_id, writer_rowid, sequence, original_hash, " +
                            "projection_bytes, status) VALUES ($scopeRow, 'historical-rejected', $writerRow, 1, " +
                            "'${bogusOp.hash}', X'$hexBytes', 'rejected')",
                    )

                    val cycle = source.state().itemCycles.getValue(item.id)
                    val page = (1..8).map { i ->
                        source.author(
                            RecordActivity("act-$i", item, cycle, 10_000L + i, 0L, emptySet(), "Deliv", "Ch 1"),
                        )
                    }
                    var reduceCalls = 0
                    mockkObject(SyncReducer)
                    try {
                        every { SyncReducer.reduce(any(), any()) } answers {
                            reduceCalls++
                            callOriginal()
                        }
                        target.applyDelivery(
                            2L,
                            10L,
                            page.mapIndexed { i, op -> SyncDeliveryRecord(i + 3L, op) },
                        ) { true }
                    } finally {
                        unmockkObject(SyncReducer)
                    }
                    // Batched path should do 1 reduce (not >= page.size sequential reductions).
                    (reduceCalls <= 2) shouldBe true
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ContentDecision resolveBatch resolves edition and multi-item conflicts atomically and rolls back on failure`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            var failOutbox = false
            val repo = f.repository(failpoint = { if (failOutbox && it == PersistencePoint.OUTBOX) error("tx-abort") })
            val (titleId, item1Id) = f.seed(url = "/batch-conf", itemUrl = "/batch-conf/1")
            val (_, item2Id) = f.seed(url = "/tmp-2", itemUrl = "/batch-conf/2")
            val parentCol = if (stack == Stack.MANGA) "manga_id" else "anime_id"
            f.execute("UPDATE ${f.itemTable} SET $parentCol = $titleId WHERE id = $item2Id")

            val edition = EditionKey("collection", stack, 1L, "/batch-conf")
            val item1 = ItemKey(edition.id, "/batch-conf/1")
            val item2 = ItemKey(edition.id, "/batch-conf/2")
            repo.bindEdition(edition, titleId)
            repo.bindItem(item1, item1Id)
            repo.bindItem(item2, item2Id)

            repo.author(DeclareEdition(edition, "Batch Conflict", "Source"))
            repo.author(DeclareItem(item1, "Ch 1"))
            repo.author(DeclareItem(item2, "Ch 2"))

            // Create concurrent conflicts on title FAVORITE + item1 BOOKMARK + item2 BOOKMARK.
            val localCtx = mapOf("phone" to 3L)
            repo.author(SetFavorite(edition.id, true))
            repo.author(SetBookmark(edition.id, item1.id, true))
            repo.author(SetBookmark(edition.id, item2.id, true))

            val peerOps = listOf(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "tablet",
                    1L,
                    "p-fav",
                    SetFavorite(edition.id, false),
                    localCtx,
                ),
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "tablet",
                    2L,
                    "p-b1",
                    SetBookmark(edition.id, item1.id, false),
                    localCtx + ("tablet" to 1L),
                ),
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "tablet",
                    3L,
                    "p-b2",
                    SetBookmark(edition.id, item2.id, false),
                    localCtx + ("tablet" to 2L),
                ),
            )
            peerOps.forEach { repo.receive(StoredOperation.create(it).bytes()) }

            ContentSessions.provider = ContentSyncProvider { _, _, localItem ->
                val key = when (localItem) {
                    item1Id -> item1
                    item2Id -> item2
                    else -> null
                }
                ContentSyncTarget(repo, edition, key)
            }

            val resolutions = listOf(
                FieldRef(Field.FAVORITE, edition.id) to Value.BooleanValue(true),
                FieldRef(Field.BOOKMARK, edition.id, item1.id) to Value.BooleanValue(true),
                FieldRef(Field.BOOKMARK, edition.id, item2.id) to Value.BooleanValue(true),
            )

            // Verify atomic rollback when mid-batch failpoint triggers.
            val beforeOutbox = repo.outbox()
            val failingDecision = ContentDecision.open(stack, titleId, null, false)
            failOutbox = true
            assertThrows<IllegalStateException> { failingDecision.resolveBatch(resolutions) }
            failOutbox = false
            repo.outbox() shouldBe beforeOutbox

            // Now resolve all 3 conflicts in 1 atomic batch!
            val decision = ContentDecision.open(stack, titleId, null, false)
            val resolved = decision.resolveBatch(resolutions)
            resolved.registers.values.count { it.conflictId != null } shouldBe 0
            repo.outbox().size shouldBe beforeOutbox.size + 3
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id = $titleId") shouldBe "1"
            f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id = $item1Id") shouldBe "1"
            f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id = $item2Id") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `OrganizationSession resolveConflictBatch resolves multiple non-delete category conflicts atomically`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            f.seedCategory(10L, "Action", order = 0L)
            f.seedCategory(11L, "Drama", order = 1L)
            repo.bindCategory("cat-a", 10L)
            repo.bindCategory("cat-b", 11L)
            repo.author(CreateCategory("cat-a", "Action"))
            repo.author(CreateCategory("cat-b", "Drama"))

            val baseCtx = mapOf("phone" to 2L)
            repo.author(EditCategory("cat-a", "Action Local"))
            repo.author(SetCategoryOrder(listOf("cat-a", "cat-b")))
            listOf(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "tablet",
                    1L,
                    "rem-name",
                    EditCategory("cat-a", "Action Peer"),
                    baseCtx,
                ),
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "tablet",
                    2L,
                    "rem-order",
                    SetCategoryOrder(listOf("cat-b", "cat-a")),
                    baseCtx + ("tablet" to 1L),
                ),
            ).forEach { repo.receive(StoredOperation.create(it).bytes()) }

            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionLocalId: Long, itemLocalId: Long): ContentSyncTarget? =
                    null
                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repo
            }

            val nameField = FieldRef(Field.CATEGORY_NAME, categoryId = "cat-a")
            val orderField = FieldRef(Field.CATEGORY_ORDER)
            val orgSession = OrganizationSessions.open(stack, false)
            val preview = orgSession.previewConflict(nameField)
            val outboxBefore = repo.outbox().size
            orgSession.resolveConflictBatch(
                preview,
                listOf(
                    nameField to Value.TextValue("Action Local"),
                    orderField to Value.IdsValue(listOf("cat-a", "cat-b")),
                ),
            ) { true } shouldBe true
            orgSession.requiresConflictDecision shouldBe false
            repo.outbox().size shouldBe outboxBefore + 2
            repo.state().organization.registers.values.count { it.conflictId != null } shouldBe 0
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `materialize backfills blank title without bumping generation and parses item numbers with parent title`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val scope = SyncScope("collection", "epoch", "phone")
            val session = if (stack == Stack.MANGA) {
                MangaDatabaseSession(requireNotNull(f.manga))
            } else {
                AnimeDatabaseSession(requireNotNull(f.anime))
            }
            val local = CausalIncorporationStore(session, scope)
            val editionKey = EditionKey("collection", stack, 1L, "/baker")

            // Seed blank-titled stub first.
            val stubId = local.materialize(DeclareEdition(editionKey, "", "Source"))
            val genBefore = local.generation("edition", stubId)
            f.scalar("SELECT remote_title FROM ${f.titleTable} WHERE id = $stubId") shouldBe ""

            // Backfill blank stub with non-blank title -> updates remote_title, preserves generation.
            local.materialize(DeclareEdition(editionKey, "Baker", "Source")) shouldBe stubId
            f.scalar("SELECT remote_title FROM ${f.titleTable} WHERE id = $stubId") shouldBe "Baker"
            local.generation("edition", stubId) shouldBe genBefore

            // Non-blank title is NOT overwritten by a different title.
            local.materialize(DeclareEdition(editionKey, "Other Name", "Source")) shouldBe stubId
            f.scalar("SELECT remote_title FROM ${f.titleTable} WHERE id = $stubId") shouldBe "Baker"

            // PREFERRED_EDITION_DECLARATION picks non-blank over "".
            val picked = listOf(
                DeclareEdition(editionKey, "", "Source"),
                DeclareEdition(editionKey, "Baker", "Source"),
            ).minWith(PREFERRED_EDITION_DECLARATION)
            picked.name shouldBe "Baker"

            // ChapterRecognition / EpisodeRecognition with parent title ("86").
            val numEditionKey = EditionKey("collection", stack, 1L, "/86")
            val numParentId = local.materialize(DeclareEdition(numEditionKey, "86", "Source"))
            val numberCol = if (stack == Stack.MANGA) "remote_chapter_number" else "remote_episode_number"
            val itemName1 = if (stack == Stack.MANGA) "Vol.16 Ch.114" else "Episode 114"
            val itemName2 = if (stack == Stack.MANGA) "86 Ch.1" else "86 Ep.1"
            val itemId1 = local.materialize(DeclareItem(ItemKey(numEditionKey.id, "/86/114"), itemName1), numParentId)
            val itemId2 = local.materialize(DeclareItem(ItemKey(numEditionKey.id, "/86/1"), itemName2), numParentId)

            f.scalar("SELECT $numberCol FROM ${f.itemTable} WHERE id = $itemId1")!!.toDouble() shouldBe 114.0
            f.scalar("SELECT $numberCol FROM ${f.itemTable} WHERE id = $itemId2")!!.toDouble() shouldBe 1.0
        }
    }

    private fun SyncSqliteFixture.delivery(
        verifier: PrivacyReceiptVerifier = PrivacyReceiptVerifier.Reject,
        failpoint: (PersistencePoint) -> Unit = {},
    ): SyncDeliveryPersistence {
        val tabletScope = SyncScope("collection", "epoch", "tablet")
        return when (stack) {
            Stack.MANGA -> MangaSyncRepository(
                requireNotNull(mangaHandler),
                tabletScope,
                failpoint,
                "account",
                verifier,
            )
            Stack.ANIME -> AnimeSyncRepository(
                requireNotNull(animeHandler),
                tabletScope,
                failpoint,
                "account",
                verifier,
            )
        }
    }

    private fun emptyCut() = SyncDeliveryCut("snapshot-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())
}
