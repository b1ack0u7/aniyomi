package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class TrackerIncomingEntryReuseTest {
    private var generation = 1L

    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        mockkObject(SecondaryContentRows)
        coEvery { SecondaryContentRows.identity(any(), any(), any(), any()) } answers {
            SecondaryContentIdentity(secondArg(), thirdArg(), arg(3), editionGeneration = generation)
        }
        coEvery { SecondaryContentRows.current(any(), any()) } answers {
            secondArg<List<SecondaryContentIdentity>>().all { it.editionGeneration == generation }
        }
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(SecondaryContentRows)
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `refresh of the same parent preserves a tracking dialog lease`(stack: Stack) = runBlocking<Unit> {
        val original = TrackerIncomingEntry.capture(stack, 7, 1, "/title") { false }
        val token = original.token()
        try {
            val refreshed = TrackerIncomingEntry.observe(original, stack, 7, 1, "/title") { false }
            (refreshed === original) shouldBe true
            TrackerIncomingEntry.resolve(token)?.isCurrent shouldBe true
            refreshed.validate()
        } finally {
            original.close()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `replaced parent revokes old dialog before a fresh observation`(stack: Stack) = runBlocking<Unit> {
        val original = TrackerIncomingEntry.capture(stack, 7, 1, "/title") { false }
        val token = original.token()
        generation++
        val refreshed = TrackerIncomingEntry.observe(original, stack, 7, 1, "/title") { false }
        try {
            (refreshed === original) shouldBe false
            refreshed.identity.editionGeneration shouldBe generation
            TrackerIncomingEntry.resolve(token) shouldBe null
            refreshed.validate()
        } finally {
            original.close()
            refreshed.close()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA revokes the dialog even with unchanged parent rows`(stack: Stack) = runBlocking<Unit> {
        val original = TrackerIncomingEntry.capture(stack, 7, 1, "/title") { false }
        val token = original.token()
        ContentSessions.provider = null
        val refreshed = TrackerIncomingEntry.observe(original, stack, 7, 1, "/title") { false }
        try {
            (refreshed === original) shouldBe false
            TrackerIncomingEntry.resolve(token) shouldBe null
            refreshed.validate()
        } finally {
            original.close()
            refreshed.close()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private parent cannot renew a public tracking dialog`(stack: Stack) = runBlocking<Unit> {
        var private = false
        val original = TrackerIncomingEntry.capture(stack, 7, 1, "/title") { private }
        val token = original.token()
        private = true
        try {
            assertThrows<IllegalStateException> {
                TrackerIncomingEntry.observe(original, stack, 7, 1, "/title") { private }
            }
            TrackerIncomingEntry.resolve(token) shouldBe null
        } finally {
            original.close()
        }
    }
}
