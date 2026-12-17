package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncReducer
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit

class SnapshotAbruptProcessTest {
    @ParameterizedTest
    @CsvSource(
        "MANGA,SNAPSHOT_CAPTURE", "ANIME,SNAPSHOT_CAPTURE",
        "MANGA,SNAPSHOT_CHUNK", "ANIME,SNAPSHOT_CHUNK",
        "MANGA,SNAPSHOT_VERIFY", "ANIME,SNAPSHOT_VERIFY",
        "MANGA,SNAPSHOT_REPLAY", "ANIME,SNAPSHOT_REPLAY",
        "MANGA,SNAPSHOT_ACTIVATE", "ANIME,SNAPSHOT_ACTIVATE",
        "MANGA,COMMITTED", "ANIME,COMMITTED",
    )
    fun `abrupt JVM death recovers exact local operations and resumable snapshot state`(stack: Stack, cut: String) =
        runBlocking<Unit> {
            val directory = Files.createTempDirectory("snapshot-process-halt")
            try {
                val child = ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp",
                    runtimeClasspath(),
                    SnapshotCrashWriter::class.java.name,
                    stack.name,
                    directory.toString(),
                    cut,
                ).redirectErrorStream(true).redirectOutput(directory.resolve("child.log").toFile()).start()
                try {
                    check(child.waitFor(30, TimeUnit.SECONDS)) { "Snapshot crash writer timed out" }
                    check(child.exitValue() == 73) { String(Files.readAllBytes(directory.resolve("child.log"))) }
                } finally {
                    child.destroyForcibly()
                }
                val wire = Files.readAllLines(directory.resolve("outbox.b64")).map {
                    StoredOperation.decode(Base64.getDecoder().decode(it))
                }
                SyncSqliteFixture(stack, directory, create = false).use { fixture ->
                    val repo = fixture.repository()
                    repo.outbox().map { it.bytes().toList() } shouldBe wire.map { it.bytes().toList() }
                    repo.state() shouldBe SyncReducer.reduce(wire.map { it.operation })
                    val checkpoints = repo.checkpoints()
                    val sequence = fixture.scalar("SELECT next_sequence FROM sync_scope")
                    var job = repo.snapshots().singleOrNull()
                    if (cut == "SNAPSHOT_CAPTURE") {
                        job shouldBe null
                        job = repo.prepareSnapshot { true }
                    } else {
                        requireNotNull(job).phase shouldBe when (cut) {
                            "SNAPSHOT_CHUNK", "SNAPSHOT_VERIFY" -> SnapshotPhase.CAPTURED
                            "COMMITTED" -> SnapshotPhase.ACTIVE
                            else -> SnapshotPhase.REVIEW
                        }
                    }
                    val id = requireNotNull(job).snapshotId
                    repeat(20) {
                        if (job?.phase == SnapshotPhase.CAPTURED || job?.phase == SnapshotPhase.BUILDING) {
                            job = repo.resumeSnapshot(id) { true }
                        }
                    }
                    val preview = repo.previewSnapshot(id) { true }
                    repo.activateSnapshot(preview) { true }.phase shouldBe SnapshotPhase.ACTIVE
                    repo.state() shouldBe SyncReducer.reduce(wire.map { it.operation })
                    repo.outbox().map { it.bytes().toList() } shouldBe wire.map { it.bytes().toList() }
                    repo.checkpoints() shouldBe checkpoints
                    fixture.scalar("SELECT next_sequence FROM sync_scope") shouldBe sequence
                    fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                    fixture.scalar("PRAGMA foreign_key_check") shouldBe null
                }
            } finally {
                directory.toFile().deleteRecursively()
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

object SnapshotCrashWriter {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val stack = Stack.valueOf(args[0])
        val directory = Path.of(args[1])
        val cut = args[2]
        val fixture = SyncSqliteFixture(stack, directory)
        val setup = fixture.repository()
        val keys = fixture.prepare(setup)
        setup.author(keys.advance(21), operationId = "snapshot-crash-pending")
        Files.write(
            directory.resolve("outbox.b64"),
            setup.outbox().map { Base64.getEncoder().encodeToString(it.bytes()) },
        )
        val writer = fixture.repository(failpoint = { point ->
            if (point.name == cut) Runtime.getRuntime().halt(73)
        })
        var job = writer.prepareSnapshot { true }
        repeat(20) {
            if (job.phase == SnapshotPhase.CAPTURED || job.phase == SnapshotPhase.BUILDING) {
                job = writer.resumeSnapshot(job.snapshotId) { true }
            }
        }
        writer.activateSnapshot(writer.previewSnapshot(job.snapshotId) { true }) { true }
        Runtime.getRuntime().halt(73)
    }
}
