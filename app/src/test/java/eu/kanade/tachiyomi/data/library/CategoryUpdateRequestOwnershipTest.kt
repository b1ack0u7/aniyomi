package eu.kanade.tachiyomi.data.library

import androidx.work.Data
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.category.model.Category

class CategoryUpdateRequestOwnershipTest {
    private val original = Category(7, "Same", 0, 9, false, "observed-lifetime")

    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `queued proof cannot authorize a replacement with identical numeric and visible fields`(stack: Stack) {
        val request = sealed(stack)
        val persisted = request.attachTo(Data.EMPTY)
        val reopened = requireNotNull(CategoryUpdateRequest.fromData(persisted, stack, 7))
        val replacement = original.copy(referenceIdentity = "replacement-lifetime")
        reopened.isCurrent(false) shouldBe true
        reopened.matches(replacement) shouldBe false
        reopened.matches(null) shouldBe false
        val fresh = requireNotNull(CategoryUpdateOrigin.observe(stack, listOf(replacement)) { false }.seal(replacement))
        fresh.matches(replacement) shouldBe true
        fresh.matches(original) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an older rendered origin cannot adopt a later DTO or a mutation of the input list`(stack: Stack) {
        val rendered = mutableListOf(original)
        val origin = CategoryUpdateOrigin.observe(stack, rendered) { false }
        val replacement = original.copy(referenceIdentity = "replacement-lifetime")
        rendered[0] = replacement
        origin.seal(replacement) shouldBe null
        requireNotNull(origin.seal(original)).matches(replacement) shouldBe false
        CategoryUpdateOrigin.observe(stack, rendered) { false }.seal(replacement) shouldNotBe null
        origin.seal(original.copy(referenceIdentity = null)) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a request writes its own target and rejects conflicting or cross stack WorkData`(stack: Stack) {
        val input = Data.Builder().putLong(targetKey(stack), 99).putString("marker", "preserved").build()
        val data = sealed(stack).attachTo(input)
        data.getLong(targetKey(stack), -1) shouldBe 7
        data.getLong("category", -1) shouldBe 7
        data.getString("marker") shouldBe "preserved"
        requireNotNull(CategoryUpdateRequest.fromData(data, stack, 7)).localId shouldBe 7
        CategoryUpdateRequest.fromData(data, other(stack), 7) shouldBe null
        CategoryUpdateRequest.fromData(data, stack, 8) shouldBe null
        val replacedTarget = Data.Builder().putAll(data).putLong(targetKey(stack), 8).build()
        CategoryUpdateRequest.fromData(replacedTarget, stack, 8) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy or partial positive data never becomes a valid current category request`(stack: Stack) {
        CategoryUpdateRequest.fromData(Data.Builder().putLong(targetKey(stack), 7).build(), stack, 7) shouldBe null
        val valid = sealed(stack).attachTo(Data.EMPTY)
        val missingIdentity = Data.Builder().putAll(valid).putString("category_reference_identity", "").build()
        CategoryUpdateRequest.fromData(missingIdentity, stack, 7) shouldBe null
        CategoryUpdateRequest.fromData(Data.EMPTY, stack, 7) shouldBe null
        CategoryUpdateRequest.fromData(Data.EMPTY, stack, -1) shouldBe null
        CategoryUpdateRequest.fromData(Data.Builder().putLong(targetKey(stack), 0).build(), stack, 0) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `rename order presentation and current members do not replace an unchanged row lifetime`(stack: Stack) {
        val request = sealed(stack)
        request.matches(original.copy(name = "Renamed", order = 12, flags = 777, hidden = true)) shouldBe true
        request.matches(original.copy(id = 8)) shouldBe false
        request.isCurrent(false) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy transitions expire both an unsubmitted origin and its queued proof permanently`(stack: Stack) {
        val origin = CategoryUpdateOrigin.observe(stack, listOf(original)) { false }
        val request = requireNotNull(origin.seal(original))
        val data = request.attachTo(Data.EMPTY)
        ContentPrivacyBoundary.change { }
        origin.isCurrent() shouldBe false
        origin.seal(original) shouldBe null
        request.isCurrent(false) shouldBe false
        requireNotNull(CategoryUpdateRequest.fromData(data, stack, 7)).isCurrent(false) shouldBe false
        sealed(stack).isCurrent(false) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider replacement and return cannot renew an old origin or persisted proof`(stack: Stack) {
        val provider = Provider(stack, "local-owner")
        ContentSessions.provider = provider
        val origin = CategoryUpdateOrigin.observe(stack, listOf(original)) { false }
        val request = requireNotNull(origin.seal(original))
        ContentSessions.provider = null
        ContentSessions.provider = provider
        origin.isCurrent() shouldBe false
        origin.seal(original) shouldBe null
        request.isCurrent(false) shouldBe false
        sealed(stack).isCurrent(false) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing local owner cannot borrow another stack while a valid own owner stays local`(stack: Stack) {
        ContentSessions.provider = Provider(other(stack), "other-owner")
        CategoryUpdateOrigin.observe(stack, listOf(original)) { false }.seal(original) shouldBe null
        val owner = "owner-that-must-not-be-written-legibly"
        ContentSessions.provider = Provider(stack, owner)
        val request = sealed(stack)
        request.isCurrent(false) shouldBe true
        request.attachTo(Data.EMPTY).keyValueMap.values.filterIsInstance<String>()
            .none { owner in it } shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `process replacement requires a new manual request while global incognito stays allowed`(stack: Stack) {
        val valid = sealed(stack).attachTo(Data.EMPTY)
        val oldProcess = Data.Builder().putAll(valid)
            .putString("category_reference_process", "previous-process").build()
        requireNotNull(CategoryUpdateRequest.fromData(oldProcess, stack, 7)).isCurrent(false) shouldBe false
        var private = true
        val privateOrigin = CategoryUpdateOrigin.observe(stack, listOf(original)) { private }
        privateOrigin.seal(original) shouldNotBe null
        private = false
        privateOrigin.seal(original) shouldNotBe null
        sealed(stack).isCurrent(true) shouldBe true
        sealed(stack).isCurrent(false) shouldBe true
    }

    private fun sealed(stack: Stack) =
        requireNotNull(CategoryUpdateOrigin.observe(stack, listOf(original)) { false }.seal(original))

    private fun targetKey(stack: Stack) = if (stack == Stack.MANGA) "category" else "animeCategory"
    private fun other(stack: Stack) = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA

    private class Provider(private val own: Stack, private val owner: String) : ContentSyncProvider {
        override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
        override fun historyIntentOwner(stack: Stack): String? = owner.takeIf { stack == own }
    }
}
