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
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class NotificationNavigationTest {
    private val retained = mutableListOf<Pair<PublicNotificationActions, String>>()

    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        mockkObject(SecondaryContentRows, NotificationContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { NotificationContentRows.eligible(any(), any()) } returns true
    }

    @AfterEach
    fun cleanup() {
        retained.forEach { (registry, token) -> registry.cancel(token) }
        ContentSessions.provider = null
        unmockkObject(SecondaryContentRows, NotificationContentRows)
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `public gateway dispatches the exact observed destination once and closes its RAM origin`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        val f = Fixture(stack, title)
        val token = f.capture(backgroundScope).shouldNotBeNull()
        var opened = 0
        lateinit var consumed: PublicNotificationActions.Origin
        NotificationNavigation.dispatch(token, f.action) { origin ->
            consumed = origin
            origin.stack shouldBe stack
            origin.parentId shouldBe 7
            origin.source shouldBe 1
            origin.url shouldBe "/title"
            origin.groupId shouldBe 123
            origin.selection?.identities shouldBe listOf(f.identity)
            origin.selection?.isPrivate shouldBe false
            origin.isCurrent shouldBe true
            opened++
            true
        } shouldBe true
        consumed.isCurrent shouldBe false
        NotificationNavigation.dispatch(token, f.action) {
            opened++
            true
        } shouldBe false
        opened shouldBe 1
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `scoped navigation validates the original destination without authoring content or history before handoff`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        unmockkObject(NotificationContentRows)
        val repository = mockk<SyncPersistence>()
        val edition = EditionKey("collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        every { repository.scope } returns SyncScope("collection", "epoch", "device")
        coEvery { repository.state() } returns SyncReducer.reduce(emptyList())
        coEvery { repository.categoryBindings() } returns emptyMap()
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget {
                stack shouldBe edition.stack
                editionId shouldBe 7
                itemId shouldBe if (title) -1 else 8
                return ContentSyncTarget(repository, edition, item.takeUnless { title })
            }
        }
        val f = Fixture(stack, title)
        val token = f.capture(backgroundScope).shouldNotBeNull()
        var opened = 0
        NotificationNavigation.dispatch(token, f.action) {
            it.selection?.identities shouldBe listOf(f.identity)
            it.stack shouldBe stack
            it.groupId shouldBe 123
            opened++
            true
        } shouldBe true
        opened shouldBe 1
        coVerify(exactly = 0) { repository.authorBatch(any(), any()) }
        coVerify(exactly = 0) { repository.author(any(), any(), any(), any()) }
        coVerify(exactly = 0) { repository.authorObservedSecondaryBatch(any(), any(), any(), any(), any()) }
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `altering a known navigation action consumes no destination and cannot revive the button`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        val f = Fixture(stack, title)
        val token = f.capture(backgroundScope).shouldNotBeNull()
        val wrong = if (title) NotificationNavigation.OPEN_ITEM else NotificationNavigation.OPEN_TITLE
        var opened = 0
        NotificationNavigation.dispatch(token, wrong) {
            opened++
            true
        } shouldBe false
        NotificationNavigation.dispatch(token, f.action) {
            opened++
            true
        } shouldBe false
        opened shouldBe 0
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `a parent cannot become an item destination and a child cannot become a title destination`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        val f = Fixture(stack, title)
        val wrongShapeAction = if (title) NotificationNavigation.OPEN_ITEM else NotificationNavigation.OPEN_TITLE
        val token = f.capture(backgroundScope, action = wrongShapeAction).shouldNotBeNull()
        var opened = 0
        NotificationNavigation.dispatch(token, wrongShapeAction) {
            opened++
            true
        } shouldBe false
        opened shouldBe 0
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `navigation from another process registry is rejected without rebuilding a destination`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        val previousProcess = PublicNotificationActions()
        val f = Fixture(stack, title, previousProcess)
        val token = f.capture(backgroundScope).shouldNotBeNull()
        var opened = 0
        NotificationNavigation.dispatch(token, f.action) {
            opened++
            true
        } shouldBe false
        opened shouldBe 0
        previousProcess.cancel(token)
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `a replaced physical destination rejects navigation instead of learning its current row`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        val f = Fixture(stack, title)
        val token = f.capture(backgroundScope).shouldNotBeNull()
        coEvery { SecondaryContentRows.current(stack, listOf(f.identity)) } returns false
        var opened = 0
        NotificationNavigation.dispatch(token, f.action) {
            opened++
            true
        } shouldBe false
        opened shouldBe 0
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `notification replacement during eligibility await cannot dispatch or cancel its new owner`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        val f = Fixture(stack, title)
        val token = f.capture(backgroundScope).shouldNotBeNull()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { NotificationContentRows.eligible(stack, any()) } coAnswers {
            entered.complete(Unit)
            resume.await()
            true
        }
        var opened = 0
        val dispatch = async(start = CoroutineStart.UNDISPATCHED) {
            NotificationNavigation.dispatch(token, f.action) {
                opened++
                true
            }
        }
        entered.await()
        val next = Fixture(stack, title)
        coEvery { NotificationContentRows.eligible(stack, any()) } returns true
        val currentToken = next.capture(backgroundScope).shouldNotBeNull()
        resume.complete(Unit)
        dispatch.await() shouldBe false
        opened shouldBe 0
        NotificationNavigation.dispatch(currentToken, next.action) {
            opened++
            true
        } shouldBe true
        opened shouldBe 1
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `provider ABA during the last eligibility await closes navigation before the open callback`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        val f = Fixture(stack, title)
        val token = f.capture(backgroundScope).shouldNotBeNull()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { NotificationContentRows.eligible(stack, any()) } coAnswers {
            entered.complete(Unit)
            resume.await()
            true
        }
        var opened = 0
        val dispatch = async(start = CoroutineStart.UNDISPATCHED) {
            NotificationNavigation.dispatch(token, f.action) {
                opened++
                true
            }
        }
        entered.await()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        resume.complete(Unit)
        dispatch.await() shouldBe false
        opened shouldBe 0
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `private navigation cannot survive mode exit as a public button`(stack: Stack, title: Boolean) = runTest {
        val f = Fixture(stack, title)
        f.private.value = true
        val token = f.capture(backgroundScope)
        token shouldBe null
        ContentPrivacyBoundary.change { f.private.value = false }
        var opened = 0
        NotificationNavigation.dispatch(token, f.action) {
            opened++
            true
        } shouldBe false
        opened shouldBe 0
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `active collection with a missing target cannot create a navigation fallback`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        unmockkObject(NotificationContentRows)
        val repository = mockk<SyncPersistence>()
        every { repository.scope } returns SyncScope("collection", "epoch", "device")
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
        }
        val f = Fixture(stack, title)
        f.capture(backgroundScope) shouldBe null
    }

    @ParameterizedTest
    @MethodSource("routes")
    fun `a dispatch failure still consumes the token and closes the original RAM context`(
        stack: Stack,
        title: Boolean,
    ) = runTest {
        val f = Fixture(stack, title)
        val token = f.capture(backgroundScope).shouldNotBeNull()
        lateinit var consumed: PublicNotificationActions.Origin
        assertThrows<IllegalStateException> {
            NotificationNavigation.dispatch(token, f.action) {
                consumed = it
                error("target launch rejected")
            }
        }
        consumed.isCurrent shouldBe false
        NotificationNavigation.dispatch(token, f.action) { error("failed dispatch revived") } shouldBe false
    }

    private inner class Fixture(
        val stack: Stack,
        title: Boolean,
        val registry: PublicNotificationActions = NotificationMutationOrigins.actions,
    ) {
        val private = MutableStateFlow(false)
        val action = if (title) NotificationNavigation.OPEN_TITLE else NotificationNavigation.OPEN_ITEM
        val identity = if (title) {
            SecondaryContentIdentity(7, 1, "/title", editionGeneration = 10, editionBindings = emptySet())
        } else {
            SecondaryContentIdentity(7, 1, "/title", 8, "/item", 10, 20, emptySet(), emptySet())
        }
        private val owner = registry.beginNotification(stack, 7)

        suspend fun capture(scope: CoroutineScope, action: String = this.action): String? = registry.captureNavigation(
            stack, 7, 1, "/title", { private.value }, private, scope, identity, action, 123,
            captureCurrent = { registry.current(owner) },
        )?.also { retained += registry to it }
    }

    companion object {
        @JvmStatic
        fun routes() = Stack.entries.flatMap { stack -> listOf(false, true).map { Arguments.of(stack, it) } }
    }
}
