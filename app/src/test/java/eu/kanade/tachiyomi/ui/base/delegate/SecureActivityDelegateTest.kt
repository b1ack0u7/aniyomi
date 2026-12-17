package eu.kanade.tachiyomi.ui.base.delegate

import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences.SecureScreenMode
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class SecureActivityDelegateTest {
    @Test
    fun `defaultSecureIncognitoFlow is true when global or any manga or anime extension is incognito`() =
        runBlocking<Unit> {
            val globalFlow = MutableStateFlow(false)
            val mangaExtFlow = MutableStateFlow(emptySet<String>())
            val animeExtFlow = MutableStateFlow(emptySet<String>())
            val basePrefs = mockk<BasePreferences> {
                every { incognitoMode() } returns mockk { every { changes() } returns globalFlow }
            }
            val sourcePrefs = mockk<SourcePreferences> {
                every { incognitoMangaExtensions() } returns mockk { every { changes() } returns mangaExtFlow }
                every { incognitoAnimeExtensions() } returns mockk { every { changes() } returns animeExtFlow }
            }
            val flow = defaultSecureIncognitoFlow(basePrefs, sourcePrefs)

            flow.first() shouldBe false

            mangaExtFlow.value = setOf("eu.kanade.tachiyomi.extension.en.private")
            flow.first() shouldBe true

            mangaExtFlow.value = emptySet()
            animeExtFlow.value = setOf("eu.kanade.tachiyomi.animeextension.en.private")
            flow.first() shouldBe true

            animeExtFlow.value = emptySet()
            globalFlow.value = true
            flow.first() shouldBe true

            globalFlow.value = false
            flow.first() shouldBe false
        }

    @Test
    fun `scopedSecureIncognitoFlow fails closed while sourceId is unresolved and tracks resolved source`() =
        runBlocking<Unit> {
            val globalFlow = MutableStateFlow(false)
            val extFlow = MutableStateFlow(setOf("private.pkg"))
            val sourceIdFlow = MutableStateFlow<Long?>(null)
            val basePrefs = mockk<BasePreferences> {
                every { incognitoMode() } returns mockk { every { changes() } returns globalFlow }
            }
            val flow = scopedSecureIncognitoFlow(
                sourceIdFlow = sourceIdFlow,
                subscribeIncognito = { sourceId -> flowOf(sourceId == 99L) },
                basePreferences = basePrefs,
                incognitoExtensionsFlow = extFlow,
            )

            // Unresolved sourceId with an incognito extension configured -> fail-closed
            flow.first() shouldBe true

            // Resolves to public source -> turns off even though another extension is incognito
            sourceIdFlow.value = 1L
            flow.first() shouldBe false

            // Resolves to incognito source -> active
            sourceIdFlow.value = 99L
            flow.first() shouldBe true

            // Unresolved with no incognito extensions and global off -> false
            extFlow.value = emptySet()
            sourceIdFlow.value = null
            flow.first() shouldBe false
        }

    @Test
    fun `resolveSecureScreen honors alwaysSecure and SecureScreenMode`() {
        resolveSecureScreen(alwaysSecure = true, SecureScreenMode.NEVER, incognitoMode = false) shouldBe true
        resolveSecureScreen(alwaysSecure = false, SecureScreenMode.ALWAYS, incognitoMode = false) shouldBe true
        resolveSecureScreen(alwaysSecure = false, SecureScreenMode.NEVER, incognitoMode = true) shouldBe false
        resolveSecureScreen(alwaysSecure = false, SecureScreenMode.INCOGNITO, incognitoMode = false) shouldBe false
        resolveSecureScreen(alwaysSecure = false, SecureScreenMode.INCOGNITO, incognitoMode = true) shouldBe true
    }
}
