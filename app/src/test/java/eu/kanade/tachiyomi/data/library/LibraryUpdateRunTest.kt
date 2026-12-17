package eu.kanade.tachiyomi.data.library

import aniyomi.domain.sync.causal.CatalogMutationPolicy
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class LibraryUpdateRunTest {

    @Test
    fun `integration installed before the update cannot start a previously populated queue`() = runTest {
        val previousProvider = ContentSessions.provider
        try {
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            val policy = CatalogMutationPolicy.capture()
            var enqueueAttempts = 0
            var starts = 0
            val run = LibraryUpdateRun(
                startDownloads = { starts++ },
                onSuccess = {},
                canDownload = { policy.permitsAutomaticDownloads },
            )
            run.execute {
                queueDownloads {
                    enqueueAttempts++
                    true
                }
                LibraryUpdateSummary(1, 0)
            }

            enqueueAttempts shouldBe 0
            starts shouldBe 0
        } finally {
            ContentSessions.provider = previousProvider
        }
    }

    @Test
    fun `provider ABA during enqueue expires the sink and prevents automatic start`() = runTest {
        val previousProvider = ContentSessions.provider
        try {
            ContentSessions.provider = null
            val policy = CatalogMutationPolicy.capture()
            var inserted = 0
            var starts = 0
            val run = LibraryUpdateRun(
                startDownloads = { starts++ },
                onSuccess = {},
                canDownload = { policy.permitsAutomaticDownloads },
            )
            run.execute {
                queueDownloads { isCurrent ->
                    isCurrent().also { if (it) inserted++ }
                }
                queueDownloads { isCurrent ->
                    ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
                    ContentSessions.provider = null
                    isCurrent().also { if (it) inserted++ }
                }
                LibraryUpdateSummary(2, 0)
            }

            inserted shouldBe 1
            starts shouldBe 0
        } finally {
            ContentSessions.provider = previousProvider
        }
    }

    @Test
    fun `expired category context at the sink denies insertion and starting a previously populated queue`() = runTest {
        var categoryCurrent = true
        var inserted = 0
        var starts = 0
        val run = LibraryUpdateRun(
            startDownloads = { starts++ },
            onSuccess = {},
            canDownload = { categoryCurrent },
        )
        run.execute {
            queueDownloads { isCurrent ->
                isCurrent().also { if (it) inserted++ }
            }
            queueDownloads { isCurrent ->
                categoryCurrent = false
                isCurrent().also { if (it) inserted++ }
            }
            LibraryUpdateSummary(2, 0)
        }

        inserted shouldBe 1
        starts shouldBe 0
    }

    @Test
    fun `cancellation during synchronous finalization does not record success`() = runTest {
        var successfulRuns = 0
        var downloadsStarted = 0
        val run = LibraryUpdateRun({ downloadsStarted++ }, { successfulRuns++ })
        val worker = launch {
            run.execute {
                queueDownloads { true }
                currentCoroutineContext().cancel()
                LibraryUpdateSummary(1, 0)
            }
        }

        worker.join()

        worker.isCancelled shouldBe true
        successfulRuns shouldBe 0
        downloadsStarted shouldBe 1
    }

    @Test
    fun `cancellation starts queued downloads after all sources stop without recording success`() = runTest {
        val queued = CompletableDeferred<Unit>()
        val slowSourceStarted = CompletableDeferred<Unit>()
        var slowSourceStopped = false
        var downloadsStarted = 0
        var successfulRuns = 0
        val run = LibraryUpdateRun(
            startDownloads = {
                slowSourceStopped shouldBe true
                downloadsStarted++
            },
            onSuccess = { successfulRuns++ },
        )
        val worker = launch {
            run.execute {
                coroutineScope {
                    launch {
                        slowSourceStarted.await()
                        queueDownloads { queued.complete(Unit) }
                    }
                    launch {
                        try {
                            slowSourceStarted.complete(Unit)
                            awaitCancellation()
                        } finally {
                            slowSourceStopped = true
                        }
                    }
                }
                LibraryUpdateSummary(1, 0)
            }
        }

        queued.await()
        downloadsStarted shouldBe 0
        worker.cancelAndJoin()

        downloadsStarted shouldBe 1
        successfulRuns shouldBe 0
        worker.isCancelled shouldBe true
    }

    @Test
    fun `successful parallel sources start downloads once after the update finishes`() = runTest {
        var queued = 0
        var downloadsStarted = 0
        var successfulRuns = 0
        val run = LibraryUpdateRun(
            startDownloads = {
                queued shouldBe 5
                downloadsStarted++
            },
            onSuccess = { successfulRuns++ },
        )

        val summary = run.execute {
            coroutineScope {
                repeat(5) {
                    launch {
                        queueDownloads {
                            queued++
                            true
                        }
                    }
                }
            }
            downloadsStarted shouldBe 0
            LibraryUpdateSummary(5, 0)
        }

        summary shouldBe LibraryUpdateSummary(5, 0)
        downloadsStarted shouldBe 1
        successfulRuns shouldBe 1
    }

    @Test
    fun `partial source failures still start saved downloads without advancing success timestamp`() = runTest {
        var downloadsStarted = 0
        var successfulRuns = 0
        val run = LibraryUpdateRun({ downloadsStarted++ }, { successfulRuns++ })

        run.execute {
            queueDownloads { true }
            LibraryUpdateSummary(2, 1)
        }

        downloadsStarted shouldBe 1
        successfulRuns shouldBe 0
    }

    @Test
    fun `failure during finalization does not strand downloads or record a successful run`() = runTest {
        var downloadsStarted = 0
        var successfulRuns = 0
        val run = LibraryUpdateRun({ downloadsStarted++ }, { successfulRuns++ })

        val error = runCatching {
            run.execute {
                queueDownloads { true }
                throw IllegalStateException("notification failed")
            }
        }.exceptionOrNull()

        error?.message shouldBe "notification failed"
        downloadsStarted shouldBe 1
        successfulRuns shouldBe 0
    }

    @Test
    fun `a run without downloads records success without resuming a paused queue`() = runTest {
        var downloadsStarted = 0
        var successfulRuns = 0
        val run = LibraryUpdateRun({ downloadsStarted++ }, { successfulRuns++ })

        run.execute { LibraryUpdateSummary(0, 0) }

        downloadsStarted shouldBe 0
        successfulRuns shouldBe 1
    }

    @Test
    fun `a rejected enqueue does not resume downloads`() = runTest {
        var downloadsStarted = 0
        val run = LibraryUpdateRun({ downloadsStarted++ }, {})

        run.execute {
            queueDownloads { false }
            LibraryUpdateSummary(0, 1)
        }

        downloadsStarted shouldBe 0
    }
}
