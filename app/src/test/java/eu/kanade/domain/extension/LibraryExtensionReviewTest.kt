package eu.kanade.domain.extension

import eu.kanade.domain.extension.anime.interactor.GetAnimeExtensionsByType
import eu.kanade.domain.extension.manga.interactor.GetMangaExtensionsByType
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.source.MangaSource
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class LibraryExtensionReviewTest {
    private val preferences = mockk<SourcePreferences> {
        every { enabledLanguages().changes() } returns MutableStateFlow(setOf("en"))
        every { showNsfwSource().changes() } returns MutableStateFlow(false)
    }

    @Test
    fun `anime review matches exact source IDs and keeps install update and trust actions`() = runTest {
        val update = mockk<AnimeExtension.Installed> {
            every { pkgName } returns "fixture.update"
            every { name } returns "Update"
            every { sources } returns listOf(mockk<AnimeSource> { every { id } returns 7L })
            every { hasUpdate } returns true
            every { isObsolete } returns false
        }
        val trusted = mockk<AnimeExtension.Installed> {
            every { pkgName } returns "fixture.trusted"
            every { name } returns "Other installed source"
            every { sources } returns listOf(mockk<AnimeSource> { every { id } returns 12L })
            every { hasUpdate } returns false
            every { isObsolete } returns false
        }
        val untrusted = mockk<AnimeExtension.Untrusted> {
            every { pkgName } returns "fixture.untrusted"
            every { name } returns "Untrusted"
        }
        val manager = mockk<AnimeExtensionManager> {
            coEvery { awaitInitialized() } returns Unit
            every { installedExtensionsFlow } returns MutableStateFlow(listOf(update, trusted))
            every { availableExtensionsFlow } returns MutableStateFlow(
                listOf(
                    availableAnime("fixture.install", 17, 70),
                    availableAnime("fixture.untrusted", 19),
                    availableAnime("fixture.hidden", 20).copy(isNsfw = true),
                ),
            )
            every { untrustedExtensionsFlow } returns MutableStateFlow(listOf(untrusted))
        }

        val interactor = GetAnimeExtensionsByType(preferences, manager)
        val result = interactor.subscribe(setOf(7, 17, 19, 20, 21)).first()
        result.updates shouldBe listOf(update)
        result.installed shouldBe emptyList()
        result.available.single().sources.map { it.id } shouldBe listOf(17L)
        result.untrusted shouldBe listOf(untrusted)
        result.unavailableSources shouldBe setOf(20L, 21L)
        interactor.subscribe().first().available shouldBe emptyList()
    }

    private fun availableAnime(packageName: String, vararg ids: Long) = AnimeExtension.Available(
        name = "Fixture",
        pkgName = packageName,
        versionName = "1.0",
        versionCode = 1,
        libVersion = 1.0,
        lang = "es",
        isNsfw = false,
        isTorrent = false,
        sources = ids.map { AnimeExtension.Available.AnimeSource(it, "es", "Fixture", "https://fixture.invalid") },
        apkUrl = "https://fixture.invalid/apk/extension.apk",
        iconUrl = "",
        repoUrl = "https://fixture.invalid",
    )

    @Test
    fun `manga review matches exact source IDs and keeps install update and trust actions`() = runTest {
        val update = mockk<MangaExtension.Installed> {
            every { pkgName } returns "fixture.update"
            every { name } returns "Update"
            every { sources } returns listOf(mockk<MangaSource> { every { id } returns 7L })
            every { hasUpdate } returns true
            every { isObsolete } returns false
        }
        val trusted = mockk<MangaExtension.Installed> {
            every { pkgName } returns "fixture.trusted"
            every { name } returns "Other installed source"
            every { sources } returns listOf(mockk<MangaSource> { every { id } returns 12L })
            every { hasUpdate } returns false
            every { isObsolete } returns false
        }
        val untrusted = mockk<MangaExtension.Untrusted> {
            every { pkgName } returns "fixture.untrusted"
            every { name } returns "Untrusted"
        }
        val manager = mockk<MangaExtensionManager> {
            coEvery { awaitInitialized() } returns Unit
            every { installedExtensionsFlow } returns MutableStateFlow(listOf(update, trusted))
            every { availableExtensionsFlow } returns MutableStateFlow(
                listOf(
                    availableManga("fixture.install", 17, 70),
                    availableManga("fixture.untrusted", 19),
                    availableManga("fixture.hidden", 20).copy(isNsfw = true),
                ),
            )
            every { untrustedExtensionsFlow } returns MutableStateFlow(listOf(untrusted))
        }

        val interactor = GetMangaExtensionsByType(preferences, manager)
        val result = interactor.subscribe(setOf(7, 17, 19, 20, 21)).first()
        result.updates shouldBe listOf(update)
        result.installed shouldBe emptyList()
        result.available.single().sources.map { it.id } shouldBe listOf(17L)
        result.untrusted shouldBe listOf(untrusted)
        result.unavailableSources shouldBe setOf(20L, 21L)
        interactor.subscribe().first().available shouldBe emptyList()
    }

    private fun availableManga(packageName: String, vararg ids: Long) = MangaExtension.Available(
        name = "Fixture",
        pkgName = packageName,
        versionName = "1.0",
        versionCode = 1,
        libVersion = 1.0,
        lang = "es",
        isNsfw = false,
        sources = ids.map { MangaExtension.Available.MangaSource(it, "es", "Fixture", "https://fixture.invalid") },
        apkUrl = "https://fixture.invalid/extension.apk",
        iconUrl = "",
        repoUrl = "https://fixture.invalid",
    )
}
