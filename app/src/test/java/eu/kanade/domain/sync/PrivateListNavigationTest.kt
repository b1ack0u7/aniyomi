package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class PrivateListNavigationTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reader player and list marks share RAM and preserve public unedited fields`(stack: Stack) = runTest {
        val parent = SecondaryContentIdentity(30, 1, "/parent")
        val child = parent.copy(itemId = 31, itemUrl = "/child")
        val context = SecondaryContentContext(stack, backgroundScope, { true }, { flowOf(true) }, onBlocked = {})
        context.observe(listOf(parent, child)) shouldBe true
        val selection = context.capture(listOf(parent))!!
        context.mutatePrivate(selection, listOf(SecondaryContentMutation(child, bookmark = true))) shouldBe true
        val progress = context.progress(selection, parent)!!
        val item = PrivateProgressSession.Item(31, 30, "/child")
        val cycle = progress.cycle(item)
        progress.checkpoint(cycle, 17, completed = true) shouldBe true
        context.project(child)?.bookmark shouldBe true
        context.project(child)?.completion shouldBe true
        context.projectProgress(child, 400, false) shouldBe PrivateProgressSession.Progress(17, true)
        progress.mark(31, bookmark = false, filler = true.takeIf { stack == Stack.ANIME }) shouldBe true
        context.project(child)?.bookmark shouldBe false
        when (stack) {
            Stack.MANGA -> {
                val public = Chapter.create().copy(id = 31, mangaId = 30, url = "/child", name = "Public metadata")
                val projected = progress.projectChapter(public)
                projected.name shouldBe public.name
                projected.read shouldBe true
                projected.lastPageRead shouldBe 17L
                projected.bookmark shouldBe false
            }
            Stack.ANIME -> {
                val public = Episode.create().copy(id = 31, animeId = 30, url = "/child", name = "Public metadata")
                val projected = progress.projectEpisode(public)
                projected.name shouldBe public.name
                projected.seen shouldBe true
                projected.lastSecondSeen shouldBe 17L
                projected.bookmark shouldBe false
                projected.fillermark shouldBe true
                context.project(child)?.filler shouldBe true
            }
        }
        context.close()
        progress.isCurrent shouldBe false
        context.project(child) shouldBe null
        val after = when (stack) {
            Stack.MANGA -> progress.projectChapter(Chapter.create().copy(id = 31, mangaId = 30, url = "/child"))
                .bookmark
            Stack.ANIME -> progress.projectEpisode(Episode.create().copy(id = 31, animeId = 30, url = "/child"))
                .bookmark
        }
        after shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `standalone selected validation preserves the private progress boundary`(stack: Stack) = runTest {
        var private = true
        val session = PrivateProgressSession(stack, 30, 1, "/standalone") { private }
        try {
            val item = PrivateProgressSession.Item(31, 30, "/child")
            session.observe(item) shouldBe true
            session.validateSelected(item) shouldBe true
            session.checkpoint(session.cycle(item), 17, completed = true) shouldBe true
            session.project(item, 0, false) shouldBe PrivateProgressSession.Progress(17, true)
            val offered = PrivateProgressLaunches.offer(session, item)
            val later = PrivateProgressSession.Item(32, 30, "/later")
            session.observe(later) shouldBe true
            offered.validateSelected(later) shouldBe true
            (PrivateProgressLaunches.consume(stack) === offered) shouldBe true
            ContentPrivacyBoundary.change { Unit }
            session.validateSelected(item) shouldBe true
            session.isCurrent shouldBe true
            ContentPrivacyBoundary.change { private = false }
            session.validateSelected(item) shouldBe false
            session.isCurrent shouldBe false
        } finally {
            session.close()
            PrivateProgressLaunches.consume(stack)
        }
    }
}
