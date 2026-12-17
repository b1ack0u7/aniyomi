package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ActivityValidation
import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncPriorDeliveryReview
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncWire
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class PrivacyDeliveryIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `prior review reports the protected hold without private payloads`(stack: Stack) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val old = fixture.controlledRepository(authority) as SyncDeliveryPersistence
                old.activateDelivery(
                    SyncDeliveryCut("snapshot-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
                ) { true }
                val keys = fixture.prepare(old)
                val activity = old.author(keys.activity("history"), operationId = "history")
                old.author(ClearHistory(HistoryScope()), operationId = "barrier")
                old.privacyHeld().single().operationId shouldBe activity.operation.operationId
                val replacement = fixture.controlledRepository(authority, "replacement") as SyncDeliveryPersistence
                replacement.priorDeliveryReview { true } shouldBe SyncPriorDeliveryReview(2, 0, true)
                fixture.scalar("SELECT length(original_bytes) FROM sync_outbox WHERE operation_id = 'history'") shouldBe
                    "0"
                old.privacyHeld().single().operationId shouldBe activity.operation.operationId
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `authenticated pull suppresses a committed own operation without a prepared control`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { first ->
                    SyncSqliteFixture(stack).use { second ->
                        val origin = first.controlledRepository(authority) as SyncDeliveryPersistence
                        val peer = second.controlledRepository(authority, "tablet")
                        val keys = first.prepare(origin)
                        authority.enroll("account", phone, stack)
                        authority.enroll("account", tablet, stack)
                        val declarationRecords = origin.outbox().mapIndexed { i, op ->
                            requireNotNull(authority.publish("account", "phone", op.bytes()))
                            peer.receive(op.bytes())
                            SyncDeliveryRecord(i + 1L, op)
                        }
                        origin.activateDelivery(
                            SyncDeliveryCut("snapshot-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
                        ) { true }
                        origin.applyDelivery(0, 2, declarationRecords) { true }
                        val activity = origin.author(keys.activity("own-committed"), operationId = "own-committed")
                        requireNotNull(authority.publish("account", "phone", activity.bytes()))
                        peer.receive(activity.bytes())
                        val barrier = peer.author(ClearHistory(HistoryScope()), operationId = "foreign-clear")
                        requireNotNull(authority.publish("account", "tablet", barrier.bytes()))
                        val operation = activity.operation
                        val payload = operation.payload as RecordActivity
                        val validation =
                            ActivityValidation(payload.cycle, payload.checkpoint, payload.observedBarriers, null)
                        val marker = StoredOperation.create(
                            operation.copy(
                                payload = RedactedActivity(
                                    operation.operationId, activity.hash, operation.dot, payload.activityId,
                                    null, null, null, payload.item.editionId, payload.item.id, false,
                                    payload.item.urlHash, validation,
                                ),
                            ),
                        )
                        val request = PrivacyControlRequest.create("account", marker, barrier)
                        val privacy = SyncDeliveryPrivacy(request, authority.reconcile("account", "phone", request))
                        privacy.receipt.outcome shouldBe PrivacyControlOutcome.SUPPRESSED
                        origin.privacyControls() shouldBe emptyList()
                        runCatching { origin.reconcileDeliveryPrivacy(privacy) { true } }.isFailure shouldBe true
                        origin.applyDelivery(
                            2,
                            3,
                            listOf(SyncDeliveryRecord(3, marker, activity.hash, privacy)),
                        ) { true } shouldBe 3L
                        origin.privacyReceipts().single() shouldBe privacy.receipt
                        origin.state().history.eligibleActivities shouldBe emptyMap()
                        first.scalar("SELECT COUNT(*) FROM ${first.historyTable}") shouldBe "0"
                        origin.outbox().any { it.operation.operationId == operation.operationId } shouldBe false
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `never published activity is cancelled and later progress survives reversed durable delivery`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    val receiver = SyncSqliteFixture(stack)
                    var reopenedReceiver: SyncSqliteFixture? = null
                    try {
                        val source = sender.controlledRepository(authority)
                        val destination = receiver.controlledRepository(authority, "tablet")
                        val keys = sender.prepare(source)
                        val (receiverTitle, receiverItem) = receiver.seed()
                        destination.bindEdition(keys.edition, receiverTitle)
                        destination.bindItem(keys.item, receiverItem)
                        authority.enroll("account", phone, stack)
                        authority.enroll("account", tablet, stack)
                        val activity = source.author(keys.activity("private-session"), operationId = "held")
                        source.author(ClearHistory(HistoryScope()), operationId = "barrier")
                        val progress = source.author(keys.advance(83), operationId = "later-progress")
                        source.outbox().map { it.operation.operationId }.contains("held") shouldBe false
                        val request = source.preparePrivacyControls().single()
                        request.bytes().toString(Charsets.UTF_8).contains("Secret activity") shouldBe false
                        val initialBytes = sender.scalar(
                            "SELECT hex(original_bytes) FROM sync_outbox WHERE operation_id='held'",
                        )
                        initialBytes shouldBe ""
                        source.outbox().filter { it.operation.sequence < activity.operation.sequence }.forEach {
                            source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                        }
                        val receipt = authority.reconcile("account", "phone", request)
                        receipt.outcome shouldBe PrivacyControlOutcome.CANCELLED
                        source.reconcilePrivacy(request, receipt)
                        sender.scalar("SELECT count(*) FROM sync_outbox WHERE operation_id='held'") shouldBe "0"
                        source.privacyHeld() shouldBe emptyList()
                        source.outbox().forEach {
                            source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                        }
                        authority.publishedAttempts.any { it.contentEquals(activity.bytes()) } shouldBe false
                        val received = authority.downloads(tablet, stack).reversed()
                        received.forEach { destination.receive(it.bytes()) }
                        destination.checkpoints()["phone"] shouldBe 2L
                        destination.reconcilePrivacy(request, receipt)
                        destination.reconcilePrivacy(request, receipt)
                        received.forEach { destination.receive(it.bytes()) }
                        destination.checkpoints()["phone"] shouldBe progress.operation.sequence
                        receiver.scalar("SELECT ${receiver.progressColumn} FROM ${receiver.itemTable}") shouldBe "83"
                        receiver.scalar("SELECT count(*) FROM ${receiver.historyTable}") shouldBe "0"
                        destination.state().history.eligibleActivities shouldBe emptyMap()
                        receiver.scalar(
                            "SELECT count(*) FROM sync_event WHERE CAST(projection_bytes AS TEXT) LIKE '%Secret activity%'",
                        ) shouldBe
                            "0"
                        authority.snapshotText(phone, stack).contains("Secret activity") shouldBe false
                        runCatching { authority.publish("account", "phone", activity.bytes()) }.isFailure shouldBe true
                        destination.receive(activity.bytes())
                        destination.state().history.eligibleActivities shouldBe emptyMap()
                        destination.outbox() shouldBe emptyList()
                        receiver.closeConnection()
                        val reopened = SyncSqliteFixture(stack, receiver.directory, create = false)
                        reopenedReceiver = reopened
                        val recovered = reopened.controlledRepository(authority, "tablet")
                        recovered.checkpoints()["phone"] shouldBe progress.operation.sequence
                        reopened.scalar("SELECT ${reopened.progressColumn} FROM ${reopened.itemTable}") shouldBe "83"
                        reopened.scalar("SELECT count(*) FROM ${reopened.historyTable}") shouldBe "0"
                        recovered.privacyControls().single().bytes().contentEquals(request.bytes()) shouldBe true
                        recovered.privacyReceipts().single() shouldBe receipt
                        recovered.receive(activity.bytes())
                        recovered.reconcilePrivacy(request, receipt)
                        recovered.state().history.eligibleActivities shouldBe emptyMap()
                        recovered.checkpoints()["phone"] shouldBe progress.operation.sequence
                    } finally {
                        (reopenedReceiver ?: receiver).close()
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `lost publication ACK becomes suppression and lost terminal response is replayed after authority reopen`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            val authority = ControlledPrivacyAuthority()
            val authorityPath = authority.path
            val sender = SyncSqliteFixture(stack)
            val senderPath = sender.directory
            val source = sender.controlledRepository(authority)
            val keys = sender.prepare(source)
            authority.enroll("account", phone, stack)
            source.outbox().forEach {
                source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
            }
            val activity = source.author(keys.activity("committed-before-clear"), operationId = "lost-ack")
            requireNotNull(authority.publish("account", "phone", activity.bytes()))
            source.author(ClearHistory(HistoryScope(keys.edition.id)), operationId = "clear-lost-ack")
            val bookmark = source.author(
                SetBookmark(keys.edition.id, keys.item.id, true),
                operationId = "later-bookmark",
            )
            val request = source.preparePrivacyControls().single()
            val lost = authority.reconcile("account", "phone", request)
            lost.outcome shouldBe PrivacyControlOutcome.SUPPRESSED
            source.privacyHeld().single().hash shouldBe activity.hash
            sender.closeConnection()
            authority.close()
            ControlledPrivacyAuthority(authorityPath).use { recoveredAuthority ->
                SyncSqliteFixture(stack, senderPath, create = false).use { recoveredSender ->
                    val recovered = recoveredSender.controlledRepository(recoveredAuthority)
                    recovered.privacyControls().single().bytes().contentEquals(request.bytes()) shouldBe true
                    val replay = recoveredAuthority.reconcile("account", "phone", recovered.privacyControls().single())
                    replay.bytes().contentEquals(lost.bytes()) shouldBe true
                    recovered.reconcilePrivacy(request, replay)
                    recovered.reconcilePrivacy(request, replay)
                    recovered.privacyReceipts().single() shouldBe replay
                    recovered.outbox().forEach {
                        recovered.acknowledge(
                            requireNotNull(recoveredAuthority.publish("account", "phone", it.bytes())),
                        )
                    }
                    recovered.outbox() shouldBe emptyList()
                    SyncSqliteFixture(stack).use { receiver ->
                        val target = receiver.controlledRepository(recoveredAuthority, "tablet")
                        recoveredAuthority.downloads(tablet, stack).reversed().forEach { target.receive(it.bytes()) }
                        recoveredAuthority.controls().forEach { (control, receipt) ->
                            target.reconcilePrivacy(control, receipt)
                        }
                        target.checkpoints()["phone"] shouldBe bookmark.operation.sequence
                        target.state().history.eligibleActivities shouldBe emptyMap()
                        recoveredAuthority.snapshotText(phone, stack).contains("Secret activity") shouldBe false
                        runCatching {
                            recoveredAuthority.publish("account", "phone", activity.bytes())
                        }.isFailure shouldBe
                            true
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `post ACK suppression still creates technical reconciliation without an outbox row`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { sender ->
                val source = sender.controlledRepository(authority)
                val keys = sender.prepare(source)
                authority.enroll("account", phone, stack)
                val activity = source.author(keys.activity("acked"), operationId = "acked-history")
                source.outbox().forEach {
                    source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                }
                source.author(ClearHistory(HistoryScope(keys.edition.id, keys.item.id)), operationId = "clear-acked")
                source.privacyHeld() shouldBe emptyList()
                val request = source.preparePrivacyControls().single()
                (request.marker.operation.payload as aniyomi.domain.sync.causal.RedactedActivity).originalHash shouldBe
                    activity.hash
                val receipt = authority.reconcile("account", "phone", request)
                receipt.outcome shouldBe PrivacyControlOutcome.SUPPRESSED
                source.reconcilePrivacy(request, receipt)
                source.preparePrivacyControls().map { it.digest } shouldBe listOf(request.digest)
                authority.snapshotText(phone, stack).contains("Secret activity") shouldBe false
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `consecutive checkpoints and interleaved progress reconcile without fabricating predecessor knowledge`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    SyncSqliteFixture(stack).use { receiver ->
                        val source = sender.controlledRepository(authority)
                        val destination = receiver.controlledRepository(authority, "tablet")
                        val keys = sender.prepare(source)
                        authority.enroll("account", phone, stack)
                        val start = source.author(keys.activity("session"), operationId = "session-start")
                        source.author(
                            keys.activity("session").copy(checkpoint = 1, startOperationId = "session-start"),
                            operationId = "session-checkpoint",
                        )
                        source.author(keys.advance(41), operationId = "interleaved-progress")
                        source.author(keys.activity("other-session"), operationId = "other-start")
                        source.author(ClearHistory(HistoryScope()), operationId = "clear-many")
                        val later = source.author(keys.advance(96), operationId = "later-96")
                        val controls = source.preparePrivacyControls().sortedBy { it.marker.operation.sequence }
                        controls.size shouldBe 3
                        source.outbox().filter { it.operation.sequence < start.operation.sequence }.forEach {
                            source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                        }
                        val receipts = controls.map { control ->
                            control to
                                authority.reconcile("account", "phone", control)
                        }
                        source.outbox().forEach { authority.publish("account", "phone", it.bytes()) }
                        receipts.reversed().forEach { (control, receipt) ->
                            destination.reconcilePrivacy(control, receipt)
                        }
                        destination.checkpoints()["phone"] shouldBe null
                        authority.downloads(tablet, stack).reversed().forEach { destination.receive(it.bytes()) }
                        destination.checkpoints()["phone"] shouldBe later.operation.sequence
                        destination.state().history.eligibleActivities shouldBe emptyMap()
                        receipts.forEach { (control, receipt) -> source.reconcilePrivacy(control, receipt) }
                        source.privacyHeld() shouldBe emptyList()
                        sender.scalar("SELECT count(*) FROM sync_outbox WHERE suppressed=1") shouldBe "0"
                        receiver.scalar("SELECT count(*) FROM ${receiver.historyTable}") shouldBe "0"
                        source.state().pendingOperationIds shouldBe emptySet()
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent foreign deletion requires authenticated barrier and preserves later local advances`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { sender ->
                SyncSqliteFixture(stack).use { peer ->
                    val source = sender.controlledRepository(authority)
                    val other = peer.controlledRepository(authority, "tablet")
                    val keys = sender.prepare(source)
                    authority.enroll("account", phone, stack)
                    authority.enroll("account", tablet, stack)
                    source.outbox().forEach {
                        authority.publish("account", "phone", it.bytes())
                        other.receive(it.bytes())
                    }
                    val hidden = source.author(keys.activity("offline"), operationId = "offline-held")
                    val barrier = other.author(ClearHistory(HistoryScope()), operationId = "tablet-clear")
                    source.receive(barrier.bytes())
                    val progress = source.author(keys.advance(67), operationId = "after-foreign-clear")
                    val request = source.preparePrivacyControls().single()
                    runCatching { authority.reconcile("account", "phone", request) }.isFailure shouldBe true
                    requireNotNull(authority.publish("account", "tablet", barrier.bytes()))
                    val receipt = authority.reconcile("account", "phone", request)
                    source.reconcilePrivacy(request, receipt)
                    source.outbox().forEach { authority.publish("account", "phone", it.bytes()) }
                    other.reconcilePrivacy(request, receipt)
                    authority.downloads(tablet, stack).forEach { other.receive(it.bytes()) }
                    other.checkpoints()["phone"] shouldBe progress.operation.sequence
                    other.state().history.eligibleActivities shouldBe emptyMap()
                    authority.publishedAttempts.any { it.contentEquals(hidden.bytes()) } shouldBe false
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `forged receipt and principal stream swaps leave held bytes prefix and later progress intact`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { sender ->
                val source = sender.controlledRepository(authority)
                val keys = sender.prepare(source)
                authority.enroll("account", phone, stack)
                source.author(keys.activity("held-negative"), operationId = "held-negative")
                source.author(ClearHistory(HistoryScope()), operationId = "clear-negative")
                source.author(keys.advance(74), operationId = "advance-negative")
                val request = source.preparePrivacyControls().single()
                val receipt = authority.reconcile("account", "phone", request)
                val before = sender.scalar(
                    "SELECT hex(original_bytes) FROM sync_outbox WHERE operation_id='held-negative'",
                )
                val checkpoints = source.checkpoints()
                val invalid = listOf(
                    receipt.copy(proof = "forged"),
                    receipt.copy(authorityId = "impostor"),
                    receipt.copy(accountId = "other-account"),
                    receipt.copy(requestDigest = "0".repeat(64)),
                    receipt.copy(outcome = PrivacyControlOutcome.SUPPRESSED),
                )
                invalid.forEach { forged ->
                    runCatching { source.reconcilePrivacy(request, forged) }.isFailure shouldBe true
                    sender.scalar(
                        "SELECT hex(original_bytes) FROM sync_outbox WHERE operation_id='held-negative'",
                    ) shouldBe
                        before
                    source.checkpoints() shouldBe checkpoints
                    source.privacyReceipts() shouldBe emptyList()
                }
                runCatching { authority.reconcile("other-account", "phone", request) }.isFailure shouldBe true
                runCatching { authority.reconcile("account", "tablet", request) }.isFailure shouldBe true
                val altered = PrivacyControlRequest.create(
                    "account",
                    StoredOperation.create(
                        request.marker.operation.copy(origin = aniyomi.domain.sync.causal.Origin.REMOTE),
                    ),
                    request.barrier,
                )
                runCatching { source.reconcilePrivacy(altered, receipt) }.isFailure shouldBe true
                source.reconcilePrivacy(request, receipt)
                source.privacyHeld() shouldBe emptyList()
                sender.scalar("SELECT ${sender.progressColumn} FROM ${sender.itemTable}") shouldBe "74"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `in flight publication races cancellation into one immutable terminal outcome`(
        stack: Stack,
    ) = runBlocking<Unit> {
        repeat(4) {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    val source = sender.controlledRepository(authority)
                    val keys = sender.prepare(source)
                    authority.enroll("account", phone, stack)
                    source.outbox().forEach {
                        source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                    }
                    val activity = source.author(keys.activity("in-flight"), operationId = "in-flight")
                    val inFlightBytes = source.outbox().single().bytes()
                    source.author(ClearHistory(HistoryScope()), operationId = "clear-in-flight")
                    val request = source.preparePrivacyControls().single()
                    val gate = java.util.concurrent.CountDownLatch(1)
                    val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
                    try {
                        val publication = executor.submit<Boolean> {
                            gate.await()
                            runCatching { authority.publish("account", "phone", inFlightBytes) }.isSuccess
                        }
                        val cancellation = executor.submit<aniyomi.domain.sync.causal.PrivacyControlReceipt> {
                            gate.await()
                            authority.reconcile("account", "phone", request)
                        }
                        gate.countDown()
                        val receipt = cancellation.get(10, java.util.concurrent.TimeUnit.SECONDS)
                        val committedOriginal = publication.get(10, java.util.concurrent.TimeUnit.SECONDS)
                        receipt.outcome shouldBe
                            if (committedOriginal) PrivacyControlOutcome.SUPPRESSED else PrivacyControlOutcome.CANCELLED
                        authority.reconcile("account", "phone", request) shouldBe receipt
                        authority.controls().size shouldBe 1
                        source.reconcilePrivacy(request, receipt)
                        authority.snapshotText(phone, stack).contains("Secret activity") shouldBe false
                        runCatching { authority.publish("account", "phone", activity.bytes()) }.isFailure shouldBe true
                        source.privacyHeld() shouldBe emptyList()
                    } finally {
                        executor.shutdownNow()
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicitly recovered import is suppressed only by the later unknown barrier and keeps import proof`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    SyncSqliteFixture(stack).use { receiver ->
                        val source = sender.controlledRepository(authority)
                        val destination = receiver.controlledRepository(authority, "tablet")
                        val keys = sender.prepare(source)
                        authority.enroll("account", phone, stack)
                        source.author(ClearHistory(HistoryScope()), operationId = "a-known-barrier")
                        val recovered = ImportDecision(
                            "a".repeat(64),
                            "recover-decision",
                            setOf("a-known-barrier"),
                            recoverHistory = true,
                            activity = keys.activity("recovered-session"),
                        )
                        val imported = source.author(
                            recovered,
                            basis = setOf("a-known-barrier"),
                            origin = Origin.IMPORT,
                            operationId = "imported-history",
                        )
                        source.state().history.eligibleActivities.keys shouldBe setOf("recovered-session")
                        source.author(ClearHistory(HistoryScope()), operationId = "z-later-barrier")
                        val request = source.preparePrivacyControls().single()
                        request.barrier.operation.operationId shouldBe "z-later-barrier"
                        val marker = request.marker.operation.payload as RedactedActivity
                        marker.importSourceId shouldBe "a".repeat(64)
                        marker.decisionId shouldBe "recover-decision"
                        marker.decisionHash shouldBe SyncWire.payloadHash(recovered)
                        marker.originalHash shouldBe imported.hash
                        source.outbox().filter { it.operation.sequence < imported.operation.sequence }.forEach {
                            source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                        }
                        val receipt = authority.reconcile("account", "phone", request)
                        source.reconcilePrivacy(request, receipt)
                        source.outbox().forEach { authority.publish("account", "phone", it.bytes()) }
                        destination.reconcilePrivacy(request, receipt)
                        authority.downloads(tablet, stack).forEach { destination.receive(it.bytes()) }
                        destination.checkpoints()["phone"] shouldBe 5L
                        destination.state().history.eligibleActivities shouldBe emptyMap()
                        val receiverMarker = receiver.scalar(
                            "SELECT CAST(projection_bytes AS TEXT) FROM sync_event WHERE operation_id='imported-history'",
                        )!!
                        receiverMarker.contains("recover-decision") shouldBe true
                        receiverMarker.contains("Secret activity") shouldBe false
                        destination.receive(imported.bytes())
                        destination.state().history.eligibleActivities shouldBe emptyMap()
                        destination.outbox() shouldBe emptyList()
                    }
                }
            }
        }

    private val phone get() = SyncScope("collection", "epoch", "phone")
    private val tablet get() = SyncScope("collection", "epoch", "tablet")
}

internal fun SyncSqliteFixture.controlledRepository(
    authority: ControlledPrivacyAuthority,
    device: String = "phone",
    account: String = "account",
    failpoint: (PersistencePoint) -> Unit = {},
    verifier: PrivacyReceiptVerifier = authority.verifier(account),
): SyncPersistence = if (stack == Stack.MANGA) {
    MangaSyncRepository(
        requireNotNull(mangaHandler),
        SyncScope("collection", "epoch", device),
        failpoint,
        account,
        verifier,
    )
} else {
    AnimeSyncRepository(
        requireNotNull(animeHandler),
        SyncScope("collection", "epoch", device),
        failpoint,
        account,
        verifier,
    )
}

internal suspend fun SyncSqliteFixture.prepare(repository: SyncPersistence): PrivacyKeys {
    val (title, child) = seed()
    val edition = EditionKey("collection", stack, 1, "/title")
    val item = ItemKey(edition.id, "/item")
    repository.bindEdition(edition, title)
    repository.bindItem(item, child)
    repository.author(DeclareEdition(edition, "Title", "Source"), operationId = "declare-title")
    repository.author(DeclareItem(item, "Item"), operationId = "declare-item")
    return PrivacyKeys(stack, edition, item)
}

internal data class PrivacyKeys(val stack: Stack, val edition: EditionKey, val item: ItemKey) {
    val cycle: CycleRef get() {
        val titleCycle = ProgressCycles.editionRoot("collection", stack, edition.id)
        return CycleRef(titleCycle, ProgressCycles.itemRoot(titleCycle, item.id))
    }
    fun advance(value: Long) = Advance(
        edition.id,
        item.id,
        cycle,
        if (stack == Stack.MANGA) Position.Pages(value) else Position.Milliseconds(value),
        ProgressCycles.forwardBranch(cycle),
    )
    fun activity(
        id: String,
    ) = RecordActivity(id, item, cycle, 12345, 0, emptySet(), "Secret activity title", "Secret activity item")
}
