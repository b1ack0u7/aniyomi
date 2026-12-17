package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.presentation.entries.anime.EpisodeOptionsDialogScreen
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.util.stream.Stream

class PublicListActionTest {
    enum class Transition { GLOBAL, SOURCE, PROVIDER }

    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public action authorizes its original callback but a private token never authorizes it`(
        stack: Stack,
    ) = runTest {
        val public = Fixture(stack, backgroundScope)
        public.context.observe(listOf(public.identity)) shouldBe true
        val action = PublicListAction(public.context, public.context.capture(listOf(public.identity))!!)
        action.isCurrent shouldBe true
        action.validate() shouldBe true
        var dispatched = 0
        if (action.validate()) dispatched++
        dispatched shouldBe 1
        val private = Fixture(stack, backgroundScope, private = true)
        private.context.observe(listOf(private.identity)) shouldBe true
        val denied = PublicListAction(private.context, private.context.capture(listOf(private.identity))!!)
        denied.isCurrent shouldBe false
        denied.validate() shouldBe false
        if (denied.validate()) dispatched++
        dispatched shouldBe 1
    }

    @ParameterizedTest
    @MethodSource("transitions")
    fun `a deferred public action cannot revive after a context roundtrip or fresh observation`(
        stack: Stack,
        transition: Transition,
    ) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.identity)) shouldBe true
        val action = PublicListAction(f.context, f.context.capture(listOf(f.identity))!!)
        action.validate() shouldBe true
        when (transition) {
            Transition.GLOBAL -> ContentPrivacyBoundary.change {
                f.global.value = true
                f.global.value = false
            }
            Transition.SOURCE -> ContentPrivacyBoundary.change {
                f.source.value = true
                f.source.value = false
            }
            Transition.PROVIDER -> {
                ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
                ContentSessions.provider = null
            }
        }
        f.context.observe(listOf(f.identity)) shouldBe true
        action.isCurrent shouldBe false
        action.validate() shouldBe false
        val fresh = PublicListAction(f.context, f.context.capture(listOf(f.identity))!!)
        fresh.validate() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a deferred action rejects a changed target even before its next list emission`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val edition = EditionKey("collection", stack, f.identity.sourceId, f.identity.url)
        val repository = mockk<SyncPersistence>()
        every { repository.scope } returns SyncScope("collection", "epoch", "device")
        coEvery { repository.state() } returns SimulatedReplica("collection", stack, "epoch", "device").state
        coEvery { repository.categoryBindings() } returns emptyMap()
        var target: ContentSyncTarget? = ContentSyncTarget(repository, edition, ItemKey(edition.id, "/child"))
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> target }
        val currentFixture = Fixture(stack, backgroundScope)
        currentFixture.context.observe(listOf(currentFixture.identity)) shouldBe true
        val action = PublicListAction(
            currentFixture.context,
            currentFixture.context.capture(listOf(currentFixture.identity))!!,
        )
        action.validate() shouldBe true
        target = null
        action.validate() shouldBe false
        action.isCurrent shouldBe false
    }

    @Test
    fun `serialized contextual quality screen fails closed while an ordinary public screen remains usable`() = runTest {
        val f = Fixture(Stack.ANIME, backgroundScope)
        f.context.observe(listOf(f.identity))
        val action = PublicListAction(f.context, f.context.capture(listOf(f.identity))!!)
        val contextual = EpisodeOptionsDialogScreen(false, "Public title", 31, 30, 1, true, action)
        isCurrent(contextual) shouldBe true
        val restored = roundTrip(contextual)
        EpisodeOptionsDialogScreen::class.java.getDeclaredField("publicAction").apply { isAccessible = true }
            .get(restored) shouldBe null
        isCurrent(restored) shouldBe false
        val ordinary = roundTrip(EpisodeOptionsDialogScreen(false, "Public title", 31, 30, 1))
        isCurrent(ordinary) shouldBe true
    }

    private fun isCurrent(screen: EpisodeOptionsDialogScreen): Boolean =
        EpisodeOptionsDialogScreen::class.java.getDeclaredMethod("current").apply { isAccessible = true }
            .invoke(screen) as Boolean

    private fun roundTrip(screen: EpisodeOptionsDialogScreen): EpisodeOptionsDialogScreen {
        val bytes = ByteArrayOutputStream().use { output ->
            ObjectOutputStream(output).use { it.writeObject(screen) }
            output.toByteArray()
        }
        return ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() as EpisodeOptionsDialogScreen }
    }

    private class Fixture(stack: Stack, scope: CoroutineScope, private: Boolean = false) {
        val identity = SecondaryContentIdentity(30, 1, "/parent", 31, "/child")
        val global = MutableStateFlow(private)
        val source = MutableStateFlow(false)
        val context = SecondaryContentContext(
            stack,
            scope,
            { id -> global.value || id != null && source.value },
            { id -> combine(global, source) { global, source -> global || id != null && source } },
            onBlocked = {},
        )
    }

    companion object {
        @JvmStatic
        fun transitions(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            Transition.entries.map { Arguments.of(stack, it) }
        }.stream()
    }
}
