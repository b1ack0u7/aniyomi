package eu.kanade.domain.sync

import eu.kanade.tachiyomi.sync.v3.LatteSyncFailure
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors

class LibrarySyncV3RecoveryReviewTest {
    @Test
    fun `reviewRecovery runs disk work on IO dispatcher and restarts only after success`() = runBlocking<Unit> {
        val events = mutableListOf<String>()
        val ioThreads = mutableListOf<Thread>()
        var workerThread: Thread? = null
        var restartThread: Thread? = null
        val callerThread = Thread.currentThread()
        val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "recovery-io-worker").also { workerThread = it }
        }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            LibrarySyncV3Platform.reviewRecovery(
                ioDispatcher = ioDispatcher,
                hasProtectedDrafts = {
                    ioThreads += Thread.currentThread()
                    events += "drafts"
                    false
                },
                clearPendingCaches = {
                    ioThreads += Thread.currentThread()
                    events += "clear"
                },
                archiveAndSelect = {
                    ioThreads += Thread.currentThread()
                    events += "archive"
                },
                fenceForProfileSwitch = {
                    ioThreads += Thread.currentThread()
                    events += "fence"
                },
                acceptRecovery = {
                    ioThreads += Thread.currentThread()
                    events += "accept"
                },
                finishAndRestart = {
                    restartThread = Thread.currentThread()
                    events += "restart"
                },
            )
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }

        events shouldBe listOf("drafts", "clear", "archive", "fence", "accept", "restart")
        ioThreads.all { it === workerThread } shouldBe true
        restartThread shouldBe callerThread
    }

    @Test
    fun `reviewRecovery does not kill process or fence runtime when archiveAndSelect throws`() = runBlocking<Unit> {
        val events = mutableListOf<String>()

        val failure = runCatching {
            LibrarySyncV3Platform.reviewRecovery(
                hasProtectedDrafts = {
                    events += "drafts"
                    false
                },
                clearPendingCaches = { events += "clear" },
                archiveAndSelect = {
                    events += "archive"
                    throw IllegalStateException("backup failed")
                },
                fenceForProfileSwitch = { events += "fence" },
                acceptRecovery = { events += "accept" },
                finishAndRestart = { events += "restart" },
            )
        }.exceptionOrNull()

        (failure is IllegalStateException) shouldBe true
        events shouldBe listOf("drafts", "clear", "archive")
    }

    @Test
    fun `reviewRecovery does not kill process when protected drafts are pending`() = runBlocking<Unit> {
        val events = mutableListOf<String>()

        val failure = runCatching {
            LibrarySyncV3Platform.reviewRecovery(
                hasProtectedDrafts = {
                    events += "drafts"
                    true
                },
                clearPendingCaches = { events += "clear" },
                archiveAndSelect = { events += "archive" },
                fenceForProfileSwitch = { events += "fence" },
                acceptRecovery = { events += "accept" },
                finishAndRestart = { events += "restart" },
            )
        }.exceptionOrNull() as LatteSyncFailure

        failure.code shouldBe "protected-drafts-pending"
        events shouldBe listOf("drafts")
    }

    @Test
    fun `reviewRecovery does not kill process when acceptRecovery fails or cancels`() = runBlocking<Unit> {
        val acceptEvents = mutableListOf<String>()
        val acceptFailure = runCatching {
            LibrarySyncV3Platform.reviewRecovery(
                hasProtectedDrafts = { false },
                clearPendingCaches = { acceptEvents += "clear" },
                archiveAndSelect = { acceptEvents += "archive" },
                fenceForProfileSwitch = { acceptEvents += "fence" },
                acceptRecovery = {
                    acceptEvents += "accept"
                    throw IllegalStateException("keystore failed")
                },
                finishAndRestart = { acceptEvents += "restart" },
            )
        }.exceptionOrNull()

        (acceptFailure is IllegalStateException) shouldBe true
        acceptEvents shouldBe listOf("clear", "archive", "fence", "accept")

        val cancelEvents = mutableListOf<String>()
        val cancelFailure = runCatching {
            LibrarySyncV3Platform.reviewRecovery(
                hasProtectedDrafts = { false },
                clearPendingCaches = { cancelEvents += "clear" },
                archiveAndSelect = { throw CancellationException("cancelled") },
                fenceForProfileSwitch = { cancelEvents += "fence" },
                acceptRecovery = { cancelEvents += "accept" },
                finishAndRestart = { cancelEvents += "restart" },
            )
        }.exceptionOrNull()

        (cancelFailure is CancellationException) shouldBe true
        cancelEvents shouldBe listOf("clear")
    }
}
