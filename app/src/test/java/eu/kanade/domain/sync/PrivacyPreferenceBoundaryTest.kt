package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

class PrivacyPreferenceBoundaryTest {
    @Test
    fun `global mode round trip invalidates an old callback without collecting flows`() {
        val raw = InMemoryPreference(Preference.appStateKey("incognito_mode"), false, false)
        val store = mockk<PreferenceStore>()
        every { store.getBoolean(raw.key(), false) } returns raw
        val preferences = BasePreferences(mockk(), store)
        val gate = SecondaryRouteGate(privateNow = { preferences.incognitoMode().get() }, onBlocked = {})

        preferences.incognitoMode().set(true)
        preferences.incognitoMode().set(false)

        gate.allow() shouldBe false
        raw.get() shouldBe false
        preferences.incognitoMode().key() shouldBe Preference.appStateKey("incognito_mode")
    }

    @Test
    fun `manga extension privacy round trip invalidates a callback without collecting flows`() {
        val raw = InMemoryPreference<Set<String>>("incognito_manga_extensions", emptySet(), emptySet())
        val store = mockk<PreferenceStore>()
        every { store.getStringSet(raw.key(), emptySet()) } returns raw
        val preferences = SourcePreferences(store)
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})

        preferences.incognitoMangaExtensions().set(setOf("qa.extension"))
        preferences.incognitoMangaExtensions().set(emptySet())

        gate.allow() shouldBe false
        raw.get() shouldBe emptySet()
        preferences.incognitoMangaExtensions().key() shouldBe "incognito_manga_extensions"
    }

    @Test
    fun `anime extension privacy round trip invalidates a callback without collecting flows`() {
        val raw = InMemoryPreference<Set<String>>("incognito_anime_extensions", emptySet(), emptySet())
        val store = mockk<PreferenceStore>()
        every { store.getStringSet(raw.key(), emptySet()) } returns raw
        val preferences = SourcePreferences(store)
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})

        preferences.incognitoAnimeExtensions().set(setOf("qa.extension"))
        preferences.incognitoAnimeExtensions().set(emptySet())

        gate.allow() shouldBe false
        raw.get() shouldBe emptySet()
        preferences.incognitoAnimeExtensions().key() shouldBe "incognito_anime_extensions"
    }

    @Test
    fun `writing the same privacy value keeps the context and serialized primitive unchanged`() {
        val raw = InMemoryPreference("same", false, false)
        val preference = raw.withContentPrivacyBoundary()
        val gate = SecondaryRouteGate(privateNow = { preference.get() }, onBlocked = {})
        val generation = ContentPrivacyBoundary.generation

        preference.set(false)
        preference.delete()

        ContentPrivacyBoundary.generation shouldBe generation
        gate.allow() shouldBe true
        raw.get() shouldBe false
    }

    @Test
    fun `deleting a nondefault privacy preference invalidates previous views`() {
        val raw = InMemoryPreference("delete", true, false)
        val preference = raw.withContentPrivacyBoundary()
        val gate = SecondaryRouteGate(privateNow = { false }, onBlocked = {})

        preference.delete()

        gate.allow() shouldBe false
        raw.get() shouldBe false
        raw.isSet() shouldBe false
    }

    @Test
    fun `a view created inside a failing privacy setter cannot write during or after transition`() {
        val raw = mockk<Preference<Boolean>>()
        every { raw.get() } returns false
        lateinit var during: SecondaryRouteGate
        every { raw.set(true) } answers {
            during = SecondaryRouteGate(privateNow = { false }, onBlocked = {})
            ContentPrivacyBoundary.isChanging shouldBe true
            during.allow() shouldBe false
            error("failed preference write")
        }

        runCatching { raw.withContentPrivacyBoundary().set(true) }.isFailure shouldBe true

        ContentPrivacyBoundary.isChanging shouldBe false
        during.allow() shouldBe false
        SecondaryRouteGate(privateNow = { false }, onBlocked = {}).allow() shouldBe true
    }

    @Test
    fun `durable invalidation runs inside the boundary before changing or deleting privacy`() {
        val raw = InMemoryPreference("privacy", false, false)
        val observed = mutableListOf<Boolean>()
        val preference = raw.withContentPrivacyBoundary {
            ContentPrivacyBoundary.isChanging shouldBe true
            observed += raw.get()
        }

        preference.set(true)
        preference.delete()
        preference.set(false)

        observed shouldBe listOf(false, true)
        raw.get() shouldBe false
    }

    @Test
    fun `failed durable invalidation prevents the privacy write`() {
        val raw = InMemoryPreference("privacy", false, false)
        val preference = raw.withContentPrivacyBoundary { error("storage unavailable") }

        runCatching { preference.set(true) }.isFailure shouldBe true

        raw.get() shouldBe false
        ContentPrivacyBoundary.isChanging shouldBe false
    }

    @Test
    fun `privacy preference toggles bump boundary generation without invalidating restores`() {
        val rawGlobal = InMemoryPreference(Preference.appStateKey("incognito_mode"), false, false)
        val rawManga = InMemoryPreference<Set<String>>("incognito_manga_extensions", emptySet(), emptySet())
        val rawAnime = InMemoryPreference<Set<String>>("incognito_anime_extensions", emptySet(), emptySet())
        val store = mockk<AndroidPreferenceStore>(relaxed = true) {
            every { getBoolean(rawGlobal.key(), false) } returns rawGlobal
            every { getStringSet(rawManga.key(), emptySet()) } returns rawManga
            every { getStringSet(rawAnime.key(), emptySet()) } returns rawAnime
        }
        val base = BasePreferences(mockk(), store)
        val sources = SourcePreferences(store)

        val before = ContentPrivacyBoundary.generation
        base.incognitoMode().set(true)
        sources.incognitoMangaExtensions().set(setOf("pkg.manga"))
        sources.incognitoAnimeExtensions().set(setOf("pkg.anime"))

        ContentPrivacyBoundary.generation shouldBe before + 6L
        verify(exactly = 0) { store.invalidateRestores() }
    }
}
