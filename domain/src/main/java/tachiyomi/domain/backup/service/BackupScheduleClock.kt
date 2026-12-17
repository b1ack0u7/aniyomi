package tachiyomi.domain.backup.service

import java.util.concurrent.TimeUnit

class BackupScheduleClock(private val preferences: BackupPreferences) {
    enum class Destination { LOCAL, CLOUD }

    fun completed(destination: Destination, timestamp: Long) {
        when (destination) {
            Destination.LOCAL -> preferences.lastLocalBackupTimestamp()
            Destination.CLOUD -> preferences.lastCloudBackupTimestamp()
        }.set(timestamp)
    }

    fun next(destination: Destination, intervalHours: Int, now: Long): Long? {
        if (intervalHours <= 0) return null
        val last = when (destination) {
            Destination.LOCAL -> maxOf(
                preferences.lastLocalBackupTimestamp().get(),
                preferences.lastAutoBackupTimestamp().get(),
            )
            Destination.CLOUD -> preferences.lastCloudBackupTimestamp().get()
        }
        if (last <= 0) return null
        return (last + TimeUnit.HOURS.toMillis(intervalHours.toLong())).takeIf { it > now }
    }
}
