package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.CategoryReferenceBoundary
import aniyomi.domain.sync.causal.CategoryReferencePersistence
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.CategoryReferenceSnapshot
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.ui.sync.CategoryReferenceReviewLink
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class CategoryReferenceInspectionOwnershipTest {
    private val previousInjekt = Injekt
    private val previousContext = CategoryPreferenceWitness.context
    private val previousIdentities = CategoryPreferenceWitness.identities
    private val previousOnWrite = CategoryPreferenceWitness.onWrite
    private var privateMode = false
    private val values = mutableMapOf<String, Any>()
    private val store = mockk<PreferenceStore>()
    private val repository = Sidecars()

    @BeforeEach
    fun prepare() {
        Injekt = InjektScope(DefaultRegistrar())
        val preferences = mockk<BasePreferences>()
        every { preferences.incognitoMode().get() } answers { privateMode }
        Injekt.addSingleton(preferences)
        LocalCategoryReferences.install()
        ContentSessions.provider = null
        Stack.entries.forEach(CategoryReferenceSafety::invalidate)
        every { store.getAll() } answers { values.toMap() }
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        Stack.entries.forEach { stack ->
            LocalCategoryReferences.keys(stack).forEach { CategoryPreferenceWitness.commitResult(it, true) }
            CategoryReferenceSafety.invalidate(stack)
        }
        CategoryPreferenceWitness.context = previousContext
        CategoryPreferenceWitness.identities = previousIdentities
        CategoryPreferenceWitness.onWrite = previousOnWrite
        Injekt = previousInjekt
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `valid references need no user repair despite an unacknowledged technical boundary`(stack: Stack) =
        runBlocking<Unit> {
            reference(stack, "current")
            val token = CategoryReferenceSafety.token(stack)
            val before = values.toMap()
            val inspection = inspect(stack)
            inspection.status shouldBe LocalCategoryReferences.InspectionStatus.VALID
            LocalCategoryReferences.canReview(inspection) shouldBe false
            CategoryReferenceSafety.token(stack) shouldBe token
            CategoryReferenceSafety.allowed(stack) shouldBe false
            repository.snapshot.boundaries.size shouldBe 1
            assertReadOnly(before)
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `obsolete settings remain pending and actionable without altering local values`(
        stack: Stack,
    ) = runBlocking<Unit> {
        reference(stack, "retired")
        val before = values.toMap()
        val token = CategoryReferenceSafety.token(stack)
        val inspection = inspect(stack)
        inspection.status shouldBe LocalCategoryReferences.InspectionStatus.PENDING
        LocalCategoryReferences.canReview(inspection) shouldBe true
        CategoryReferenceSafety.token(stack) shouldBe token
        CategoryReferenceSafety.allowed(stack) shouldBe false
        repository.snapshot.boundaries.size shouldBe 1
        assertReadOnly(before)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a failed save or wrong stored type cannot be announced valid by a read only status`(stack: Stack) =
        runBlocking<Unit> {
            reference(stack, "current")
            CategoryPreferenceWitness.commitResult(defaultKey(stack), false)
            val before = values.toMap()
            inspect(stack).status shouldBe LocalCategoryReferences.InspectionStatus.PENDING
            CategoryPreferenceWitness.hasFailed(setOf(defaultKey(stack))) shouldBe true
            assertReadOnly(before)
            CategoryPreferenceWitness.commitResult(defaultKey(stack), true)
            values[defaultKey(stack)] = setOf("7")
            val malformed = values.toMap()
            inspect(stack).status shouldBe LocalCategoryReferences.InspectionStatus.PENDING
            assertReadOnly(malformed)
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private mode status remains inspectable and actionable for durable category references`(stack: Stack) =
        runBlocking<Unit> {
            reference(stack, "retired")
            val before = values.toMap()
            val inspection = LocalCategoryReferences.inspectReadOnly(stack, repository, store, privateMode = true)
            inspection.status shouldBe LocalCategoryReferences.InspectionStatus.PENDING
            LocalCategoryReferences.canReview(inspection) shouldBe true
            repository.reads shouldBe 1
            assertReadOnly(before)
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `single stack owner can inspect pending settings and missing local owner stays unavailable`(stack: Stack) =
        runBlocking<Unit> {
            reference(stack, "retired")
            val own = Provider(stack)
            ContentSessions.provider = own
            val before = values.toMap()
            val inspection = inspect(stack)
            inspection.status shouldBe LocalCategoryReferences.InspectionStatus.PENDING
            LocalCategoryReferences.canReview(inspection) shouldBe true
            own.ownerLookups.all { it == stack } shouldBe true
            ContentSessions.provider = Provider(other(stack))
            val reads = repository.reads
            inspect(stack).status shouldBe LocalCategoryReferences.InspectionStatus.UNAVAILABLE
            repository.reads shouldBe reads
            LocalCategoryReferences.canReview(inspection) shouldBe false
            assertReadOnly(before)
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a changed reference revision during inspection cannot publish an obsolete valid result`(stack: Stack) =
        runBlocking<Unit> {
            reference(stack, "current")
            val before = values.toMap()
            repository.afterSnapshot = { CategoryReferenceSafety.invalidate(stack) }
            val inspection = inspect(stack)
            inspection.status shouldBe LocalCategoryReferences.InspectionStatus.UNAVAILABLE
            LocalCategoryReferences.canReview(inspection) shouldBe false
            CategoryReferenceSafety.allowed(stack) shouldBe false
            assertReadOnly(before)
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a late review link scope lookup cannot navigate after entering private mode`(stack: Stack) =
        runBlocking<Unit> {
            reference(stack, "retired")
            val provider = Provider(stack)
            ContentSessions.provider = provider
            val inspection = inspect(stack)
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            provider.beforeTarget = {
                reached.complete(Unit)
                release.await()
            }
            val permission = async { LocalCategoryReferences.canReview(inspection) }
            reached.await()
            ContentPrivacyBoundary.change { privateMode = true }
            release.complete(Unit)
            permission.await() shouldBe false
            assertReadOnly(values.toMap())
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a disposed link cannot borrow a fresh link and each current link navigates only once`(stack: Stack) =
        runBlocking<Unit> {
            reference(stack, "retired")
            val inspection = inspect(stack)
            val old = CategoryReferenceReviewLink(inspection) { true }
            old.close()
            val fresh = CategoryReferenceReviewLink(inspection) { true }
            old.target() shouldBe null
            fresh.target() shouldBe stack
            fresh.target() shouldBe null
            assertReadOnly(values.toMap())
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a review link replaced during scope lookup cannot navigate even after becoming current again`(stack: Stack) =
        runBlocking<Unit> {
            reference(stack, "retired")
            val provider = Provider(stack)
            ContentSessions.provider = provider
            val inspection = inspect(stack)
            var current = true
            val old = CategoryReferenceReviewLink(inspection) { current }
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            provider.beforeTarget = {
                reached.complete(Unit)
                release.await()
            }
            val navigation = async { old.target() }
            reached.await()
            current = false
            release.complete(Unit)
            navigation.await() shouldBe null
            current = true
            old.target() shouldBe null
            CategoryReferenceReviewLink(inspection) { true }.target() shouldBe stack
            assertReadOnly(values.toMap())
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `counterpart settings do not invalidate this stack pending review action`(stack: Stack) = runBlocking<Unit> {
        reference(stack, "retired")
        val inspection = inspect(stack)
        CategoryReferenceSafety.invalidate(other(stack))
        CategoryReferenceSafety.invalidatePreferences(other(stack))
        LocalCategoryReferences.inspectionCurrent(inspection) shouldBe true
        CategoryReferenceReviewLink(inspection) { true }.target() shouldBe stack
        assertReadOnly(values.toMap())
    }

    private suspend fun inspect(stack: Stack) =
        LocalCategoryReferences.inspectReadOnly(stack, repository, store, privateMode = false)

    private fun reference(stack: Stack, identity: String) {
        values[defaultKey(stack)] = 7
        values[CategoryPreferenceWitness.PREFIX + defaultKey(stack)] = "revision\n7=$identity"
    }

    private fun defaultKey(stack: Stack) = when (stack) {
        Stack.MANGA -> LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY
        Stack.ANIME -> LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY
    }

    private fun assertReadOnly(before: Map<String, Any>) {
        values shouldBe before
        repository.acks shouldBe 0
        verify(exactly = 0) { store.getInt(any(), any()) }
        verify(exactly = 0) { store.getStringSet(any(), any()) }
    }

    private fun other(stack: Stack) = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA

    private class Sidecars : CategoryReferencePersistence {
        val snapshot = CategoryReferenceSnapshot(
            mapOf(7L to "current"),
            listOf(CategoryReferenceBoundary(11, 7, "retired", "binding")),
        )
        var reads = 0
        var acks = 0
        var afterSnapshot: () -> Unit = {}
        override suspend fun categoryReferenceSnapshot(): CategoryReferenceSnapshot {
            reads++
            return snapshot.also { afterSnapshot() }
        }
        override suspend fun acknowledgeCategoryReferences(boundaryIds: Set<Long>, isCurrent: () -> Boolean) {
            acks++
            error("Read only inspection must not acknowledge a boundary")
        }
    }

    private class Provider(private val owned: Stack) : ContentSyncProvider {
        val ownerLookups = mutableListOf<Stack>()
        var beforeTarget: suspend () -> Unit = {}
        private val repository = mockk<SyncPersistence>().also {
            every { it.scope } returns SyncScope("collection", "epoch", "device")
        }
        override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
        override suspend fun organizationTarget(stack: Stack): SyncPersistence? {
            beforeTarget()
            return repository.takeIf { stack == owned }
        }
        override fun historyIntentOwner(stack: Stack): String? {
            ownerLookups += stack
            return "owner".takeIf { stack == owned }
        }
    }
}
