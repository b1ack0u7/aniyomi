package eu.kanade.tachiyomi.ui.sync

import android.app.Application
import android.content.Context
import aniyomi.domain.sync.causal.ContentConflictException
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.tachiyomi.util.system.toast
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.IOException
import eu.kanade.tachiyomi.ui.entries.anime.track.handleTrackerRegistrationError as handleAnimeTrackerRegistrationError
import eu.kanade.tachiyomi.ui.entries.manga.track.handleTrackerRegistrationError as handleMangaTrackerRegistrationError

@OptIn(ExperimentalCoroutinesApi::class)
class SyncToastCoreFixesTest {

    @Test
    fun `catalog admission separates active incognito from provider or scope drift`() {
        classifyCatalogAdmissionBlock(
            incognitoActive = true,
            contextDrifted = false,
        ) shouldBe CatalogAdmissionBlockReason.INCOGNITO

        classifyCatalogAdmissionBlock(
            incognitoActive = false,
            contextDrifted = true,
        ) shouldBe CatalogAdmissionBlockReason.STALE

        classifyCatalogAdmissionBlock(
            incognitoActive = true,
            contextDrifted = true,
        ) shouldBe CatalogAdmissionBlockReason.INCOGNITO

        classifyCatalogAdmissionBlock(
            incognitoActive = false,
            contextDrifted = false,
        ) shouldBe null
    }

    @Test
    fun `sync extensions maps incognito IllegalStateException without blaming network`() {
        isIncognitoExtensionSyncError(IllegalStateException("Check failed."), incognitoActive = true) shouldBe true
        isIncognitoExtensionSyncError(IllegalStateException("Check failed."), incognitoActive = false) shouldBe false
        isIncognitoExtensionSyncError(IOException("offline"), incognitoActive = true) shouldBe false
    }

    @Test
    fun `tracker registration error maps conflict stale network and generic errors accurately for manga and anime`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val previousInjekt = Injekt
            val toasts = mutableListOf<StringResource>()
            mockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
            mockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
            try {
                val app = mockk<Application>(relaxed = true)
                Injekt = InjektScope(DefaultRegistrar())
                Injekt.addSingleton<Application>(app)
                every { any<Context>().toast(any<StringResource>(), any(), any()) } answers {
                    toasts += secondArg<StringResource>()
                    mockk()
                }
                justRun { showStaleViewBlocked() }

                handleMangaTrackerRegistrationError(ContentConflictException(), routeCurrent = true)
                handleAnimeTrackerRegistrationError(ContentConflictException(), routeCurrent = true)
                toasts shouldBe listOf(
                    AYMR.strings.content_session_conflict_requires_resolution,
                    AYMR.strings.content_session_conflict_requires_resolution,
                )

                toasts.clear()
                handleMangaTrackerRegistrationError(IllegalStateException("stale"), routeCurrent = false)
                handleAnimeTrackerRegistrationError(IllegalStateException("stale"), routeCurrent = false)
                verify(exactly = 2) { showStaleViewBlocked() }
                toasts shouldBe emptyList()

                handleMangaTrackerRegistrationError(IOException("offline"), routeCurrent = true)
                handleAnimeTrackerRegistrationError(IOException("offline"), routeCurrent = true)
                toasts shouldBe listOf(
                    AYMR.strings.sync_action_blocked_network,
                    AYMR.strings.sync_action_blocked_network,
                )

                toasts.clear()
                handleMangaTrackerRegistrationError(RuntimeException("unexpected"), routeCurrent = true)
                handleAnimeTrackerRegistrationError(RuntimeException("unexpected"), routeCurrent = true)
                toasts shouldBe listOf(
                    MR.strings.internal_error,
                    MR.strings.internal_error,
                )
            } finally {
                Injekt = previousInjekt
                unmockkStatic("eu.kanade.domain.sync.SecondaryRouteGateKt")
                unmockkStatic("eu.kanade.tachiyomi.util.system.ToastExtensionsKt")
                Dispatchers.resetMain()
            }
        }
}
