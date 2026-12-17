package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.lang.reflect.Modifier

class PrivateLaunchAbaTest {
    private val sessions = mutableListOf<PrivateProgressSession>()

    @AfterEach
    fun cleanup() {
        sessions.forEach(PrivateProgressSession::close)
        Stack.entries.forEach { PrivateProgressLaunches.consume(it) }
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired empty action cannot adopt a replacement origin or cancel its pending launch`(stack: Stack) {
        val old = session(stack, 30, "/private-origin-a")
        val replacement = session(stack, 40, "/private-origin-b")
        val oldItem = PrivateProgressSession.Item(31, 30, "/private-child-a")
        val newItem = PrivateProgressSession.Item(41, 40, "/private-child-b")
        old.checkpoint(old.cycle(oldItem), 17, completed = true) shouldBe true
        val oldRequest = PrivateProgressLaunches.offer(old, oldItem)
        old.close()
        oldRequest.isCurrent shouldBe false
        assertThrows<IllegalStateException> { PrivateProgressLaunches.offer(replacement, newItem) }
        val pending = PrivateProgressLaunches::class.java.getDeclaredField("pending").apply { isAccessible = true }
            .get(PrivateProgressLaunches) as Map<*, *>
        val tombstone = pending[stack]!!
        (tombstone is PrivateProgressLaunches.Request) shouldBe false
        val retained = tombstone.javaClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.map {
            it.apply { isAccessible = true }.get(tombstone)
        }
        retained.any {
            it is PrivateProgressSession ||
                it is PrivateProgressLaunches.Request ||
                it is PrivateProgressSession.Item ||
                it is PrivateProgressSession.Cycle ||
                it is SecondaryContentIdentity ||
                it == old.titleUrl ||
                it == oldItem.url
        } shouldBe false
        PrivateProgressLaunches.consume(stack) shouldBe null
        val newRequest = PrivateProgressLaunches.offer(replacement, newItem)
        PrivateProgressLaunches.cancel(oldRequest)
        (PrivateProgressLaunches.consume(stack) === newRequest) shouldBe true
        replacement.project(newItem, 77, false) shouldBe PrivateProgressSession.Progress(77, false)
        oldRequest.isCurrent shouldBe false
        PrivateProgressLaunches.consume(stack) shouldBe null
    }

    private fun session(stack: Stack, id: Long, url: String): PrivateProgressSession =
        PrivateProgressSession(stack, id, 1, url) { true }.also { sessions += it }
}
