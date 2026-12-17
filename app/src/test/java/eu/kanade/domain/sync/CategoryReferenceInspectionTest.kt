package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.CategoryReferenceBoundary
import aniyomi.domain.sync.causal.CategoryReferencePersistence
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.CategoryReferenceSnapshot
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences

class CategoryReferenceInspectionTest {
    private val previousContext = CategoryPreferenceWitness.context

    @AfterEach
    fun resetContext() {
        CategoryPreferenceWitness.context = previousContext
        ContentSessions.provider = null
        Stack.entries.forEach { CategoryReferenceSafety.setAllowed(it, false) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `read-only status warns on invalid references without repairing or changing consumer permission`(stack: Stack) =
        runBlocking<Unit> {
            ContentSessions.provider = null
            CategoryPreferenceWitness.context = { "local-context" }
            val repository = ReadOnlyRepository()
            val store = mockk<PreferenceStore>()
            val key = if (stack == Stack.MANGA) {
                LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY
            } else {
                LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY
            }
            val values = mapOf(key to 7)
            every { store.getAll() } returns values
            CategoryReferenceSafety.setAllowed(stack, true)

            val inspection = LocalCategoryReferences.inspectReadOnly(stack, repository, store, false)

            inspection.status shouldBe LocalCategoryReferences.InspectionStatus.PENDING
            LocalCategoryReferences.canReview(inspection) shouldBe true
            repository.acknowledgements shouldBe 0
            CategoryReferenceSafety.allowed(stack) shouldBe true
            store.getAll() shouldBe values
            verify(exactly = 0) { store.getInt(any(), any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `technical journal entries alone are not a local settings review warning`(stack: Stack) = runBlocking<Unit> {
        ContentSessions.provider = null
        CategoryPreferenceWitness.context = { "local-context" }
        val repository = ReadOnlyRepository()
        val store = mockk<PreferenceStore>()
        every { store.getAll() } returns emptyMap<String, Any>()

        val inspection = LocalCategoryReferences.inspectReadOnly(stack, repository, store, false)

        inspection.status shouldBe LocalCategoryReferences.InspectionStatus.VALID
        LocalCategoryReferences.canReview(inspection) shouldBe false
        repository.acknowledgements shouldBe 0
    }

    private class ReadOnlyRepository : CategoryReferencePersistence {
        var acknowledgements = 0
        override suspend fun categoryReferenceSnapshot() = CategoryReferenceSnapshot(
            mapOf(7L to "current-row"),
            listOf(CategoryReferenceBoundary(1, 7, "old-row", "binding")),
        )

        override suspend fun acknowledgeCategoryReferences(boundaryIds: Set<Long>, isCurrent: () -> Boolean) {
            acknowledgements++
        }
    }
}
