package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.ui.entries.anime.AnimeContentOverlay
import eu.kanade.tachiyomi.ui.entries.manga.MangaContentOverlay
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode
import java.util.stream.Stream

class PrivateProgressSessionTest {
    enum class TitleReuse { ID, SOURCE, URL }
    enum class ItemReuse { PARENT, URL }

    private val sessions = mutableListOf<PrivateProgressSession>()
    private val first = PrivateProgressSession.Item(12, 31, "/first")
    private val sibling = PrivateProgressSession.Item(13, 31, "/sibling")

    @AfterEach
    fun detach() {
        sessions.forEach(PrivateProgressSession::close)
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `child reset invalidates only that child generation and preserves sibling and future public progress`(
        stack: Stack,
    ) {
        val session = session(stack)
        val oldFirst = session.cycle(first)
        val oldSibling = session.cycle(sibling)
        session.reset(session.preview(first.id))
        session.project(first, 88, true) shouldBe PrivateProgressSession.Progress(0, false)
        session.project(sibling, 27, true) shouldBe PrivateProgressSession.Progress(27, true)
        val future = PrivateProgressSession.Item(14, 31, "/future")
        session.project(future, 19, true) shouldBe PrivateProgressSession.Progress(19, true)
        session.isCurrent(oldFirst) shouldBe false
        session.isCurrent(oldSibling) shouldBe true
        session.checkpoint(oldFirst, 999, true) shouldBe false
        session.checkpoint(oldSibling, 28, true) shouldBe true
        session.project(sibling, 100, false) shouldBe PrivateProgressSession.Progress(28, true)
        val fresh = session.cycle(first)
        (fresh != oldFirst) shouldBe true
        session.checkpoint(fresh, 7) shouldBe true
        session.project(first, 999, true) shouldBe PrivateProgressSession.Progress(7, false)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `title reset invalidates every old cycle and resets items first observed afterwards`(stack: Stack) {
        val session = session(stack)
        val oldFirst = session.cycle(first)
        val oldSibling = session.cycle(sibling)
        session.reset(session.preview(null))
        val revision = session.updates.value
        session.checkpoint(oldFirst, 100, true) shouldBe false
        session.checkpoint(oldSibling, 200, true) shouldBe false
        session.updates.value shouldBe revision
        session.project(first, 77, true) shouldBe PrivateProgressSession.Progress(0, false)
        session.project(sibling, 88, true) shouldBe PrivateProgressSession.Progress(0, false)
        val future = PrivateProgressSession.Item(14, 31, "/future")
        session.project(future, 99, true) shouldBe PrivateProgressSession.Progress(0, false)
        val cycle = session.cycle(future)
        session.checkpoint(cycle, 5, true) shouldBe true
        session.project(future, 150, false) shouldBe PrivateProgressSession.Progress(5, true)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `second observed reset creates another generation without reapplying old private progress`(stack: Stack) {
        val session = session(stack)
        session.cycle(first)
        session.reset(session.preview(first.id))
        val cycleOne = session.cycle(first)
        session.checkpoint(cycleOne, 17, true) shouldBe true
        session.reset(session.preview(first.id))
        val cycleTwo = session.cycle(first)
        (cycleTwo != cycleOne) shouldBe true
        session.isCurrent(cycleOne) shouldBe false
        session.project(first, 400, true) shouldBe PrivateProgressSession.Progress(0, false)
        session.checkpoint(cycleOne, 900, true) shouldBe false
        session.checkpoint(cycleTwo, 3) shouldBe true
        session.project(first, 901, true) shouldBe PrivateProgressSession.Progress(3, false)
        assertThrows<IllegalArgumentException> { session.checkpoint(cycleTwo, -1) }
        session.project(first, 902, true) shouldBe PrivateProgressSession.Progress(3, false)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private checkpoint after preview makes that reset stale instead of erasing the advance`(stack: Stack) {
        val session = session(stack)
        val cycle = session.cycle(first)
        val preview = session.preview(first.id)
        session.checkpoint(cycle, 33, true) shouldBe true
        assertThrows<IllegalStateException> { session.reset(preview) }
        session.project(first, 99, false) shouldBe PrivateProgressSession.Progress(33, true)
        session.isCurrent(cycle) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `automatic completion preserves position and rejects the previous private generation`(stack: Stack) {
        val session = session(stack)
        val previous = session.cycle(first)
        session.reset(session.preview(first.id))
        val cycle = session.cycle(first)
        session.checkpoint(cycle, 7) shouldBe true
        val revision = session.updates.value
        session.completion(previous, true) shouldBe false
        session.updates.value shouldBe revision
        session.project(first, 99, true) shouldBe PrivateProgressSession.Progress(7, false)
        session.completion(cycle, true) shouldBe true
        session.project(first, 99, false) shouldBe PrivateProgressSession.Progress(7, true)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manual unmark invalidates old reset preview but does not manufacture a new cycle`(stack: Stack) {
        val session = session(stack)
        val cycle = session.cycle(first)
        val preview = session.preview(first.id)
        session.completion(first.id, false)
        assertThrows<IllegalStateException> { session.reset(preview) }
        session.isCurrent(cycle) shouldBe true
        session.project(first, 44, true) shouldBe PrivateProgressSession.Progress(0, false)
        session.reset(session.preview(first.id))
        session.isCurrent(cycle) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a child reset cannot be previewed for an item that the private session never observed`(stack: Stack) {
        val session = session(stack)
        val revision = session.updates.value
        assertThrows<IllegalArgumentException> { session.preview(first.id) }
        session.isCurrent shouldBe true
        session.updates.value shouldBe revision
        session.project(first, 43, true) shouldBe PrivateProgressSession.Progress(43, true)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `tokens from another identical session cannot reset or advance a replacement session`(stack: Stack) {
        val prior = session(stack)
        val replacement = session(stack)
        val foreignCycle = prior.cycle(first)
        val foreignPreview = prior.preview(first.id)
        val ownCycle = replacement.cycle(first)
        replacement.isCurrent(foreignCycle) shouldBe false
        replacement.checkpoint(foreignCycle, 900, true) shouldBe false
        assertThrows<IllegalStateException> { replacement.reset(foreignPreview) }
        replacement.project(first, 66, true) shouldBe PrivateProgressSession.Progress(66, true)
        replacement.isCurrent(ownCycle) shouldBe true
        prior.close()
        replacement.isCurrent(foreignCycle) shouldBe false
        replacement.checkpoint(ownCycle, 4, false) shouldBe true
        replacement.project(first, 67, true) shouldBe PrivateProgressSession.Progress(4, false)
    }

    @ParameterizedTest
    @MethodSource("titleReuseCases")
    fun `a changed title identity closes private progress permanently`(stack: Stack, reuse: TitleReuse) {
        val session = session(stack)
        session.cycle(first)
        session.reset(session.preview(null))
        val accepted = when (reuse) {
            TitleReuse.ID -> session.observeTitle(32, 5, "/title")
            TitleReuse.SOURCE -> session.observeTitle(31, 6, "/title")
            TitleReuse.URL -> session.observeTitle(31, 5, "/replacement")
        }
        accepted shouldBe false
        session.observeTitle(31, 5, "/title") shouldBe false
        session.project(first, 77, true) shouldBe PrivateProgressSession.Progress(77, true)
    }

    @ParameterizedTest
    @MethodSource("itemReuseCases")
    fun `a reused item identity returns the current public row and cannot revive the old overlay`(
        stack: Stack,
        reuse: ItemReuse,
    ) {
        val session = session(stack)
        val cycle = session.cycle(first)
        session.reset(session.preview(first.id))
        val replacement = when (reuse) {
            ItemReuse.PARENT -> first.copy(parentId = 32)
            ItemReuse.URL -> first.copy(url = "/replacement")
        }
        session.project(replacement, 88, true) shouldBe PrivateProgressSession.Progress(88, true)
        session.isCurrent shouldBe false
        session.observe(first) shouldBe false
        session.checkpoint(cycle, 901) shouldBe false
        session.project(first, 99, false) shouldBe PrivateProgressSession.Progress(99, false)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA without an intervening read permanently expires cycles and previews`(stack: Stack) {
        val provider = ContentSyncProvider { _, _, _ -> error("Private progress must not query a provider") }
        ContentSessions.provider = provider
        val session = session(stack)
        val cycle = session.cycle(first)
        val preview = session.preview(null)
        ContentSessions.provider = null
        ContentSessions.provider = provider
        session.isCurrent shouldBe false
        session.checkpoint(cycle, 500) shouldBe false
        assertThrows<IllegalStateException> { session.reset(preview) }
        session.project(first, 123, true) shouldBe PrivateProgressSession.Progress(123, true)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unrelated privacy boundary change preserves private session while transient isChanging blocks writes`(
        stack: Stack,
    ) {
        var mode = true
        val session = session(stack) { mode }
        val cycle = session.cycle(first)
        var currentDuringChange = true
        ContentPrivacyBoundary.change {
            currentDuringChange = session.isCurrent
            mode = true
        }
        currentDuringChange shouldBe false
        session.isCurrent shouldBe true
        session.checkpoint(cycle, 77) shouldBe true
        session.project(first, 155, false) shouldBe PrivateProgressSession.Progress(77, false)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `observed public mode and close cannot be undone by returning the lambda to private`(stack: Stack) {
        var mode = true
        val session = session(stack) { mode }
        session.cycle(first)
        session.reset(session.preview(first.id))
        mode = false
        session.isCurrent shouldBe false
        mode = true
        session.isCurrent shouldBe false
        session.project(first, 144, true) shouldBe PrivateProgressSession.Progress(144, true)
        assertThrows<IllegalStateException> { session.preview(first.id) }
        val revision = session.updates.value
        session.close()
        session.updates.value shouldBe revision
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reset projection preserves every other field from the latest public title and item`(stack: Stack) {
        val session = session(stack)
        if (stack == Stack.MANGA) {
            val overlay = MangaContentOverlay { session }
            val title = Manga.create().copy(id = 31, source = 5, url = "/title", title = "Before")
            val item = Chapter.create().copy(
                id = 12,
                mangaId = 31,
                url = "/first",
                name = "Before",
                read = true,
                lastPageRead = 44,
                bookmark = true,
            )
            overlay.apply(title)
            overlay.apply(item)
            session.reset(session.preview(null))
            val currentTitle = title.copy(title = "Current", favorite = true)
            val currentItem = item.copy(name = "Current", bookmark = false, lastPageRead = 77)
            overlay.apply(currentTitle) shouldBe currentTitle
            overlay.apply(currentItem) shouldBe currentItem.copy(read = false, lastPageRead = 0)
            session.checkpoint(session.cycle(first), 9) shouldBe true
            val newer = currentItem.copy(name = "Newer", bookmark = true, lastPageRead = 99)
            overlay.apply(newer) shouldBe newer.copy(read = false, lastPageRead = 9)
            session.close()
            overlay.apply(newer) shouldBe newer
        } else {
            val overlay = AnimeContentOverlay { session }
            val title = Anime.create().copy(id = 31, source = 5, url = "/title", title = "Before")
            val item = Episode.create().copy(
                id = 12,
                animeId = 31,
                url = "/first",
                name = "Before",
                seen = true,
                lastSecondSeen = 44000,
                bookmark = true,
                fillermark = true,
            )
            overlay.apply(title)
            overlay.apply(item)
            session.reset(session.preview(null))
            val currentTitle = title.copy(title = "Current", favorite = true)
            val currentItem = item.copy(name = "Current", bookmark = false, fillermark = false, lastSecondSeen = 77000)
            overlay.apply(currentTitle) shouldBe currentTitle
            overlay.apply(currentItem) shouldBe currentItem.copy(seen = false, lastSecondSeen = 0)
            session.checkpoint(session.cycle(first), 9000) shouldBe true
            val newer = currentItem.copy(name = "Newer", bookmark = true, fillermark = true, lastSecondSeen = 99000)
            overlay.apply(newer) shouldBe newer.copy(seen = false, lastSecondSeen = 9000)
            session.close()
            overlay.apply(newer) shouldBe newer
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reset decision latches an expired callback instead of allowing a false true roundtrip`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val session = session(stack)
        var callbackCurrent = true
        var writes = 0
        val decision = PrivateResetDecision({ callbackCurrent && session.isCurrent }) { writes++ }
        callbackCurrent = false
        decision.isCurrent shouldBe false
        callbackCurrent = true
        decision.isCurrent shouldBe false
        assertThrows<IllegalStateException> { decision.confirm() }
        writes shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reset decision consumes itself before a suspended commit so a double confirmation cannot enter twice`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val session = session(stack)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var commits = 0
        val decision = PrivateResetDecision({ session.isCurrent }) {
            commits++
            entered.complete(Unit)
            release.await()
        }
        val firstConfirm = async(start = CoroutineStart.UNDISPATCHED) { decision.confirm() }
        entered.await()
        val secondConfirm = async(start = CoroutineStart.UNDISPATCHED) { runCatching { decision.confirm() } }
        release.complete(Unit)
        firstConfirm.await()
        secondConfirm.await().isFailure shouldBe true
        commits shouldBe 1
        decision.isCurrent shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed private reset commit stays consumed and cannot replay later`(stack: Stack) = runBlocking<Unit> {
        val session = session(stack)
        var commits = 0
        val decision = PrivateResetDecision({ session.isCurrent }) {
            commits++
            error("RAM commit aborted")
        }
        assertThrows<IllegalStateException> { decision.confirm() }
        assertThrows<IllegalStateException> { decision.confirm() }
        decision.isCurrent shouldBe false
        commits shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `hasChanges is false until progress marks or resets occur and clears on close`(stack: Stack) {
        val completionSession = session(stack)
        completionSession.observe(first) shouldBe true
        completionSession.hasChanges shouldBe false
        completionSession.completion(first.id, true)
        completionSession.hasChanges shouldBe true
        completionSession.close()
        completionSession.hasChanges shouldBe false

        val markSession = session(stack)
        markSession.observe(first) shouldBe true
        markSession.hasChanges shouldBe false
        markSession.mark(first.id, bookmark = true) shouldBe true
        markSession.hasChanges shouldBe true

        val itemResetSession = session(stack)
        itemResetSession.observe(first) shouldBe true
        itemResetSession.hasChanges shouldBe false
        itemResetSession.reset(itemResetSession.preview(first.id))
        itemResetSession.hasChanges shouldBe true

        val titleResetSession = session(stack)
        titleResetSession.observe(first) shouldBe true
        titleResetSession.hasChanges shouldBe false
        titleResetSession.reset(titleResetSession.preview(null))
        titleResetSession.hasChanges shouldBe true
        titleResetSession.close()
        titleResetSession.hasChanges shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `applyBatch mutates multiple items atomically and emits updates once`(stack: Stack) {
        val session = session(stack)
        val items = (1L..5L).map { id -> PrivateProgressSession.Item(id, 31, "/item-$id") }
        items.forEach { session.observe(it) shouldBe true }
        val beforeRevision = session.updates.value
        val batch = items.map { item ->
            PrivateProgressSession.BatchItemMutation(
                itemId = item.id,
                completion = true,
                bookmark = true,
                filler = if (stack == Stack.ANIME) true else null,
            )
        }
        session.applyBatch(batch) shouldBe true
        session.updates.value shouldBe beforeRevision + 1L
        items.forEach { item ->
            session.completionOverride(item) shouldBe true
            session.marks(item.id)?.bookmark shouldBe true
            if (stack == Stack.ANIME) {
                session.marks(item.id)?.filler shouldBe true
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `applyBatch rejects atomically with zero partial mutations when validation or guard fails`(stack: Stack) {
        val session = session(stack)
        session.observe(first) shouldBe true
        val beforeRevision = session.updates.value

        // Unobserved second item fails validation before mutating the first item.
        session.applyBatch(
            listOf(
                PrivateProgressSession.BatchItemMutation(first.id, completion = true, bookmark = true),
                PrivateProgressSession.BatchItemMutation(999L, completion = true),
            ),
        ) shouldBe false
        session.updates.value shouldBe beforeRevision
        session.hasChanges shouldBe false

        // Failing guard aborts before mutating.
        session.applyBatch(
            listOf(PrivateProgressSession.BatchItemMutation(first.id, completion = true)),
            guard = { false },
        ) shouldBe false
        session.updates.value shouldBe beforeRevision
        session.hasChanges shouldBe false

        // Filler mark on Manga rejects atomically.
        if (stack == Stack.MANGA) {
            session.applyBatch(
                listOf(PrivateProgressSession.BatchItemMutation(first.id, completion = true, filler = true)),
            ) shouldBe false
            session.updates.value shouldBe beforeRevision
            session.hasChanges shouldBe false
        }
    }

    private fun session(stack: Stack, privateNow: () -> Boolean = { true }) =
        PrivateProgressSession(stack, 31, 5, "/title", privateNow).also { sessions += it }

    companion object {
        @JvmStatic
        fun titleReuseCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            TitleReuse.entries.map { Arguments.of(stack, it) }
        }.stream()

        @JvmStatic
        fun itemReuseCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            ItemReuse.entries.map { Arguments.of(stack, it) }
        }.stream()
    }
}
