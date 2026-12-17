package eu.kanade.tachiyomi.data.library

import androidx.work.Data
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.model.Category

class CategoryUpdateRequestTest {
    @BeforeEach
    fun publicLocalContext() {
        ContentSessions.provider = null
    }

    @AfterEach
    fun clearProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `queued category requests retain the observed row lifetime through WorkData`(stack: Stack) {
        val original = Category(7, "Original", 0, 0, false, "first-row")
        val origin = CategoryUpdateOrigin.observe(stack, listOf(original)) { false }
        val request = requireNotNull(origin.seal(original))
        val data = request.attachTo(Data.Builder().putLong("category", 7).build())
        val restored = requireNotNull(CategoryUpdateRequest.fromData(data, stack, 7))

        restored.isCurrent(false) shouldBe true
        restored.isCurrent(true) shouldBe true
        restored.matches(original) shouldBe true
        restored.matches(original.copy(referenceIdentity = "reused-row")) shouldBe false
        restored.matches(original.copy(name = "Renamed", order = 2, hidden = true)) shouldBe true
        CategoryUpdateRequest.fromData(data, Stack.entries.single { it != stack }, 7) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `global incognito does not abort category update origins or queued requests`(stack: Stack) {
        val original = Category(7, "Original", 0, 0, false, "first-row")
        val origin = CategoryUpdateOrigin.observe(stack, listOf(original)) { true }
        val request = requireNotNull(origin.seal(original))

        origin.isCurrent() shouldBe true
        request.isCurrent(privateMode = true) shouldBe true
        request.isCurrent(privateMode = false) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an old UI origin cannot adopt a replacement fetched later using the same ID`(stack: Stack) {
        val original = Category(7, "Same fields", 0, 0, false, "first-row")
        val old = CategoryUpdateOrigin.observe(stack, listOf(original)) { false }
        val replacement = original.copy(referenceIdentity = "replacement-row")

        old.seal(replacement) shouldBe null
        CategoryUpdateOrigin.observe(stack, listOf(replacement)) { false }.seal(replacement) shouldNotBe null
        CategoryUpdateRequest.fromData(Data.Builder().putLong("category", 7).build(), stack, 7) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy ABA and process replacement expire the original queued request`(stack: Stack) {
        val category = Category(7, "Category", 0, 0, false, "row")
        val origin = CategoryUpdateOrigin.observe(stack, listOf(category)) { false }
        val request = requireNotNull(origin.seal(category))
        val oldData = request.attachTo(Data.EMPTY)
        val replaced = Data.Builder().putAll(oldData).putString("category_reference_process", "later-process").build()

        requireNotNull(CategoryUpdateRequest.fromData(replaced, stack, 7)).isCurrent(false) shouldBe false
        ContentPrivacyBoundary.change { }
        origin.seal(category) shouldBe null
        request.isCurrent(false) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `the sealed target survives empty input and rejects discordant category IDs`(stack: Stack) {
        val category = Category(7, "Observed", 0, 0, false, "row")
        val request = requireNotNull(CategoryUpdateOrigin.observe(stack, listOf(category)) { false }.seal(category))
        val data = request.attachTo(Data.EMPTY)
        val effectiveKey = if (stack == Stack.ANIME) "animeCategory" else "category"

        data.getLong("category", -1) shouldBe 7L
        data.getLong(effectiveKey, -1) shouldBe 7L
        CategoryUpdateRequest.fromData(data, stack, 7) shouldNotBe null
        CategoryUpdateRequest.fromData(data, stack, 8) shouldBe null
        val changed = Data.Builder().putAll(data).putLong(effectiveKey, 8).build()
        CategoryUpdateRequest.fromData(changed, stack, 8) shouldBe null
        CategoryUpdateRequest.fromData(changed, stack, 7) shouldBe null
        request.attachTo(Data.Builder().putLong(effectiveKey, 99).build()).getLong(effectiveKey, -1) shouldBe 7L
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `sealed requests never become a global update when routed to the other worker`(stack: Stack) {
        val category = Category(7, "Observed", 0, 0, false, "row")
        val data = requireNotNull(CategoryUpdateOrigin.observe(stack, listOf(category)) { false }.seal(category))
            .attachTo(Data.EMPTY)
        val other = Stack.entries.single { it != stack }
        val effectiveKey = if (other == Stack.ANIME) "animeCategory" else "category"
        val routed = Data.Builder().putAll(data).putLong(effectiveKey, -1).build()

        assertThrows<CategoryUpdateRequestExpired> { CategoryUpdateRequest.readCategoryId(routed, other) }
        if (other == Stack.ANIME) {
            assertThrows<CategoryUpdateRequestExpired> { CategoryUpdateRequest.readCategoryId(data, other) }
        }
        CategoryUpdateRequest.fromData(data, other, 7) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unsealed global and system IDs remain valid while malformed IDs expire`(stack: Stack) {
        val key = if (stack == Stack.ANIME) "animeCategory" else "category"
        CategoryUpdateRequest.readCategoryId(Data.EMPTY, stack) shouldBe -1L
        CategoryUpdateRequest.readCategoryId(Data.Builder().putInt(key, 0).build(), stack) shouldBe 0L
        CategoryUpdateRequest.readCategoryId(Data.Builder().putLong(key, -1).build(), stack) shouldBe -1L
        assertThrows<CategoryUpdateRequestExpired> {
            CategoryUpdateRequest.readCategoryId(Data.Builder().putString(key, "0").build(), stack)
        }
        assertThrows<CategoryUpdateRequestExpired> {
            CategoryUpdateRequest.readCategoryId(Data.Builder().putLong(key, -2).build(), stack)
        }
    }

    @Test
    fun `expired category requests never mark an update run successful`() = runBlocking<Unit> {
        var successes = 0
        var downloads = 0
        val run = LibraryUpdateRun({ downloads++ }, { successes++ })

        assertThrows<CategoryUpdateRequestExpired> {
            run.execute { throw CategoryUpdateRequestExpired() }
        }
        successes shouldBe 0
        downloads shouldBe 0
    }

    @Test
    fun `an expired outcome cannot update the last-success timestamp`() = runBlocking<Unit> {
        var successes = 0
        val run = LibraryUpdateRun({}, { successes++ })

        run.execute { LibraryUpdateSummary(0, 0, categoryExpired = true) }

        successes shouldBe 0
    }
}
