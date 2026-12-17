package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

@OptIn(ExperimentalCoroutinesApi::class)
class PrivateListsTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private decisions merge explicit fields and never visit the durable writer`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.child)) shouldBe true
        val selection = f.context.capture(listOf(f.child))!!
        f.context.mutatePrivate(selection, listOf(SecondaryContentMutation(f.child, bookmark = true))) shouldBe true
        f.context.mutatePrivate(selection, listOf(SecondaryContentMutation(f.child, completion = false))) shouldBe true
        val delta = f.context.project(f.child)!!
        delta.completion shouldBe false
        delta.bookmark shouldBe true
        delta.favorite shouldBe null
        delta.memberships shouldBe null
        f.context.prepare(listOf(SecondaryContentMutation(f.child, completion = true))) shouldBe null
        f.writes shouldBe 0
        f.context.allow(listOf(f.child)) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `source-private origin survives public global mode and mixed selection is rejected whole`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack, backgroundScope, globalPrivate = false)
        f.sources.value = setOf(f.child.sourceId)
        val public = f.child.copy(editionId = 90, sourceId = 2, url = "/public", itemId = 91)
        f.context.observe(listOf(f.child, public)) shouldBe true
        f.context.capture(listOf(f.child))!!.isPrivate shouldBe true
        f.context.capture(listOf(public))!!.isPrivate shouldBe false
        f.context.capture(listOf(f.child, public)) shouldBe null
        f.context.combineSelections(
            listOf(f.context.capture(listOf(f.child)), f.context.capture(listOf(public))),
        ) shouldBe null
        f.writes shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a child token cannot change an observed sibling even under the same private parent`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val sibling = f.child.copy(itemId = 42, itemUrl = "/sibling")
        f.context.observe(listOf(f.child, sibling)) shouldBe true
        val selection = f.context.capture(listOf(f.child))!!
        f.context.mutatePrivate(selection, listOf(SecondaryContentMutation(sibling, bookmark = true))) shouldBe false
        f.context.project(sibling) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `contradictory duplicate private decisions reject without partial projection`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.child))
        val selection = f.context.capture(listOf(f.child))!!
        f.context.mutatePrivate(
            selection,
            listOf(
                SecondaryContentMutation(f.child, completion = true),
                SecondaryContentMutation(f.child, completion = false),
            ),
        ) shouldBe false
        f.context.project(f.child) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy ABA expires tokens and discards edits before the next public emission`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.child))
        val old = f.context.capture(listOf(f.child))!!
        f.context.mutatePrivate(old, listOf(SecondaryContentMutation(f.child, bookmark = true)))
        ContentPrivacyBoundary.change {
            f.global.value = false
            f.global.value = true
        }
        f.context.current(old) shouldBe false
        f.context.project(f.child) shouldBe null
        f.context.observe(listOf(f.child)) shouldBe true
        f.context.current(old) shouldBe false
        f.context.mutatePrivate(old, listOf(SecondaryContentMutation(f.child, completion = true))) shouldBe false
        f.context.capture(listOf(f.child))!!.isPrivate shouldBe true
        f.writes shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA cannot resurrect an old private callback after a fresh observation`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.child))
        val old = f.context.capture(listOf(f.child))!!
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        f.context.observe(listOf(f.child)) shouldBe true
        f.context.current(old) shouldBe false
        f.context.mutatePrivate(old, listOf(SecondaryContentMutation(f.child, favorite = false))) shouldBe false
        f.context.project(f.child) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `identity replacement rejects old selection and never projects its marks on replacement`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.child))
        val old = f.context.capture(listOf(f.child))!!
        f.context.mutatePrivate(old, listOf(SecondaryContentMutation(f.child, bookmark = true)))
        val replacement = f.child.copy(itemUrl = "/replacement")
        f.context.observe(listOf(replacement)) shouldBe false
        f.context.current(old) shouldBe false
        f.context.project(replacement) shouldBe null
        f.context.observe(listOf(replacement)) shouldBe true
        f.context.mutatePrivate(old, listOf(SecondaryContentMutation(replacement, bookmark = true))) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `mode changes publish discard revision even when no database row emits`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.child))
        val selection = f.context.capture(listOf(f.child))!!
        f.context.mutatePrivate(selection, listOf(SecondaryContentMutation(f.child, bookmark = true)))
        val before = f.context.updates.value
        ContentPrivacyBoundary.change { f.global.value = false }
        runCurrent()
        (f.context.updates.value > before) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `closing the view loses private state and prohibits renewal through stale callbacks`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.child))
        val old = f.context.capture(listOf(f.child))!!
        f.context.mutatePrivate(old, listOf(SecondaryContentMutation(f.child, bookmark = true)))
        f.context.close()
        f.context.project(f.child) shouldBe null
        f.context.current(old) shouldBe false
        f.context.observe(listOf(f.child)) shouldBe false
        f.context.capture(listOf(f.child)) shouldBe null
        f.writes shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public positive control reaches checked legacy persistence exactly once`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope, globalPrivate = false)
        f.context.observe(listOf(f.child)) shouldBe true
        val public = f.context.capture(listOf(f.child))!!
        public.isPrivate shouldBe false
        f.context.mutatePrivate(public, listOf(SecondaryContentMutation(f.child, bookmark = true))) shouldBe false
        val batch = f.context.prepare(listOf(SecondaryContentMutation(f.child, bookmark = true)))!!
        f.context.commit(batch) shouldBe true
        f.context.commit(batch) shouldBe false
        f.writes shouldBe 1
        batch.permitsEffects shouldBe true
        f.context.project(f.child) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private conflict overlay leaves public candidates untouched and never authors commands`(
        stack: Stack,
    ) = runTest {
        val edition = EditionKey("collection", stack, 1, "/parent")
        val repository = mockk<SyncPersistence>()
        val publicState = SimulatedReplica("collection", stack, "epoch", "device").state.copy(
            blockedEditions = setOf(edition.id),
        )
        every { repository.scope } returns SyncScope("collection", "epoch", "device")
        coEvery { repository.state() } returns publicState
        coEvery { repository.categoryBindings() } returns emptyMap()
        var target: ContentSyncTarget? = ContentSyncTarget(repository, edition, ItemKey(edition.id, "/child"))
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> target }
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.child)) shouldBe true
        val selection = f.context.capture(listOf(f.child))!!
        f.context.mutatePrivate(selection, listOf(SecondaryContentMutation(f.child, completion = true))) shouldBe true
        f.context.project(f.child)?.completion shouldBe true
        repository.state() shouldBe publicState
        coVerify(exactly = 0) { repository.authorBatch(any(), any()) }
        f.writes shouldBe 0
        target = null
        f.context.mutatePrivate(selection, listOf(SecondaryContentMutation(f.child, bookmark = true))) shouldBe false
        f.context.project(f.child) shouldBe null
        f.writes shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private organization mutations are rejected by RAM mutatePrivate and use durable prepare`(
        stack: Stack,
    ) = runTest {
        val f = Fixture(stack, backgroundScope)
        val parent = f.child.copy(itemId = -1, itemUrl = null)
        f.context.observe(listOf(parent)) shouldBe true
        val selection = f.context.capture(listOf(parent))!!
        f.context.mutatePrivate(
            selection,
            listOf(SecondaryContentMutation(parent, favorite = true, memberships = setOf(50))),
        ) shouldBe false
        f.context.project(parent) shouldBe null
        val batch = requireNotNull(
            f.context.prepare(selection, listOf(SecondaryContentMutation(parent, favorite = true))),
        )
        f.context.commit(batch) shouldBe true
        f.writes shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `identical source and URLs do not preserve a selection across physical row lifetimes`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        val original = f.child.copy(editionGeneration = 10, itemGeneration = 20)
        f.context.observe(listOf(original)) shouldBe true
        val old = f.context.capture(listOf(original))!!
        val replacement = original.copy(itemGeneration = 21)
        f.context.observe(listOf(replacement)) shouldBe false
        f.context.current(old) shouldBe false
        f.context.project(replacement) shouldBe null
        f.context.observe(listOf(replacement)) shouldBe true
        f.context.current(old) shouldBe false
        val replacementParent = replacement.copy(editionGeneration = 11)
        val priorParent = f.context.capture(listOf(replacement))!!
        f.context.observe(listOf(replacementParent)) shouldBe false
        f.context.current(priorParent) shouldBe false
        f.writes shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider transitions publish discard without requiring database emissions`(stack: Stack) = runTest {
        val f = Fixture(stack, backgroundScope)
        f.context.observe(listOf(f.child))
        val selection = f.context.capture(listOf(f.child))!!
        f.context.mutatePrivate(selection, listOf(SecondaryContentMutation(f.child, bookmark = true)))
        val before = f.context.updates.value
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        runCurrent()
        (f.context.updates.value > before) shouldBe true
        f.context.project(f.child) shouldBe null
        f.context.current(selection) shouldBe false
    }

    private class Fixture(stack: Stack, scope: CoroutineScope, globalPrivate: Boolean = true) {
        val global = MutableStateFlow(globalPrivate)
        val sources = MutableStateFlow(emptySet<Long>())
        val child = SecondaryContentIdentity(30, 1, "/parent", 31, "/child")
        var writes = 0
        val context = SecondaryContentContext(
            stack,
            scope,
            { source -> global.value || source in sources.value },
            { source -> combine(global, sources) { global, sources -> global || source in sources } },
            onBlocked = {},
            legacyWriter = {
                SecondaryContentWriter { _, current ->
                    check(current())
                    writes++
                }
            },
        )
    }
}
