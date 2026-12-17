package eu.kanade.domain.source

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SourcePrivacyResolutionTest {
    @Test
    fun `season defaults stay permitted across public, ambiguous, and incognito anime states`() {
        val f = Fixture(Stack.ANIME)
        val owner = MutableStateFlow(setOf("public.pkg"))
        every { f.animeExtensions.sourceOwnersForSeasonDefaults(1) } answers { owner.value }
        val policy = GetAnimeIncognitoState(f.base, f.sources, f.animeExtensions)

        f.read(1) shouldBe true
        policy.permitsSeasonDefaults(1) shouldBe true
        owner.value = setOf("public.pkg", "private.pkg")
        policy.permitsSeasonDefaults(1) shouldBe true
        f.privatePackages.value = emptySet()
        policy.permitsSeasonDefaults(1) shouldBe true
        owner.value = emptySet()
        policy.permitsSeasonDefaults(1) shouldBe true
        f.global.value = true
        policy.permitsSeasonDefaults(1) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unresolved source is private while an extension privacy configuration exists`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.read(1) shouldBe true
        f.changes(1).first() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing source without private extensions retains public legacy behavior`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.privatePackages.value = emptySet()
        f.read(1) shouldBe false
        f.changes(1).first() shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `known public package stays public despite another private extension`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.packageName.value = "public.pkg"
        f.read(1) shouldBe false
        f.changes(1).first() shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `known private package remains private after resolution`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.packageName.value = "private.pkg"
        f.read(1) shouldBe true
        f.changes(1).first() shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `builtin local source does not inherit an unrelated extension privacy setting`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.read(0) shouldBe false
        f.changes(0).first() shouldBe false
        verify(exactly = 0) { f.mangaExtensions.getExtensionPackage(0) }
        verify(exactly = 0) { f.animeExtensions.getExtensionPackage(0) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `global private mode still covers local and source independent decisions`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.global.value = true
        f.read(0) shouldBe true
        f.read(null) shouldBe true
        f.changes(0).first() shouldBe true
        f.changes(null).first() shouldBe true
    }

    private class Fixture(stack: Stack) {
        val global = MutableStateFlow(false)
        val privatePackages = MutableStateFlow(setOf("private.pkg"))
        val packageName = MutableStateFlow<String?>(null)
        val mangaExtensions = mockk<MangaExtensionManager>()
        val animeExtensions = mockk<AnimeExtensionManager>()
        val base = mockk<BasePreferences>()
        val sources = mockk<SourcePreferences>()
        val read: (Long?) -> Boolean
        val changes: (Long?) -> Flow<Boolean>

        init {
            every { base.incognitoMode().get() } answers { global.value }
            every { base.incognitoMode().changes() } returns global
            every { sources.incognitoMangaExtensions().get() } answers { privatePackages.value }
            every { sources.incognitoAnimeExtensions().get() } answers { privatePackages.value }
            every { sources.incognitoMangaExtensions().changes() } returns privatePackages
            every { sources.incognitoAnimeExtensions().changes() } returns privatePackages
            every { mangaExtensions.getExtensionPackage(any()) } answers { packageName.value }
            every { animeExtensions.getExtensionPackage(any()) } answers { packageName.value }
            every { mangaExtensions.getExtensionPackageAsFlow(any()) } returns packageName
            every { animeExtensions.getExtensionPackageAsFlow(any()) } returns packageName
            if (stack == Stack.MANGA) {
                val policy = GetMangaIncognitoState(base, sources, mangaExtensions)
                read = policy::await
                changes = policy::subscribe
            } else {
                val policy = GetAnimeIncognitoState(base, sources, animeExtensions)
                read = policy::await
                changes = policy::subscribe
            }
        }
    }
}
