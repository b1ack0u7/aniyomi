package eu.kanade.tachiyomi.data.backup

import aniyomi.core.common.torrent.TorrentPreferences
import eu.kanade.tachiyomi.data.backup.cloud.DevicePlaybackSettings
import eu.kanade.tachiyomi.ui.player.settings.AdvancedPlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.settings.DecoderPreferences
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

class DevicePlaybackSettingsTest {
    @Test
    fun `every reader and player preference is classified as device local`() {
        val store = object : PreferenceStore by InMemoryPreferenceStore() {
            override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
                InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue)
        }
        val groups = listOf(
            ReaderPreferences(store),
            PlayerPreferences(store),
            AudioPreferences(store),
            DecoderPreferences(store),
            GesturePreferences(store),
            SubtitlePreferences(store),
            AdvancedPlayerPreferences(store),
            TorrentPreferences(store),
        )
        val keys = groups.flatMap { group ->
            group.javaClass.declaredMethods.filter {
                it.parameterCount == 0 && Preference::class.java.isAssignableFrom(it.returnType)
            }.map { (it.invoke(group) as Preference<*>).key() }
        }.toSet()
        assertTrue(keys.isNotEmpty())
        assertTrue(
            DevicePlaybackSettings.keys.containsAll(keys),
            "Missing device preferences: ${keys - DevicePlaybackSettings.keys}",
        )
    }
}
