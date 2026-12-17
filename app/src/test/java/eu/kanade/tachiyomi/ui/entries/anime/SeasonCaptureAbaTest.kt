package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

class SeasonCaptureAbaTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `privacy ABA before capture cannot capture a new session for the old season view`() =
        runBlocking<Unit> {
            ContentSessions.provider = null
            val parent = Anime.create().copy(id = 41, source = 1, url = "/parent", title = "Parent")
            val child = Anime.create().copy(id = 42, source = 1, url = "/child", parentId = 41)
            val privacy = mockk<GetAnimeIncognitoState>()
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = unsafeField.get(null)
            val model = unsafeClass.getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, AnimeScreenModel::class.java) as AnimeScreenModel
            fun set(name: String, value: Any?) {
                AnimeScreenModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(model, value)
            }
            set("getIncognitoState", privacy)
            set("privateSessionOrigin", false)
            set("seasonViewPrivacyGeneration", ContentPrivacyBoundary.generation)
            set("seasonViewProviderGeneration", ContentSessions.providerGeneration)
            set("observedSeasonParent", parent.seasonIdentity())
            set("seasonOrganizationOverlay", AnimeSeasonOrganizationOverlay())
            ContentPrivacyBoundary.invalidate()
            ContentPrivacyBoundary.invalidate()
            val capture = AnimeScreenModel::class.java.declaredMethods.single {
                it.name == "captureSeasonDecision"
            }.apply { isAccessible = true }
            val decision = suspendCoroutineUninterceptedOrReturn<SeasonOrganizationDecision?> { continuation ->
                capture.invoke(model, parent, listOf(child), null, continuation)
            }
            (decision == null || !decision.session.isCurrent) shouldBe true
        }
}
