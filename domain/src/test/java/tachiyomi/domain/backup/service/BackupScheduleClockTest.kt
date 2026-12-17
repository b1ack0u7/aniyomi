package tachiyomi.domain.backup.service

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.backup.service.BackupScheduleClock.Destination
import java.util.concurrent.TimeUnit

class BackupScheduleClockTest {
    @Test
    fun `manual completions restart only their own destination after reopening settings`() {
        val preferences = preferences()
        val clock = BackupScheduleClock(preferences)
        clock.completed(Destination.LOCAL, hour(10))
        clock.completed(Destination.CLOUD, hour(12))
        clock.completed(Destination.LOCAL, hour(15))

        val reopened = BackupScheduleClock(preferences)
        reopened.next(Destination.LOCAL, 24, hour(16)) shouldBe hour(39)
        reopened.next(Destination.CLOUD, 24, hour(16)) shouldBe hour(36)

        reopened.completed(Destination.CLOUD, hour(20))
        reopened.next(Destination.LOCAL, 24, hour(21)) shouldBe hour(39)
        reopened.next(Destination.CLOUD, 24, hour(21)) shouldBe hour(44)
    }

    @Test
    fun `a completion while disabled records the copy without enabling automatic backups`() {
        val preferences = preferences()
        every { preferences.backupInterval().get() } returns 0
        val clock = BackupScheduleClock(preferences)
        clock.completed(Destination.LOCAL, hour(10))
        clock.completed(Destination.CLOUD, hour(12))

        preferences.backupInterval().get() shouldBe 0
        preferences.cloudBackupScheduled().get() shouldBe false
        clock.next(Destination.LOCAL, 0, hour(13)) shouldBe null
        clock.next(Destination.CLOUD, 0, hour(13)) shouldBe null
        clock.next(Destination.LOCAL, 24, hour(13)) shouldBe hour(34)
    }

    @Test
    fun `interval changes use the last completion without overriding overdue work and its retries`() {
        val preferences = preferences()
        preferences.lastAutoBackupTimestamp().set(hour(10))
        val clock = BackupScheduleClock(preferences)

        clock.next(Destination.LOCAL, 12, hour(11)) shouldBe hour(22)
        clock.next(Destination.LOCAL, 6, hour(11)) shouldBe hour(16)
        clock.next(Destination.LOCAL, 6, hour(16)) shouldBe null
        clock.next(Destination.LOCAL, 6, hour(17)) shouldBe null
        clock.next(Destination.CLOUD, 24, hour(11)) shouldBe null
    }

    private fun hour(value: Long) = TimeUnit.HOURS.toMillis(value)

    private fun preferences(): BackupPreferences {
        val values = mutableMapOf<String, Long>()
        val longs = mutableMapOf<String, Preference<Long>>()
        val store = mockk<PreferenceStore>()
        every { store.getLong(any(), any()) } answers {
            val key = firstArg<String>()
            val default = secondArg<Long>()
            longs.getOrPut(key) {
                mockk {
                    every { get() } answers { values[key] ?: default }
                    every { set(any()) } answers { values[key] = firstArg() }
                }
            }
        }
        every { store.getInt(any(), any()) } returns mockk { every { get() } returns 0 }
        every { store.getBoolean(any(), any()) } returns mockk { every { get() } returns false }
        return BackupPreferences(store)
    }
}
