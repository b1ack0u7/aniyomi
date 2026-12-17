package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class PrivacyControlRecoveryTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SQL abort and exceptions roll back requests receipts retained bytes and projections`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                var fail: PersistencePoint? = null
                val repository = fixture.controlledRepository(authority, failpoint = {
                    if (it ==
                        fail
                    ) {
                        error("injected-$it")
                    }
                })
                val keys = fixture.prepare(repository)
                authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                repository.author(keys.activity("recover"), operationId = "recover-held")
                repository.author(ClearHistory(HistoryScope()), operationId = "recover-clear")
                repository.author(keys.advance(55), operationId = "recover-progress")
                val heldBytes = fixture.scalar(
                    "SELECT hex(original_bytes) FROM sync_outbox WHERE operation_id='recover-held'",
                )
                val checkpoints = repository.checkpoints()
                fail = PersistencePoint.CONTROL_REQUEST
                runCatching { repository.preparePrivacyControls() }.isFailure shouldBe true
                fixture.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                fail = null
                fixture.execute(
                    "CREATE TRIGGER fail_control BEFORE INSERT ON sync_control " +
                        "BEGIN SELECT RAISE(ABORT, 'real-sql-control-abort'); END",
                )
                runCatching { repository.preparePrivacyControls() }.isFailure shouldBe true
                fixture.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                fixture.execute("DROP TRIGGER fail_control")
                val request = repository.preparePrivacyControls().single()
                val receipt = authority.reconcile("account", "phone", request)
                for (point in listOf(PersistencePoint.CONTROL_RECEIPT, PersistencePoint.CONTROL_RELEASE)) {
                    fail = point
                    runCatching { repository.reconcilePrivacy(request, receipt) }.isFailure shouldBe true
                    repository.privacyReceipts() shouldBe emptyList()
                    fixture.scalar(
                        "SELECT hex(original_bytes) FROM sync_outbox WHERE operation_id='recover-held'",
                    ) shouldBe
                        heldBytes
                    repository.checkpoints() shouldBe checkpoints
                    fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "55"
                }
                fail = null
                fixture.execute(
                    "CREATE TRIGGER fail_release BEFORE DELETE ON sync_outbox " +
                        "WHEN old.operation_id='recover-held' BEGIN SELECT RAISE(ABORT, 'real-sql-release-abort'); END",
                )
                runCatching { repository.reconcilePrivacy(request, receipt) }.isFailure shouldBe true
                repository.privacyReceipts() shouldBe emptyList()
                fixture.scalar("SELECT hex(original_bytes) FROM sync_outbox WHERE operation_id='recover-held'") shouldBe
                    heldBytes
                fixture.execute("DROP TRIGGER fail_release")
                repository.reconcilePrivacy(request, receipt)
                repository.privacyReceipts().single() shouldBe receipt
                fixture.scalar("SELECT count(*) FROM sync_outbox WHERE suppressed=1") shouldBe "0"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reconciling many already-redacted privacy controls avoids quadratic replays and preserves state`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.controlledRepository(authority)
                val keys = fixture.prepare(repository)
                authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                val count = 40
                for (index in 0 until count) {
                    repository.author(keys.activity("bulk-$index"), operationId = "bulk-act-$index")
                }
                repository.author(ClearHistory(HistoryScope()), operationId = "bulk-clear")
                repository.author(keys.advance(77), operationId = "bulk-progress")
                val requests = repository.preparePrivacyControls()
                requests.size shouldBe count
                val startNanos = System.nanoTime()
                for (request in requests) {
                    val receipt = authority.reconcile("account", "phone", request)
                    repository.reconcilePrivacy(request, receipt)
                }
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                (elapsedMs < 15_000L) shouldBe true
                repository.privacyReceipts().size shouldBe count
                fixture.scalar("SELECT count(*) FROM sync_outbox WHERE suppressed=1") shouldBe "0"
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "77"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `abrupt JVM halt before and after control commits recovers durable requests receipts and release`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            for (mode in listOf(
                "request-before",
                "request-after",
                "receipt-before",
                "release-before",
                "receipt-after",
            )) {
                val directory = Files.createTempDirectory("privacy-control-halt")
                val authorityPath = directory.resolve("authority.db")
                val process = ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp",
                    runtimeClasspath(),
                    PrivacyControlCrashWriter::class.java.name,
                    stack.name,
                    directory.toString(),
                    authorityPath.toString(),
                    mode,
                ).redirectErrorStream(true).redirectOutput(directory.resolve("child.log").toFile()).start()
                try {
                    check(process.waitFor(30, TimeUnit.SECONDS)) { "Control crash writer timed out" }
                    check(process.exitValue() == 72) {
                        "Control crash writer failed: ${String(Files.readAllBytes(directory.resolve("child.log")))}"
                    }
                } finally {
                    process.destroyForcibly()
                }
                ControlledPrivacyAuthority(authorityPath).use { authority ->
                    SyncSqliteFixture(stack, directory, create = false).use { fixture ->
                        val repository = fixture.controlledRepository(authority)
                        val requestCommitted = mode != "request-before"
                        val receiptCommitted = mode == "receipt-after"
                        fixture.scalar("SELECT count(*) FROM sync_control") shouldBe if (requestCommitted) "1" else "0"
                        fixture.scalar("SELECT count(*) FROM sync_control WHERE receipt_bytes IS NOT NULL") shouldBe
                            if (receiptCommitted) "1" else "0"
                        fixture.scalar("SELECT count(*) FROM sync_outbox WHERE operation_id='crash-held'") shouldBe
                            if (receiptCommitted) "0" else "1"
                        repository.checkpoints()["phone"] shouldBe 5L
                        fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "88"
                        fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "0"
                        val request = repository.preparePrivacyControls().single()
                        val receipt = authority.reconcile("account", "phone", request)
                        repository.reconcilePrivacy(request, receipt)
                        repository.privacyReceipts().single() shouldBe receipt
                        repository.privacyHeld() shouldBe emptyList()
                        fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `receiver control abort between technical dot and barrier rolls back the whole transaction`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { sender ->
                    SyncSqliteFixture(stack).use { receiver ->
                        val source = sender.controlledRepository(authority)
                        val keys = sender.prepare(source)
                        authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                        source.author(keys.activity("receiver-crash"), operationId = "receiver-held")
                        source.author(ClearHistory(HistoryScope()), operationId = "receiver-barrier")
                        val request = source.preparePrivacyControls().single()
                        val receipt = authority.reconcile("account", "phone", request)
                        var fail: PersistencePoint? = null
                        val target = receiver.controlledRepository(authority, "tablet", failpoint = {
                            if (it == fail) error("receiver-fail-$it")
                        })
                        for (point in listOf(
                            PersistencePoint.EVENT,
                            PersistencePoint.CONTROL_RECEIPT,
                            PersistencePoint.CONTROL_RELEASE,
                        )) {
                            fail = point
                            runCatching { target.reconcilePrivacy(request, receipt) }.isFailure shouldBe true
                            receiver.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                            receiver.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                            receiver.scalar("SELECT count(*) FROM sync_checkpoint") shouldBe "0"
                        }
                        fail = null
                        receiver.execute(
                            "CREATE TRIGGER fail_barrier BEFORE INSERT ON sync_event " +
                                "WHEN new.operation_id='receiver-barrier' BEGIN SELECT RAISE(ABORT, 'control-barrier-abort'); END",
                        )
                        runCatching { target.reconcilePrivacy(request, receipt) }.isFailure shouldBe true
                        receiver.scalar("SELECT count(*) FROM sync_event") shouldBe "0"
                        receiver.scalar("SELECT count(*) FROM sync_control") shouldBe "0"
                        receiver.execute("DROP TRIGGER fail_barrier")
                        target.reconcilePrivacy(request, receipt)
                        receiver.scalar("SELECT count(*) FROM sync_event") shouldBe "2"
                        target.checkpoints() shouldBe emptyMap()
                        target.privacyReceipts().single() shouldBe receipt
                        authority.downloads(SyncScope("collection", "epoch", "tablet"), stack).forEach {
                            target.receive(it.bytes())
                        }
                        source.outbox().filter { it.operation.sequence <= 2 }.forEach { target.receive(it.bytes()) }
                        target.checkpoints()["phone"] shouldBe 4L
                        target.state().history.eligibleActivities shouldBe emptyMap()
                        target.outbox() shouldBe emptyList()
                    }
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

object PrivacyControlCrashWriter {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking<Unit> {
        val stack = Stack.valueOf(args[0])
        val directory = Path.of(args[1])
        val mode = args[3]
        val authority = ControlledPrivacyAuthority(Path.of(args[2]))
        val fixture = SyncSqliteFixture(stack, directory)
        val setup = fixture.controlledRepository(authority)
        val keys = fixture.prepare(setup)
        authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
        setup.author(keys.activity("crash-session"), operationId = "crash-held")
        setup.author(ClearHistory(HistoryScope()), operationId = "crash-barrier")
        setup.author(keys.advance(88), operationId = "crash-progress")
        val repository = fixture.controlledRepository(authority, failpoint = { point ->
            val halt = when (mode) {
                "request-before" -> point == PersistencePoint.CONTROL_REQUEST
                "receipt-before" -> point == PersistencePoint.CONTROL_RECEIPT
                "release-before" -> point == PersistencePoint.CONTROL_RELEASE
                else -> false
            }
            if (halt) Runtime.getRuntime().halt(72)
        })
        val request = repository.preparePrivacyControls().single()
        if (mode == "request-after") Runtime.getRuntime().halt(72)
        val receipt = authority.reconcile("account", "phone", request)
        repository.reconcilePrivacy(request, receipt)
        Runtime.getRuntime().halt(72)
    }
}
