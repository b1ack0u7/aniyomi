package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ContentCaptureStartupTest {
    @Test
    fun `cold startup captures the restored provider after local readiness instead of a revoked startup guard`() =
        runBlocking<Unit> {
            val previous = ContentSessions.provider
            try {
                fun installStartup() {
                    ContentSessions.provider = object : ContentSyncProvider, ContentCaptureReadiness {
                        override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? =
                            error("Startup guard cannot supply an observed target")

                        override suspend fun awaitCaptureReady() {
                            ContentSessions.provider = null
                        }
                    }
                }
                installStartup()
                ContentSessions.open(Stack.MANGA, 1, 2, false).let {
                    it.isCurrentContext shouldBe true
                    it.permitsLegacyWrites shouldBe true
                    it.close()
                }
                for (stack in Stack.entries) {
                    installStartup()
                    val organization = OrganizationSessions.open(stack, false)
                    organization.isCurrent shouldBe true
                    organization.permitsLegacyWrites shouldBe true
                    organization.close()
                }
                installStartup()
                val sessions = ContentSessions.openBatch(Stack.ANIME, 1, listOf(2, 3), false)
                sessions.values.forEach {
                    requireNotNull(it).isCurrentContext shouldBe true
                    it.close()
                }
            } finally {
                ContentSessions.provider = previous
            }
        }
}
