package eu.kanade.presentation.more.settings.screen.browse

import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mihon.domain.extensionstore.anime.interactor.CreateAnimeExtensionStore
import mihon.domain.extensionstore.anime.interactor.DeleteAnimeExtensionStore
import mihon.domain.extensionstore.anime.interactor.GetAnimeExtensionStore
import mihon.domain.extensionstore.anime.interactor.UpdateAnimeExtensionStore
import mihon.domain.extensionstore.manga.interactor.CreateMangaExtensionStore
import mihon.domain.extensionstore.manga.interactor.DeleteMangaExtensionStore
import mihon.domain.extensionstore.manga.interactor.GetMangaExtensionStore
import mihon.domain.extensionstore.manga.interactor.UpdateMangaExtensionStore
import mihon.domain.extensionstore.model.CreateExtensionStoreResult
import mihon.domain.extensionstore.model.ExtensionStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

@OptIn(InternalVoyagerApi::class)
class ExtensionStoresScreenModelTest {

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun store(indexUrl: String, name: String = "Keiyoushi") = ExtensionStore(
        indexUrl = indexUrl,
        name = name,
        badgeLabel = "KEI",
        signingKey = "deadbeef",
        contact = ExtensionStore.Contact(website = "https://keiyoushi.example", discord = null),
        isLegacy = false,
        extensionListUrl = null,
        iconUrl = null,
    )

    @Test
    fun `manga cold-start deeplink survives Loading and DB emissions never wipe open dialogs`() = runBlocking {
        val holderKey = "manga-stores-${UUID.randomUUID()}"
        val deepLinkUrl = "https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.pb"
        val storesFlow = MutableSharedFlow<List<ExtensionStore>>(replay = 1)
        val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val refreshCalled = CompletableDeferred<Unit>()

        val manager = mockk<MangaExtensionManager> {
            every { scope } returns managerScope
            coEvery { findAvailableExtensions() } coAnswers {
                refreshCalled.complete(Unit)
            }
        }
        val createInteractor = mockk<CreateMangaExtensionStore>()
        val deleteInteractor = mockk<DeleteMangaExtensionStore>(relaxed = true)
        val updateInteractor = mockk<UpdateMangaExtensionStore>(relaxed = true)
        val getInteractor = mockk<GetMangaExtensionStore> {
            every { subscribeAll() } returns storesFlow
        }

        val model = ScreenModelStore.getOrPut(holderKey, "manga") {
            MangaExtensionStoresScreenModel(
                initialUrl = deepLinkUrl,
                getExtensionStore = getInteractor,
                createExtensionStore = createInteractor,
                deleteExtensionStore = deleteInteractor,
                updateExtensionStore = updateInteractor,
                extensionManager = manager,
            )
        }

        try {
            // Initially Loading before DB emits
            model.state.value shouldBe ExtensionStoreScreenState.Loading

            // First DB emission delivers Success WITH Confirm(deepLinkUrl) preserved
            storesFlow.emit(emptyList())
            val firstSuccess = withTimeout(5_000) {
                model.state.first { it is ExtensionStoreScreenState.Success } as ExtensionStoreScreenState.Success
            }
            firstSuccess.dialog shouldBe ExtensionStoreDialog.Confirm(url = deepLinkUrl)

            // Subsequent background DB emission must NOT wipe open Confirm dialog
            val otherStore = store("https://other.example/index.pb", "Other")
            storesFlow.emit(listOf(otherStore))
            val afterBgUpdate = withTimeout(5_000) {
                model.state.first {
                    it is ExtensionStoreScreenState.Success && it.stores.size == 1
                } as ExtensionStoreScreenState.Success
            }
            afterBgUpdate.dialog shouldBe ExtensionStoreDialog.Confirm(url = deepLinkUrl)

            // Failure keeps dialog open with inline error
            coEvery { createInteractor.await(deepLinkUrl) } returns CreateExtensionStoreResult.InvalidUrl
            model.createStore(deepLinkUrl)
            val afterError = withTimeout(5_000) {
                model.state.first {
                    val dialog = (it as? ExtensionStoreScreenState.Success)?.dialog as? ExtensionStoreDialog.Confirm
                    dialog != null && !dialog.processing && dialog.error != null
                } as ExtensionStoreScreenState.Success
            }
            afterError.dialog.shouldBeInstanceOf<ExtensionStoreDialog.Confirm>().error shouldBe
                ExtensionStoreError.InvalidUrl

            // Success dismisses dialog and triggers extensionManager.findAvailableExtensions()
            coEvery { createInteractor.await(deepLinkUrl) } returns CreateExtensionStoreResult.Success(
                store(deepLinkUrl),
            )
            model.createStore(deepLinkUrl)
            withTimeout(5_000) {
                model.state.first {
                    it is ExtensionStoreScreenState.Success && it.dialog == null
                }
            }
            withTimeout(5_000) { refreshCalled.await() }
        } finally {
            disposeAndJoinScreenModels(holderKey)
        }
    }

    @Test
    fun `anime cold-start deeplink and deleteStore trigger refresh and preserve dialog across DB emissions`() =
        runBlocking {
            val holderKey = "anime-stores-${UUID.randomUUID()}"
            val deepLinkUrl = "https://raw.githubusercontent.com/yuzono/anime-repo/repo/index.pb"
            val storesFlow = MutableSharedFlow<List<ExtensionStore>>(replay = 1)
            val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val deleteRefreshCalled = CompletableDeferred<Unit>()

            val manager = mockk<AnimeExtensionManager> {
                every { scope } returns managerScope
                coEvery { findAvailableExtensions() } coAnswers {
                    deleteRefreshCalled.complete(Unit)
                }
            }
            val createInteractor = mockk<CreateAnimeExtensionStore>()
            val deleteInteractor = mockk<DeleteAnimeExtensionStore> {
                coEvery { await(deepLinkUrl) } returns Unit
            }
            val updateInteractor = mockk<UpdateAnimeExtensionStore>(relaxed = true)
            val getInteractor = mockk<GetAnimeExtensionStore> {
                every { subscribeAll() } returns storesFlow
            }

            val model = ScreenModelStore.getOrPut(holderKey, "anime") {
                AnimeExtensionStoresScreenModel(
                    initialUrl = deepLinkUrl,
                    getExtensionStore = getInteractor,
                    createExtensionStore = createInteractor,
                    deleteExtensionStore = deleteInteractor,
                    updateExtensionStore = updateInteractor,
                    extensionManager = manager,
                )
            }

            try {
                storesFlow.emit(listOf(store(deepLinkUrl, "Yuzono")))
                val loaded = withTimeout(5_000) {
                    model.state.first { it is ExtensionStoreScreenState.Success } as ExtensionStoreScreenState.Success
                }
                loaded.dialog shouldBe ExtensionStoreDialog.Confirm(url = deepLinkUrl)

                model.dismissDialog()
                withTimeout(5_000) {
                    model.state.first { it is ExtensionStoreScreenState.Success && it.dialog == null }
                }

                model.deleteStore(deepLinkUrl)
                withTimeout(5_000) { deleteRefreshCalled.await() }
                coVerify(exactly = 1) { deleteInteractor.await(deepLinkUrl) }
            } finally {
                disposeAndJoinScreenModels(holderKey)
            }
        }
}
