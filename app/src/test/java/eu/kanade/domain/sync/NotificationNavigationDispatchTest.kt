package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class NotificationNavigationDispatchTest {
    private val actions get() = NotificationMutationOrigins.actions
    private val parent =
        SecondaryContentIdentity(70017, 1, "/title", editionGeneration = 10, editionBindings = emptySet())
    private val child get() = parent.copy(
        itemId = 80017,
        itemUrl = "/child",
        itemGeneration = 20,
        itemBindings = emptySet(),
    )

    @BeforeEach
    fun setup() {
        ContentSessions.provider = null
        mockkObject(SecondaryContentRows, NotificationContentRows)
        coEvery { SecondaryContentRows.current(any(), any()) } returns true
        coEvery { NotificationContentRows.eligible(any(), any()) } returns true
    }

    @AfterEach
    fun cleanup() {
        Stack.entries.forEach { stack -> actions.currentTokens(stack, parent.editionId).forEach(actions::cancel) }
        unmockkObject(SecondaryContentRows, NotificationContentRows)
        ContentSessions.provider = null
    }

    private suspend fun capture(
        stack: Stack,
        scope: CoroutineScope,
        item: Boolean,
    ): String? = actions.captureNavigation(
        stack, parent.editionId, parent.sourceId, parent.url, { false }, MutableStateFlow(false), scope,
        if (item) child else parent,
        if (item) NotificationNavigation.OPEN_ITEM else NotificationNavigation.OPEN_TITLE,
        groupId = 17,
    )

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public title dispatch retains parent-only identity and original notification group`(stack: Stack) =
        runBlocking<Unit> {
            val token = capture(stack, this, item = false).shouldNotBeNull()
            var opened = 0
            NotificationNavigation.dispatch(token, NotificationNavigation.OPEN_TITLE) { origin ->
                origin.stack shouldBe stack
                origin.selection!!.identities shouldBe listOf(parent)
                origin.groupId shouldBe 17
                opened++
                true
            } shouldBe true
            NotificationNavigation.dispatch(token, NotificationNavigation.OPEN_TITLE) { error("duplicate") } shouldBe
                false
            opened shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public first-item dispatch retains exact physical child without inventing a content mutation`(stack: Stack) =
        runBlocking<Unit> {
            val token = capture(stack, this, item = true).shouldNotBeNull()
            NotificationNavigation.dispatch(token, NotificationNavigation.OPEN_ITEM) { origin ->
                origin.selection!!.identities shouldBe listOf(child)
                origin.parentId shouldBe parent.editionId
                origin.stack shouldBe stack
                true
            } shouldBe true
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `title token cannot be promoted to native first-item navigation`(stack: Stack) = runBlocking<Unit> {
        val token = capture(stack, this, item = false).shouldNotBeNull()
        NotificationNavigation.dispatch(token, NotificationNavigation.OPEN_ITEM) { error("wrong destination") } shouldBe
            false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `physical child replacement after button capture rejects dispatch`(stack: Stack) = runBlocking<Unit> {
        val token = capture(stack, this, item = true).shouldNotBeNull()
        coEvery { SecondaryContentRows.current(stack, listOf(child)) } returns false
        NotificationNavigation.dispatch(token, NotificationNavigation.OPEN_ITEM) { error("reused child") } shouldBe
            false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `notification dismissal captures both navigation buttons without retaining a future owner`(stack: Stack) =
        runBlocking<Unit> {
            val owner = actions.beginNotification(stack, parent.editionId)
            val first = capture(stack, this, item = true).shouldNotBeNull()
            val second = capture(stack, this, item = false).shouldNotBeNull()
            val dismissed = actions.currentTokens(stack, parent.editionId, owner)
            dismissed.toSet() shouldBe setOf(first, second)
            val freshOwner = actions.beginNotification(stack, parent.editionId)
            val fresh = capture(stack, this, item = true).shouldNotBeNull()
            dismissed.forEach(actions::cancel)
            actions.currentTokens(stack, parent.editionId, freshOwner).toSet() shouldBe setOf(fresh)
            NotificationNavigation.dispatch(fresh, NotificationNavigation.OPEN_ITEM) { true } shouldBe true
        }
}
