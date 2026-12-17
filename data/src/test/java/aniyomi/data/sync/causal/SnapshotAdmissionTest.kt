package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SnapshotAdmission
import aniyomi.domain.sync.causal.SnapshotAdmissionVerifier
import aniyomi.domain.sync.causal.SnapshotArtifact
import aniyomi.domain.sync.causal.SnapshotManifest
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.security.MessageDigest

class SnapshotAdmissionTest {
    private val json = Json { encodeDefaults = true }
    private val admission = SnapshotAdmission("independent-test-authority", "controlled-admission")

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `admitted but forged H and unsupported manifest cannot establish an active generation`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { source ->
                val sender = source.repository()
                source.prepare(sender)
                val artifact = finish(sender)
                val manifest = json.decodeFromString<SnapshotManifest>(artifact.manifest.toString(Charsets.UTF_8))
                val variants = listOf(
                    manifest.copy(head = manifest.head.mapValues { it.value + 17 }),
                    manifest.copy(head = emptyMap()),
                    manifest.copy(operationCount = manifest.operationCount + 1),
                    manifest.copy(version = 87),
                    manifest.copy(capabilities = manifest.capabilities + "unknown-mandatory-capability"),
                )
                variants.forEach { invalid ->
                    SyncSqliteFixture(stack).use { target ->
                        val receiver = target.admittedRepository()
                        val before = receiver.state()
                        val forged = SnapshotArtifact(json.encodeToString(invalid).toByteArray(), artifact.chunks)
                        runCatching { receiver.importSnapshot(forged, admission) { true } }.isFailure shouldBe true
                        receiver.state() shouldBe before
                        receiver.checkpoints() shouldBe emptyMap()
                        receiver.snapshots().none { it.phase == SnapshotPhase.ACTIVE } shouldBe true
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `coordinated head and status claims cannot conceal an already applicable causal prefix`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { source ->
                val sender = source.repository()
                source.prepare(sender)
                val artifact = finish(sender)
                val manifest = json.decodeFromString<SnapshotManifest>(artifact.manifest.toString(Charsets.UTF_8))
                val contents = json.decodeFromString<SnapshotContents>(
                    artifact.chunks.fold(ByteArray(0)) { all, next -> all + next }.toString(Charsets.UTF_8),
                )
                val forgedContents = contents.copy(events = contents.events.map { it.copy(status = "pending") })
                val bytes = json.encodeToString(forgedContents).toByteArray()
                val chunks = bytes.toList().chunked(65536).map { it.toByteArray() }
                val hashes = chunks.map { chunk ->
                    MessageDigest.getInstance("SHA-256").digest(chunk).joinToString("") { "%02x".format(it) }
                }
                val forged = SnapshotArtifact(
                    json.encodeToString(
                        manifest.copy(
                            head = emptyMap(),
                            byteCount = bytes.size,
                            chunkHashes = hashes,
                        ),
                    ).toByteArray(),
                    chunks,
                )
                SyncSqliteFixture(stack).use { target ->
                    val receiver = target.admittedRepository()
                    runCatching { receiver.importSnapshot(forged, admission) { true } }.isFailure shouldBe true
                    receiver.checkpoints() shouldBe emptyMap()
                    target.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                    target.scalar("SELECT count(*) FROM sync_snapshot_chunk") shouldBe "0"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `every manifest addressed chunk must exist once in exact order with exact bytes`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { source ->
                val sender = source.repository()
                source.prepare(sender)
                repeat(18) { index -> sender.author(CreateCategory("wide-$index", "x".repeat(4096))) }
                val artifact = finish(sender)
                (artifact.chunks.size > 1) shouldBe true
                val corrupt = artifact.chunks.map { it.copyOf() }.also { it[0][0] = (it[0][0].toInt() xor 1).toByte() }
                val variants = listOf(
                    artifact.chunks.dropLast(1),
                    artifact.chunks + artifact.chunks.last(),
                    artifact.chunks.reversed(),
                    artifact.chunks.mapIndexed { index, bytes ->
                        if (index == 0) bytes.dropLast(1).toByteArray() else bytes
                    },
                    corrupt,
                )
                variants.forEach { chunks ->
                    SyncSqliteFixture(stack).use { target ->
                        val receiver = target.admittedRepository()
                        val before = receiver.state()
                        runCatching {
                            receiver.importSnapshot(SnapshotArtifact(artifact.manifest, chunks), admission) { true }
                        }.isFailure shouldBe true
                        receiver.state() shouldBe before
                        receiver.checkpoints() shouldBe emptyMap()
                        receiver.outbox() shouldBe emptyList()
                        target.scalar("SELECT count(*) FROM sync_snapshot_chunk") shouldBe "0"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `active retry must revalidate retention instead of returning an expired success`(stack: Stack) =
        runBlocking<Unit> {
            var now = 1000L
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.admittedRepository(clock = { now })
                fixture.prepare(repo)
                val job = repo.prepareSnapshot { true }
                complete(repo, job.snapshotId)
                val preview = repo.previewSnapshot(job.snapshotId) { true }
                repo.activateSnapshot(preview) { true }.phase shouldBe SnapshotPhase.ACTIVE
                now += 3_600_001L
                runCatching { repo.activateSnapshot(preview) { true } }.isFailure shouldBe true
                repo.snapshots().single().phase shouldBe SnapshotPhase.INVALID
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `activation SQL failure preserves review and exact pending wire for retry`(stack: Stack) = runBlocking<Unit> {
        var fail = false
        SyncSqliteFixture(stack).use { fixture ->
            val repo = fixture.admittedRepository(failpoint = { point ->
                if (fail && point == PersistencePoint.SNAPSHOT_ACTIVATE) error("independent-activation-failure")
            })
            val keys = fixture.prepare(repo)
            repo.author(keys.advance(29), operationId = "pending-before-stage")
            val job = repo.prepareSnapshot { true }
            complete(repo, job.snapshotId)
            val preview = repo.previewSnapshot(job.snapshotId) { true }
            val before = repo.state()
            val wire = repo.outbox().map { it.bytes().toList() }
            val checkpoints = repo.checkpoints()
            fail = true
            runCatching { repo.activateSnapshot(preview) { true } }.isFailure shouldBe true
            repo.state() shouldBe before
            repo.outbox().map { it.bytes().toList() } shouldBe wire
            repo.checkpoints() shouldBe checkpoints
            repo.snapshots().single().phase shouldBe SnapshotPhase.REVIEW
            fail = false
            repo.activateSnapshot(preview) { true }.phase shouldBe SnapshotPhase.ACTIVE
            repo.outbox().map { it.bytes().toList() } shouldBe wire
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired sibling cleanup preserves fresh active generation and pending local wire`(stack: Stack) =
        runBlocking<Unit> {
            var now = 1000L
            SyncSqliteFixture(stack).use { fixture ->
                val repo = fixture.admittedRepository(clock = { now })
                val keys = fixture.prepare(repo)
                repo.author(keys.advance(31), operationId = "pending-across-sibling-expiry")
                val first = repo.prepareSnapshot { true }
                complete(repo, first.snapshotId)
                repo.activateSnapshot(repo.previewSnapshot(first.snapshotId) { true }) { true }
                now += 1_800_000L
                val fresh = repo.prepareSnapshot { true }
                complete(repo, fresh.snapshotId)
                val active = repo.activateSnapshot(repo.previewSnapshot(fresh.snapshotId) { true }) { true }
                val state = repo.state()
                val wire = repo.outbox().map { it.bytes().toList() }
                val checkpoint = repo.checkpoints()
                now += 1_800_001L
                val jobs = repo.snapshots().associateBy { it.snapshotId }
                jobs.getValue(first.snapshotId).phase shouldBe SnapshotPhase.INVALID
                jobs.getValue(fresh.snapshotId).phase shouldBe SnapshotPhase.ACTIVE
                jobs.getValue(fresh.snapshotId).generation shouldBe active.generation
                jobs.getValue(fresh.snapshotId).activationCheckpoint shouldBe active.activationCheckpoint
                repo.exportSnapshot(fresh.snapshotId) { true }.chunks.isNotEmpty() shouldBe true
                repo.state() shouldBe state
                repo.checkpoints() shouldBe checkpoint
                repo.outbox().map { it.bytes().toList() } shouldBe wire
            }
        }

    private suspend fun complete(repo: SyncPersistence, id: String) {
        repeat(64) {
            if (repo.resumeSnapshot(id) { true }.phase == SnapshotPhase.VERIFIED) return
        }
        error("Independent fixture failed to finish bounded snapshot")
    }

    private suspend fun finish(repo: SyncPersistence): SnapshotArtifact {
        val initial = repo.prepareSnapshot { true }
        repeat(64) {
            if (repo.resumeSnapshot(initial.snapshotId) { true }.phase == SnapshotPhase.VERIFIED) {
                return repo.exportSnapshot(initial.snapshotId) { true }
            }
        }
        error("Independent fixture failed to finish bounded snapshot")
    }

    private fun SyncSqliteFixture.admittedRepository(
        clock: () -> Long = System::currentTimeMillis,
        failpoint: (PersistencePoint) -> Unit = {},
    ): SyncPersistence = if (stack == Stack.MANGA) {
        MangaSyncRepository(
            requireNotNull(mangaHandler),
            SyncScope("collection", "epoch", "receiver"),
            failpoint,
            snapshotAdmissionVerifier = SnapshotAdmissionVerifier { _, _, _ -> true },
            snapshotClock = clock,
        )
    } else {
        AnimeSyncRepository(
            requireNotNull(animeHandler),
            SyncScope("collection", "epoch", "receiver"),
            failpoint,
            snapshotAdmissionVerifier = SnapshotAdmissionVerifier { _, _, _ -> true },
            snapshotClock = clock,
        )
    }
}
