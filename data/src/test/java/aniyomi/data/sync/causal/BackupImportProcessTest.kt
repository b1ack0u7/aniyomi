package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.stream.Stream

class BackupImportProcessTest {
    @ParameterizedTest
    @MethodSource("processCases")
    fun `actual process death resumes only the committed backup import prefix`(stack: Stack, committed: Boolean) =
        runBlocking<Unit> {
            val directory = Files.createTempDirectory("backup-import-halt")
            try {
                val process = ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp",
                    runtimeClasspath(),
                    BackupImportCrashWriter::class.java.name,
                    stack.name,
                    directory.toString(),
                    committed.toString(),
                ).redirectErrorStream(true).redirectOutput(directory.resolve("child.log").toFile()).start()
                try {
                    check(process.waitFor(30, TimeUnit.SECONDS)) { "Incorporation crash writer timed out" }
                    check(process.exitValue() == 79) {
                        "Incorporation crash writer failed: ${String(
                            Files.readAllBytes(directory.resolve("child.log")),
                        )}"
                    }
                } finally {
                    process.destroyForcibly()
                }
                SyncSqliteFixture(stack, directory, create = false).use { f ->
                    val repository = f.repository()
                    var job = repository.backupImportJobs().single()
                    job.completed shouldBe if (committed) 2 else 1
                    job.status shouldBe LocalIncorporationStatus.RUNNING
                    f.scalar("SELECT COUNT(*) FROM sync_event WHERE status!='applied'") shouldBe "0"
                    f.scalar("PRAGMA integrity_check") shouldBe "ok"
                    f.scalar("PRAGMA foreign_key_check") shouldBe null
                    while (job.status == LocalIncorporationStatus.RUNNING) {
                        job = repository.resumeBackupImport(job.jobId, 1) { true }
                    }
                    job.status shouldBe LocalIncorporationStatus.COMPLETE
                    f.scalar("SELECT COUNT(*) FROM ${f.titleTable} WHERE favorite=1") shouldBe "3"
                    f.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='edition'") shouldBe "3"
                    val outbox = repository.outbox()
                    repository.resumeBackupImport(job.jobId, 1) { true } shouldBe job
                    repository.outbox() shouldBe outbox
                    outbox.map { it.operation.operationId }.distinct().size shouldBe outbox.size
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

    companion object {
        @JvmStatic
        fun processCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            listOf(false, true).map { committed -> Arguments.of(stack, committed) }
        }.stream()
    }
}

object BackupImportCrashWriter {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val stack = Stack.valueOf(args[0])
        val committed = args[2].toBooleanStrict()
        val f = SyncSqliteFixture(stack, Path.of(args[1]))
        val setup = f.repository()
        val source = aniyomi.domain.sync.causal.BackupImportSource(
            "e".repeat(64),
            stack,
            listOf("/one", "/two", "/three").map {
                aniyomi.domain.sync.causal.BackupImportTitle(51, it, it, true, emptyList(), listOf(1))
            },
            listOf(aniyomi.domain.sync.causal.BackupImportCategory(1, "Imported category", 1)),
            seasonsPresent = false,
        )
        val preview = setup.previewBackupImport(source) { true }
        val job = setup.startBackupImport(preview) { true }
        setup.resumeBackupImport(job.jobId, 1) { true }
        val writer = f.repository(failpoint = {
            if (!committed && it == PersistencePoint.OUTBOX) Runtime.getRuntime().halt(79)
        })
        writer.resumeBackupImport(job.jobId, 1) { true }
        Runtime.getRuntime().halt(79)
    }
}
