package tachiyomi.core.common.preference

import android.content.SharedPreferences
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.emptyFlow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class CategoryPreference2b12IndependentTest {
    private val key = "category-test"
    private var identities = mapOf(7L to "first")

    @AfterEach
    fun resetBridge() {
        CategoryPreferenceWitness.identities = null
        CategoryPreferenceWitness.onWrite = null
        CategoryPreferenceWitness.context = null
        CategoryPreferenceWitness.commitResult(key, true)
    }

    @Test
    fun `one editor commits value and proof together and independent same-value reselection gets fresh proof`() {
        install()
        val store = DiskAndMemoryPreferences()
        val preference = intPreference(store)
        preference.set(7)
        store.commits shouldBe 1
        store.disk[key] shouldBe 7
        val proof = store.disk[CategoryPreferenceWitness.PREFIX + key] as String
        CategoryPreferenceWitness.matches(7, proof, identities) shouldBe true
        preference.set(7)
        store.commits shouldBe 2
        store.disk[CategoryPreferenceWitness.PREFIX + key] shouldNotBe proof
        store.disk[key] shouldBe 7
    }

    @Test
    fun `failed disk commit raises error despite mutated memory and successful retry persists a fresh proof`() {
        install()
        val store = DiskAndMemoryPreferences()
        val preference = intPreference(store)
        preference.set(7)
        val persisted = store.disk.toMap()
        store.commitSucceeds = false
        shouldThrow<IllegalStateException> { preference.delete() }
        store.memory.containsKey(key) shouldBe false
        store.disk shouldBe persisted
        store.memory[CategoryPreferenceWitness.PREFIX + key] shouldNotBe
            persisted[CategoryPreferenceWitness.PREFIX + key]
        store.commitSucceeds = true
        preference.delete()
        store.disk.containsKey(key) shouldBe false
        CategoryPreferenceWitness.matches(-1, store.disk[CategoryPreferenceWitness.PREFIX + key] as String, identities)
            .shouldBe(true)
    }

    @Test
    fun `an old preference handle cannot assign a reused category row or adopt its new identity`() {
        install()
        val store = DiskAndMemoryPreferences()
        val stale = intPreference(store)
        identities = mapOf(7L to "second")
        shouldThrow<IllegalStateException> { stale.set(7) }
        store.commits shouldBe 0
        store.memory shouldBe emptyMap()
        intPreference(store).set(7)
        CategoryPreferenceWitness.matches(
            7,
            store.disk[CategoryPreferenceWitness.PREFIX + key] as String,
            identities,
        ) shouldBe true
    }

    @Test
    fun `proof for an old identity cannot make an existing rule refer to a replacement row`() {
        install()
        val store = DiskAndMemoryPreferences()
        intPreference(store).set(7)
        val proof = store.disk[CategoryPreferenceWitness.PREFIX + key] as String
        identities = mapOf(7L to "replacement")
        CategoryPreferenceWitness.matches(7, proof, identities) shouldBe false
        CategoryPreferenceWitness.matches(setOf("7"), proof, identities) shouldBe false
        CategoryPreferenceWitness.matches(0, null, identities) shouldBe true
        CategoryPreferenceWitness.matches(-1, null, identities) shouldBe true
        CategoryPreferenceWitness.matches(setOf("bad"), proof, identities) shouldBe false
        CategoryPreferenceWitness.matches(setOf("-1"), null, identities) shouldBe false
    }

    @Test
    fun `saving a set is atomic and does not clear another preference or system category`() {
        install()
        val store = DiskAndMemoryPreferences()
        store.disk["unrelated"] = "untouched"
        store.memory.putAll(store.disk)
        val preference = AndroidPreference.StringSetPrimitive(store.api, emptyFlow(), key, emptySet())
        preference.set(setOf("0", "7"))
        store.disk[key] shouldBe setOf("0", "7")
        store.disk["unrelated"] shouldBe "untouched"
        CategoryPreferenceWitness.matches(
            store.disk[key],
            store.disk[CategoryPreferenceWitness.PREFIX + key] as String,
            identities,
        ) shouldBe true
        Preference.isAppState(CategoryPreferenceWitness.PREFIX + key) shouldBe true
    }

    @Test
    fun `public private public transitions cannot rehabilitate an old settings handle`() {
        install()
        var context: String? = "public:1"
        CategoryPreferenceWitness.context = { context }
        val store = DiskAndMemoryPreferences()
        val stale = intPreference(store)
        context = null
        shouldThrow<IllegalStateException> { stale.set(7) }
        context = "public:3"
        shouldThrow<IllegalStateException> { stale.set(7) }
        store.commits shouldBe 0
        intPreference(store).set(7)
        store.disk[key] shouldBe 7
    }

    @Test
    fun `failed disk save remains tagged until successful save even though RAM proof matches`() {
        install()
        val store = DiskAndMemoryPreferences()
        store.commitSucceeds = false
        shouldThrow<IllegalStateException> { intPreference(store).set(7) }
        CategoryPreferenceWitness.matches(
            store.memory[key],
            store.memory[CategoryPreferenceWitness.PREFIX + key] as String,
            identities,
        ) shouldBe true
        CategoryPreferenceWitness.hasFailed(setOf(key)) shouldBe true
        store.commitSucceeds = true
        intPreference(store).set(7)
        CategoryPreferenceWitness.hasFailed(setOf(key)) shouldBe false
    }

    @Test
    fun `exception after preference memory commit keeps a failed-save marker`() {
        install()
        val store = DiskAndMemoryPreferences()
        store.throwAfterMemory = true
        shouldThrow<IllegalStateException> { intPreference(store).set(7) }
        store.memory[key] shouldBe 7
        store.disk.containsKey(key) shouldBe false
        CategoryPreferenceWitness.hasFailed(setOf(key)) shouldBe true
    }

    @Test
    fun `wrong-type category reads preserve raw data and invalidate default permission`() {
        install()
        val store = DiskAndMemoryPreferences()
        store.memory[key] = "wrong-type"
        store.disk.putAll(store.memory)
        var invalidations = 0
        CategoryPreferenceWitness.onWrite = { invalidations++ }
        intPreference(store).get() shouldBe -1
        store.memory[key] shouldBe "wrong-type"
        store.disk[key] shouldBe "wrong-type"
        store.memory.containsKey(CategoryPreferenceWitness.PREFIX + key) shouldBe false
        store.commits shouldBe 0
        invalidations shouldBe 1
        CategoryPreferenceWitness.matches(store.memory[key], null, identities) shouldBe false
    }

    @Test
    fun `source preference namespace with matching key does not acquire application category witnesses`() {
        install()
        CategoryPreferenceWitness.context = { null }
        val store = DiskAndMemoryPreferences()
        AndroidPreference.IntPrimitive(store.api, emptyFlow(), key, -1, protectCategoryReferences = false).set(7)
        store.disk[key] shouldBe 7
        store.disk.containsKey(CategoryPreferenceWitness.PREFIX + key) shouldBe false
        store.commits shouldBe 0
    }

    @Test
    fun `decision observation cannot recapture a newer identity when creating its preference handle`() {
        install()
        val observed = identities.toMap()
        identities = mapOf(7L to "new-identity")
        val store = DiskAndMemoryPreferences()
        shouldThrow<IllegalStateException> {
            CategoryPreferenceWitness.withObservation(observed, "public:1") {
                intPreference(store).set(7)
            }
        }
        store.commits shouldBe 0
        store.memory.containsKey(key) shouldBe false
        intPreference(store).set(7)
        store.disk[key] shouldBe 7
    }

    @Test
    fun `decision observation cannot recapture a newer context when creating its preference handle`() {
        install()
        CategoryPreferenceWitness.context = { "public:3" }
        val store = DiskAndMemoryPreferences()
        shouldThrow<IllegalStateException> {
            CategoryPreferenceWitness.withObservation(identities, "public:1") {
                intPreference(store).set(7)
            }
        }
        store.commits shouldBe 0
        intPreference(store).set(7)
        store.disk[key] shouldBe 7
    }

    @Test
    fun `decision observation cannot fall back to an unprotected write when storage disappears`() {
        install()
        val observed = identities.toMap()
        val store = DiskAndMemoryPreferences()
        CategoryPreferenceWitness.identities = null
        shouldThrow<IllegalStateException> {
            CategoryPreferenceWitness.withObservation(observed, "public:1") {
                intPreference(store).set(7)
            }
        }
        store.commits shouldBe 0
        store.memory.containsKey(key) shouldBe false
    }

    @Test
    fun `mutating an external identity map cannot change the identity captured by an older preference handle`() {
        val mutable = mutableMapOf(7L to "original")
        CategoryPreferenceWitness.identities = { mutable }
        val store = DiskAndMemoryPreferences()
        val captured = requireNotNull(CategoryPreferenceWitness.capture(key))
        val stale = intPreference(store)
        mutable[7L] = "reused"
        captured[7L] shouldBe "original"
        requireNotNull(CategoryPreferenceWitness.capture(key))[7L] shouldBe "reused"
        shouldThrow<IllegalStateException> { stale.set(7) }
        store.commits shouldBe 0
        intPreference(store).set(7)
        CategoryPreferenceWitness.matches(
            7,
            store.disk[CategoryPreferenceWitness.PREFIX + key] as String,
            mutable,
        ) shouldBe true
    }

    @Test
    fun `frozen identity maps are reusable immutable snapshots with structural equality`() {
        val original = mutableMapOf(7L to "row")
        val frozen = CategoryPreferenceWitness.freeze(original)
        (CategoryPreferenceWitness.freeze(frozen) === frozen) shouldBe true
        frozen shouldBe mapOf(7L to "row")
        original[7L] = "later"
        frozen[7L] shouldBe "row"
        runCatching { (frozen as MutableMap<Long, String>)[7L] = "tamper" }.isFailure shouldBe true
        frozen[7L] shouldBe "row"
    }

    private fun install() {
        CategoryPreferenceWitness.identities = { identities.takeIf { it.isNotEmpty() } }
    }

    private fun intPreference(store: DiskAndMemoryPreferences) =
        AndroidPreference.IntPrimitive(store.api, emptyFlow(), key, -1)

    private class DiskAndMemoryPreferences {
        val disk = mutableMapOf<String, Any>()
        val memory = mutableMapOf<String, Any>()
        var commitSucceeds = true
        var commits = 0
        var throwAfterMemory = false
        val api = mockk<SharedPreferences>()

        init {
            every { api.getInt(any(), any()) } answers {
                val value = memory[firstArg<String>()]
                if (value == null) secondArg<Int>() else value as Int
            }
            every { api.edit() } answers {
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
                every { editor.putStringSet(any(), any()) } answers {
                    writes[firstArg()] = secondArg<Set<String>?>()?.toSet()
                    editor
                }
                every { editor.remove(any()) } answers {
                    writes[firstArg()] = null
                    editor
                }
                every { editor.apply() } answers {
                    writes.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
                    disk.clear()
                    disk.putAll(memory)
                }
                every { editor.commit() } answers {
                    commits++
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
        }
    }
}
