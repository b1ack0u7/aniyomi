package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SyncPrivacyAdversarialTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `signed control with absent prefix reserves technical rows without inventing causal knowledge`(stack: Stack) =
        runBlocking<Unit> {
            attackFixture(stack) { authority, sender, source, keys, request, receipt ->
                SyncSqliteFixture(stack).use { receiver ->
                    val target = receiver.controlledRepository(authority, "tablet")
                    target.reconcilePrivacy(request, receipt)
                    receiver.scalar("SELECT status FROM sync_event WHERE operation_id='held-adversarial'") shouldBe
                        "pending"
                    receiver.scalar("SELECT count(*) FROM sync_checkpoint") shouldBe "0"
                    receiver.scalar("SELECT count(*) FROM ${receiver.historyTable}") shouldBe "0"
                    target.checkpoints() shouldBe emptyMap()
                    val later = source.author(keys.advance(99), operationId = "after-control")
                    target.receive(later.bytes())
                    target.checkpoints() shouldBe emptyMap()
                    source.outbox().filter {
                        it.operation.sequence <= 2
                    }.reversed().forEach { target.receive(it.bytes()) }
                    target.checkpoints()["phone"] shouldBe later.operation.sequence
                    receiver.scalar("SELECT count(*) FROM sync_event WHERE status='pending'") shouldBe "0"
                    target.state().history.eligibleActivities shouldBe emptyMap()
                    target.reconcilePrivacy(request, receipt)
                    receiver.scalar("SELECT count(*) FROM sync_control") shouldBe "1"
                    receiver.scalar("SELECT count(*) FROM sync_event") shouldBe "5"
                    target.outbox() shouldBe emptyList()
                    sender.scalar("SELECT count(*) FROM sync_outbox WHERE suppressed=1") shouldBe "1"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `tampered request fields cannot reuse a terminal proof or release original retention`(
        stack: Stack,
    ) = runBlocking<Unit> {
        attackFixture(stack) { _, sender, source, _, request, receipt ->
            val marker = request.marker.operation
            val redaction = marker.payload as RedactedActivity
            val before = sender.scalar(
                "SELECT hex(original_bytes) FROM sync_outbox WHERE operation_id='held-adversarial'",
            )
            val prefix = source.checkpoints()
            val alterations = listOf<(Operation) -> Operation>(
                {
                    it.copy(
                        operationId = "different-id",
                        payload = redaction.copy(originalOperationId = "different-id"),
                    )
                },
                {
                    it.copy(
                        sequence = 9,
                        context = mapOf("phone" to 8),
                        payload = redaction.copy(originalDot = it.dot.copy(sequence = 9)),
                    )
                },
                { it.copy(payload = redaction.copy(originalHash = "f".repeat(64))) },
                {
                    it.copy(
                        deviceId = "intruder",
                        context = mapOf("intruder" to 2),
                        payload = redaction.copy(originalDot = it.dot.copy(deviceId = "intruder")),
                    )
                },
                { it.copy(context = it.context + ("invented-device" to 500L)) },
                { it.copy(basis = setOf("invented-intention")) },
            )
            alterations.forEach { alter ->
                val changed = PrivacyControlRequest.create(
                    "account",
                    StoredOperation.create(alter(marker)),
                    request.barrier,
                )
                runCatching { source.reconcilePrivacy(changed, receipt) }.isFailure shouldBe true
                source.checkpoints() shouldBe prefix
                source.privacyReceipts() shouldBe emptyList()
                sender.scalar(
                    "SELECT hex(original_bytes) FROM sync_outbox WHERE operation_id='held-adversarial'",
                ) shouldBe
                    before
            }
            val changedBarrier = PrivacyControlRequest.create(
                "account",
                request.marker,
                StoredOperation.create(request.barrier.operation.copy(operationId = "different-barrier")),
            )
            runCatching { source.reconcilePrivacy(changedBarrier, receipt) }.isFailure shouldBe true
            source.reconcilePrivacy(request, receipt)
            sender.scalar("SELECT count(*) FROM sync_outbox WHERE operation_id='held-adversarial'") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `genuine authority proof cannot overwrite receiver identity collisions and transaction remains empty`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            attackFixture(stack) { authority, _, _, _, request, receipt ->
                for (collisionByDot in listOf(false, true)) {
                    SyncSqliteFixture(stack).use { receiver ->
                        val target = receiver.controlledRepository(authority, "tablet")
                        val collided = StoredOperation.create(
                            request.marker.operation.copy(
                                operationId = if (collisionByDot) "occupied-dot" else "held-adversarial",
                                payload = ClearHistory(HistoryScope()),
                            ),
                        )
                        target.receive(collided.bytes())
                        val bytesBefore = receiver.scalar("SELECT hex(projection_bytes) FROM sync_event")
                        runCatching { target.reconcilePrivacy(request, receipt) }.isFailure shouldBe true
                        receiver.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                        receiver.scalar("SELECT count(*) FROM sync_event") shouldBe "1"
                        receiver.scalar("SELECT hex(projection_bytes) FROM sync_event") shouldBe bytesBefore
                        target.checkpoints() shouldBe emptyMap()
                        target.outbox() shouldBe emptyList()
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `account epoch collection stack and default trust boundaries reject genuine foreign proof`(
        stack: Stack,
    ) = runBlocking<Unit> {
        attackFixture(stack) { authority, _, _, _, request, receipt ->
            val otherStack = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA
            val variants = listOf(
                Triple(stack, SyncScope("collection", "epoch", "tablet"), "other-account"),
                Triple(stack, SyncScope("other-collection", "epoch", "tablet"), "account"),
                Triple(stack, SyncScope("collection", "other-epoch", "tablet"), "account"),
                Triple(otherStack, SyncScope("collection", "epoch", "tablet"), "account"),
            )
            variants.forEach { (targetStack, scope, account) ->
                SyncSqliteFixture(targetStack).use { receiver ->
                    val target: SyncPersistence = if (targetStack == Stack.MANGA) {
                        MangaSyncRepository(
                            requireNotNull(receiver.mangaHandler),
                            scope,
                            controlAccountId = account,
                            receiptVerifier = authority.verifier(account),
                        )
                    } else {
                        AnimeSyncRepository(
                            requireNotNull(receiver.animeHandler),
                            scope,
                            controlAccountId = account,
                            receiptVerifier = authority.verifier(account),
                        )
                    }
                    runCatching { target.reconcilePrivacy(request, receipt) }.isFailure shouldBe true
                    receiver.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                    receiver.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                    receiver.scalar("SELECT count(*) FROM sync_checkpoint") shouldBe "0"
                }
            }
            SyncSqliteFixture(stack).use { receiver ->
                val target = receiver.controlledRepository(
                    authority,
                    "tablet",
                    verifier = PrivacyReceiptVerifier.Reject,
                )
                runCatching { target.reconcilePrivacy(request, receipt) }.isFailure shouldBe true
                receiver.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending and rejected activity cannot create local control or erase legitimate activity`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.controlledRepository(authority)
                val keys = fixture.prepare(repository)
                val good = repository.author(keys.activity("legitimate"), operationId = "good-activity")
                for (pending in listOf(false, true)) {
                    val operation = Operation(
                        "collection",
                        stack,
                        "epoch",
                        if (pending) "pending-device" else "rejected-device",
                        if (pending) 2 else 1,
                        if (pending) "pending-activity" else "rejected-activity",
                        keys.activity("legitimate").copy(occurredAtUtcMs = 999999),
                        if (pending) {
                            mapOf("pending-device" to 1, "phone" to good.operation.sequence)
                        } else {
                            mapOf(
                                "phone" to good.operation.sequence,
                            )
                        },
                    )
                    repository.receive(StoredOperation.create(operation).bytes())
                    repository.preparePrivacyControls() shouldBe emptyList()
                    fixture.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                    repository.state().history.eligibleActivities.keys shouldBe setOf("legitimate")
                    fixture.scalar(
                        "SELECT last_${if (stack == Stack.MANGA) "read" else "seen"} FROM ${fixture.historyTable}",
                    ) shouldBe
                        "12345"
                }
                repository.checkpoints() shouldBe mapOf("phone" to 3L)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `authenticated cancellation cannot rewrite known original metadata to erase unrelated activity`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    SyncSqliteFixture(stack).use { receiver ->
                        val source = sender.controlledRepository(authority)
                        val target = receiver.controlledRepository(authority, "tablet")
                        val keys = sender.prepare(source)
                        authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                        source.outbox().forEach {
                            authority.publish("account", "phone", it.bytes())
                            target.receive(it.bytes())
                        }
                        val original = source.author(keys.activity("original-activity"), operationId = "original-held")
                        target.receive(original.bytes())
                        val otherEdition = EditionKey("collection", stack, 1, "/unrelated-title")
                        val otherItem = ItemKey(otherEdition.id, "/unrelated-item")
                        target.author(
                            DeclareEdition(otherEdition, "Unrelated", "Source"),
                            operationId = "unrelated-title",
                        )
                        target.author(DeclareItem(otherItem, "Unrelated item"), operationId = "unrelated-item")
                        val otherKeys = PrivacyKeys(stack, otherEdition, otherItem)
                        val unrelated = target.author(
                            otherKeys.activity("legitimate-unrelated"),
                            operationId = "legitimate-unrelated",
                        )
                        target.state().history.eligibleActivities.keys shouldBe
                            setOf("original-activity", "legitimate-unrelated")
                        source.author(
                            ClearHistory(HistoryScope(keys.edition.id, keys.item.id)),
                            operationId = "specific-clear",
                        )
                        val real = source.preparePrivacyControls().single()
                        val marker = real.marker.operation.payload as RedactedActivity
                        val forgedMetadata = PrivacyControlRequest.create(
                            "account",
                            StoredOperation.create(
                                real.marker.operation.copy(payload = marker.copy(activityId = "legitimate-unrelated")),
                            ),
                            real.barrier,
                        )
                        val signed = authority.reconcile("account", "phone", forgedMetadata)
                        val prefix = target.checkpoints()
                        runCatching { target.reconcilePrivacy(forgedMetadata, signed) }.isFailure shouldBe true
                        target.checkpoints() shouldBe prefix
                        target.state().history.eligibleActivities.keys shouldBe
                            setOf("original-activity", "legitimate-unrelated")
                        target.state().appliedOperationIds.contains(unrelated.operation.operationId) shouldBe true
                        receiver.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled unknown payload cannot suppress same activity token on unrelated item`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { sender ->
                SyncSqliteFixture(stack).use { receiver ->
                    val source = sender.controlledRepository(authority)
                    val target = receiver.controlledRepository(authority, "tablet")
                    val keys = sender.prepare(source)
                    authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                    source.outbox().forEach {
                        authority.publish("account", "phone", it.bytes())
                        target.receive(it.bytes())
                    }
                    source.author(keys.activity("original-activity"), operationId = "absent-original")
                    val otherEdition = EditionKey("collection", stack, 1, "/unrelated-title")
                    val otherItem = ItemKey(otherEdition.id, "/unrelated-item")
                    target.author(DeclareEdition(otherEdition, "Unrelated", "Source"), operationId = "unrelated-title")
                    target.author(DeclareItem(otherItem, "Unrelated item"), operationId = "unrelated-item")
                    val otherKeys = PrivacyKeys(stack, otherEdition, otherItem)
                    target.author(otherKeys.activity("legitimate-unrelated"), operationId = "legitimate-unrelated")
                    target.state().history.eligibleActivities.keys shouldBe setOf("legitimate-unrelated")
                    source.author(
                        ClearHistory(HistoryScope(keys.edition.id, keys.item.id)),
                        operationId = "specific-clear",
                    )
                    val real = source.preparePrivacyControls().single()
                    val marker = real.marker.operation.payload as RedactedActivity
                    val forgedMetadata = PrivacyControlRequest.create(
                        "account",
                        StoredOperation.create(
                            real.marker.operation.copy(payload = marker.copy(activityId = "legitimate-unrelated")),
                        ),
                        real.barrier,
                    )
                    val signed = authority.reconcile("account", "phone", forgedMetadata)
                    target.reconcilePrivacy(forgedMetadata, signed)
                    target.state().history.eligibleActivities.keys shouldBe setOf("legitimate-unrelated")
                    target.state().rejected shouldBe emptyMap()
                    target.checkpoints()["phone"] shouldBe 4L
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unproven cancelled session token cannot reserve identity of a new post barrier activity`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    SyncSqliteFixture(stack).use { receiver ->
                        val source = sender.controlledRepository(authority)
                        val target = receiver.controlledRepository(authority, "tablet")
                        val keys = sender.prepare(source)
                        authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                        source.outbox().forEach {
                            authority.publish("account", "phone", it.bytes())
                            target.receive(it.bytes())
                        }
                        source.author(keys.activity("original-activity"), operationId = "absent-original")
                        source.author(
                            ClearHistory(HistoryScope(keys.edition.id, keys.item.id)),
                            operationId = "specific-clear",
                        )
                        val real = source.preparePrivacyControls().single()
                        val marker = real.marker.operation.payload as RedactedActivity
                        val forgedMetadata = PrivacyControlRequest.create(
                            "account",
                            StoredOperation.create(
                                real.marker.operation.copy(payload = marker.copy(activityId = "future-legitimate")),
                            ),
                            real.barrier,
                        )
                        val signed = authority.reconcile("account", "phone", forgedMetadata)
                        target.reconcilePrivacy(forgedMetadata, signed)
                        val future = target.author(
                            keys.activity("future-legitimate").copy(observedBarriers = setOf("specific-clear")),
                            operationId = "real-new-session",
                        )
                        target.state().history.eligibleActivities.keys shouldBe setOf("future-legitimate")
                        target.state().appliedOperationIds.contains(future.operation.operationId) shouldBe true
                        target.checkpoints()["phone"] shouldBe 4L
                        target.checkpoints()["tablet"] shouldBe 1L
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cancelled unproven import metadata cannot quarantine unrelated confirmed import decision`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    SyncSqliteFixture(stack).use { receiver ->
                        val source = sender.controlledRepository(authority)
                        val target = receiver.controlledRepository(authority, "tablet")
                        val keys = sender.prepare(source)
                        authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                        source.outbox().forEach {
                            authority.publish("account", "phone", it.bytes())
                            target.receive(it.bytes())
                        }
                        source.author(keys.activity("original-activity"), operationId = "absent-original")
                        val otherEdition = EditionKey("collection", stack, 1, "/imported-title")
                        val otherItem = ItemKey(otherEdition.id, "/imported-item")
                        target.author(
                            DeclareEdition(otherEdition, "Imported", "Source"),
                            operationId = "imported-title",
                        )
                        target.author(DeclareItem(otherItem, "Imported item"), operationId = "imported-item")
                        val otherKeys = PrivacyKeys(stack, otherEdition, otherItem)
                        target.author(
                            ImportDecision(
                                "b".repeat(64),
                                "legitimate-decision",
                                emptySet(),
                                activity = otherKeys.activity("legitimate-import"),
                            ),
                            operationId = "legitimate-import",
                        )
                        target.state().history.eligibleActivities.keys shouldBe setOf("legitimate-import")
                        source.author(
                            ClearHistory(HistoryScope(keys.edition.id, keys.item.id)),
                            operationId = "specific-clear",
                        )
                        val real = source.preparePrivacyControls().single()
                        val marker = real.marker.operation.payload as RedactedActivity
                        val forgedMetadata = PrivacyControlRequest.create(
                            "account",
                            StoredOperation.create(
                                real.marker.operation.copy(
                                    payload = marker.copy(
                                        importSourceId = "b".repeat(64),
                                        decisionId = "legitimate-decision",
                                        decisionHash = "c".repeat(64),
                                    ),
                                ),
                            ),
                            real.barrier,
                        )
                        val signed = authority.reconcile("account", "phone", forgedMetadata)
                        target.reconcilePrivacy(forgedMetadata, signed)
                        target.state().history.eligibleActivities.keys shouldBe setOf("legitimate-import")
                        target.state().history.importConflicts shouldBe emptySet()
                    }
                }
            }
        }

    private suspend fun attackFixture(
        stack: Stack,
        block: suspend (
            ControlledPrivacyAuthority,
            SyncSqliteFixture,
            SyncPersistence,
            PrivacyKeys,
            PrivacyControlRequest,
            PrivacyControlReceipt,
        ) -> Unit,
    ) {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val source = fixture.controlledRepository(authority)
                val keys = fixture.prepare(source)
                authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                source.author(keys.activity("held-adversarial"), operationId = "held-adversarial")
                source.author(ClearHistory(HistoryScope()), operationId = "barrier-adversarial")
                val request = source.preparePrivacyControls().single()
                val receipt = authority.reconcile("account", "phone", request)
                block(authority, fixture, source, keys, request, receipt)
            }
        }
    }
}
