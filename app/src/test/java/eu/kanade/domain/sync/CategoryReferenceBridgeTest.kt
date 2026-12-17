package eu.kanade.domain.sync

import android.content.SharedPreferences
import aniyomi.domain.sync.causal.CategoryReferenceBoundary
import aniyomi.domain.sync.causal.CategoryReferencePersistence
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.CategoryReferenceSnapshot
import aniyomi.domain.sync.causal.Stack
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.AndroidPreference
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences

class CategoryReferenceBridgeTest {
    private val stack = Stack.MANGA
    private val key = LibraryPreferences.mangaCategoryPreferenceKeys.single { it.contains("default") }
    private val repository = LocalSidecar()
    private val memory = mutableMapOf<String, Any>()
    private val disk = mutableMapOf<String, Any>()
    private var commitSucceeds = true
    private var throwAfterMemory = false
    private val preferences = mockk<SharedPreferences>()
    private val store = mockk<PreferenceStore>()

    init {
        every { store.getAll() } answers { memory.toMap() }
        every { preferences.edit() } answers {
            val writes = mutableMapOf<String, Any?>()
            val editor = mockk<SharedPreferences.Editor>()
            every { editor.putInt(any(), any()) } answers {
                writes[firstArg()] = secondArg<Int>()
                editor
            }
            every { editor.putString(any(), any()) } answers {
                writes[firstArg()] = secondArg<String?>()
                editor
            }
            every { editor.remove(any()) } answers {
                writes[firstArg()] = null
                editor
            }
            every { editor.commit() } answers {
                writes.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
                if (throwAfterMemory) error("cut-after-memory-before-disk")
                if (commitSucceeds) {
                    disk.clear()
                    disk.putAll(memory)
                }
                commitSucceeds
            }
            editor
        }
        CategoryPreferenceWitness.context = { "public-current" }
        CategoryPreferenceWitness.identities = { repository.snapshot.identities }
        CategoryPreferenceWitness.onWrite = { CategoryReferenceSafety.invalidatePreferences(stack) }
        CategoryPreferenceWitness.commitResult(key, true)
        CategoryReferenceSafety.invalidate(stack)
    }

    @AfterEach
    fun reset() {
        CategoryPreferenceWitness.identities = null
        CategoryPreferenceWitness.context = null
        CategoryPreferenceWitness.onWrite = null
        CategoryPreferenceWitness.commitResult(key, true)
        Stack.entries.forEach(CategoryReferenceSafety::invalidate)
    }

    @Test
    fun `failed commit cannot reopen the bridge using newer RAM`() = runBlocking<Unit> {
        preference().set(7)
        refresh() shouldBe true
        val persisted = disk.toMap()
        repository.snapshot = repository.snapshot.copy(boundaries = listOf(boundary()))
        commitSucceeds = false
        shouldThrow<IllegalStateException> { preference().delete() }
        memory.containsKey(key) shouldBe false
        disk shouldBe persisted
        refresh() shouldBe false
        CategoryReferenceSafety.allowed(stack) shouldBe false
        repository.acknowledged shouldBe emptyList()
        repository.snapshot.boundaries.size shouldBe 1
        commitSucceeds = true
        preference().delete()
        refresh() shouldBe true
        repository.acknowledged shouldBe listOf(setOf(1L))
        disk.containsKey(key) shouldBe false
    }

    @Test
    fun `journal recovery preserves old value and waits for a fresh explicit identity choice`() = runBlocking<Unit> {
        preference().set(7)
        refresh() shouldBe true
        val old = memory.toMap()
        repository.snapshot = CategoryReferenceSnapshot(mapOf(7L to "replacement"), listOf(boundary()))
        CategoryReferenceSafety.invalidate(stack)
        refresh() shouldBe false
        memory shouldBe old
        disk shouldBe old
        repository.acknowledged shouldBe emptyList()
        preference().set(7)
        refresh() shouldBe true
        repository.acknowledged shouldBe listOf(setOf(1L))
        memory[key] shouldBe 7
    }

    @Test
    fun `SQL mutation after snapshot cannot publish old safety proof`() = runBlocking<Unit> {
        preference().set(7)
        repository.afterSnapshot = { CategoryReferenceSafety.invalidate(stack) }
        refresh() shouldBe false
        CategoryReferenceSafety.allowed(stack) shouldBe false
        repository.acknowledged shouldBe emptyList()
    }

    @Test
    fun `preference change during acknowledgement does not reopen an older safety generation`() = runBlocking<Unit> {
        preference().set(7)
        repository.snapshot = repository.snapshot.copy(boundaries = listOf(boundary()))
        repository.onAcknowledge = { preference().set(0) }
        refresh() shouldBe false
        CategoryReferenceSafety.allowed(stack) shouldBe false
        memory[key] shouldBe 0
        repository.onAcknowledge = {}
        refresh() shouldBe true
        memory[key] shouldBe 0
    }

    @Test
    fun `refresh during privacy mode still validates durable category references`() = runBlocking<Unit> {
        preference().set(7)
        repository.snapshot = repository.snapshot.copy(boundaries = listOf(boundary()))
        val before = memory.toMap()
        LocalCategoryReferences.refresh(stack, repository, store, privateMode = true) shouldBe true
        repository.acknowledged shouldBe listOf(setOf(1L))
        memory shouldBe before
        CategoryReferenceSafety.allowed(stack) shouldBe true
    }

    @Test
    fun `acknowledgement exception keeps consumers closed and exact retry preserves preferences`() = runBlocking<Unit> {
        preference().set(7)
        repository.snapshot = repository.snapshot.copy(boundaries = listOf(boundary()))
        val before = memory.toMap()
        repository.onAcknowledge = { error("cut-before-ack") }
        shouldThrow<IllegalStateException> { refresh() }
        CategoryReferenceSafety.allowed(stack) shouldBe false
        repository.snapshot.boundaries.size shouldBe 1
        memory shouldBe before
        repository.onAcknowledge = {}
        refresh() shouldBe true
        memory shouldBe before
    }

    @Test
    fun `privacy context transition while SQL snapshot awaits cannot reopen public consumers`() = runBlocking<Unit> {
        preference().set(7)
        repository.afterSnapshot = { CategoryPreferenceWitness.context = { null } }
        refresh() shouldBe false
        CategoryReferenceSafety.allowed(stack) shouldBe false
        repository.acknowledged shouldBe emptyList()
    }

    @Test
    fun `exception after memory commit cannot reopen consumers on a refresh`() = runBlocking<Unit> {
        throwAfterMemory = true
        shouldThrow<IllegalStateException> { preference().set(7) }
        memory[key] shouldBe 7
        disk.containsKey(key) shouldBe false
        refresh() shouldBe false
        CategoryReferenceSafety.allowed(stack) shouldBe false
        repository.acknowledged shouldBe emptyList()
    }

    @Test
    fun `wrong stored types never authorize default or category-rule consumers even for empty or system selections`() =
        runBlocking<Unit> {
            Stack.entries.forEach { candidateStack ->
                LocalCategoryReferences.keys(candidateStack).forEach { candidateKey ->
                    val isDefault = candidateKey == LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY ||
                        candidateKey == LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY
                    val invalid: List<Any> = if (isDefault) {
                        listOf(setOf("7"), setOf("0"), emptySet<String>(), "7", 7L, false)
                    } else {
                        listOf(7, 0, -1, "7", 7L, false)
                    }
                    invalid.forEach { value ->
                        memory.clear()
                        memory[candidateKey] = value
                        memory[CategoryPreferenceWitness.PREFIX + candidateKey] = "revision\n7=original"
                        val before = memory.toMap()
                        LocalCategoryReferences.refresh(candidateStack, repository, store, privateMode = false) shouldBe
                            false
                        CategoryReferenceSafety.allowed(candidateStack) shouldBe false
                        memory shouldBe before
                    }
                }
            }
        }

    @Test
    fun `privacy transition after staged SQL acknowledgement rolls it back and leaves an actionable retry`() =
        runBlocking<Unit> {
            preference().set(7)
            repository.snapshot = repository.snapshot.copy(boundaries = listOf(boundary()))
            val before = memory.toMap()
            repository.duringDelete = { CategoryPreferenceWitness.context = { null } }
            refresh() shouldBe false
            repository.snapshot.boundaries shouldBe listOf(boundary())
            repository.acknowledged shouldBe emptyList()
            memory shouldBe before
            CategoryReferenceSafety.allowed(stack) shouldBe false
            repository.duringDelete = {}
            CategoryPreferenceWitness.context = { "public-current" }
            refresh() shouldBe true
            repository.acknowledged shouldBe listOf(setOf(1L))
            memory shouldBe before
        }

    @Test
    fun `observation encoding distinguishes stored types set delimiters and proof types while ignoring set order`() {
        LocalCategoryReferences.canonicalObservation(7, "proof") shouldNotBe
            LocalCategoryReferences.canonicalObservation("7", "proof")
        LocalCategoryReferences.canonicalObservation(setOf("1", "2"), "proof") shouldNotBe
            LocalCategoryReferences.canonicalObservation(setOf("1, 2"), "proof")
        LocalCategoryReferences.canonicalObservation(null, "proof") shouldNotBe
            LocalCategoryReferences.canonicalObservation("null", "proof")
        LocalCategoryReferences.canonicalObservation(7, 12) shouldNotBe
            LocalCategoryReferences.canonicalObservation(7, "12")
        LocalCategoryReferences.canonicalObservation(linkedSetOf("2", "1"), "proof") shouldBe
            LocalCategoryReferences.canonicalObservation(linkedSetOf("1", "2"), "proof")
    }

    private suspend fun refresh() = LocalCategoryReferences.refresh(stack, repository, store, privateMode = false)

    private fun preference() = AndroidPreference.IntPrimitive(preferences, emptyFlow(), key, -1)

    private fun boundary() = CategoryReferenceBoundary(1, 7, "original", "delete")

    private class LocalSidecar : CategoryReferencePersistence {
        var snapshot = CategoryReferenceSnapshot(mapOf(7L to "original"), emptyList())
        var afterSnapshot: () -> Unit = {}
        var onAcknowledge: () -> Unit = {}
        var duringDelete: () -> Unit = {}
        val acknowledged = mutableListOf<Set<Long>>()

        override suspend fun categoryReferenceSnapshot(): CategoryReferenceSnapshot = snapshot.also { afterSnapshot() }

        override suspend fun acknowledgeCategoryReferences(boundaryIds: Set<Long>, isCurrent: () -> Boolean) {
            val before = snapshot
            try {
                check(isCurrent()) { "Category reference context expired" }
                onAcknowledge()
                check(isCurrent()) { "Category reference context expired" }
                snapshot = snapshot.copy(boundaries = snapshot.boundaries.filterNot { it.id in boundaryIds })
                duringDelete()
                check(isCurrent()) { "Category reference context expired" }
                acknowledged += boundaryIds
            } catch (error: Exception) {
                snapshot = before
                throw error
            }
        }
    }
}
