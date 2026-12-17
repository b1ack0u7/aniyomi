package eu.kanade.tachiyomi.ui.more

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.presentation.more.onboarding.OnboardingScreen
import eu.kanade.presentation.more.settings.screen.data.rememberRestoreBackupFile
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.sync.ManageLibrarySyncScreen
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class OnboardingScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow

        val basePreferences = remember { Injekt.get<BasePreferences>() }
        val shownOnboardingFlow by basePreferences.shownOnboardingFlow().collectAsState()

        var recovering by rememberSaveable { mutableStateOf(false) }
        val openBackup = rememberRestoreBackupFile(fromOnboarding = true)
        LaunchedEffect(shownOnboardingFlow) {
            if (recovering && shownOnboardingFlow && navigator.lastItem == this@OnboardingScreen) navigator.pop()
        }

        val finishOnboarding: () -> Unit = {
            basePreferences.shownOnboardingFlow().set(true)
            navigator.pop()
        }

        BackHandler(
            enabled = !shownOnboardingFlow,
            onBack = {
                // Prevent exiting if onboarding hasn't been completed
            },
        )

        OnboardingScreen(
            onComplete = finishOnboarding,
            onRestoreBackup = {
                recovering = true
                openBackup()
            },
            onRecoverSync = if (LibrarySyncPlatform.runtime() != null) {
                {
                    recovering = true
                    navigator.push(ManageLibrarySyncScreen(fromOnboarding = true))
                }
            } else {
                null
            },
        )
    }
}
