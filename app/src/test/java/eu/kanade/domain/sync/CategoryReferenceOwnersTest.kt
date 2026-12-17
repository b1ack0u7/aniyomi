package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.base.BasePreferences
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class CategoryReferenceOwnersTest {
    private val previousInjekt = Injekt
    private val previousContext = CategoryPreferenceWitness.context
    private val previousIdentities = CategoryPreferenceWitness.identities
    private val previousOnWrite = CategoryPreferenceWitness.onWrite
    private var privateMode = false

    @BeforeEach
    fun installActualBridge() {
        Injekt = InjektScope(DefaultRegistrar())
        val preferences = mockk<BasePreferences>()
        every { preferences.incognitoMode().get() } answers { privateMode }
        Injekt.addSingleton(preferences)
        LocalCategoryReferences.install()
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        CategoryPreferenceWitness.context = previousContext
        CategoryPreferenceWitness.identities = previousIdentities
        CategoryPreferenceWitness.onWrite = previousOnWrite
        Injekt = previousInjekt
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an owner scoped to one stack enables its own six keys without borrowing a counterpart owner`(stack: Stack) {
        val other = other(stack)
        val provider = Provider(mapOf(stack to "owned"), setOf(stack))
        ContentSessions.provider = provider
        runBlocking { provider.organizationTarget(stack) } shouldNotBe null
        runBlocking { provider.organizationTarget(other) } shouldBe null
        val own = requireNotNull(LocalCategoryReferences.contextFor(stack, privateMode = false))
        context(stack) shouldBe own
        LocalCategoryReferences.keys(stack).forEach { key ->
            requireNotNull(CategoryPreferenceWitness.context).invoke(key) shouldBe own
        }
        LocalCategoryReferences.contextFor(other, privateMode = false) shouldBe null
        LocalCategoryReferences.keys(other).forEach { key ->
            requireNotNull(CategoryPreferenceWitness.context).invoke(key) shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a scope without its own owner cannot use another stack authority`(stack: Stack) {
        val other = other(stack)
        val provider = Provider(mapOf(other to "foreign-owner"), Stack.entries.toSet())
        ContentSessions.provider = provider
        runBlocking { provider.organizationTarget(stack) } shouldNotBe null
        LocalCategoryReferences.contextFor(stack, privateMode = false) shouldBe null
        context(stack) shouldBe null
        LocalCategoryReferences.keys(stack).forEach { key ->
            requireNotNull(CategoryPreferenceWitness.context).invoke(key) shouldBe null
        }
        LocalCategoryReferences.contextFor(other, privateMode = false) shouldNotBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy local references with an explicit local owner remain available without that stack scope`(stack: Stack) {
        val provider = Provider(Stack.entries.associateWith { "owner-${it.name}" }, setOf(other(stack)))
        ContentSessions.provider = provider
        runBlocking { provider.organizationTarget(stack) } shouldBe null
        val own = requireNotNull(LocalCategoryReferences.contextFor(stack, privateMode = false))
        context(stack) shouldBe own
        LocalCategoryReferences.keys(stack).forEach { key ->
            requireNotNull(CategoryPreferenceWitness.context).invoke(key) shouldBe own
        }
        ContentPrivacyBoundary.change { privateMode = true }
        val duringIncognito = context(stack)
        duringIncognito shouldNotBe null
        duringIncognito shouldNotBe own
        ContentPrivacyBoundary.change { privateMode = false }
        context(stack) shouldNotBe null
        context(stack) shouldNotBe own
        context(stack) shouldNotBe duringIncognito
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `equal owner labels on both stacks still yield distinct key contexts`(stack: Stack) {
        ContentSessions.provider = Provider(Stack.entries.associateWith { "same-owner" }, Stack.entries.toSet())
        val own = requireNotNull(LocalCategoryReferences.contextFor(stack, privateMode = false))
        val counterpart = requireNotNull(LocalCategoryReferences.contextFor(other(stack), privateMode = false))
        own shouldNotBe counterpart
        LocalCategoryReferences.keys(stack).forEach { key ->
            requireNotNull(CategoryPreferenceWitness.context).invoke(key) shouldBe own
        }
        LocalCategoryReferences.keys(other(stack)).forEach { key ->
            requireNotNull(CategoryPreferenceWitness.context).invoke(key) shouldBe counterpart
        }
        requireNotNull(CategoryPreferenceWitness.context).invoke("unrelated-setting") shouldBe null
    }

    private fun context(stack: Stack): String? = requireNotNull(CategoryPreferenceWitness.context).invoke(
        when (stack) {
            Stack.MANGA -> LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY
            Stack.ANIME -> LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY
        },
    )

    private fun other(stack: Stack) = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA

    private class Provider(private val owners: Map<Stack, String>, scoped: Set<Stack>) : ContentSyncProvider {
        private val repositories = scoped.associateWith { stack ->
            mockk<SyncPersistence>().also { repository ->
                every { repository.scope } returns SyncScope("collection-${stack.name}", "epoch", "device")
            }
        }
        override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
        override suspend fun organizationTarget(stack: Stack): SyncPersistence? = repositories[stack]
        override fun historyIntentOwner(stack: Stack): String? = owners[stack]
    }
}
