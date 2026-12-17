package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryProvenance
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncPriorDeliveryReview
import aniyomi.domain.sync.causal.SyncRetainedVolume
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class NormalLibraryDeliveryTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `fresh epoch volume retains the old bound library without carrying drafts`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { preceding ->
            SyncSqliteFixture(stack).use { fresh ->
                val old = preceding.normalDelivery()
                val (title) = preceding.seed()
                val key = EditionKey(SCOPE.collectionId, stack, 1L, "/previous")
                old.activateDelivery(emptyCut()) { true }
                val (previousTitle) = preceding.seed(url = key.url)
                old.bindEdition(key, previousTitle)
                old.author(DeclareEdition(key, "Retained canary", "Source"))
                old.author(SetFavorite(key.id, true))
                val exact = old.outbox()
                val witness = old.retainedVolume { true }
                witness.ordinaryDrafts shouldBe 2
                witness.protectedPending shouldBe false
                val encoded = Json.encodeToString(witness)
                encoded.contains("Retained canary") shouldBe false
                val parsed = Json.decodeFromString<SyncRetainedVolume>(encoded)

                val target = SyncScope(SCOPE.collectionId, "fresh-epoch", "fresh-writer")
                val next = fresh.normalDelivery(scope = target)
                runCatching { next.attachRetainedVolume(parsed.copy(ordinaryDrafts = 0)) { true } }
                    .isFailure shouldBe true
                runCatching { fresh.normalDelivery().attachRetainedVolume(parsed) { true } }.isFailure shouldBe true
                next.attachRetainedVolume(parsed) { true }
                next.attachRetainedVolume(parsed) { true }
                val wrong = fresh.normalDelivery(scope = target.copy(deviceId = "foreign-writer"))
                runCatching { wrong.activateDelivery(emptyCut()) { true } }.isFailure shouldBe true
                val wrongEpoch = fresh.normalDelivery(scope = target.copy(dataEpoch = "unselected"))
                runCatching { wrongEpoch.activateDelivery(emptyCut()) { true } }.isFailure shouldBe true
                runCatching { next.stageEpochReentry(emptyCut()) { true } }.isFailure shouldBe true
                val cut = emptyCut().copy(lineage = witness.sourceEpochs)
                val review = requireNotNull(next.stageEpochReentry(cut) { true })
                review.retainedDrafts shouldBe 2
                review.projectionCompatible shouldBe true
                review.protectedPending shouldBe false
                runCatching { next.activateDelivery(cut) { true } }.isFailure shouldBe true
                next.approveEpochReentry(review) { true }
                next.activateDelivery(cut) { true } shouldBe 0L
                next.attachRetainedVolume(parsed) { true }
                wrong.deliveryRevision { true } shouldBe null
                runCatching { wrong.attachRetainedVolume(parsed) { true } }.isFailure shouldBe true
                runCatching { fresh.normalDelivery().deliveryRevision { true } }.isFailure shouldBe true
                next.retainedVolume { true }.ordinaryDrafts shouldBe 2
                next.outbox() shouldBe emptyList()
                next.state().appliedOperationIds shouldBe emptySet()
                fresh.scalar("SELECT COUNT(*) FROM ${fresh.titleTable}") shouldBe "0"
                preceding.scalar("SELECT favorite FROM ${preceding.titleTable} WHERE id = $previousTitle") shouldBe "1"
                preceding.scalar("SELECT favorite FROM ${preceding.titleTable} WHERE id = $title") shouldBe "0"
                old.outbox() shouldBe exact
                old.retainedVolume { true } shouldBe witness
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `retained protected pending keeps the fresh epoch inactive`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { preceding ->
            SyncSqliteFixture(stack).use { fresh ->
                val old = preceding.normalDelivery()
                old.activateDelivery(emptyCut()) { true }
                val deletion = old.author(ClearHistory(HistoryScope()), operationId = "local-deletion")
                val witness = old.retainedVolume { true }
                witness.protectedPending shouldBe true
                witness.ordinaryDrafts shouldBe 0
                Json.encodeToString(witness).contains("local-deletion") shouldBe false
                val target = SyncScope(SCOPE.collectionId, "fresh-epoch", "fresh-writer")
                val beforeSwitch = preceding.normalDelivery(scope = target)
                val oldProfileReview = requireNotNull(
                    beforeSwitch.stageEpochReentry(emptyCut().copy(lineage = witness.sourceEpochs)) { true },
                )
                oldProfileReview.protectedPending shouldBe true
                val next = fresh.normalDelivery(scope = target)
                next.attachRetainedVolume(witness) { true }
                val cut = emptyCut().copy(lineage = witness.sourceEpochs)
                val review = requireNotNull(next.stageEpochReentry(cut) { true })
                review.projectionCompatible shouldBe true
                review.protectedPending shouldBe true
                val denied = runCatching { next.approveEpochReentry(review) { true } }.exceptionOrNull()
                denied?.message shouldBe "The retained library has unresolved protected operations"
                runCatching { next.activateDelivery(cut) { true } }.isFailure shouldBe true
                next.deliveryRevision { true } shouldBe null
                old.outbox() shouldBe listOf(deletion)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new epoch requires explicit approval of the exact durable cut`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val old = fixture.normalDelivery()
            old.activateDelivery(emptyCut()) { true }
            val oldEdition = EditionKey(SCOPE.collectionId, stack, 1L, "/older")
            val pending = old.author(DeclareEdition(oldEdition, "Older", "Source"))
            val scope = SyncScope(SCOPE.collectionId, "epoch-2", "new-writer")
            val next = fixture.normalDelivery(scope = scope)
            val baseline = emptyCut().copy(lineage = setOf(SCOPE.dataEpoch))
            val newEdition = EditionKey(scope.collectionId, stack, 2L, "/new")
            val delivered = StoredOperation.create(
                Operation(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    "remote",
                    1,
                    "new-only",
                    DeclareEdition(newEdition, "New", "Source"),
                ),
            )
            val later = baseline.copy(through = 1, replay = listOf(SyncDeliveryRecord(1, delivered)))
            runCatching { next.activateDelivery(baseline) { true } }.isFailure shouldBe true
            var checks = 0
            runCatching { next.stageEpochReentry(baseline) { ++checks == 1 } }.isFailure shouldBe true
            next.epochReentryPreview { true } shouldBe null
            val first = requireNotNull(next.stageEpochReentry(baseline) { true })
            first.projectionCompatible shouldBe true
            first.approved shouldBe false
            next.approveEpochReentry(first) { true }
            val preview = requireNotNull(next.stageEpochReentry(later) { true })
            preview.approved shouldBe false
            preview.through shouldBe 1L
            runCatching { next.approveEpochReentry(first) { true } }.isFailure shouldBe true
            runCatching { next.stageEpochReentry(baseline) { true } }.isFailure shouldBe true
            next.deliveryRevision { true } shouldBe null
            next.state().appliedOperationIds shouldBe emptySet()
            fixture.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "1"
            next.approveEpochReentry(preview) { true }
            next.approveEpochReentry(preview) { true }
            next.activateDelivery(later) { true } shouldBe 1L
            next.epochReentryPreview { true } shouldBe null
            next.state().appliedOperationIds shouldBe setOf("new-only")
            next.outbox() shouldBe emptyList()
            old.outbox() shouldBe listOf(pending)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incompatible epoch review retains old bound rows and pending outbox`(stack: Stack) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        val old = fixture.normalDelivery()
        val (title) = fixture.seed()
        val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/title")
        old.activateDelivery(emptyCut()) { true }
        old.bindEdition(edition, title)
        old.author(DeclareEdition(edition, "Title", "Source"))
        old.author(SetFavorite(edition.id, true))
        val outbox = old.outbox()
        val scope = SyncScope(SCOPE.collectionId, "epoch-2", "new-writer")
        val next = fixture.normalDelivery(scope = scope)
        val cut = emptyCut().copy(lineage = setOf(SCOPE.dataEpoch))
        val preview = requireNotNull(next.stageEpochReentry(cut) { true })
        preview.projectionCompatible shouldBe false
        runCatching { next.approveEpochReentry(preview) { true } }.isFailure shouldBe true
        runCatching { next.activateDelivery(cut) { true } }.isFailure shouldBe true
        fixture.closeConnection()

        SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
            val repository = reopened.normalDelivery(scope = scope)
            repository.epochReentryPreview { true } shouldBe preview
            repository.deliveryRevision { true } shouldBe null
            val foreign = reopened.normalDelivery(scope, account = "foreign-owner")
            runCatching { foreign.epochReentryPreview { true } }.isFailure shouldBe true
            reopened.normalDelivery().outbox() shouldBe outbox
            reopened.scalar("SELECT favorite FROM ${reopened.titleTable} WHERE id = $title") shouldBe "1"
            reopened.scalar("SELECT COUNT(*) FROM sync_delivery_cursor") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `old epoch archival retains exact drafts across reopen`(stack: Stack) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        val old = fixture.normalDelivery()
        old.activateDelivery(emptyCut()) { true }
        val first = old.author(DeclareEdition(EditionKey(SCOPE.collectionId, stack, 1L, "/one"), "One", "Source"))
        val replacement = fixture.normalDelivery(scope = SCOPE.copy(deviceId = "replacement"))
        replacement.activateDelivery(emptyCut()) { true }
        replacement.previewPriorDeliveryArchive { true } shouldBe null

        val newScope = SyncScope(SCOPE.collectionId, "epoch-2", "new-writer")
        var failArchive = true
        val current = fixture.normalDelivery(scope = newScope) { point ->
            if (failArchive && point == PersistencePoint.DELIVERY_ARCHIVE) error("Injected archival failure")
        }
        current.previewPriorDeliveryArchive { true } shouldBe null
        current.activateApprovedEpoch(emptyCut().copy(lineage = setOf(SCOPE.dataEpoch)))
        val stale = requireNotNull(current.previewPriorDeliveryArchive { true })
        val second = old.author(DeclareEdition(EditionKey(SCOPE.collectionId, stack, 1L, "/two"), "Two", "Source"))
        runCatching { current.archivePriorDelivery(stale) { true } }.isFailure shouldBe true
        val selected = requireNotNull(current.previewPriorDeliveryArchive { true })
        selected.drafts shouldBe 2
        runCatching { current.archivePriorDelivery(selected) { true } }.isFailure shouldBe true
        fixture.scalar("SELECT COUNT(*) FROM sync_delivery_archive") shouldBe "0"
        current.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(2, 0, false)
        failArchive = false
        current.archivePriorDelivery(selected) { true }
        current.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(0, 0, false, archivedByDecision = 2)
        current.outbox() shouldBe emptyList()
        old.outbox() shouldBe listOf(first, second)
        fixture.closeConnection()

        SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
            val repository = reopened.normalDelivery(scope = newScope)
            repository.archivePriorDelivery(selected) { true }
            repository.previewPriorDeliveryArchive { true } shouldBe null
            reopened.scalar("SELECT COUNT(*) FROM sync_delivery_archive") shouldBe "2"
            reopened.normalDelivery().outbox() shouldBe listOf(first, second)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incompatible projections and pending controls each prevent archival`(stack: Stack) = runBlocking<Unit> {
        for (protected in listOf(true, false)) {
            SyncSqliteFixture(stack).use { fixture ->
                val old = fixture.normalDelivery()
                old.activateDelivery(emptyCut()) { true }
                val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/title")
                old.author(DeclareEdition(edition, "Title", "Source"))
                val newScope = SyncScope(SCOPE.collectionId, "epoch-2", "new-writer")
                val current = fixture.normalDelivery(scope = newScope)
                current.activateApprovedEpoch(emptyCut().copy(lineage = setOf(SCOPE.dataEpoch)))
                val selected = requireNotNull(current.previewPriorDeliveryArchive { true })
                if (protected) {
                    old.author(ClearHistory(HistoryScope()))
                } else {
                    val (title) = fixture.seed()
                    old.bindEdition(edition, title)
                }
                current.previewPriorDeliveryArchive { true } shouldBe null
                runCatching { current.archivePriorDelivery(selected) { true } }.isFailure shouldBe true
                fixture.scalar("SELECT COUNT(*) FROM sync_delivery_archive") shouldBe "0"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `prior writer review distinguishes exact replay from an unresolved draft without moving its outbox`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val old = fixture.normalDelivery()
            old.activateDelivery(emptyCut()) { true }
            val committed = old.author(DeclareEdition(EditionKey(SCOPE.collectionId, stack, 1L, "/older"), "", ""))
            val draft = old.author(DeclareEdition(EditionKey(SCOPE.collectionId, stack, 1L, "/draft"), "", ""))
            val replacement = fixture.normalDelivery(scope = SCOPE.copy(deviceId = "replacement"))
            replacement.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(2, 0, false)
            replacement.activateDelivery(emptyCut()) { true }
            replacement.applyDelivery(0, 1, listOf(SyncDeliveryRecord(1, committed))) { true }
            replacement.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(1, 1, false)
            replacement.nextPublication { true } shouldBe null
            old.outbox() shouldBe listOf(committed, draft)

            val nextEpoch = fixture.normalDelivery(scope = SyncScope(SCOPE.collectionId, "epoch-2", "next-writer"))
            nextEpoch.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(2, 0, false)
            nextEpoch.activateApprovedEpoch(
                emptyCut().copy(
                    lineage = setOf(SCOPE.dataEpoch),
                    provenance = listOf(SyncDeliveryProvenance(1, committed, committed.hash, false, null)),
                ),
            )
            nextEpoch.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(1, 1, false)
            nextEpoch.state().appliedOperationIds shouldBe emptySet()
            old.outbox() shouldBe listOf(committed, draft)
            val foreign = fixture.normalDelivery(account = "foreign-owner")
            runCatching { foreign.priorDeliveryReview { true } }.isFailure shouldBe true
            runCatching { nextEpoch.priorDeliveryReview { false } }.isFailure shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `replacement bootstrap distinguishes an exact committed draft without manufacturing a receipt`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        val scope = SCOPE.copy(deviceId = "replacement")
        val original = try {
            val old = fixture.normalDelivery()
            old.activateDelivery(emptyCut()) { true }
            val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/committed")
            val committed = old.author(DeclareEdition(edition, "Committed", "Source"))
            val draft = old.author(DeclareEdition(edition.copy(url = "/draft"), "Draft", "Source"))
            val replacement = fixture.normalDelivery(scope = scope)
            val diverged = StoredOperation.create(committed.operation.copy(payload = DeclareEdition(edition, "", "")))
            val cut = emptyCut().copy(snapshotId = "replacement-cut", baseline = 1, through = 1)
            replacement.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(2, 0, false)
            runCatching {
                replacement.activateDelivery(cut.copy(snapshot = listOf(diverged))) { true }
            }.isFailure shouldBe true
            replacement.deliveryRevision { true } shouldBe null
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_snapshot_witness") shouldBe "0"

            val verified = cut.copy(snapshot = listOf(committed))
            replacement.activateDelivery(verified) { true } shouldBe 1L
            replacement.activateDelivery(verified) { true } shouldBe 1L
            replacement.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(1, 1, false)
            replacement.previewPriorDeliveryArchive { true } shouldBe null
            replacement.nextPublication { true } shouldBe null
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
            old.outbox() shouldBe listOf(committed, draft)
            listOf(committed, draft)
        } finally {
            fixture.closeConnection()
        }
        SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
            val current = reopened.normalDelivery(scope = scope)
            current.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(1, 1, false)
            current.previewPriorDeliveryArchive { true } shouldBe null
            reopened.normalDelivery().outbox() shouldBe original
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `process halt rolls back uncommitted application and preserves committed application`(stack: Stack) =
        runBlocking<Unit> {
            for (committed in listOf(false, true)) {
                val directory = Files.createTempDirectory("normal-delivery-crash")
                try {
                    val process = ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        runtimeClasspath(),
                        NormalDeliveryCrashWriter::class.java.name,
                        stack.name,
                        directory.toString(),
                        committed.toString(),
                    ).redirectErrorStream(true).redirectOutput(directory.resolve("child.log").toFile()).start()
                    try {
                        check(process.waitFor(30, TimeUnit.SECONDS)) { "Delivery crash writer timed out" }
                        check(process.exitValue() == 72) { directory.resolve("child.log").toFile().readText() }
                    } finally {
                        process.destroyForcibly()
                    }
                    SyncSqliteFixture(stack, directory, create = false).use { reopened ->
                        val repository = reopened.normalDelivery()
                        repository.deliveryRevision { true } shouldBe if (committed) 2L else 0L
                        reopened.scalar("SELECT COUNT(*) FROM sync_delivery_inbox") shouldBe if (committed) "2" else "0"
                        reopened.scalar("SELECT favorite FROM ${reopened.titleTable}") shouldBe
                            if (committed) "1" else "0"
                        val (_, page) = deliveryPage(stack)
                        repository.applyDelivery(0L, 2L, page) { true } shouldBe 2L
                        reopened.scalar("SELECT COUNT(*) FROM sync_delivery_inbox") shouldBe "2"
                        reopened.scalar("SELECT favorite FROM ${reopened.titleTable}") shouldBe "1"
                        reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                        reopened.scalar("PRAGMA foreign_key_check") shouldBe null
                    }
                } finally {
                    directory.toFile().deleteRecursively()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delivery rolls back inbox projection and checkpoint when its generation changes`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, _) = fixture.seed()
                var current = true
                var invalidateOnCommit = false
                val repository = fixture.normalDelivery { point ->
                    if (invalidateOnCommit && point == PersistencePoint.DELIVERY_CHECKPOINT) current = false
                }
                val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/title")
                val declaration = declaration(edition)
                val favorite = favorite(edition)
                repository.bindEdition(edition, title)
                repository.activateDelivery(emptyCut()) { current } shouldBe 0L
                val page = listOf(SyncDeliveryRecord(1L, declaration), SyncDeliveryRecord(2L, favorite))
                invalidateOnCommit = true
                runCatching { repository.applyDelivery(0L, 2L, page) { current } }.isFailure shouldBe true
                current = true
                invalidateOnCommit = false
                repository.deliveryRevision { current } shouldBe 0L
                repository.state().appliedOperationIds shouldBe emptySet()
                fixture.scalar("SELECT COUNT(*) FROM sync_delivery_inbox") shouldBe "0"
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "0"

                repository.applyDelivery(0L, 2L, page) { current } shouldBe 2L
                repository.deliveryRevision { current } shouldBe 2L
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "1"
                fixture.scalar("SELECT COUNT(*) FROM sync_delivery_inbox") shouldBe "2"
                repository.applyDelivery(0L, 2L, page) { current } shouldBe 2L
                repository.outbox() shouldBe emptyList()

                val changed = favorite(edition, value = false)
                val wrongPage = listOf(SyncDeliveryRecord(1L, declaration), SyncDeliveryRecord(2L, changed))
                runCatching { repository.applyDelivery(0L, 2L, wrongPage) { current } }.isFailure shouldBe true
                fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `inherited public activity persists evidence without adding content events`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.normalDelivery()
            val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/inherited-title")
            val stored = StoredOperation.create(
                Operation(
                    SCOPE.collectionId,
                    stack,
                    "old-epoch",
                    "old-writer",
                    1L,
                    "inherited-activity",
                    ImportDecision(
                        "a".repeat(64),
                        "legacy-activity",
                        emptySet(),
                        activity = RecordActivity(
                            "activity",
                            ItemKey(edition.id, "/item"),
                            CycleRef("title-cycle", "item-cycle"),
                            1_700_000_000_000L,
                            0,
                            emptySet(),
                            "Synthetic title",
                            "Synthetic item",
                        ),
                    ),
                    origin = Origin.IMPORT,
                ),
            )
            val evidence = SyncDeliveryProvenance(1L, stored, stored.hash, control = false, outcome = null)
            val cut = emptyCut().copy(lineage = setOf("old-epoch"), provenance = listOf(evidence))
            val mismatched = cut.copy(provenance = listOf(evidence.copy(originalHash = "b".repeat(64))))
            runCatching { repository.activateDelivery(mismatched) { true } }.isFailure shouldBe true
            repository.deliveryRevision { true } shouldBe null

            repository.activateDelivery(cut) { true } shouldBe 0L
            fixture.scalar("SELECT original_hash FROM sync_delivery_provenance") shouldBe stored.hash
            fixture.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            repository.state().appliedOperationIds shouldBe emptySet()
            repository.outbox() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `snapshot replay persists one checkpoint and rejects foreign owner and writer namespace reuse`(stack: Stack) =
        runBlocking<Unit> {
            val fixture = SyncSqliteFixture(stack)
            val (title, _) = fixture.seed()
            val repository = fixture.normalDelivery()
            val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/title")
            repository.bindEdition(edition, title)
            val cut = SyncDeliveryCut(
                "snapshot-1",
                "c".repeat(64),
                1L,
                2L,
                listOf(declaration(edition)),
                emptyList(),
                listOf(SyncDeliveryRecord(2L, favorite(edition))),
            )
            repository.activateDelivery(cut) { true } shouldBe 2L
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "1"
            fixture.closeConnection()

            SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
                val same = reopened.normalDelivery()
                same.deliveryRevision { true } shouldBe 2L
                same.activateDelivery(cut) { true } shouldBe 2L
                val differentWriter = reopened.normalDelivery(scope = SCOPE.copy(deviceId = "new-writer"))
                differentWriter.deliveryRevision { true } shouldBe null
                differentWriter.nextPublication { true } shouldBe null
                val foreign = reopened.normalDelivery(account = "another-owner")
                runCatching { foreign.activateDelivery(cut) { true } }.isFailure shouldBe true
                runCatching { foreign.deliveryRevision { true } }.isFailure shouldBe true
                val epoch = reopened.normalDelivery(scope = SCOPE.copy(dataEpoch = "new-epoch"))
                runCatching { epoch.activateDelivery(emptyCut()) { true } }.isFailure shouldBe true
                reopened.scalar("SELECT COUNT(*) FROM sync_delivery_cursor") shouldBe "1"
                reopened.scalar("SELECT favorite FROM ${reopened.titleTable} WHERE id = $title") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed receipt commit preserves outbox and reopen stores exact bytes once`(stack: Stack) =
        runBlocking<Unit> {
            val fixture = SyncSqliteFixture(stack)
            var failReceipt = true
            val repository = fixture.normalDelivery { point ->
                if (failReceipt && point == PersistencePoint.ACK) error("injected receipt failure")
            }
            val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/title")
            val declaration = repository.author(DeclareEdition(edition, "Title", "Source"))
            val proof = """{ "receipt": "exact" }""".toByteArray()
            repository.nextPublication { true } shouldBe null
            repository.activateDelivery(emptyCut()) { true } shouldBe 0L
            repository.nextPublication { true } shouldBe declaration
            runCatching { repository.confirmPublication(declaration, proof) { true } }.isFailure shouldBe true
            repository.nextPublication { true } shouldBe declaration
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
            failReceipt = false
            fixture.closeConnection()

            SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
                val same = reopened.normalDelivery()
                same.nextPublication { true } shouldBe declaration
                same.confirmPublication(declaration, proof) { true }
                same.confirmPublication(declaration, proof) { true }
                same.outbox() shouldBe emptyList()
                val changed = proof.toString(Charsets.UTF_8).replace(" ", "").toByteArray()
                runCatching { same.confirmPublication(declaration, changed) { true } }.isFailure shouldBe true
                reopened.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "1"
                reopened.scalar("SELECT CAST(authority_receipt AS TEXT) FROM sync_delivery_receipt") shouldBe
                    proof.toString(Charsets.UTF_8)
                reopened.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `batched receipt failures roll back every confirmation and preserve exact retry bytes`(stack: Stack) =
        runBlocking<Unit> {
            for (failureAt in listOf(2, 3)) {
                SyncSqliteFixture(stack).use { fixture ->
                    var acknowledgements = 0
                    var fail = true
                    val repository = fixture.normalDelivery { point ->
                        if (point == PersistencePoint.ACK && ++acknowledgements == failureAt && fail) {
                            error("injected batch receipt failure")
                        }
                    }
                    repository.activateDelivery(emptyCut()) { true }
                    val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/batch-receipts")
                    val (localId) = fixture.seed(url = edition.url)
                    repository.bindEdition(edition, localId)
                    val operations = listOf(
                        repository.author(DeclareEdition(edition, "Title", "Source")),
                        repository.author(SetFavorite(edition.id, true)),
                        repository.author(SetFavorite(edition.id, false)),
                    )
                    val receipts = operations.mapIndexed { index, operation ->
                        operation to """{ "receipt": "$index" }""".toByteArray()
                    }
                    val queued = repository.outbox()
                    runCatching { repository.confirmPublications(receipts) { true } }.isFailure shouldBe true
                    repository.outbox() shouldBe queued
                    fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
                    fail = false
                    repository.confirmPublications(receipts) { true }
                    repository.confirmPublications(receipts) { true }
                    repository.outbox() shouldBe emptyList()
                    fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "3"
                    val changed = receipts.mapIndexed { index, pair ->
                        if (index == 1) pair.first to "changed".toByteArray() else pair
                    }
                    runCatching { repository.confirmPublications(changed) { true } }.isFailure shouldBe true
                    fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "3"
                    repository.confirmPublications(receipts) { true }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `batch confirmation cannot partially acknowledge a foreign scope or a held publication`(stack: Stack) =
        runBlocking<Unit> {
            for (held in listOf(false, true)) {
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.normalDelivery()
                    repository.activateDelivery(emptyCut()) { true }
                    val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/batch-guard")
                    val (localId) = fixture.seed(url = edition.url)
                    repository.bindEdition(edition, localId)
                    val declaration = repository.author(DeclareEdition(edition, "Title", "Source"))
                    val second = repository.author(SetFavorite(edition.id, true))
                    if (held) {
                        when (stack) {
                            Stack.MANGA -> requireNotNull(fixture.mangaHandler).await(true) {
                                syncQueries.suppressOutbox(
                                    SCOPE.collectionId,
                                    SCOPE.dataEpoch,
                                    second.operation.operationId,
                                )
                            }
                            Stack.ANIME -> requireNotNull(fixture.animeHandler).await(true) {
                                syncQueries.suppressOutbox(
                                    SCOPE.collectionId,
                                    SCOPE.dataEpoch,
                                    second.operation.operationId,
                                )
                            }
                        }
                    }
                    val offered = if (held) {
                        second
                    } else {
                        StoredOperation.create(
                            second.operation.copy(dataEpoch = "foreign-epoch"),
                        )
                    }
                    val queued = repository.outbox()
                    runCatching {
                        repository.confirmPublications(
                            listOf(declaration to "first".toByteArray(), offered to "second".toByteArray()),
                        ) { true }
                    }.isFailure shouldBe true
                    repository.outbox() shouldBe queued
                    fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
                    fixture.scalar("SELECT COUNT(*) FROM sync_outbox WHERE suppressed = 1") shouldBe
                        if (held) "1" else "0"
                }
            }
        }

    private fun runtimeClasspath(): String {
        val entries = System.getProperty("java.class.path").split(File.pathSeparator).toMutableSet()
        var loader: ClassLoader? = javaClass.classLoader
        while (loader != null) {
            if (loader is URLClassLoader) entries += loader.urLs.map { Path.of(it.toURI()).toString() }
            loader = loader.parent
        }
        return entries.joinToString(File.pathSeparator)
    }
}

object NormalDeliveryCrashWriter {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val stack = Stack.valueOf(args[0])
        val committed = args[2].toBooleanStrict()
        val fixture = SyncSqliteFixture(stack, Path.of(args[1]))
        val (title) = fixture.seed()
        val (edition, page) = deliveryPage(stack)
        val repository = fixture.normalDelivery()
        repository.bindEdition(edition, title)
        repository.activateDelivery(emptyCut()) { true }
        val crashRepository = fixture.normalDelivery { point ->
            if (!committed && point == PersistencePoint.DELIVERY_CHECKPOINT) Runtime.getRuntime().halt(72)
        }
        crashRepository.applyDelivery(0L, 2L, page) { true }
        Runtime.getRuntime().halt(72)
    }
}

private fun deliveryPage(stack: Stack): Pair<EditionKey, List<SyncDeliveryRecord>> {
    val edition = EditionKey(SCOPE.collectionId, stack, 1L, "/title")
    return edition to listOf(SyncDeliveryRecord(1L, declaration(edition)), SyncDeliveryRecord(2L, favorite(edition)))
}

private fun SyncSqliteFixture.normalDelivery(
    scope: SyncScope = SCOPE,
    account: String = "owner",
    failpoint: (PersistencePoint) -> Unit = {},
): SyncDeliveryPersistence = when (stack) {
    Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, failpoint, account)
    Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, failpoint, account)
}

private fun emptyCut() =
    SyncDeliveryCut("snapshot-0", "0".repeat(64), 0L, 0L, emptyList(), emptyList(), emptyList())

private suspend fun SyncDeliveryPersistence.activateApprovedEpoch(cut: SyncDeliveryCut) {
    val preview = requireNotNull(stageEpochReentry(cut) { true })
    approveEpochReentry(preview) { true }
    activateDelivery(cut) { true }
}

private fun declaration(edition: EditionKey) = StoredOperation.create(
    Operation(
        SCOPE.collectionId,
        edition.stack,
        SCOPE.dataEpoch,
        "remote",
        1,
        "declaration",
        DeclareEdition(edition, "Title", "Source"),
    ),
)

private fun favorite(edition: EditionKey, value: Boolean = true) = StoredOperation.create(
    Operation(
        SCOPE.collectionId,
        edition.stack,
        SCOPE.dataEpoch,
        "remote",
        2,
        "favorite",
        SetFavorite(edition.id, value),
        context = mapOf("remote" to 1L),
    ),
)

private val SCOPE = SyncScope("collection", "epoch", "writer")
