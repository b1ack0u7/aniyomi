package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.SnapshotAdmission
import aniyomi.domain.sync.causal.SnapshotAdmissionVerifier
import aniyomi.domain.sync.causal.SnapshotArtifact
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class SnapshotRecoveryIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `authenticated external cut merges local pending and post cut prefix then reopens exactly`(stack: Stack) =
        runBlocking<Unit> {
            val authority = SnapshotTestAuthority()
            SyncSqliteFixture(stack).use { source ->
                val sender = source.repo(authority, "phone")
                val keys = source.prepare(sender)
                sender.author(keys.advance(22), operationId = "source-before-H")
                val initial = sender.prepareSnapshot { true }
                sender.author(keys.advance(33), operationId = "source-after-H")
                complete(sender, initial.snapshotId)
                val artifact = sender.exportSnapshot(initial.snapshotId) { true }
                val target = SyncSqliteFixture(stack)
                val receiver = target.repo(authority, "tablet")
                val (title, item) = target.seed()
                receiver.bindEdition(keys.edition, title)
                receiver.bindItem(keys.item, item)
                sender.outbox().filter { it.operation.operationId.startsWith("declare-") }
                    .forEach { receiver.receive(it.bytes()) }
                receiver.author(keys.advance(53), operationId = "tablet-pending")
                val wire = receiver.outbox().map { it.bytes().toList() }
                receiver.importSnapshot(artifact, authority.admit(artifact)) { true }
                receiver.receive(sender.outbox().single { it.operation.operationId == "source-after-H" }.bytes())
                val expected = SyncReducer.reduce((sender.outbox() + receiver.outbox()).map { it.operation })
                receiver.activateSnapshot(receiver.previewSnapshot(initial.snapshotId) { true }) { true }
                    .phase shouldBe SnapshotPhase.ACTIVE
                receiver.state() shouldBe expected
                receiver.outbox().map { it.bytes().toList() } shouldBe wire
                val checkpoints = receiver.checkpoints()
                val directory = target.directory
                target.closeConnection()
                SyncSqliteFixture(stack, directory, create = false).use { reopened ->
                    val repo = reopened.repo(authority, "tablet")
                    repo.state() shouldBe expected
                    repo.outbox().map { it.bytes().toList() } shouldBe wire
                    repo.checkpoints() shouldBe checkpoints
                    repo.snapshots().single().phase shouldBe SnapshotPhase.ACTIVE
                    reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                    reopened.scalar("SELECT ${reopened.progressColumn} FROM ${reopened.itemTable}") shouldBe "53"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `own operation with lost ACK is recognized by exact identity without echo or duplicate effect`(stack: Stack) =
        runBlocking<Unit> {
            val authority = SnapshotTestAuthority()
            SyncSqliteFixture(stack).use { phone ->
                val owner = phone.repo(authority, "phone")
                val keys = phone.prepare(owner)
                owner.author(keys.advance(17), operationId = "own-lost-ack")
                val wire = owner.outbox().map { it.bytes().toList() }
                val before = owner.state()
                val checkpoints = owner.checkpoints()
                SyncSqliteFixture(stack).use { remote ->
                    val sender = remote.repo(authority, "tablet")
                    owner.outbox().forEach { sender.receive(it.bytes()) }
                    val artifact = finish(sender)
                    val imported = owner.importSnapshot(artifact, authority.admit(artifact)) { true }
                    owner.activateSnapshot(owner.previewSnapshot(imported.snapshotId) { true }) { true }
                    owner.state() shouldBe before
                    owner.checkpoints() shouldBe checkpoints
                    owner.outbox().map { it.bytes().toList() } shouldBe wire
                    phone.scalar("SELECT count(*) FROM sync_event WHERE operation_id='own-lost-ack'") shouldBe "1"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `verified suppression and cancellation survive external cut without historical payload`(stack: Stack) =
        runBlocking<Unit> {
            for (published in listOf(false, true)) {
                val admission = SnapshotTestAuthority()
                ControlledPrivacyAuthority().use { authority ->
                    SyncSqliteFixture(stack).use { source ->
                        val sender = source.repo(admission, "phone", authority.verifier("account"), "account")
                        val keys = source.prepare(sender)
                        authority.enroll("account", sender.scope, stack)
                        val activity = sender.author(keys.activity("before-clear"), operationId = "suppressed-activity")
                        if (published) authority.publish("account", "phone", activity.bytes())
                        sender.author(ClearHistory(HistoryScope()), operationId = "clear-before-cut")
                        val request = sender.preparePrivacyControls().single()
                        val receipt = authority.reconcile("account", "phone", request)
                        receipt.outcome shouldBe if (published) {
                            PrivacyControlOutcome.SUPPRESSED
                        } else {
                            PrivacyControlOutcome.CANCELLED
                        }
                        sender.reconcilePrivacy(request, receipt)
                        val artifact = finish(sender)
                        val contents = kotlinx.serialization.json.Json.decodeFromString<SnapshotContents>(
                            artifact.chunks.fold(byteArrayOf()) { all, chunk -> all + chunk }.toString(Charsets.UTF_8),
                        )
                        contents.events.map {
                            aniyomi.domain.sync.causal.StoredOperation.decode(
                                java.util.Base64.getDecoder().decode(it.bytes),
                            ).operation.payload
                        }
                            .any {
                                it is aniyomi.domain.sync.causal.RecordActivity ||
                                    (it as? aniyomi.domain.sync.causal.ImportDecision)?.activity != null
                            } shouldBe false
                        SyncSqliteFixture(stack).use { target ->
                            val receiver = target.repo(admission, "tablet", authority.verifier("account"), "account")
                            val job = receiver.importSnapshot(artifact, admission.admit(artifact)) { true }
                            receiver.activateSnapshot(receiver.previewSnapshot(job.snapshotId) { true }) { true }
                            receiver.state() shouldBe sender.state()
                            receiver.privacyReceipts() shouldBe sender.privacyReceipts()
                            receiver.privacyControls().map { it.bytes().toList() } shouldBe
                                sender.privacyControls().map { it.bytes().toList() }
                            receiver.outbox() shouldBe emptyList()
                            receiver.state().history.eligibleActivities shouldBe emptyMap()
                            target.scalar("SELECT count(*) FROM sync_event WHERE operation_id='suppressed-activity'")
                                .shouldBe("1")
                        }
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `each durable commit failpoint rolls back and reopening retries the exact captured job`(stack: Stack) =
        runBlocking<Unit> {
            for (point in listOf(
                PersistencePoint.SNAPSHOT_CAPTURE,
                PersistencePoint.SNAPSHOT_CHUNK,
                PersistencePoint.SNAPSHOT_VERIFY,
                PersistencePoint.SNAPSHOT_REPLAY,
                PersistencePoint.SNAPSHOT_ACTIVATE,
            )) {
                val authority = SnapshotTestAuthority()
                var fail: PersistencePoint? = null
                val fixture = SyncSqliteFixture(stack)
                val repo = fixture.repo(authority, "phone", failpoint = { if (it == fail) error("injected-$it") })
                val keys = fixture.prepare(repo)
                repo.author(keys.advance(27), operationId = "pending-survives-$point")
                val wire = repo.outbox().map { it.bytes().toList() }
                val state = repo.state()
                val checkpoints = repo.checkpoints()
                var id: String? = null
                when (point) {
                    PersistencePoint.SNAPSHOT_CAPTURE -> {
                        fail = point
                        runCatching { repo.prepareSnapshot { true } }.isFailure shouldBe true
                        repo.snapshots() shouldBe emptyList()
                    }
                    PersistencePoint.SNAPSHOT_CHUNK, PersistencePoint.SNAPSHOT_VERIFY -> {
                        id = repo.prepareSnapshot { true }.snapshotId
                        fail = point
                        runCatching { repo.resumeSnapshot(requireNotNull(id)) { true } }.isFailure shouldBe true
                        repo.snapshots().single().phase shouldBe SnapshotPhase.CAPTURED
                        fixture.scalar("SELECT count(*) FROM sync_snapshot_chunk") shouldBe "0"
                    }
                    else -> {
                        id = repo.prepareSnapshot { true }.snapshotId
                        complete(repo, id)
                        val preview = repo.previewSnapshot(id) { true }
                        fail = point
                        runCatching { repo.activateSnapshot(preview) { true } }.isFailure shouldBe true
                        repo.snapshots().single().phase shouldBe SnapshotPhase.REVIEW
                    }
                }
                repo.state() shouldBe state
                repo.outbox().map { it.bytes().toList() } shouldBe wire
                repo.checkpoints() shouldBe checkpoints
                val directory = fixture.directory
                fixture.closeConnection()
                SyncSqliteFixture(stack, directory, create = false).use { reopened ->
                    val fresh = reopened.repo(authority, "phone")
                    val jobId = id ?: fresh.prepareSnapshot { true }.snapshotId
                    complete(fresh, jobId)
                    fresh.activateSnapshot(fresh.previewSnapshot(jobId) { true }) { true }.phase shouldBe
                        SnapshotPhase.ACTIVE
                    fresh.state() shouldBe state
                    fresh.outbox().map { it.bytes().toList() } shouldBe wire
                    fresh.checkpoints() shouldBe checkpoints
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `empty target explicitly incorporates declarations after authenticated protocol recovery`(stack: Stack) =
        runBlocking<Unit> {
            val authority = SnapshotTestAuthority()
            SyncSqliteFixture(stack).use { source ->
                val sender = source.repo(authority, "phone")
                val keys = source.prepare(sender)
                sender.author(keys.advance(39), operationId = "materialized-progress")
                val artifact = finish(sender)
                SyncSqliteFixture(stack).use { target ->
                    val receiver = target.repo(authority, "tablet")
                    val job = receiver.importSnapshot(artifact, authority.admit(artifact)) { true }
                    val preview = receiver.previewSnapshot(job.snapshotId) { true }
                    preview.job.requiresIncorporation shouldBe true
                    receiver.activateSnapshot(preview) { true }.requiresIncorporation shouldBe true
                    target.scalar("SELECT count(*) FROM ${target.titleTable}") shouldBe "0"
                    val incorporation = receiver.startLocalIncorporation(receiver.previewLocalIncorporation { true }) {
                        true
                    }
                    var status = incorporation
                    repeat(128) {
                        if (status.status == aniyomi.domain.sync.causal.LocalIncorporationStatus.RUNNING) {
                            status = receiver.resumeLocalIncorporation(status.jobId, isCurrent = { true })
                        }
                    }
                    status.status shouldBe aniyomi.domain.sync.causal.LocalIncorporationStatus.COMPLETE
                    target.scalar("SELECT count(*) FROM ${target.titleTable}") shouldBe "1"
                    target.scalar("SELECT ${target.progressColumn} FROM ${target.itemTable}") shouldBe "39"
                    receiver.snapshots().single().requiresIncorporation shouldBe false
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `external replay rollback reopens without partial imported effects then retries exact identity`(stack: Stack) =
        runBlocking<Unit> {
            val authority = SnapshotTestAuthority()
            SyncSqliteFixture(stack).use { source ->
                val sender = source.repo(authority, "phone")
                val keys = source.prepare(sender)
                sender.author(keys.advance(46), operationId = "external-replay-progress")
                val artifact = finish(sender)
                for (point in listOf(PersistencePoint.SNAPSHOT_REPLAY, PersistencePoint.SNAPSHOT_ACTIVATE)) {
                    var fail = false
                    val target = SyncSqliteFixture(stack)
                    val receiver = target.repo(authority, "tablet", failpoint = {
                        if (fail &&
                            it == point
                        ) {
                            error("fail")
                        }
                    })
                    val (title, item) = target.seed()
                    receiver.bindEdition(keys.edition, title)
                    receiver.bindItem(keys.item, item)
                    val job = receiver.importSnapshot(artifact, authority.admit(artifact)) { true }
                    val preview = receiver.previewSnapshot(job.snapshotId) { true }
                    val before = receiver.state()
                    fail = true
                    runCatching { receiver.activateSnapshot(preview) { true } }.isFailure shouldBe true
                    receiver.state() shouldBe before
                    target.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                    target.scalar("SELECT ${target.progressColumn} FROM ${target.itemTable}") shouldBe "0"
                    val directory = target.directory
                    target.closeConnection()
                    SyncSqliteFixture(stack, directory, create = false).use { reopened ->
                        val retry = reopened.repo(authority, "tablet")
                        retry.activateSnapshot(retry.previewSnapshot(job.snapshotId) { true }) { true }.phase shouldBe
                            SnapshotPhase.ACTIVE
                        retry.state() shouldBe sender.state()
                        reopened.scalar("SELECT ${reopened.progressColumn} FROM ${reopened.itemTable}") shouldBe "46"
                        retry.checkpoints() shouldBe sender.checkpoints()
                        retry.outbox() shouldBe emptyList()
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporation preserves projected snapshot activity and imports only exclusive legacy history`(stack: Stack) =
        runBlocking<Unit> {
            val authority = SnapshotTestAuthority()
            val sourceUtc = 1_678_912_345_678L
            val legacyUtc = 1_689_876_543_210L
            SyncSqliteFixture(stack).use { source ->
                val sender = source.repo(authority, "phone")
                val keys = source.prepare(sender)
                val original = sender.author(
                    keys.activity("source-snapshot-history").copy(occurredAtUtcMs = sourceUtc),
                    operationId = "source-history-checkpoint",
                )
                sender.author(keys.advance(39), operationId = "source-history-progress")
                val artifact = finish(sender)
                val target = SyncSqliteFixture(stack)
                val receiver = target.repo(authority, "tablet")
                val (title, item) = target.seed()
                receiver.bindEdition(keys.edition, title)
                receiver.bindItem(keys.item, item)
                val (_, legacyItemId) = target.seed("/legacy-only", "/legacy-child")
                val legacyEdition = aniyomi.domain.sync.causal.EditionKey("collection", stack, 1, "/legacy-only")
                val legacyItem = aniyomi.domain.sync.causal.ItemKey(legacyEdition.id, "/legacy-child")
                val historyItemColumn = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
                val historyUtcColumn = if (stack == Stack.MANGA) "last_read" else "last_seen"
                val historyColumns = if (stack == Stack.MANGA) ", time_read" else ""
                val historyValues = if (stack == Stack.MANGA) ", 0" else ""
                target.execute(
                    "INSERT INTO ${target.historyTable}($historyItemColumn, $historyUtcColumn$historyColumns) " +
                        "VALUES ($legacyItemId, $legacyUtc$historyValues)",
                )
                val job = receiver.importSnapshot(artifact, authority.admit(artifact)) { true }
                receiver.activateSnapshot(receiver.previewSnapshot(job.snapshotId) { true }) { true }
                val pending = receiver.author(keys.advance(46), operationId = "tablet-pending-after-snapshot")
                val previous = receiver.state().history.eligibleActivities.getValue("source-snapshot-history")
                previous shouldBe sender.state().history.eligibleActivities.getValue("source-snapshot-history")
                previous.occurredAtUtcMs shouldBe sourceUtc
                previous.provenance shouldBe setOf(original.operation.operationId)
                previous.importSources shouldBe emptySet()
                target.scalar(
                    "SELECT $historyUtcColumn FROM ${target.historyTable} WHERE $historyItemColumn=$item",
                ) shouldBe sourceUtc.toString()
                val beforeOutbox = receiver.outbox().associate { it.operation.operationId to it.bytes().toList() }
                val beforeEvents = target.scalar(
                    "SELECT group_concat(receipt, ';') FROM (SELECT operation_id || ':' || original_hash || ':' || " +
                        "hex(projection_bytes) || ':' || status AS receipt FROM sync_event ORDER BY operation_id)",
                )
                var incorporation = receiver.startLocalIncorporation(
                    receiver.previewLocalIncorporation { true },
                ) { true }
                repeat(128) {
                    if (incorporation.status == aniyomi.domain.sync.causal.LocalIncorporationStatus.RUNNING) {
                        incorporation = receiver.resumeLocalIncorporation(incorporation.jobId, isCurrent = { true })
                    }
                }
                incorporation.status shouldBe aniyomi.domain.sync.causal.LocalIncorporationStatus.COMPLETE
                receiver.state().history.eligibleActivities.getValue("source-snapshot-history") shouldBe previous
                val activities = receiver.state().history.eligibleActivities
                activities.keys.minus("source-snapshot-history").size shouldBe 1
                val legacy = activities.values.single { it.activityId != "source-snapshot-history" }
                legacy.item shouldBe legacyItem
                legacy.occurredAtUtcMs shouldBe legacyUtc
                val added = receiver.outbox().filter { it.operation.operationId !in beforeOutbox }
                val addedHistory = added.filter {
                    (it.operation.payload as? aniyomi.domain.sync.causal.ImportDecision)?.activity != null
                }.single()
                val decision = addedHistory.operation.payload as aniyomi.domain.sync.causal.ImportDecision
                requireNotNull(decision.activity).activityId shouldBe legacy.activityId
                decision.activity?.occurredAtUtcMs shouldBe legacyUtc
                legacy.provenance shouldBe setOf(addedHistory.operation.operationId)
                legacy.importSources shouldBe setOf(decision.importSourceId)
                added.none { it.operation.payload is aniyomi.domain.sync.causal.RecordActivity } shouldBe true
                receiver.outbox().filter { it.operation.operationId in beforeOutbox }
                    .associate { it.operation.operationId to it.bytes().toList() } shouldBe beforeOutbox
                receiver.outbox().single { it.operation.operationId == pending.operation.operationId }
                    .bytes().toList() shouldBe pending.bytes().toList()
                val retainedIds = beforeOutbox.keys + original.operation.operationId + "source-history-progress" +
                    setOf("declare-title", "declare-item")
                val retainedReceipts = target.scalar(
                    "SELECT group_concat(receipt, ';') FROM (SELECT operation_id || ':' || original_hash || ':' || " +
                        "hex(projection_bytes) || ':' || status AS receipt FROM sync_event WHERE operation_id IN (" +
                        retainedIds.sorted().joinToString { "'$it'" } + ") ORDER BY operation_id)",
                )
                retainedReceipts shouldBe beforeEvents
                val history = receiver.state().history
                val wire = receiver.outbox().map { it.bytes().toList() }
                val checkpoints = receiver.checkpoints()
                val directory = target.directory
                target.closeConnection()
                SyncSqliteFixture(stack, directory, create = false).use { reopened ->
                    val fresh = reopened.repo(authority, "tablet")
                    fresh.state().history shouldBe history
                    fresh.outbox().map { it.bytes().toList() } shouldBe wire
                    fresh.checkpoints() shouldBe checkpoints
                    reopened.scalar(
                        "SELECT $historyUtcColumn FROM ${reopened.historyTable} WHERE $historyItemColumn=$item",
                    ) shouldBe sourceUtc.toString()
                    var repeated = fresh.startLocalIncorporation(fresh.previewLocalIncorporation { true }) { true }
                    repeat(128) {
                        if (repeated.status == aniyomi.domain.sync.causal.LocalIncorporationStatus.RUNNING) {
                            repeated = fresh.resumeLocalIncorporation(repeated.jobId, isCurrent = { true })
                        }
                    }
                    repeated.status shouldBe aniyomi.domain.sync.causal.LocalIncorporationStatus.COMPLETE
                    fresh.state().history shouldBe history
                    fresh.outbox().map { it.bytes().toList() } shouldBe wire
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy restore stays blocked by authenticated staging alone and its invalid metadata after reopening`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val authority = SnapshotTestAuthority()
        SyncSqliteFixture(stack).use { source ->
            val sender = source.repo(authority, "phone")
            val keys = source.prepare(sender)
            sender.author(keys.advance(23), operationId = "snapshot-stage-source-progress")
            val artifact = finish(sender)
            val target = SyncSqliteFixture(stack)
            var now = System.currentTimeMillis()
            val scope = SyncScope("collection", "epoch", "tablet")
            val receiver = if (stack == Stack.MANGA) {
                MangaSyncRepository(
                    requireNotNull(target.mangaHandler),
                    scope,
                    snapshotAdmissionVerifier = authority.verifier,
                    snapshotClock = { now },
                )
            } else {
                AnimeSyncRepository(
                    requireNotNull(target.animeHandler),
                    scope,
                    snapshotAdmissionVerifier = authority.verifier,
                    snapshotClock = { now },
                )
            }
            suspend fun SyncSqliteFixture.legacyBlocked(): Boolean = if (stack == Stack.MANGA) {
                requireNotNull(mangaHandler).await { syncQueries.legacyRestoreBlocked().executeAsOne() != 0L }
            } else {
                requireNotNull(animeHandler).await { syncQueries.legacyRestoreBlocked().executeAsOne() != 0L }
            }
            suspend fun SyncSqliteFixture.legacyFootprints() = listOf("sync_scope", "sync_event", "sync_binding")
                .map { scalar("SELECT count(*) FROM $it") }
            target.legacyBlocked() shouldBe false
            target.legacyFootprints() shouldBe listOf("0", "0", "0")
            val imported = receiver.importSnapshot(artifact, authority.admit(artifact)) { true }
            imported.phase shouldBe SnapshotPhase.VERIFIED
            target.legacyFootprints() shouldBe listOf("0", "0", "0")
            val manifest = target.rows(
                "SELECT snapshot_id,hex(manifest),phase,admission_authority,admission_proof " +
                    "FROM sync_snapshot_job ORDER BY snapshot_id",
                5,
            )
            val chunks = target.rows(
                "SELECT snapshot_id,chunk_index,hex(bytes) FROM sync_snapshot_chunk ORDER BY snapshot_id,chunk_index",
                3,
            )
            target.legacyBlocked() shouldBe true
            target.rows(
                "SELECT snapshot_id,hex(manifest),phase,admission_authority,admission_proof " +
                    "FROM sync_snapshot_job ORDER BY snapshot_id",
                5,
            ) shouldBe manifest
            target.rows(
                "SELECT snapshot_id,chunk_index,hex(bytes) FROM sync_snapshot_chunk ORDER BY snapshot_id,chunk_index",
                3,
            ) shouldBe chunks
            receiver.outbox() shouldBe emptyList()
            receiver.checkpoints() shouldBe emptyMap()
            val verifiedDirectory = target.directory
            target.closeConnection()
            val reopened = SyncSqliteFixture(stack, verifiedDirectory, create = false)
            reopened.legacyBlocked() shouldBe true
            reopened.legacyFootprints() shouldBe listOf("0", "0", "0")
            val resumed = if (stack == Stack.MANGA) {
                MangaSyncRepository(
                    requireNotNull(reopened.mangaHandler),
                    scope,
                    snapshotAdmissionVerifier = authority.verifier,
                    snapshotClock = { now },
                )
            } else {
                AnimeSyncRepository(
                    requireNotNull(reopened.animeHandler),
                    scope,
                    snapshotAdmissionVerifier = authority.verifier,
                    snapshotClock = { now },
                )
            }
            now += 3_600_001L
            resumed.snapshots().single().phase shouldBe SnapshotPhase.INVALID
            reopened.scalar("SELECT count(*) FROM sync_snapshot_chunk") shouldBe "0"
            reopened.scalar("SELECT count(*) FROM sync_snapshot_job") shouldBe "1"
            reopened.legacyBlocked() shouldBe true
            reopened.legacyFootprints() shouldBe listOf("0", "0", "0")
            resumed.outbox() shouldBe emptyList()
            resumed.checkpoints() shouldBe emptyMap()
            val invalidDirectory = reopened.directory
            reopened.closeConnection()
            SyncSqliteFixture(stack, invalidDirectory, create = false).use { cold ->
                cold.legacyBlocked() shouldBe true
                cold.legacyFootprints() shouldBe listOf("0", "0", "0")
                cold.scalar("SELECT phase FROM sync_snapshot_job") shouldBe SnapshotPhase.INVALID.name
                cold.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }
    }

    private suspend fun complete(repo: SyncPersistence, id: String) {
        repeat(512) {
            if (repo.resumeSnapshot(id) { true }.phase in setOf(
                    SnapshotPhase.VERIFIED,
                    SnapshotPhase.REVIEW,
                    SnapshotPhase.ACTIVE,
                )
            ) {
                return
            }
        }
        error("Snapshot did not finish")
    }
    private suspend fun finish(repo: SyncPersistence): SnapshotArtifact {
        val job = repo.prepareSnapshot { true }
        complete(repo, job.snapshotId)
        return repo.exportSnapshot(job.snapshotId) { true }
    }
    private fun SyncSqliteFixture.repo(
        authority: SnapshotTestAuthority,
        device: String,
        verifier: PrivacyReceiptVerifier = PrivacyReceiptVerifier.Reject,
        account: String? = null,
        failpoint: (PersistencePoint) -> Unit = {},
    ): SyncPersistence = if (stack == Stack.MANGA) {
        MangaSyncRepository(
            requireNotNull(mangaHandler),
            SyncScope("collection", "epoch", device),
            failpoint,
            account,
            verifier,
            snapshotAdmissionVerifier = authority.verifier,
        )
    } else {
        AnimeSyncRepository(
            requireNotNull(animeHandler),
            SyncScope("collection", "epoch", device),
            failpoint,
            account,
            verifier,
            snapshotAdmissionVerifier = authority.verifier,
        )
    }
}

private class SnapshotTestAuthority {
    private val key = ByteArray(32).also(SecureRandom()::nextBytes)
    private fun sign(bytes: ByteArray): String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        java.util.Base64.getEncoder().encodeToString(doFinal(bytes))
    }
    fun admit(artifact: SnapshotArtifact) = SnapshotAdmission("controlled-snapshot-authority", sign(artifact.manifest))
    val verifier = SnapshotAdmissionVerifier { manifest, _, admission ->
        manifest.collectionId == "collection" &&
            manifest.dataEpoch == "epoch" &&
            admission.authorityId == "controlled-snapshot-authority" &&
            admission.proof ==
            sign(
                kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(
                    aniyomi.domain.sync.causal.SnapshotManifest.serializer(),
                    manifest,
                ).toByteArray(),
            )
    }
}
