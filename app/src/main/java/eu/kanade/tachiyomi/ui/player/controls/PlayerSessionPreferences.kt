package eu.kanade.tachiyomi.ui.player.controls

import androidx.compose.runtime.staticCompositionLocalOf
import eu.kanade.tachiyomi.ui.player.settings.AdvancedPlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.settings.DecoderPreferences
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

data class PlayerSessionPreferences(
    val player: PlayerPreferences,
    val gesture: GesturePreferences,
    val audio: AudioPreferences,
    val subtitle: SubtitlePreferences,
    val advanced: AdvancedPlayerPreferences,
    val decoder: DecoderPreferences,
)

val LocalPlayerSessionPreferences = staticCompositionLocalOf {
    PlayerSessionPreferences(
        player = Injekt.get(),
        gesture = Injekt.get(),
        audio = Injekt.get(),
        subtitle = Injekt.get(),
        advanced = Injekt.get(),
        decoder = Injekt.get(),
    )
}
