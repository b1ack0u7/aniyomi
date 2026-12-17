package eu.kanade.domain.sync

import android.util.AtomicFile
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

internal class LibrarySyncProfileManager(noBackupDirectory: File) {
    private val profileFile = AtomicFile(File(noBackupDirectory, "library-sync-profile"))
    private val disabledFile = AtomicFile(File(noBackupDirectory, "library-sync-disabled"))

    val profileWrites = Mutex()

    @Volatile
    var profile: LibrarySyncProfile? = null

    @Volatile
    var profileLoaded = false

    @Volatile
    var saving = false

    @Volatile
    var detached = disabledFile.baseFile.exists()

    fun hasSavedProfile(): Boolean = profileFile.baseFile.exists()

    fun clearDetachmentMarker() {
        disabledFile.delete()
        check(!disabledFile.baseFile.exists())
        detached = false
    }

    fun persistDetachment(): Boolean = try {
        val stream = disabledFile.startWrite()
        try {
            stream.write(1)
            disabledFile.finishWrite(stream)
            check(disabledFile.baseFile.exists())
            true
        } catch (error: Exception) {
            disabledFile.failWrite(stream)
            throw error
        }
    } catch (_: Exception) {
        profileLoaded = false
        false
    }

    fun readProfile(): LibrarySyncProfile? {
        val bytes = try {
            profileFile.readFully()
        } catch (error: FileNotFoundException) {
            if (profileFile.baseFile.exists()) throw error
            return null
        }
        return LibrarySyncProfile.decode(bytes)
    }

    suspend fun saveProfile(updated: LibrarySyncProfile) = withContext(NonCancellable) {
        withContext(kotlinx.coroutines.Dispatchers.IO) { writeProfile(updated) }
        profile = updated
    }

    private fun writeProfile(profile: LibrarySyncProfile) {
        val stream = profileFile.startWrite()
        try {
            stream.write(profile.encode())
            profileFile.finishWrite(stream)
            check(readProfile() == profile)
        } catch (error: Exception) {
            profileFile.failWrite(stream)
            throw error
        }
    }

    fun ownerKey(owner: LibrarySyncConnection): String = librarySyncOwner(owner.accountId, owner.collectionId)
}
