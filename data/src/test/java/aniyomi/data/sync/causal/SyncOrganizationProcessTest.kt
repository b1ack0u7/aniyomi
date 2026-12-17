package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class SyncOrganizationProcessTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `JVM termination keeps category membership event intention and checkpoint atomic`(stack: Stack) =
        runBlocking<Unit> {
            for (committed in listOf(false, true)) {
                val directory = Files.createTempDirectory("sync-organization-halt")
                try {
                    val process = ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        runtimeClasspath(),
                        SyncOrganizationCrashWriter::class.java.name,
                        stack.name,
                        directory.toString(),
                        committed.toString(),
                    ).redirectErrorStream(true).redirectOutput(directory.resolve("child.log").toFile()).start()
                    try {
                        check(process.waitFor(30, TimeUnit.SECONDS)) { "Organization crash writer timed out" }
                        check(process.exitValue() == 73) {
                            "Organization crash writer failed: ${String(
                                Files.readAllBytes(directory.resolve("child.log")),
                            )}"
                        }
                    } finally {
                        process.destroyForcibly()
                    }
                    SyncSqliteFixture(stack, directory, create = false).use { f ->
                        val repo = f.repository()
                        f.scalar("SELECT count(*) FROM category WHERE id > 0") shouldBe "1"
                        f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe if (committed) "1" else "0"
                        f.scalar("SELECT count(*) FROM sync_event") shouldBe if (committed) "3" else "2"
                        f.scalar("SELECT next_sequence FROM sync_scope") shouldBe if (committed) "4" else "3"
                        repo.checkpoints() shouldBe mapOf("phone" to if (committed) 3L else 2L)
                        val key = EditionKey("collection", stack, 1, "/title")
                        val category = "00000000-0000-0000-0000-000000000003"
                        val basis = setOf("create-category")
                        if (committed) {
                            val exact = repo.outbox().single { it.operation.operationId == "crash-membership" }
                            exact.operation.basis shouldBe basis
                            repo.receive(exact.bytes())
                            repo.outbox().single { it.operation.operationId == "crash-membership" } shouldBe exact
                        } else {
                            repo.author(
                                SetMemberships(key.id, setOf(category)),
                                basis,
                                operationId = "crash-membership",
                            ).operation.sequence shouldBe 3L
                        }
                        f.scalar("SELECT count(*) FROM ${f.membershipTable}") shouldBe "1"
                        f.scalar("PRAGMA integrity_check") shouldBe "ok"
                        f.scalar("PRAGMA foreign_key_check") shouldBe null
                    }
                } finally {
                    directory.toFile().deleteRecursively()
                }
            }
        }

    private fun runtimeClasspath(): String {
        val entries = requireNotNull(System.getProperty("java.class.path")).split(File.pathSeparator).toMutableSet()
        var loader: ClassLoader? = javaClass.classLoader
        while (loader != null) {
            if (loader is URLClassLoader) entries += loader.urLs.map { Path.of(it.toURI()).toString() }
            loader = loader.parent
        }
        return entries.joinToString(File.pathSeparator)
    }
}

object SyncOrganizationCrashWriter {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val stack = Stack.valueOf(args[0])
        val committed = args[2].toBooleanStrict()
        val f = SyncSqliteFixture(stack, Path.of(args[1]))
        val (title) = f.seed()
        val setup = f.repository()
        val key = EditionKey("collection", stack, 1, "/title")
        setup.bindEdition(key, title)
        setup.author(DeclareEdition(key, "Title", "Source"))
        val category = "00000000-0000-0000-0000-000000000003"
        val create = setup.author(CreateCategory(category, "Personal"), operationId = "create-category")
        val writer = f.repository(failpoint = {
            if (!committed && it == PersistencePoint.PROJECTION) Runtime.getRuntime().halt(73)
        })
        writer.author(
            SetMemberships(key.id, setOf(category)),
            setOf(create.operation.operationId),
            operationId = "crash-membership",
        )
        Runtime.getRuntime().halt(73)
    }
}
