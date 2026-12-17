package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class SyncAbruptProcessTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `process halt during projection rolls back and halt after commit preserves exact operation`(stack: Stack) =
        runBlocking {
            for (committed in listOf(false, true)) {
                val directory = Files.createTempDirectory("sync-process-halt")
                try {
                    val process = ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        runtimeClasspath(),
                        SyncCrashWriter::class.java.name,
                        stack.name,
                        directory.toString(),
                        committed.toString(),
                    ).redirectErrorStream(true).redirectOutput(directory.resolve("child.log").toFile()).start()
                    try {
                        check(process.waitFor(30, TimeUnit.SECONDS)) { "Crash writer timed out" }
                        check(process.exitValue() == 71) {
                            "Crash writer failed: ${String(Files.readAllBytes(directory.resolve("child.log")))}"
                        }
                    } finally {
                        process.destroyForcibly()
                    }
                    SyncSqliteFixture(stack, directory, create = false).use { f ->
                        val repository = f.repository(SyncScope("collection", "epoch", "phone"))
                        val key = EditionKey("collection", stack, 1, "/title")
                        f.scalar("SELECT favorite FROM ${f.titleTable}") shouldBe if (committed) "1" else "0"
                        f.scalar("SELECT count(*) FROM sync_event") shouldBe if (committed) "2" else "1"
                        f.scalar("SELECT next_sequence FROM sync_scope") shouldBe if (committed) "3" else "2"
                        repository.checkpoints()["phone"] shouldBe if (committed) 2L else 1L
                        repository.state().registers[FieldRef(Field.FAVORITE, editionId = key.id)]?.value shouldBe
                            if (committed) Value.BooleanValue(true) else null
                        val outgoing = repository.outbox()
                        outgoing.size shouldBe if (committed) 2 else 1
                        if (committed) {
                            val exact = outgoing.single { it.operation.operationId == "crash-write" }
                            repository.receive(exact.bytes())
                            repository.outbox().single { it.operation.operationId == "crash-write" } shouldBe exact
                            f.scalar("SELECT count(*) FROM sync_event") shouldBe "2"
                        } else {
                            repository.author(SetFavorite(key.id, true), operationId = "crash-write")
                                .operation.sequence shouldBe 2L
                        }
                        f.scalar("PRAGMA integrity_check") shouldBe "ok"
                        f.scalar("PRAGMA foreign_key_check") shouldBe null
                    }
                } finally {
                    directory.toFile().deleteRecursively()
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

object SyncCrashWriter {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val stack = Stack.valueOf(args[0])
        val committed = args[2].toBooleanStrict()
        val fixture = SyncSqliteFixture(stack, Path.of(args[1]))
        val (titleId) = fixture.seed()
        val scope = SyncScope("collection", "epoch", "phone")
        val key = EditionKey(scope.collectionId, stack, 1, "/title")
        val setup = fixture.repository(scope)
        setup.author(DeclareEdition(key, "Title", "Source"))
        setup.bindEdition(key, titleId)
        val writer = fixture.repository(scope) { point ->
            if (!committed && point == PersistencePoint.PROJECTION) Runtime.getRuntime().halt(71)
        }
        writer.author(SetFavorite(key.id, true), operationId = "crash-write")
        Runtime.getRuntime().halt(71)
    }
}
