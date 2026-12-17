package tachiyomi.core.common.preference

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CategoryReferenceIdentitySnapshot2b12Test {
    @AfterEach
    fun clearHooks() {
        CategoryPreferenceWitness.identities = null
        CategoryPreferenceWitness.context = null
        CategoryPreferenceWitness.onWrite = null
    }

    @Test
    fun `frozen snapshots retain structural map equality and cannot adopt changes in their input`() {
        val input = mutableMapOf(7L to "first")
        val frozen = CategoryPreferenceWitness.freeze(input)
        input[7] = "replacement"

        frozen shouldBe mapOf(7L to "first")
        frozen.hashCode() shouldBe mapOf(7L to "first").hashCode()
        runCatching { (frozen as MutableMap<Long, String>)[7] = "mutated" }.isFailure shouldBe true
        frozen[7] shouldBe "first"
    }

    @Test
    fun `accessors reuse an already immutable snapshot while external mutable hooks remain isolated`() {
        val snapshot = CategoryPreferenceWitness.freeze(mapOf(7L to "first"))
        CategoryPreferenceWitness.identities = { snapshot }
        repeat(1_000) { (CategoryPreferenceWitness.capture("default_category") === snapshot) shouldBe true }

        val mutable = mutableMapOf(7L to "before")
        CategoryPreferenceWitness.identities = { mutable }
        val captured = requireNotNull(CategoryPreferenceWitness.capture("default_category"))
        mutable[7] = "after"
        captured[7] shouldBe "before"
    }

    @Test
    fun `reused local IDs with later row lifetimes cannot rehabilitate the original snapshot`() {
        var current = CategoryPreferenceWitness.freeze(mapOf(7L to "first-lifetime"))
        CategoryPreferenceWitness.identities = { current }
        CategoryPreferenceWitness.context = { "public-session" }
        val captured = requireNotNull(CategoryPreferenceWitness.capture("default_category"))

        current = CategoryPreferenceWitness.freeze(mapOf(7L to "second-lifetime"))
        assertThrows<IllegalStateException> { CategoryPreferenceWitness.encode("default_category", 7, captured) }
        current = CategoryPreferenceWitness.freeze(mapOf(7L to "third-lifetime"))
        assertThrows<IllegalStateException> { CategoryPreferenceWitness.encode("default_category", 7, captured) }
    }
}
