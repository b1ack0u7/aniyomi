package eu.kanade.tachiyomi.extension.sync

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class ExtensionInstallQueueBatchTest {

    @AfterEach
    fun cleanup() {
        ExtensionSyncRegistry.requestRefresh = null
    }

    @Test
    fun `withInstallBatch tracks active state and fires requestRefresh once when outermost batch drains`() =
        runBlocking<Unit> {
            val refreshes = AtomicInteger(0)
            ExtensionSyncRegistry.requestRefresh = { refreshes.incrementAndGet() }

            ExtensionInstallQueue.hasActiveInstalls() shouldBe false
            val result = ExtensionInstallQueue.withInstallBatch {
                ExtensionInstallQueue.hasActiveInstalls() shouldBe true
                refreshes.get() shouldBe 0

                ExtensionInstallQueue.withInstallBatch {
                    ExtensionInstallQueue.hasActiveInstalls() shouldBe true
                    refreshes.get() shouldBe 0
                }

                ExtensionInstallQueue.hasActiveInstalls() shouldBe true
                refreshes.get() shouldBe 0
                "ok"
            }

            result shouldBe "ok"
            ExtensionInstallQueue.hasActiveInstalls() shouldBe false
            refreshes.get() shouldBe 1
        }

    @Test
    fun `withInstallBatch still drains and requests refresh when block throws`() = runBlocking<Unit> {
        val refreshes = AtomicInteger(0)
        ExtensionSyncRegistry.requestRefresh = { refreshes.incrementAndGet() }

        shouldThrow<IllegalStateException> {
            ExtensionInstallQueue.withInstallBatch {
                ExtensionInstallQueue.hasActiveInstalls() shouldBe true
                error("boom")
            }
        }

        ExtensionInstallQueue.hasActiveInstalls() shouldBe false
        refreshes.get() shouldBe 1
    }
}
