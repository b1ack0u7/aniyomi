package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri

class BackupFileValidator(private val context: Context) {
    fun validate(uri: Uri, reviewable: Boolean = false) {
        scan(uri, reviewable)
    }

    private fun scan(uri: Uri, reviewable: Boolean): BackupSummary {
        val decoder = BackupDecoder(context)
        try {
            val summary = decoder.openReader(uri, reviewable = reviewable).use { it.readSummary() }
            decoder.openReader(uri, summary.isLegacy, collectMetadata = false, reviewable = reviewable).use { reader ->
                while (true) {
                    when (reader.nextEntry()) {
                        BackupEntryType.MANGA -> {
                            reader.readMangaEntry()
                        }
                        BackupEntryType.ANIME -> {
                            reader.readAnimeEntry()
                        }
                        null -> break
                    }
                }
            }
            return summary
        } catch (e: Exception) {
            throw IllegalStateException(e)
        }
    }
}
