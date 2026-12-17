package mihon.domain.extensionstore

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mihon.domain.extensionstore.anime.interactor.CreateAnimeExtensionStore
import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository
import mihon.domain.extensionstore.manga.interactor.CreateMangaExtensionStore
import mihon.domain.extensionstore.manga.repository.MangaExtensionStoreRepository
import mihon.domain.extensionstore.model.CreateExtensionStoreResult
import mihon.domain.extensionstore.model.ExtensionStore
import mihon.domain.extensionstore.model.ExtensionStoreInsertResult
import mihon.domain.extensionstore.service.ExtensionStoreService
import org.junit.jupiter.api.Test

class CreateExtensionStoreTest {

    private val sampleStore = ExtensionStore(
        indexUrl = "https://example.test/index.pb",
        name = "Example",
        badgeLabel = "Ex",
        signingKey = "aabbcc",
        contact = ExtensionStore.Contact(website = "https://example.test", discord = null),
        isLegacy = false,
        extensionListUrl = null,
        iconUrl = null,
    )

    @Test
    fun `CreateMangaExtensionStore rejects invalid URLs without calling service and maps insert results`() = runTest {
        val repo = mockk<MangaExtensionStoreRepository>()
        val service = mockk<ExtensionStoreService>()
        val interactor = CreateMangaExtensionStore(repo, service)

        interactor.await("http://insecure.example/index.pb") shouldBe CreateExtensionStoreResult.InvalidUrl
        interactor.await("https://user:secret@example.test/index.pb") shouldBe CreateExtensionStoreResult.InvalidUrl
        coVerify(exactly = 0) { service.fetchStore(any(), any(), any()) }

        coEvery { service.fetchStore("https://example.test/index.pb") } returns Result.success(sampleStore)
        coEvery { repo.insert(sampleStore) } returnsMany listOf(
            ExtensionStoreInsertResult.Inserted,
            ExtensionStoreInsertResult.AlreadyExists,
            ExtensionStoreInsertResult.SigningKeyMismatch,
        )

        interactor.await("https://example.test/index.pb") shouldBe CreateExtensionStoreResult.Success(sampleStore)
        interactor.await("https://example.test/index.pb") shouldBe CreateExtensionStoreResult.StoreAlreadyExists
        interactor.await("https://example.test/index.pb") shouldBe CreateExtensionStoreResult.SigningKeyMismatch

        coEvery {
            service.fetchStore("https://failing.test/index.pb")
        } returns Result.failure(IllegalStateException("boom"))
        interactor.await("https://failing.test/index.pb").shouldBeInstanceOf<CreateExtensionStoreResult.Error>()
    }

    @Test
    fun `CreateAnimeExtensionStore mirrors Manga validation and insert mapping`() = runTest {
        val repo = mockk<AnimeExtensionStoreRepository>()
        val service = mockk<ExtensionStoreService>()
        val interactor = CreateAnimeExtensionStore(repo, service)

        interactor.await("not-a-url") shouldBe CreateExtensionStoreResult.InvalidUrl
        coVerify(exactly = 0) { service.fetchStore(any(), any(), any()) }

        coEvery { service.fetchStore("https://example.test/index.pb") } returns Result.success(sampleStore)
        coEvery { repo.insert(sampleStore) } returns ExtensionStoreInsertResult.Inserted

        interactor.await("https://example.test/index.pb") shouldBe CreateExtensionStoreResult.Success(sampleStore)
    }
}
