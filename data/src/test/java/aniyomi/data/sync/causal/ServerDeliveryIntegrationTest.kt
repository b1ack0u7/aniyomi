package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ActivityValidation
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.v3.AuthenticatedServerChannel
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import aniyomi.domain.sync.v3.ServerScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ServerDeliveryIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `authenticated confirmation commits durable outbox once and survives identical retry`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.serverRepository()
                repository.activateDelivery(emptyCut()) { true }
                val operation = repository.author(ClearHistory(HistoryScope()), operationId = "clear")
                val scope = ServerScope("production", "recovery-1", "scope", "epoch", stack, 0, "collection")
                val channel = AuthenticatedServerChannel(
                    "https://sync.example.org",
                    "production",
                    "recovery-1",
                    "owner",
                ) {
                    true
                }
                val confirmation = channel.accept(
                    scope, scope, operation, "clear", "phone", operation.operation.sequence, operation.hash, 1,
                    "commit",
                )
                repository.confirmServerPublications(listOf(operation to confirmation)) { true }
                repository.confirmServerPublications(listOf(operation to confirmation)) { true }
                repository.outbox() shouldBe emptyList()
                repository.publicationsConfirmedThrough(operation.operation.sequence) { true } shouldBe true
                fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "1"
                val changed = channel.accept(
                    scope, scope, operation, "clear", "phone", operation.operation.sequence, operation.hash, 1,
                    "changed",
                )
                runCatching {
                    repository.confirmServerPublications(listOf(operation to changed)) { true }
                }.isFailure shouldBe true
                fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `owner fence closes after HTTP response and rolls back SQLite publication`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.serverRepository()
            repository.activateDelivery(emptyCut()) { true }
            val operation = repository.author(ClearHistory(HistoryScope()), operationId = "clear")
            val scope = ServerScope("production", "recovery-1", "scope", "epoch", stack, 0, "collection")
            var current = true
            val channel = AuthenticatedServerChannel("https://sync.example.org", "production", "recovery-1", "owner") {
                current
            }
            val confirmation = channel.accept(
                scope, scope, operation, "clear", "phone", operation.operation.sequence, operation.hash, 1, "commit",
            )
            current = false
            runCatching {
                repository.confirmServerPublications(listOf(operation to confirmation)) { true }
            }.isFailure shouldBe true
            repository.outbox() shouldBe listOf(operation)
            fixture.scalar("SELECT COUNT(*) FROM sync_delivery_receipt") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `trusted privacy snapshot uses authenticated capability and rejects its backup bytes as proof`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    SyncSqliteFixture(stack).use { receiver ->
                        SyncSqliteFixture(stack).use { untrusted ->
                            val source = sender.controlledRepository(
                                authority,
                                verifier = PrivacyReceiptVerifier.Reject,
                            )
                                as ServerDeliveryPersistence
                            source.activateDelivery(emptyCut()) { true }
                            val keys = sender.prepare(source)
                            val channel = AuthenticatedServerChannel(
                                "https://sync.example.org",
                                "production",
                                "recovery-1",
                                "account",
                            ) { true }
                            val fence = ServerScope(
                                "production",
                                "recovery-1",
                                "scope",
                                "epoch",
                                stack,
                                0,
                                "collection",
                            )
                            authority.enroll("account", source.scope, stack)
                            val declarations = source.outbox()
                            declarations.forEachIndexed { index, operation ->
                                authority.publish("account", "phone", operation.bytes())
                                val confirmation = channel.accept(
                                    fence, fence, operation, operation.operation.operationId, "phone",
                                    operation.operation.sequence, operation.hash, index + 1L, "commit-$index",
                                )
                                source.confirmServerPublications(listOf(operation to confirmation)) { true }
                            }
                            source.author(keys.activity("private-history"), operationId = "private-history")
                            val barrier = source.author(ClearHistory(HistoryScope()), operationId = "barrier")
                            val request = source.prepareDeliveryPrivacy { true }.single()
                            val outcome = authority.reconcile("account", "phone", request).outcome
                            outcome shouldBe PrivacyControlOutcome.CANCELLED
                            val privacyFence = fence.copy(privacyGeneration = 1)
                            val confirmation = channel.acceptPrivacy(
                                privacyFence,
                                privacyFence,
                                request,
                                request.digest,
                                outcome,
                                "privacy-commit",
                            )
                            source.reconcileServerPrivacy(request, confirmation) { true }
                            source.state().history.eligibleActivities shouldBe emptyMap()
                            val trusted = SyncDeliveryPrivacy.fromServer(request, confirmation)
                            val events = declarations + request.marker + barrier
                            val cut = SyncDeliveryCut(
                                "trusted-snapshot",
                                "0".repeat(64),
                                4,
                                4,
                                events,
                                listOf(trusted),
                                emptyList(),
                            )
                            val destination = receiver.controlledRepository(
                                authority,
                                "tablet",
                                verifier = PrivacyReceiptVerifier.Reject,
                            ) as ServerDeliveryPersistence
                            destination.activateDelivery(cut) { true } shouldBe 4L
                            destination.state().history.eligibleActivities shouldBe emptyMap()
                            receiver.scalar("SELECT COUNT(*) FROM ${receiver.historyTable}") shouldBe "0"
                            val copied = SyncDeliveryPrivacy(request, confirmation.storageReceipt(request))
                            val rejected = untrusted.controlledRepository(
                                authority,
                                "tablet",
                                verifier = PrivacyReceiptVerifier.Reject,
                            ) as ServerDeliveryPersistence
                            runCatching {
                                rejected.activateDelivery(cut.copy(snapshotControls = listOf(copied))) { true }
                            }.isFailure shouldBe true
                            rejected.deliveryRevision { true } shouldBe null
                            SyncSqliteFixture(stack).use { ordinary ->
                                var fail = false
                                val delivery = ordinary.controlledRepository(
                                    authority,
                                    "tablet",
                                    verifier = PrivacyReceiptVerifier.Reject,
                                    failpoint = {
                                        if (fail &&
                                            it == PersistencePoint.DELIVERY_CHECKPOINT
                                        ) {
                                            error("crash")
                                        }
                                    },
                                ) as ServerDeliveryPersistence
                                delivery.activateDelivery(emptyCut()) { true }
                                val later = source.author(keys.advance(5), operationId = "after-cancelled-dot")
                                val records = (declarations + barrier + later).mapIndexed { index, operation ->
                                    SyncDeliveryRecord(index + 1L, operation)
                                }
                                fail = true
                                runCatching {
                                    delivery.applyServerDelivery(0, 4, records, listOf(trusted)) { true }
                                }.isFailure shouldBe true
                                delivery.deliveryRevision { true } shouldBe 0L
                                delivery.privacyReceipts() shouldBe emptyList()
                                fail = false
                                delivery.applyServerDelivery(0, 4, records, listOf(trusted)) { true } shouldBe 4L
                                delivery.checkpoints()["phone"] shouldBe 5L
                                delivery.state().appliedOperationIds.contains("after-cancelled-dot") shouldBe true
                                delivery.state().history.eligibleActivities shouldBe emptyMap()
                            }
                        }
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `batched server privacy delivery redacts 128 remote activities in one pass with exact state`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    SyncSqliteFixture(stack).use { receiver ->
                        val source = sender.controlledRepository(
                            authority,
                            verifier = PrivacyReceiptVerifier.Reject,
                        ) as ServerDeliveryPersistence
                        source.activateDelivery(emptyCut()) { true }
                        val keys = sender.prepare(source)
                        val channel = AuthenticatedServerChannel(
                            "https://sync.example.org",
                            "production",
                            "recovery-1",
                            "account",
                        ) { true }
                        val fence = ServerScope(
                            "production",
                            "recovery-1",
                            "scope",
                            "epoch",
                            stack,
                            0,
                            "collection",
                        )
                        authority.enroll("account", source.scope, stack)
                        val initialCount = 128
                        repeat(initialCount) { index ->
                            source.author(keys.activity("act-$index"), operationId = "act-$index")
                        }
                        val published = source.outbox()
                        val initialRecords = published.mapIndexed { index, operation ->
                            authority.publish("account", "phone", operation.bytes())
                            val confirmation = channel.accept(
                                fence,
                                fence,
                                operation,
                                operation.operation.operationId,
                                "phone",
                                operation.operation.sequence,
                                operation.hash,
                                index + 1L,
                                "commit-$index",
                            )
                            source.confirmServerPublications(listOf(operation to confirmation)) { true }
                            SyncDeliveryRecord(index + 1L, operation)
                        }
                        val destination = receiver.controlledRepository(
                            authority,
                            "tablet",
                            verifier = PrivacyReceiptVerifier.Reject,
                        ) as ServerDeliveryPersistence
                        destination.activateDelivery(emptyCut()) { true }
                        val deliveredRev = initialRecords.size.toLong()
                        destination.applyServerDelivery(0, deliveredRev, initialRecords, emptyList()) { true } shouldBe
                            deliveredRev
                        destination.state().history.eligibleActivities.size shouldBe initialCount

                        val barrier = source.author(ClearHistory(HistoryScope()), operationId = "clear-all")
                        authority.publish("account", "phone", barrier.bytes())
                        val barrierRev = deliveredRev + 1L
                        val barrierConfirm = channel.accept(
                            fence,
                            fence,
                            barrier,
                            barrier.operation.operationId,
                            "phone",
                            barrier.operation.sequence,
                            barrier.hash,
                            barrierRev,
                            "commit-clear",
                        )
                        source.confirmServerPublications(listOf(barrier to barrierConfirm)) { true }
                        val controls = source.prepareDeliveryPrivacy { true }
                        controls.size shouldBe initialCount
                        val privacyFence = fence.copy(privacyGeneration = 1)
                        val deliveredControls = controls.mapIndexed { index, request ->
                            val outcome = authority.reconcile("account", "phone", request).outcome
                            outcome shouldBe PrivacyControlOutcome.SUPPRESSED
                            val confirmation = channel.acceptPrivacy(
                                privacyFence,
                                privacyFence,
                                request,
                                request.digest,
                                outcome,
                                "privacy-commit-$index",
                            )
                            SyncDeliveryPrivacy.fromServer(request, confirmation)
                        }
                        val startNs = System.nanoTime()
                        destination.applyServerDelivery(
                            deliveredRev,
                            deliveredRev,
                            emptyList(),
                            deliveredControls,
                        ) { true } shouldBe deliveredRev
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                        (elapsedMs < 15_000L) shouldBe true
                        destination.privacyReceipts().size shouldBe initialCount
                        destination.state().history.eligibleActivities shouldBe emptyMap()
                        receiver.scalar("SELECT COUNT(*) FROM ${receiver.historyTable}") shouldBe "0"

                        // Idempotent re-delivery of the same 128-control page must remain a fast no-op.
                        destination.applyServerDelivery(
                            deliveredRev,
                            deliveredRev,
                            emptyList(),
                            deliveredControls,
                        ) { true } shouldBe deliveredRev
                        destination.privacyReceipts().size shouldBe initialCount
                        destination.state().history.eligibleActivities shouldBe emptyMap()
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delivered server suppression supersedes an unconfirmed local control for the same activity`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { tabletFixture ->
                    SyncSqliteFixture(stack).use { phoneFixture ->
                        val tablet = tabletFixture.controlledRepository(
                            authority,
                            "tablet",
                            verifier = PrivacyReceiptVerifier.Reject,
                        ) as ServerDeliveryPersistence
                        val phone = phoneFixture.controlledRepository(
                            authority,
                            "phone",
                            verifier = PrivacyReceiptVerifier.Reject,
                        ) as ServerDeliveryPersistence
                        tablet.activateDelivery(emptyCut()) { true }
                        phone.activateDelivery(emptyCut()) { true }
                        val keys = tabletFixture.prepare(tablet)
                        val channel = AuthenticatedServerChannel(
                            "https://sync.example.org",
                            "production",
                            "recovery-1",
                            "account",
                        ) { true }
                        val fence = ServerScope(
                            "production",
                            "recovery-1",
                            "scope",
                            "epoch",
                            stack,
                            0,
                            "collection",
                        )
                        authority.enroll("account", tablet.scope, stack)
                        authority.enroll("account", phone.scope, stack)

                        // Publish declarations + tablet's initial activity to both devices.
                        val activity = tablet.author(keys.activity("shared-session"), operationId = "act-1")
                        var rev = 0L
                        val initialRecords = tablet.outbox().map { op ->
                            rev++
                            authority.publish("account", "tablet", op.bytes())
                            val conf = channel.accept(
                                fence, fence, op, op.operation.operationId, "tablet",
                                op.operation.sequence, op.hash, rev, "commit-$rev",
                            )
                            tablet.confirmServerPublications(listOf(op to conf)) { true }
                            SyncDeliveryRecord(rev, op)
                        }
                        tablet.applyServerDelivery(0, rev, initialRecords, emptyList()) { true } shouldBe rev
                        phone.applyServerDelivery(0, rev, initialRecords, emptyList()) { true } shouldBe rev

                        // Both devices concurrently clear history offline.
                        tablet.author(ClearHistory(HistoryScope()), operationId = "clear-tablet")
                        val phoneBarrier = phone.author(ClearHistory(HistoryScope()), operationId = "clear-phone")

                        // Tablet prepares an unconfirmed local control citing tabletBarrier.
                        val localPending = tablet.prepareDeliveryPrivacy { true }
                        localPending.size shouldBe 1
                        val localControl = localPending.single()
                        localControl.barrier.operation.operationId shouldBe "clear-tablet"
                        tabletFixture.scalar(
                            "SELECT COUNT(*) FROM sync_control WHERE receipt_bytes IS NULL",
                        ) shouldBe "1"

                        // Server receives phoneBarrier first and scrubs act-1 citing phoneBarrier (distinct digest).
                        val payload = activity.operation.payload as RecordActivity
                        val marker = StoredOperation.create(
                            activity.operation.copy(
                                payload = RedactedActivity(
                                    activity.operation.operationId,
                                    activity.hash,
                                    activity.operation.dot,
                                    payload.activityId,
                                    null,
                                    null,
                                    null,
                                    payload.item.editionId,
                                    payload.item.id,
                                    false,
                                    payload.item.urlHash,
                                    ActivityValidation(
                                        payload.cycle,
                                        payload.checkpoint,
                                        payload.observedBarriers,
                                        null,
                                    ),
                                ),
                            ),
                        )
                        val serverControl = PrivacyControlRequest.create("account", marker, phoneBarrier)
                        (serverControl.digest != localControl.digest) shouldBe true
                        val privacyFence = fence.copy(privacyGeneration = 1)
                        val serverConfirmation = channel.acceptPrivacy(
                            privacyFence,
                            privacyFence,
                            serverControl,
                            serverControl.digest,
                            PrivacyControlOutcome.SUPPRESSED,
                            "privacy-commit-peer",
                        )
                        val deliveredPrivacy = SyncDeliveryPrivacy.fromServer(serverControl, serverConfirmation)

                        // Deliver phoneBarrier + server SUPPRESSED control to supersede the unconfirmed local row.
                        rev++
                        tablet.applyServerDelivery(
                            rev - 1,
                            rev,
                            listOf(SyncDeliveryRecord(rev, phoneBarrier)),
                            listOf(deliveredPrivacy),
                        ) { true } shouldBe rev

                        tablet.prepareDeliveryPrivacy { true } shouldBe emptyList()
                        tabletFixture.scalar(
                            "SELECT COUNT(*) FROM sync_control WHERE receipt_bytes IS NULL",
                        ) shouldBe "0"
                        tabletFixture.scalar("SELECT COUNT(*) FROM sync_control") shouldBe "1"
                        tablet.privacyReceipts().single().requestDigest shouldBe serverControl.digest
                        tablet.state().history.eligibleActivities shouldBe emptyMap()
                        tabletFixture.scalar("SELECT COUNT(*) FROM ${tabletFixture.historyTable}") shouldBe "0"

                        // Confirmed control must remain terminal and cannot be superseded by a different digest.
                        val conflictingConfirmation = channel.acceptPrivacy(
                            privacyFence,
                            privacyFence,
                            localControl,
                            localControl.digest,
                            PrivacyControlOutcome.SUPPRESSED,
                            "privacy-commit-late",
                        )
                        runCatching {
                            tablet.applyServerDelivery(
                                rev,
                                rev,
                                emptyList(),
                                listOf(SyncDeliveryPrivacy.fromServer(localControl, conflictingConfirmation)),
                            ) { true }
                        }.isFailure shouldBe true
                        tablet.privacyReceipts().single().requestDigest shouldBe serverControl.digest
                    }
                }
            }
        }

    private fun SyncSqliteFixture.serverRepository(): ServerDeliveryPersistence {
        val scope = SyncScope("collection", "epoch", "phone")
        return when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, controlAccountId = "owner")
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, controlAccountId = "owner")
        }
    }

    private fun emptyCut() = SyncDeliveryCut("empty", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())
}
