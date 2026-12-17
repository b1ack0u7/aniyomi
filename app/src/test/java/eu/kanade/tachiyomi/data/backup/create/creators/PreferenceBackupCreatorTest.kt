package eu.kanade.tachiyomi.data.backup.create.creators

import eu.kanade.domain.source.service.SourcePreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

class PreferenceBackupCreatorTest {
    @Test
    fun `private settings opt in preserves credentials and incognito extensions without exporting global incognito`() {
        val credential = Preference.privateKey("test-token")
        val preferences = mockk<PreferenceStore>()
        every { preferences.getAll() } returns mapOf(
            "show_nsfw_source" to false,
            credential to "synthetic",
            "incognito_mode" to true,
            Preference.appStateKey("incognito_mode") to true,
            "pref_hardware_bitmap_threshold" to 8192,
            "last_ext_check" to 1_795_734_613_906L,
            SourcePreferences.INCOGNITO_ANIME_EXTENSIONS to setOf("anime.source"),
            SourcePreferences.INCOGNITO_MANGA_EXTENSIONS to setOf("manga.source"),
        )
        val creator = PreferenceBackupCreator(mockk(), mockk(), preferences)

        assertEquals(
            setOf(
                "show_nsfw_source",
                SourcePreferences.INCOGNITO_ANIME_EXTENSIONS,
                SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
            ),
            creator.createApp(false).map { it.key }.toSet(),
        )
        assertEquals(
            setOf(
                "show_nsfw_source",
                credential,
                SourcePreferences.INCOGNITO_ANIME_EXTENSIONS,
                SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
            ),
            creator.createApp(true).map { it.key }.toSet(),
        )
    }
}
