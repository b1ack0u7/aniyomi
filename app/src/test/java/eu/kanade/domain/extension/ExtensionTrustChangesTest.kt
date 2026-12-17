package eu.kanade.domain.extension

import eu.kanade.domain.extension.anime.interactor.TrustAnimeExtension
import eu.kanade.domain.extension.manga.interactor.TrustMangaExtension
import eu.kanade.domain.source.service.SourcePreferences
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository
import mihon.domain.extensionstore.manga.repository.MangaExtensionStoreRepository
import mihon.domain.extensionstore.model.ExtensionStore
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExtensionTrustChangesTest {
    @Test
    fun `trust changes include store keys and manual trust without index refresh noise`() = runTest {
        for (anime in listOf(true, false)) {
            val trusted = MutableStateFlow(emptySet<String>())
            val stores = MutableStateFlow(emptyList<ExtensionStore>())
            val preferences = mockk<SourcePreferences> {
                every { trustedExtensions().changes() } returns trusted
            }
            val changes = if (anime) {
                val repository = mockk<AnimeExtensionStoreRepository> {
                    every { subscribeAll() } returns stores
                }
                TrustAnimeExtension(repository, preferences).changes()
            } else {
                val repository = mockk<MangaExtensionStoreRepository> {
                    every { subscribeAll() } returns stores
                }
                TrustMangaExtension(repository, preferences).changes()
            }
            var events = 0
            val job = backgroundScope.launch { changes.collect { events++ } }
            runCurrent()
            events shouldBe 0

            val store = ExtensionStore(
                indexUrl = "https://repo.example/index.pb",
                name = "Store",
                badgeLabel = "Store",
                signingKey = "key",
                contact = ExtensionStore.Contact(website = "https://repo.example", discord = null),
                isLegacy = false,
                extensionListUrl = null,
                iconUrl = null,
            )
            stores.value = listOf(store)
            runCurrent()
            events shouldBe 1

            stores.value = listOf(store.copy(name = "Refreshed metadata", signingKey = "KEY"))
            runCurrent()
            events shouldBe 1

            trusted.value = setOf("package:1:manual-key")
            runCurrent()
            events shouldBe 2

            trusted.value = emptySet()
            runCurrent()
            events shouldBe 3

            stores.value = emptyList()
            runCurrent()
            events shouldBe 4
            job.cancel()
        }
    }
}
