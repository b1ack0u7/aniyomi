package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.SnapshotAdmission
import aniyomi.domain.sync.causal.SnapshotAdmissionVerifier
import aniyomi.domain.sync.causal.SnapshotArtifact
import aniyomi.domain.sync.causal.SnapshotManifest
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.security.MessageDigest
import java.util.Base64

class SnapshotControlTest {
    private val json = Json { encodeDefaults = true }
    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `authenticated cancellation cannot rewrite technical metadata of an already known activity`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { source ->
                    SyncSqliteFixture(stack).use { target ->
                        val sender = source.controlledRepository(authority)
                        val receiver = target.admittedRepository(authority)
                        authority.enroll("account", sender.scope, stack)
                        val keys = source.prepare(sender)
                        sender.outbox().forEach {
                            authority.publish("account", "phone", it.bytes())
                            receiver.receive(it.bytes())
                        }
                        val original = sender.author(keys.activity("real-activity"), operationId = "known-activity")
                        receiver.receive(original.bytes())
                        val clear = sender.author(ClearHistory(HistoryScope()), operationId = "known-clear")
                        receiver.receive(clear.bytes())
                        val request = sender.preparePrivacyControls().single()
                        val marker = request.marker.operation
                        val forged = StoredOperation.create(
                            marker.copy(
                                payload = (marker.payload as RedactedActivity).copy(activityId = "different-activity"),
                            ),
                        )
                        val wrongMetadata = PrivacyControlRequest.create("account", forged, request.barrier)
                        val receipt = authority.reconcile("account", "phone", wrongMetadata)
                        receipt.outcome shouldBe PrivacyControlOutcome.CANCELLED
                        val artifact = finish(sender)
                        val replacement = rewrite(artifact, wrongMetadata, receipt)
                        val state = receiver.state()
                        val events = target.rows(
                            "SELECT operation_id,original_hash,hex(projection_bytes),status " +
                                "FROM sync_event ORDER BY operation_id",
                            4,
                        )
                        runCatching {
                            receiver.importSnapshot(replacement, SnapshotAdmission("fixture", "admitted")) { true }
                        }.isFailure shouldBe true
                        receiver.state() shouldBe state
                        target.rows(
                            "SELECT operation_id,original_hash,hex(projection_bytes),status " +
                                "FROM sync_event ORDER BY operation_id",
                            4,
                        ) shouldBe events
                        receiver.privacyControls() shouldBe emptyList()
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manifest cannot claim a current barrier absent from snapshot contents`(stack: Stack) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { source ->
                SyncSqliteFixture(stack).use { target ->
                    val sender = source.repository()
                    val receiver = target.admittedRepository(authority)
                    val keys = source.prepare(sender)
                    sender.author(keys.activity("old-before-cut"), operationId = "old-cut-activity")
                    sender.outbox().forEach { receiver.receive(it.bytes()) }
                    val artifact = finish(sender)
                    val clear = receiver.author(ClearHistory(HistoryScope()), operationId = "receiver-current-clear")
                    val manifest = json.decodeFromString<SnapshotManifest>(artifact.manifest.toString(Charsets.UTF_8))
                    val forged = SnapshotArtifact(
                        json.encodeToString(
                            manifest.copy(
                                barrierIds = manifest.barrierIds + clear.operation.operationId,
                            ),
                        ).toByteArray(),
                        artifact.chunks,
                    )
                    val state = receiver.state()
                    runCatching {
                        receiver.importSnapshot(forged, SnapshotAdmission("fixture", "admitted")) { true }
                    }.isFailure shouldBe true
                    receiver.state() shouldBe state
                    target.scalar("SELECT count(*) FROM sync_snapshot_chunk") shouldBe "0"
                    receiver.outbox().single().operation.operationId shouldBe "receiver-current-clear"
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `valid original hash cannot retain suppressed historical payload beside its authentic barrier`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { source ->
                    SyncSqliteFixture(stack).use { target ->
                        val sender = source.repository()
                        val receiver = target.admittedRepository(authority)
                        val keys = source.prepare(sender)
                        val original = sender.author(
                            keys.activity("suppressed-in-chunk"),
                            operationId = "suppressed-original",
                        )
                        sender.author(ClearHistory(HistoryScope()), operationId = "authentic-chunk-clear")
                        val artifact = finish(sender)
                        val contents = contents(artifact)
                        val restoredPayload = contents.copy(
                            events = contents.events.map { event ->
                                if (StoredOperation.decode(decoder.decode(event.bytes)).operation.operationId ==
                                    original.operation.operationId
                                ) {
                                    event.copy(bytes = encoder.encodeToString(original.bytes()))
                                } else {
                                    event
                                }
                            },
                            controls = emptyList(),
                        )
                        val forged = repack(artifact, restoredPayload)
                        runCatching {
                            receiver.importSnapshot(forged, SnapshotAdmission("fixture", "admitted")) { true }
                        }.isFailure shouldBe true
                        receiver.state().history.eligibleActivities shouldBe emptyMap()
                        target.scalar("SELECT count(*) FROM sync_snapshot_chunk") shouldBe "0"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `authenticated marker proof cannot attest a different outer durable receipt hash`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { source ->
                    val sender = source.controlledRepository(authority)
                    authority.enroll("account", sender.scope, stack)
                    val keys = source.prepare(sender)
                    sender.outbox().forEach { authority.publish("account", "phone", it.bytes()) }
                    sender.author(keys.activity("outer-receipt-history"), operationId = "outer-receipt-original")
                    sender.author(ClearHistory(HistoryScope()), operationId = "outer-receipt-clear")
                    val request = sender.preparePrivacyControls().single()
                    val receipt = authority.reconcile("account", "phone", request)
                    sender.reconcilePrivacy(request, receipt)
                    val artifact = finish(sender)
                    val forgedContents = contents(artifact).let { contents ->
                        contents.copy(
                            events = contents.events.map { event ->
                                if (StoredOperation.decode(decoder.decode(event.bytes)).operation.operationId ==
                                    "outer-receipt-original"
                                ) {
                                    val replacement = (if (event.originalHash.first() == '0') "1" else "0") +
                                        event.originalHash.drop(1)
                                    event.copy(originalHash = replacement)
                                } else {
                                    event
                                }
                            },
                        )
                    }
                    SyncSqliteFixture(stack).use { target ->
                        val receiver = target.admittedRepository(authority)
                        runCatching {
                            receiver.importSnapshot(
                                repack(artifact, forgedContents),
                                SnapshotAdmission("fixture", "admitted"),
                            ) { true }
                        }.isFailure shouldBe true
                        target.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                        target.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                        target.scalar("SELECT count(*) FROM sync_snapshot_chunk") shouldBe "0"
                    }
                }
            }
        }

    private fun contents(artifact: SnapshotArtifact): SnapshotContents = json.decodeFromString(
        artifact.chunks.fold(ByteArray(0)) { all, next -> all + next }.toString(Charsets.UTF_8),
    )

    private fun repack(artifact: SnapshotArtifact, contents: SnapshotContents): SnapshotArtifact {
        val manifest = json.decodeFromString<SnapshotManifest>(artifact.manifest.toString(Charsets.UTF_8))
        val bytes = json.encodeToString(contents).toByteArray()
        val chunks = bytes.toList().chunked(65536).map { it.toByteArray() }
        val hashes = chunks.map { chunk ->
            MessageDigest.getInstance("SHA-256").digest(chunk).joinToString("") { "%02x".format(it) }
        }
        return SnapshotArtifact(
            json.encodeToString(
                manifest.copy(
                    byteCount = bytes.size,
                    chunkHashes = hashes,
                ),
            ).toByteArray(),
            chunks,
        )
    }

    private fun rewrite(
        artifact: SnapshotArtifact,
        request: PrivacyControlRequest,
        receipt: PrivacyControlReceipt,
    ): SnapshotArtifact {
        val manifest = json.decodeFromString<SnapshotManifest>(artifact.manifest.toString(Charsets.UTF_8))
        val contents = json.decodeFromString<SnapshotContents>(
            artifact.chunks.fold(ByteArray(0)) { all, next -> all + next }.toString(Charsets.UTF_8),
        )
        val replaced = contents.copy(
            events = contents.events.map { event ->
                if (StoredOperation.decode(decoder.decode(event.bytes)).operation.operationId ==
                    request.marker.operation.operationId
                ) {
                    event.copy(bytes = encoder.encodeToString(request.marker.bytes()))
                } else {
                    event
                }
            },
            controls = listOf(
                SnapshotControl(
                    encoder.encodeToString(request.bytes()),
                    encoder.encodeToString(receipt.bytes()),
                ),
            ),
        )
        val bytes = json.encodeToString(replaced).toByteArray()
        val chunks = bytes.toList().chunked(65536).map { it.toByteArray() }
        val hashes = chunks.map { chunk ->
            MessageDigest.getInstance("SHA-256").digest(chunk).joinToString("") { "%02x".format(it) }
        }
        return SnapshotArtifact(
            json.encodeToString(
                manifest.copy(
                    byteCount = bytes.size,
                    chunkHashes = hashes,
                ),
            ).toByteArray(),
            chunks,
        )
    }

    private suspend fun finish(repo: SyncPersistence): SnapshotArtifact {
        val job = repo.prepareSnapshot { true }
        repeat(64) {
            if (repo.resumeSnapshot(job.snapshotId) { true }.phase == SnapshotPhase.VERIFIED) {
                return repo.exportSnapshot(job.snapshotId) { true }
            }
        }
        error("Independent fixture failed to finish bounded snapshot")
    }

    private fun SyncSqliteFixture.admittedRepository(authority: ControlledPrivacyAuthority): SyncPersistence =
        if (stack == Stack.MANGA) {
            MangaSyncRepository(
                requireNotNull(mangaHandler),
                SyncScope("collection", "epoch", "receiver"),
                controlAccountId = "account",
                receiptVerifier = authority.verifier("account"),
                snapshotAdmissionVerifier = SnapshotAdmissionVerifier { _, _, _ -> true },
            )
        } else {
            AnimeSyncRepository(
                requireNotNull(animeHandler),
                SyncScope("collection", "epoch", "receiver"),
                controlAccountId = "account",
                receiptVerifier = authority.verifier("account"),
                snapshotAdmissionVerifier = SnapshotAdmissionVerifier { _, _, _ -> true },
            )
        }
}
