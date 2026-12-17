package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class NotificationCaptureBoundaryTest {
    @AfterEach
    fun restore() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public boundary spans the physical lookup without adopting privacy ABA`(stack: Stack) = runBlocking<Unit> {
        val boundary = NotificationCaptureBoundary { false }
        boundary.observeTargets(stack, listOf(SecondaryContentIdentity(1, 2, "/title", 3, "/child"))) shouldBe true
        ContentPrivacyBoundary.invalidate()
        boundary.current() shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider replacement during first target await cannot rearm capture`(stack: Stack) = runBlocking<Unit> {
        lateinit var provider: ContentSyncProvider
        provider = ContentSyncProvider { _, _, _ ->
            ContentSessions.provider = null
            ContentSessions.provider = provider
            null
        }
        ContentSessions.provider = provider
        val boundary = NotificationCaptureBoundary { false }
        boundary.observeTargets(stack, listOf(SecondaryContentIdentity(1, 2, "/title", 3, "/child"))) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA during physical lookup cannot adopt a fresh session`(stack: Stack) = runBlocking<Unit> {
        val boundary = NotificationCaptureBoundary { false }
        boundary.observeTargets(stack, listOf(SecondaryContentIdentity(1, 2, "/title", 3, "/child"))) shouldBe true
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        boundary.current() shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private capture boundary never becomes public after mode exit`(stack: Stack) = runBlocking<Unit> {
        var private = true
        val boundary = NotificationCaptureBoundary { private }
        private = false
        boundary.observeTargets(stack, listOf(SecondaryContentIdentity(1, 2, "/title", 3, "/child"))) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `target replacement during physical lookup cannot adopt the new binding`(stack: Stack) = runBlocking<Unit> {
        val repository = mockk<SyncPersistence>()
        every { repository.scope } returns SyncScope("collection", "epoch", "device")
        val edition = EditionKey("collection", stack, 2, "/title")
        val original = ContentSyncTarget(repository, edition, ItemKey(edition.id, "/child"))
        var target: ContentSyncTarget? = original
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> target }
        val boundary = NotificationCaptureBoundary { false }
        boundary.observeTargets(stack, listOf(SecondaryContentIdentity(1, 2, "/title", 3, "/child"))) shouldBe true
        target = null
        boundary.validate() shouldBe false
        target = original
        boundary.validate() shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `organization scope changes during physical lookup expire unbound capture`(stack: Stack) = runBlocking<Unit> {
        val first = mockk<SyncPersistence>()
        val next = mockk<SyncPersistence>()
        every { first.scope } returns SyncScope("collection", "epoch", "device")
        every { next.scope } returns SyncScope("collection", "next", "device")
        var organization: SyncPersistence? = first
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack): SyncPersistence? = organization
        }
        val boundary = NotificationCaptureBoundary { false }
        boundary.observeTargets(stack, listOf(SecondaryContentIdentity(1, 2, "/title", 3, "/child"))) shouldBe true
        organization = next
        boundary.validate() shouldBe false
        organization = first
        boundary.validate() shouldBe false
    }
}
