package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class PrivateDecisionOrderTest {
    private val sessions = mutableListOf<PrivateProgressSession>()
    private val item = PrivateProgressSession.Item(31, 30, "/child")

    @AfterEach
    fun cleanup() {
        sessions.forEach(PrivateProgressSession::close)
        Stack.entries.forEach { PrivateProgressLaunches.consume(it) }
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manual unmark rejects older queued progress without expiring the cycle`(stack: Stack) {
        val session = session(stack)
        val cycle = session.cycle(item)
        session.checkpoint(cycle, 20, completed = true) shouldBe true
        val queued = session.checkpointToken(cycle)!!
        session.completion(item.id, false)
        session.isCurrent(cycle) shouldBe true
        session.isCurrent(queued) shouldBe false
        session.checkpoint(queued, 100, completed = true) shouldBe false
        session.completion(queued, true) shouldBe false
        session.project(item, 77, true) shouldBe PrivateProgressSession.Progress(0, false)
        session.isCurrent shouldBe true
        val fresh = session.checkpointToken(cycle)!!
        session.checkpoint(fresh, 3) shouldBe true
        session.completion(fresh, true) shouldBe true
        session.project(item, 77, false) shouldBe PrivateProgressSession.Progress(3, true)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `manual completion rejects old unmark and preserves current public position`(stack: Stack) {
        val session = session(stack)
        val cycle = session.cycle(item)
        val queued = session.checkpointToken(cycle)!!
        session.completion(item.id, true)
        session.checkpoint(queued, 99, completed = false) shouldBe false
        session.completion(queued, false) shouldBe false
        session.project(item, 77, false) shouldBe PrivateProgressSession.Progress(77, true)
        session.isCurrent(cycle) shouldBe true
        val fresh = session.checkpointToken(cycle)!!
        session.checkpoint(fresh, 78) shouldBe true
        session.project(item, 100, false) shouldBe PrivateProgressSession.Progress(78, true)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `deliberate zero seek rejects old advance and permits fresh progress`(stack: Stack) {
        val session = session(stack)
        val cycle = session.cycle(item)
        session.checkpoint(cycle, 40, completed = false) shouldBe true
        val oldAutomatic = session.checkpointToken(cycle)!!
        val seek = session.checkpointToken(cycle)!!
        session.checkpoint(seek, 0, deliberate = true) shouldBe true
        session.checkpoint(oldAutomatic, 41) shouldBe false
        session.project(item, 90, true) shouldBe PrivateProgressSession.Progress(0, false)
        session.isCurrent(cycle) shouldBe true
        val fresh = session.checkpointToken(cycle)!!
        session.checkpoint(fresh, 1) shouldBe true
        session.project(item, 90, true) shouldBe PrivateProgressSession.Progress(1, false)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `automatic completion preserves queued progress in the same manual revision`(stack: Stack) {
        val session = session(stack)
        val cycle = session.cycle(item)
        val completion = session.checkpointToken(cycle)!!
        val advancement = session.checkpointToken(cycle)!!
        session.completion(completion, true) shouldBe true
        session.isCurrent(advancement) shouldBe true
        session.checkpoint(advancement, 50) shouldBe true
        session.project(item, 80, false) shouldBe PrivateProgressSession.Progress(50, true)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late native bookmark cannot replace a newer list mark while fresh marks remain allowed`(stack: Stack) {
        val session = session(stack)
        val cycle = session.cycle(item)
        val queued = session.checkpointToken(cycle)!!
        session.mark(item.id, bookmark = true) shouldBe true
        session.mark(queued, bookmark = false) shouldBe false
        session.marks(item.id)?.bookmark shouldBe true
        session.isCurrent(cycle) shouldBe true
        val fresh = session.checkpointToken(cycle)!!
        session.mark(fresh, bookmark = false) shouldBe true
        session.marks(item.id)?.bookmark shouldBe false
        session.checkpoint(queued, 15) shouldBe true
        session.project(item, 90, false) shouldBe PrivateProgressSession.Progress(15, false)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `field tokens merge unrelated decisions and stale multi field marks reject before any edit`(stack: Stack) {
        val session = session(stack)
        val cycle = session.cycle(item)
        val earlier = session.checkpointToken(cycle)!!
        session.completion(item.id, true)
        session.mark(earlier, bookmark = true) shouldBe true
        session.checkpoint(earlier, 10) shouldBe false
        session.project(item, 77, false) shouldBe PrivateProgressSession.Progress(77, true)
        val position = session.checkpointToken(cycle)!!
        session.mark(item.id, bookmark = false) shouldBe true
        session.checkpoint(position, 10) shouldBe true
        val mixed = session.checkpointToken(cycle)!!
        if (stack == Stack.ANIME) {
            session.mark(item.id, bookmark = true) shouldBe true
            session.mark(mixed, bookmark = false, filler = true) shouldBe false
            session.marks(item.id) shouldBe PrivateProgressSession.Marks(bookmark = true, filler = null)
            val fresh = session.checkpointToken(cycle)!!
            session.mark(fresh, bookmark = false, filler = true) shouldBe true
            session.mark(mixed, filler = false) shouldBe false
            session.marks(item.id) shouldBe PrivateProgressSession.Marks(bookmark = false, filler = true)
            val bookmark = session.checkpointToken(cycle)!!
            session.mark(item.id, filler = false) shouldBe true
            session.mark(bookmark, bookmark = true) shouldBe true
            session.marks(item.id) shouldBe PrivateProgressSession.Marks(bookmark = true, filler = false)
        } else {
            session.mark(mixed, bookmark = true, filler = true) shouldBe false
            session.marks(item.id) shouldBe PrivateProgressSession.Marks(bookmark = false, filler = null)
        }
        session.project(item, 90, false) shouldBe PrivateProgressSession.Progress(10, true)
        session.isCurrent shouldBe true
    }

    private fun session(stack: Stack): PrivateProgressSession =
        PrivateProgressSession(stack, 30, 1, "/parent") { true }.also { sessions += it }
}
