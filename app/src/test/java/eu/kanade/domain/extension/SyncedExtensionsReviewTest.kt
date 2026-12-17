package eu.kanade.domain.extension

import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.extension.manga.interactor.GetMangaExtensionsByType
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.extension.sync.CloudExtensionCandidate
import eu.kanade.tachiyomi.extension.sync.ExtensionSyncRegistry
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class SyncedExtensionsReviewTest {
    @AfterEach
    fun clearCatalog() {
        ExtensionSyncRegistry.clear()
    }

    @Test
    fun `account filter deduplicates a repository winner with disabled languages`() = runTest {
        val candidate = CloudExtensionCandidate(
            "artifact", "fixture.package", 1, "1.6.1", "Fixture", 1.6, "en", false,
            setOf(Stack.MANGA), setOf("signer"), "hash", 1, "permission",
        )
        ExtensionSyncRegistry.replace(listOf(candidate)) { error("List review must not download APKs") }
        val available = MangaExtension.Available(
            "Fixture", "fixture.package", "1.6.2", 2, 1.6, "en", false,
            listOf(
                MangaExtension.Available.MangaSource(1, "en", "First", "https://first.invalid"),
                MangaExtension.Available.MangaSource(2, "en", "Second", "https://second.invalid"),
            ),
            "https://fixture.invalid/extension.apk", "", "https://fixture.invalid", "signer",
        )
        val preferences = mockk<SourcePreferences> {
            every { enabledLanguages().changes() } returns MutableStateFlow(setOf("es"))
            every { showNsfwSource().changes() } returns MutableStateFlow(false)
        }
        val manager = mockk<MangaExtensionManager> {
            coEvery { awaitInitialized() } returns Unit
            every { installedExtensionsFlow } returns MutableStateFlow(emptyList())
            every { untrustedExtensionsFlow } returns MutableStateFlow(emptyList())
            every { availableExtensionsFlow } returns MutableStateFlow(listOf(available))
        }

        val result = GetMangaExtensionsByType(preferences, manager).subscribe(fromSyncOnly = true).first()

        result.available.single().pkgName shouldBe "fixture.package"
        result.available.single().sources.map { it.id } shouldBe listOf(1L, 2L)
        result.updates shouldBe emptyList()
        result.installed shouldBe emptyList()
    }
}
