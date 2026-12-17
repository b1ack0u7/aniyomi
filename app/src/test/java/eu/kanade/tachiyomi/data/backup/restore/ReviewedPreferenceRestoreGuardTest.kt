package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.core.common.preference.AndroidPreferenceStore

class ReviewedPreferenceRestoreGuardTest {
    private val context = mockk<Context>()
    private val key = "appearance"
    private val backup = Backup(backupPreferences = listOf(BackupPreference(key, StringPreferenceValue("D"))))

    @Test
    fun `persisted restore request preserves B to C to B instead of applying the backup`() = runBlocking<Unit> {
        val disk = PreferenceDisk(mapOf(key to "B"))
        val store = disk.open()
        val captured = ReviewedPreferenceRestoreGuard.capture(context, "restore", backup, store)
        val request = Json.encodeToString(captured)
        store.getString(key).set("C")
        store.getString(key).set("B")
        val reopened = disk.open()
        val protection = Json.decodeFromString<ReviewedPreferenceRestoreGuard>(request)
        val restorer = PreferenceRestorer(context, mockk(), mockk(), reopened)
        var validatedValue = false

        assertThrows<PreferenceChangedDuringRestore> {
            restorer.restoreApp(
                backup.backupPreferences,
                null,
                null,
                beforeWrite = { validatedValue = true },
                scheduleTasks = false,
                protection = protection,
            )
        }

        validatedValue shouldBe false
        disk.open().getString(key).get() shouldBe "B"
        protection.release(context, reopened)
        disk.open().getAll() shouldBe mapOf(key to "B")
    }

    @Test
    fun `an untouched setting restores after request and preferences reopen`() = runBlocking<Unit> {
        val disk = PreferenceDisk(mapOf(key to "B"))
        val captured = ReviewedPreferenceRestoreGuard.capture(context, "restore", backup, disk.open())
        val protection = Json.decodeFromString<ReviewedPreferenceRestoreGuard>(Json.encodeToString(captured))
        val reopened = disk.open()
        val restorer = PreferenceRestorer(context, mockk(), mockk(), reopened)

        restorer.restoreApp(
            backup.backupPreferences,
            null,
            null,
            scheduleTasks = false,
            protection = protection,
        ) shouldBe emptyList()

        disk.open().getString(key).get() shouldBe "D"
        protection.requireAppUnchanged(key, disk.open())
    }

    @Test
    fun `released protection cannot be reused by a late worker`() {
        val disk = PreferenceDisk(mapOf(key to "B"))
        val store = disk.open()
        val protection = ReviewedPreferenceRestoreGuard.capture(context, "restore", backup, store)

        protection.release(context, store)

        assertThrows<PreferenceChangedDuringRestore> { protection.requireAppUnchanged(key, disk.open()) }
        disk.open().getString(key).get() shouldBe "B"
    }

    private inner class PreferenceDisk(initial: Map<String, Any>) {
        private var durable = initial.toMap()

        fun open(): AndroidPreferenceStore {
            val memory = durable.toMutableMap()
            val preferences = mockk<SharedPreferences>()
            every { preferences.all } answers { memory.toMap() }
            every { preferences.getString(any(), any()) } answers { memory[firstArg()] as? String ?: secondArg() }
            every { preferences.edit() } answers {
                val staged = mutableMapOf<String, Any?>()
                val editor = mockk<SharedPreferences.Editor>()
                every { editor.putString(any(), any()) } answers {
                    staged[firstArg()] = secondArg<String?>()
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
            return AndroidPreferenceStore(context, preferences)
        }
    }
}
