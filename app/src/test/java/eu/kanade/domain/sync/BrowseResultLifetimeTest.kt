package eu.kanade.domain.sync

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BrowseResultLifetimeTest {
    @Test
    fun `refresh invalidates the old result even after the same query returns`() {
        val results = BrowseResultLifetime()
        val original = results.replace()
        original.isCurrent shouldBe true
        val refreshed = results.replace()
        original.isCurrent shouldBe false
        refreshed.isCurrent shouldBe true
        results.close()
        original.isCurrent shouldBe false
        refreshed.isCurrent shouldBe false
        results.replace().isCurrent shouldBe true
        original.isCurrent shouldBe false
    }

    @Test
    fun `equal-looking public rows keep separate observation identities`() {
        val old = BrowseResult("same public values")
        val replacement = BrowseResult("same public values")
        (old == replacement) shouldBe false
        old.entry shouldBe replacement.entry
    }
}
