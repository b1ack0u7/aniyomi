package tachiyomi.core.common.preference

import android.content.Context
import android.content.SharedPreferences
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class RestorePreferenceProtectionTest {
    private val key = "appearance"

    @Test
    fun `returning to the initial value remains a newer durable user decision`() {
        val disk = PreferenceDisk(mapOf(key to "B"))
        val store = disk.open()
        val revision = store.protectRestore("restore", setOf(key)).getValue(key)

        store.getString(key).set("C")
        store.getString(key).set("B")

        store.getString(key).get() shouldBe "B"
        store.isRestoreUnchanged("restore", key, revision) shouldBe false
        val reopened = disk.open()
        reopened.getString(key).get() shouldBe "B"
        reopened.isRestoreUnchanged("restore", key, revision) shouldBe false
    }

    @Test
    fun `an untouched setting retains its protection after reopening preferences`() {
        val disk = PreferenceDisk(mapOf(key to "B"))
        val revision = disk.open().protectRestore("restore", setOf(key)).getValue(key)

        disk.open().isRestoreUnchanged("restore", key, revision) shouldBe true
    }

    @Test
    fun `explicitly setting the existing value and deleting then recreating it both invalidate the backup`() {
        for (delete in listOf(false, true)) {
            val disk = PreferenceDisk(mapOf(key to "B"))
            val store = disk.open()
            val revision = store.protectRestore("restore", setOf(key)).getValue(key)
            if (delete) store.getString(key).delete()
            store.getString(key).set("B")

            disk.open().isRestoreUnchanged("restore", key, revision) shouldBe false
        }
    }

    @Test
    fun `unrelated preference writes do not cancel restoration of an untouched setting`() {
        val disk = PreferenceDisk(mapOf(key to "B", "unrelated" to 1))
        val store = disk.open()
        val revision = store.protectRestore("restore", setOf(key)).getValue(key)

        store.getInt("unrelated").set(2)

        disk.open().isRestoreUnchanged("restore", key, revision) shouldBe true
    }

    @Test
    fun `restore writes preserve the user revision while later user writes invalidate it`() {
        val disk = PreferenceDisk(mapOf(key to "B"))
        val store = disk.open()
        val revision = store.protectRestore("restore", setOf(key)).getValue(key)

        store.restoring { store.getString(key).set("D") }

        store.isRestoreUnchanged("restore", key, revision) shouldBe true
        store.getString(key).set("B")
        disk.open().getString(key).get() shouldBe "B"
        disk.open().isRestoreUnchanged("restore", key, revision) shouldBe false
    }

    @Test
    fun `every supported primitive records a durable revision with its value`() {
        val disk = PreferenceDisk(emptyMap())
        val store = disk.open()
        val writes = mapOf<String, () -> Unit>(
            "string" to { store.getString("string").set("C") },
            "long" to { store.getLong("long").set(9L) },
            "int" to { store.getInt("int").set(3) },
            "float" to { store.getFloat("float").set(4.5f) },
            "boolean" to { store.getBoolean("boolean").set(true) },
            "set" to { store.getStringSet("set").set(setOf("value")) },
            "object" to { store.getObject("object", 0, Int::toString, String::toInt).set(5) },
        )
        val revisions = store.protectRestore("restore", writes.keys)

        writes.values.forEach { it() }

        val reopened = disk.open()
        revisions.forEach { (key, revision) -> reopened.isRestoreUnchanged("restore", key, revision) shouldBe false }
        reopened.getString("string").get() shouldBe "C"
        reopened.getLong("long").get() shouldBe 9L
        reopened.getInt("int").get() shouldBe 3
        reopened.getFloat("float").get() shouldBe 4.5f
        reopened.getBoolean("boolean").get() shouldBe true
        reopened.getStringSet("set").get() shouldBe setOf("value")
        reopened.getObject("object", 0, Int::toString, String::toInt).get() shouldBe 5
    }

    @Test
    fun `a second restore cannot take ownership and release removes only its own metadata`() {
        val disk = PreferenceDisk(mapOf(key to "B"))
        val store = disk.open()
        val revision = store.protectRestore("first", setOf(key)).getValue(key)

        assertThrows<IllegalStateException> { store.protectRestore("second", setOf(key)) }
        store.releaseRestore("second")
        store.isRestoreUnchanged("first", key, revision) shouldBe true
        store.releaseRestore("first")

        disk.open().getAll() shouldBe mapOf(key to "B")
        store.isRestoreUnchanged("first", key, revision) shouldBe false
    }

    @Test
    fun `restore authorization invalidation survives reopening and advances on every transition`() {
        val disk = PreferenceDisk(mapOf(key to "B"))
        val store = disk.open()
        store.restoreAuthorization() shouldBe ""

        store.invalidateRestores()
        val first = store.restoreAuthorization()
        first.isNotEmpty() shouldBe true
        val reopened = disk.open()
        reopened.restoreAuthorization() shouldBe first
        reopened.invalidateRestores()

        val second = disk.open().restoreAuthorization()
        second.isNotEmpty() shouldBe true
        (second == first) shouldBe false
        disk.open().getString(key).get() shouldBe "B"
    }

    private class PreferenceDisk(initial: Map<String, Any>) {
        private var durable = initial.toMap()

        fun open(): AndroidPreferenceStore {
            val memory = durable.toMutableMap()
            val preferences = mockk<SharedPreferences>()
            every { preferences.all } answers { memory.toMap() }
            every { preferences.getString(any(), any()) } answers { memory[firstArg()] as? String ?: secondArg() }
            every { preferences.getInt(any(), any()) } answers { memory[firstArg()] as? Int ?: secondArg() }
            every { preferences.getLong(any(), any()) } answers { memory[firstArg()] as? Long ?: secondArg() }
            every { preferences.getFloat(any(), any()) } answers { memory[firstArg()] as? Float ?: secondArg() }
            every { preferences.getBoolean(any(), any()) } answers { memory[firstArg()] as? Boolean ?: secondArg() }
            every { preferences.getStringSet(any(), any()) } answers {
                @Suppress("UNCHECKED_CAST")
                (memory[firstArg()] as? Set<String>) ?: secondArg()
            }
            every { preferences.edit() } answers {
                val staged = mutableMapOf<String, Any?>()
                val editor = mockk<SharedPreferences.Editor>()
                every { editor.putString(any(), any()) } answers {
                    staged[firstArg()] = secondArg<String?>()
                    editor
                }
                every { editor.putLong(any(), any()) } answers {
                    staged[firstArg()] = secondArg<Long>()
                    editor
                }
                every { editor.putInt(any(), any()) } answers {
                    staged[firstArg()] = secondArg<Int>()
                    editor
                }
                every { editor.putFloat(any(), any()) } answers {
                    staged[firstArg()] = secondArg<Float>()
                    editor
                }
                every { editor.putBoolean(any(), any()) } answers {
                    staged[firstArg()] = secondArg<Boolean>()
                    editor
                }
                every { editor.putStringSet(any(), any()) } answers {
                    staged[firstArg()] = secondArg<Set<String>?>()?.toSet()
                    editor
                }
                every { editor.remove(any()) } answers {
                    staged[firstArg()] = null
                    editor
                }
                fun save() {
                    staged.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
                    durable = memory.toMap()
                }
                every { editor.commit() } answers {
                    save()
                    true
                }
                every { editor.apply() } answers { save() }
                editor
            }
            return AndroidPreferenceStore(mockk<Context>(), preferences)
        }
    }
}
