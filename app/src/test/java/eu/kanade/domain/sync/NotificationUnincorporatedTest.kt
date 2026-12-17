package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class NotificationUnincorporatedTest {
    @AfterEach
    fun restore() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `active scope with missing title target rejects download before legacy database lookup`(stack: Stack) =
        runBlocking<Unit> {
            val repository = mockk<SyncPersistence>()
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
            }
            NotificationContentRows.eligible(
                stack,
                listOf(SecondaryContentIdentity(7, 1, "/title", 8, "/child", 10, 11, emptySet(), emptySet())),
            ) shouldBe false
        }
}
