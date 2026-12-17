package eu.kanade.tachiyomi.ui.browse

import android.app.Application
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.extension.anime.interactor.GetAnimeExtensionsByType
import eu.kanade.domain.extension.manga.interactor.GetMangaExtensionsByType
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.extension.sync.CloudExtensionCandidate
import eu.kanade.tachiyomi.extension.sync.ExtensionSyncRegistry
import eu.kanade.tachiyomi.ui.browse.anime.extension.AnimeExtensionUiModel
import eu.kanade.tachiyomi.ui.browse.anime.extension.AnimeExtensionsScreenModel
import eu.kanade.tachiyomi.ui.browse.anime.extension.isInstallableSyncedExtension
import eu.kanade.tachiyomi.ui.browse.anime.extension.selectInstallableSyncedExtensions
import eu.kanade.tachiyomi.ui.browse.manga.extension.MangaExtensionUiModel
import eu.kanade.tachiyomi.ui.browse.manga.extension.MangaExtensionsScreenModel
import eu.kanade.tachiyomi.ui.browse.manga.extension.isInstallableSyncedExtension
import eu.kanade.tachiyomi.ui.browse.manga.extension.selectInstallableSyncedExtensions
import eu.kanade.test.disposeAndJoinScreenModels
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mihon.domain.extensionstore.anime.interactor.GetAnimeExtensionStoreCount
import mihon.domain.extensionstore.manga.interactor.GetMangaExtensionStoreCount
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.i18n.aniyomi.AYMR
import java.util.UUID

@OptIn(InternalVoyagerApi::class)
class SyncedExtensionsInstallAllTest {

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        ExtensionSyncRegistry.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun `manga selector queues only eligible synced extensions and skips installed unavailable and in-progress`() {
        val cloudIdle = availableManga(
            pkgName = "sync.manga.cloud.idle",
            cloudCandidate = candidate("sync.manga.cloud.idle", Stack.MANGA),
        )
        val cloudError = availableManga(
            pkgName = "sync.manga.cloud.error",
            cloudCandidate = candidate("sync.manga.cloud.error", Stack.MANGA),
        )
        val repoIdle = availableManga(
            pkgName = "sync.manga.repo.idle",
            apkUrl = "https://repo.invalid/sync.manga.repo.idle.apk",
            repoUrl = "https://repo.invalid",
        )
        val unavailable = availableManga(
            pkgName = "sync.manga.missing",
            apkUrl = "",
            repoUrl = "",
        )
        val downloading = availableManga(
            pkgName = "sync.manga.downloading",
            cloudCandidate = candidate("sync.manga.downloading", Stack.MANGA),
        )
        val pendingInQueue = availableManga(
            pkgName = "sync.manga.queued",
            cloudCandidate = candidate("sync.manga.queued", Stack.MANGA),
        )
        val installed = installedManga("sync.manga.installed")
        val untrusted = untrustedManga("sync.manga.untrusted")

        val items = listOf(
            MangaExtensionUiModel.Item(cloudIdle, InstallStep.Idle),
            MangaExtensionUiModel.Item(cloudIdle, InstallStep.Idle),
            MangaExtensionUiModel.Item(cloudError, InstallStep.Error),
            MangaExtensionUiModel.Item(repoIdle, InstallStep.Idle),
            MangaExtensionUiModel.Item(unavailable, InstallStep.Idle),
            MangaExtensionUiModel.Item(downloading, InstallStep.Downloading),
            MangaExtensionUiModel.Item(pendingInQueue, InstallStep.Idle),
            MangaExtensionUiModel.Item(cloudIdle.copy(pkgName = "sync.manga.already"), InstallStep.Installed),
            MangaExtensionUiModel.Item(installed, InstallStep.Idle),
            MangaExtensionUiModel.Item(untrusted, InstallStep.Idle),
        )

        val selected = selectInstallableSyncedExtensions(
            items = items,
            activeDownloads = mapOf("sync.manga.queued" to InstallStep.Pending),
        )

        selected.map { it.pkgName } shouldBe listOf(
            "sync.manga.cloud.idle",
            "sync.manga.cloud.error",
            "sync.manga.repo.idle",
        )
        MangaExtensionUiModel.Item(unavailable, InstallStep.Idle).isInstallableSyncedExtension() shouldBe false
        MangaExtensionUiModel.Item(downloading, InstallStep.Downloading).isInstallableSyncedExtension() shouldBe false
        MangaExtensionUiModel.Item(installed, InstallStep.Idle).isInstallableSyncedExtension() shouldBe false
        MangaExtensionUiModel.Item(untrusted, InstallStep.Idle).isInstallableSyncedExtension() shouldBe false
    }

    @Test
    fun `anime selector queues only eligible synced extensions and skips installed unavailable and in-progress`() {
        val cloudIdle = availableAnime(
            pkgName = "sync.anime.cloud.idle",
            cloudCandidate = candidate("sync.anime.cloud.idle", Stack.ANIME),
        )
        val cloudError = availableAnime(
            pkgName = "sync.anime.cloud.error",
            cloudCandidate = candidate("sync.anime.cloud.error", Stack.ANIME),
        )
        val repoIdle = availableAnime(
            pkgName = "sync.anime.repo.idle",
            apkUrl = "https://repo.invalid/sync.anime.repo.idle.apk",
            repoUrl = "https://repo.invalid",
        )
        val unavailable = availableAnime(
            pkgName = "sync.anime.missing",
            apkUrl = "",
            repoUrl = "",
        )
        val installing = availableAnime(
            pkgName = "sync.anime.installing",
            cloudCandidate = candidate("sync.anime.installing", Stack.ANIME),
        )
        val downloadingInQueue = availableAnime(
            pkgName = "sync.anime.queued",
            cloudCandidate = candidate("sync.anime.queued", Stack.ANIME),
        )
        val installed = installedAnime("sync.anime.installed")
        val untrusted = untrustedAnime("sync.anime.untrusted")

        val items = listOf(
            AnimeExtensionUiModel.Item(cloudIdle, InstallStep.Idle),
            AnimeExtensionUiModel.Item(cloudIdle, InstallStep.Idle),
            AnimeExtensionUiModel.Item(cloudError, InstallStep.Error),
            AnimeExtensionUiModel.Item(repoIdle, InstallStep.Idle),
            AnimeExtensionUiModel.Item(unavailable, InstallStep.Idle),
            AnimeExtensionUiModel.Item(installing, InstallStep.Installing),
            AnimeExtensionUiModel.Item(downloadingInQueue, InstallStep.Idle),
            AnimeExtensionUiModel.Item(cloudIdle.copy(pkgName = "sync.anime.already"), InstallStep.Installed),
            AnimeExtensionUiModel.Item(installed, InstallStep.Idle),
            AnimeExtensionUiModel.Item(untrusted, InstallStep.Idle),
        )

        val selected = selectInstallableSyncedExtensions(
            items = items,
            activeDownloads = mapOf("sync.anime.queued" to InstallStep.Downloading),
        )

        selected.map { it.pkgName } shouldBe listOf(
            "sync.anime.cloud.idle",
            "sync.anime.cloud.error",
            "sync.anime.repo.idle",
        )
        AnimeExtensionUiModel.Item(unavailable, InstallStep.Idle).isInstallableSyncedExtension() shouldBe false
        AnimeExtensionUiModel.Item(installing, InstallStep.Installing).isInstallableSyncedExtension() shouldBe false
        AnimeExtensionUiModel.Item(installed, InstallStep.Idle).isInstallableSyncedExtension() shouldBe false
        AnimeExtensionUiModel.Item(untrusted, InstallStep.Idle).isInstallableSyncedExtension() shouldBe false
    }

    @Test
    fun `manga installAllSyncedExtensions queues eligible items hides action while busy and avoids duplicates`() =
        runBlocking<Unit> {
            val holderKey = "manga-install-all-${UUID.randomUUID()}"
            val cloudOne = availableManga(
                pkgName = "sync.installall.manga.one",
                cloudCandidate = candidate("sync.installall.manga.one", Stack.MANGA),
            )
            val cloudTwo = availableManga(
                pkgName = "sync.installall.manga.two",
                cloudCandidate = candidate("sync.installall.manga.two", Stack.MANGA),
            )
            val nonSyncedRepo = availableManga(
                pkgName = "repo.only.manga",
                apkUrl = "https://repo.invalid/repo.only.manga.apk",
                repoUrl = "https://repo.invalid",
            )
            val installed = installedManga("sync.installall.manga.installed")
            val untrusted = untrustedManga("sync.installall.manga.untrusted")

            val requested = MutableStateFlow<List<String>>(emptyList())
            val release = CompletableDeferred<Unit>()
            val manager = mockk<MangaExtensionManager> {
                coEvery { awaitInitialized() } returns Unit
                coEvery { findAvailableExtensions() } returns Unit
                every { installedExtensionsFlow } returns MutableStateFlow(listOf(installed))
                every { untrustedExtensionsFlow } returns MutableStateFlow(listOf(untrusted))
                every { availableExtensionsFlow } returns MutableStateFlow(listOf(cloudOne, cloudTwo, nonSyncedRepo))
                every { installExtension(any()) } answers {
                    val ext = firstArg<MangaExtension.Available>()
                    requested.update { it + ext.pkgName }
                    flow {
                        emit(InstallStep.Downloading)
                        release.await()
                        emit(InstallStep.Installed)
                    }
                }
            }
            val preferences = sourcePreferences()
            val model = ScreenModelStore.getOrPut(holderKey, "manga") {
                MangaExtensionsScreenModel(
                    preferences = preferences,
                    basePreferences = basePreferences(),
                    extensionManager = manager,
                    getExtensions = GetMangaExtensionsByType(preferences, manager),
                    context = mockk<Application>(relaxed = true),
                    getExtensionStoreCount = mangaRepoCount(),
                )
            }

            try {
                val loaded = withTimeout(5_000) { model.state.first { !it.isLoading } }
                loaded.hasInstallableSyncedExtensions shouldBe true

                model.installAllSyncedExtensions()
                model.installAllSyncedExtensions()

                withTimeout(5_000) { requested.first { it.size == 2 } }
                requested.value.size shouldBe 2
                requested.value.toSet() shouldBe setOf(
                    "sync.installall.manga.one",
                    "sync.installall.manga.two",
                )
                withTimeout(5_000) { model.state.first { !it.hasInstallableSyncedExtensions } }
                model.state.value.hasInstallableSyncedExtensions shouldBe false

                release.complete(Unit)
            } finally {
                release.complete(Unit)
                disposeAndJoinScreenModels(holderKey)
            }
        }

    @Test
    fun `anime installAllSyncedExtensions queues eligible items hides action while busy and avoids duplicates`() =
        runBlocking<Unit> {
            val holderKey = "anime-install-all-${UUID.randomUUID()}"
            val cloudOne = availableAnime(
                pkgName = "sync.installall.anime.one",
                cloudCandidate = candidate("sync.installall.anime.one", Stack.ANIME),
            )
            val cloudTwo = availableAnime(
                pkgName = "sync.installall.anime.two",
                cloudCandidate = candidate("sync.installall.anime.two", Stack.ANIME),
            )
            val nonSyncedRepo = availableAnime(
                pkgName = "repo.only.anime",
                apkUrl = "https://repo.invalid/repo.only.anime.apk",
                repoUrl = "https://repo.invalid",
            )
            val installed = installedAnime("sync.installall.anime.installed")
            val untrusted = untrustedAnime("sync.installall.anime.untrusted")

            val requested = MutableStateFlow<List<String>>(emptyList())
            val release = CompletableDeferred<Unit>()
            val manager = mockk<AnimeExtensionManager> {
                coEvery { awaitInitialized() } returns Unit
                coEvery { findAvailableExtensions() } returns Unit
                every { installedExtensionsFlow } returns MutableStateFlow(listOf(installed))
                every { untrustedExtensionsFlow } returns MutableStateFlow(listOf(untrusted))
                every { availableExtensionsFlow } returns MutableStateFlow(listOf(cloudOne, cloudTwo, nonSyncedRepo))
                every { installExtension(any()) } answers {
                    val ext = firstArg<AnimeExtension.Available>()
                    requested.update { it + ext.pkgName }
                    flow {
                        emit(InstallStep.Downloading)
                        release.await()
                        emit(InstallStep.Installed)
                    }
                }
            }
            val preferences = sourcePreferences()
            val model = ScreenModelStore.getOrPut(holderKey, "anime") {
                AnimeExtensionsScreenModel(
                    preferences = preferences,
                    basePreferences = basePreferences(),
                    extensionManager = manager,
                    getExtensions = GetAnimeExtensionsByType(preferences, manager),
                    context = mockk<Application>(relaxed = true),
                    getExtensionStoreCount = animeRepoCount(),
                )
            }

            try {
                val loaded = withTimeout(5_000) { model.state.first { !it.isLoading } }
                loaded.hasInstallableSyncedExtensions shouldBe true

                model.installAllSyncedExtensions()
                model.installAllSyncedExtensions()

                withTimeout(5_000) { requested.first { it.size == 2 } }
                requested.value.size shouldBe 2
                requested.value.toSet() shouldBe setOf(
                    "sync.installall.anime.one",
                    "sync.installall.anime.two",
                )
                withTimeout(5_000) { model.state.first { !it.hasInstallableSyncedExtensions } }
                model.state.value.hasInstallableSyncedExtensions shouldBe false

                release.complete(Unit)
            } finally {
                release.complete(Unit)
                disposeAndJoinScreenModels(holderKey)
            }
        }

    @Test
    fun `fromSyncOnly groups repo-winner synced extensions in account section and installs both stacks cleanly`() =
        runBlocking<Unit> {
            val mangaHolder = "manga-from-sync-${UUID.randomUUID()}"
            val animeHolder = "anime-from-sync-${UUID.randomUUID()}"
            val mangaRepoCandidate = candidate("sync.repo.winner.manga", Stack.MANGA)
            val mangaCloudCandidate = candidate("sync.cloud.winner.manga", Stack.MANGA)
            val animeRepoCandidate = candidate("sync.repo.winner.anime", Stack.ANIME)
            val animeCloudCandidate = candidate("sync.cloud.winner.anime", Stack.ANIME)
            ExtensionSyncRegistry.replace(
                listOf(mangaRepoCandidate, mangaCloudCandidate, animeRepoCandidate, animeCloudCandidate),
            ) { error("Review and enqueue must not download APKs in unit test") }

            val mangaRepoWinner = availableManga(
                pkgName = "sync.repo.winner.manga",
                apkUrl = "https://repo.invalid/sync.repo.winner.manga.apk",
                repoUrl = "https://repo.invalid",
            )
            val mangaCloudWinner = availableManga(
                pkgName = "sync.cloud.winner.manga",
                cloudCandidate = mangaCloudCandidate,
            )
            val animeRepoWinner = availableAnime(
                pkgName = "sync.repo.winner.anime",
                apkUrl = "https://repo.invalid/sync.repo.winner.anime.apk",
                repoUrl = "https://repo.invalid",
            )
            val animeCloudWinner = availableAnime(
                pkgName = "sync.cloud.winner.anime",
                cloudCandidate = animeCloudCandidate,
            )

            val mangaRequested = MutableStateFlow<List<String>>(emptyList())
            val animeRequested = MutableStateFlow<List<String>>(emptyList())
            val mangaManager = mockk<MangaExtensionManager> {
                coEvery { awaitInitialized() } returns Unit
                coEvery { findAvailableExtensions() } returns Unit
                every { installedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { untrustedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { availableExtensionsFlow } returns MutableStateFlow(listOf(mangaRepoWinner, mangaCloudWinner))
                every { installExtension(any()) } answers {
                    val ext = firstArg<MangaExtension.Available>()
                    mangaRequested.update { it + ext.pkgName }
                    if (ext.pkgName == "sync.cloud.winner.manga") {
                        throw IllegalStateException("Simulated stale candidate")
                    }
                    flow { emit(InstallStep.Installed) }
                }
            }
            val animeManager = mockk<AnimeExtensionManager> {
                coEvery { awaitInitialized() } returns Unit
                coEvery { findAvailableExtensions() } returns Unit
                every { installedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { untrustedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { availableExtensionsFlow } returns MutableStateFlow(listOf(animeRepoWinner, animeCloudWinner))
                every { installExtension(any()) } answers {
                    val ext = firstArg<AnimeExtension.Available>()
                    animeRequested.update { it + ext.pkgName }
                    if (ext.pkgName == "sync.cloud.winner.anime") {
                        throw IllegalStateException("Simulated stale candidate")
                    }
                    flow { emit(InstallStep.Installed) }
                }
            }
            val preferences = sourcePreferences()
            val mangaModel = ScreenModelStore.getOrPut(mangaHolder, "manga") {
                MangaExtensionsScreenModel(
                    preferences = preferences,
                    basePreferences = basePreferences(),
                    extensionManager = mangaManager,
                    getExtensions = GetMangaExtensionsByType(preferences, mangaManager),
                    fromSyncOnly = true,
                    context = mockk<Application>(relaxed = true),
                    getExtensionStoreCount = mangaRepoCount(),
                )
            }
            val animeModel = ScreenModelStore.getOrPut(animeHolder, "anime") {
                AnimeExtensionsScreenModel(
                    preferences = preferences,
                    basePreferences = basePreferences(),
                    extensionManager = animeManager,
                    getExtensions = GetAnimeExtensionsByType(preferences, animeManager),
                    fromSyncOnly = true,
                    context = mockk<Application>(relaxed = true),
                    getExtensionStoreCount = animeRepoCount(),
                )
            }

            try {
                val mangaLoaded = withTimeout(5_000) { mangaModel.state.first { !it.isLoading } }
                val animeLoaded = withTimeout(5_000) { animeModel.state.first { !it.isLoading } }

                val mangaHeader = MangaExtensionUiModel.Header.Resource(
                    AYMR.strings.sync_extensions_available_in_account,
                )
                val animeHeader = AnimeExtensionUiModel.Header.Resource(
                    AYMR.strings.sync_extensions_available_in_account,
                )

                mangaLoaded.items[mangaHeader].orEmpty().map { it.extension.pkgName }.toSet() shouldBe
                    setOf("sync.repo.winner.manga", "sync.cloud.winner.manga")
                animeLoaded.items[animeHeader].orEmpty().map { it.extension.pkgName }.toSet() shouldBe
                    setOf("sync.repo.winner.anime", "sync.cloud.winner.anime")

                mangaModel.installAllSyncedExtensions()
                animeModel.installAllSyncedExtensions()

                withTimeout(5_000) { mangaRequested.first { it.size == 2 } }
                withTimeout(5_000) { animeRequested.first { it.size == 2 } }

                mangaRequested.value.size shouldBe 2
                mangaRequested.value.toSet() shouldBe setOf(
                    "sync.repo.winner.manga",
                    "sync.cloud.winner.manga",
                )
                animeRequested.value.size shouldBe 2
                animeRequested.value.toSet() shouldBe setOf(
                    "sync.repo.winner.anime",
                    "sync.cloud.winner.anime",
                )
                // Failed enqueue cleans up Pending state so the failed item remains retryable
                withTimeout(5_000) { mangaModel.state.first { it.hasInstallableSyncedExtensions } }
                withTimeout(5_000) { animeModel.state.first { it.hasInstallableSyncedExtensions } }
            } finally {
                disposeAndJoinScreenModels(mangaHolder)
                disposeAndJoinScreenModels(animeHolder)
            }
        }

    @Test
    fun `manga installAllSyncedExtensions waits for in-flight repo refresh and installs repo v2 over cloud v1`() =
        runBlocking<Unit> {
            val holderKey = "manga-refresh-race-${UUID.randomUUID()}"
            val pkgName = "sync.race.manga"
            val cloudCandidateV1 = candidate(pkgName, Stack.MANGA)
            ExtensionSyncRegistry.replace(listOf(cloudCandidateV1)) {
                error("Review and enqueue must not download APKs in unit test")
            }
            val cloudV1 = availableManga(
                pkgName = pkgName,
                versionName = "1.0.0",
                versionCode = 1,
                cloudCandidate = cloudCandidateV1,
            )
            val repoV2 = availableManga(
                pkgName = pkgName,
                versionName = "2.0.0",
                versionCode = 2,
                apkUrl = "https://repo.invalid/$pkgName-v2.apk",
                repoUrl = "https://repo.invalid",
            )

            val availableFlow = MutableStateFlow(listOf(cloudV1))
            val refreshStarted = CompletableDeferred<Unit>()
            val releaseRefresh = CompletableDeferred<Unit>()
            val installed = MutableStateFlow<List<MangaExtension.Available>>(emptyList())

            val manager = mockk<MangaExtensionManager> {
                coEvery { awaitInitialized() } returns Unit
                coEvery { findAvailableExtensions() } coAnswers {
                    refreshStarted.complete(Unit)
                    releaseRefresh.await()
                    availableFlow.value = listOf(repoV2)
                }
                every { installedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { untrustedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { availableExtensionsFlow } returns availableFlow
                every { installExtension(any()) } answers {
                    val ext = firstArg<MangaExtension.Available>()
                    installed.update { it + ext }
                    flow { emit(InstallStep.Installed) }
                }
            }
            val preferences = sourcePreferences()
            val model = ScreenModelStore.getOrPut(holderKey, "manga") {
                MangaExtensionsScreenModel(
                    preferences = preferences,
                    basePreferences = basePreferences(),
                    extensionManager = manager,
                    getExtensions = GetMangaExtensionsByType(preferences, manager),
                    fromSyncOnly = true,
                    context = mockk<Application>(relaxed = true),
                    getExtensionStoreCount = mangaRepoCount(1),
                )
            }

            try {
                withTimeout(5_000) { refreshStarted.await() }
                val loadingReposState = withTimeout(5_000) { model.state.first { !it.isLoading } }
                loadingReposState.isRefreshing shouldBe true

                model.installAllSyncedExtensions()
                model.installAllSyncedExtensions()
                installed.value shouldBe emptyList()

                releaseRefresh.complete(Unit)

                val dispatched = withTimeout(5_000) { installed.first { it.isNotEmpty() } }
                dispatched.size shouldBe 1
                dispatched.single().versionCode shouldBe 2
                dispatched.single().cloudCandidate shouldBe null
                dispatched.single().apkUrl shouldBe "https://repo.invalid/$pkgName-v2.apk"

                val settled = withTimeout(5_000) { model.state.first { !it.isRefreshing } }
                settled.showNoExtensionReposHint shouldBe false
            } finally {
                releaseRefresh.complete(Unit)
                disposeAndJoinScreenModels(holderKey)
            }
        }

    @Test
    fun `anime installAllSyncedExtensions waits for in-flight repo refresh and installs repo v2 over cloud v1`() =
        runBlocking<Unit> {
            val holderKey = "anime-refresh-race-${UUID.randomUUID()}"
            val pkgName = "sync.race.anime"
            val cloudCandidateV1 = candidate(pkgName, Stack.ANIME)
            ExtensionSyncRegistry.replace(listOf(cloudCandidateV1)) {
                error("Review and enqueue must not download APKs in unit test")
            }
            val cloudV1 = availableAnime(
                pkgName = pkgName,
                versionName = "1.0.0",
                versionCode = 1,
                cloudCandidate = cloudCandidateV1,
            )
            val repoV2 = availableAnime(
                pkgName = pkgName,
                versionName = "2.0.0",
                versionCode = 2,
                apkUrl = "https://repo.invalid/$pkgName-v2.apk",
                repoUrl = "https://repo.invalid",
            )

            val availableFlow = MutableStateFlow(listOf(cloudV1))
            val refreshStarted = CompletableDeferred<Unit>()
            val releaseRefresh = CompletableDeferred<Unit>()
            val installed = MutableStateFlow<List<AnimeExtension.Available>>(emptyList())

            val manager = mockk<AnimeExtensionManager> {
                coEvery { awaitInitialized() } returns Unit
                coEvery { findAvailableExtensions() } coAnswers {
                    refreshStarted.complete(Unit)
                    releaseRefresh.await()
                    availableFlow.value = listOf(repoV2)
                }
                every { installedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { untrustedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { availableExtensionsFlow } returns availableFlow
                every { installExtension(any()) } answers {
                    val ext = firstArg<AnimeExtension.Available>()
                    installed.update { it + ext }
                    flow { emit(InstallStep.Installed) }
                }
            }
            val preferences = sourcePreferences()
            val model = ScreenModelStore.getOrPut(holderKey, "anime") {
                AnimeExtensionsScreenModel(
                    preferences = preferences,
                    basePreferences = basePreferences(),
                    extensionManager = manager,
                    getExtensions = GetAnimeExtensionsByType(preferences, manager),
                    fromSyncOnly = true,
                    context = mockk<Application>(relaxed = true),
                    getExtensionStoreCount = animeRepoCount(1),
                )
            }

            try {
                withTimeout(5_000) { refreshStarted.await() }
                val loadingReposState = withTimeout(5_000) { model.state.first { !it.isLoading } }
                loadingReposState.isRefreshing shouldBe true

                model.installAllSyncedExtensions()
                model.installAllSyncedExtensions()
                installed.value shouldBe emptyList()

                releaseRefresh.complete(Unit)

                val dispatched = withTimeout(5_000) { installed.first { it.isNotEmpty() } }
                dispatched.size shouldBe 1
                dispatched.single().versionCode shouldBe 2
                dispatched.single().cloudCandidate shouldBe null
                dispatched.single().apkUrl shouldBe "https://repo.invalid/$pkgName-v2.apk"

                val settled = withTimeout(5_000) { model.state.first { !it.isRefreshing } }
                settled.showNoExtensionReposHint shouldBe false
            } finally {
                releaseRefresh.complete(Unit)
                disposeAndJoinScreenModels(holderKey)
            }
        }

    @Test
    fun `provenance metadata distinguishes repo winner from cloud winner and no-repo hint reflects repo count`() =
        runBlocking<Unit> {
            val mangaRepoItem = MangaExtensionUiModel.Item(
                extension = availableManga(
                    pkgName = "sync.provenance.manga.repo",
                    versionName = "2.0.0",
                    versionCode = 2,
                    apkUrl = "https://repo.invalid/manga.apk",
                    repoUrl = "https://repo.invalid",
                ),
                installStep = InstallStep.Idle,
            )
            val mangaCloudItem = MangaExtensionUiModel.Item(
                extension = availableManga(
                    pkgName = "sync.provenance.manga.cloud",
                    cloudCandidate = candidate("sync.provenance.manga.cloud", Stack.MANGA),
                ),
                installStep = InstallStep.Idle,
            )
            val mangaUnavailableItem = MangaExtensionUiModel.Item(
                extension = availableManga(pkgName = "sync.provenance.manga.missing"),
                installStep = InstallStep.Idle,
            )
            val animeRepoItem = AnimeExtensionUiModel.Item(
                extension = availableAnime(
                    pkgName = "sync.provenance.anime.repo",
                    versionName = "2.0.0",
                    versionCode = 2,
                    apkUrl = "https://repo.invalid/anime.apk",
                    repoUrl = "https://repo.invalid",
                ),
                installStep = InstallStep.Idle,
            )
            val animeCloudItem = AnimeExtensionUiModel.Item(
                extension = availableAnime(
                    pkgName = "sync.provenance.anime.cloud",
                    cloudCandidate = candidate("sync.provenance.anime.cloud", Stack.ANIME),
                ),
                installStep = InstallStep.Idle,
            )
            val animeUnavailableItem = AnimeExtensionUiModel.Item(
                extension = availableAnime(pkgName = "sync.provenance.anime.missing"),
                installStep = InstallStep.Idle,
            )

            val mangaInstalledItem = MangaExtensionUiModel.Item(
                extension = installedManga("sync.installed"),
                installStep = InstallStep.Idle,
            )
            val animeInstalledItem = AnimeExtensionUiModel.Item(
                extension = installedAnime("sync.installed"),
                installStep = InstallStep.Idle,
            )

            mangaRepoItem.syncedInstallSource shouldBe MangaExtensionUiModel.InstallSource.Repository
            mangaRepoItem.syncedInstallSource?.labelRes shouldBe AYMR.strings.ext_sync_source_repo
            mangaCloudItem.syncedInstallSource shouldBe MangaExtensionUiModel.InstallSource.Account
            mangaCloudItem.syncedInstallSource?.labelRes shouldBe AYMR.strings.ext_sync_source_account
            mangaUnavailableItem.syncedInstallSource shouldBe null
            mangaInstalledItem.syncedInstallSource shouldBe null

            animeRepoItem.syncedInstallSource shouldBe AnimeExtensionUiModel.InstallSource.Repository
            animeRepoItem.syncedInstallSource?.labelRes shouldBe AYMR.strings.ext_sync_source_repo
            animeCloudItem.syncedInstallSource shouldBe AnimeExtensionUiModel.InstallSource.Account
            animeCloudItem.syncedInstallSource?.labelRes shouldBe AYMR.strings.ext_sync_source_account
            animeUnavailableItem.syncedInstallSource shouldBe null
            animeInstalledItem.syncedInstallSource shouldBe null

            val mangaHolder = "manga-no-repos-${UUID.randomUUID()}"
            val animeHolder = "anime-no-repos-${UUID.randomUUID()}"
            val mangaManager = mockk<MangaExtensionManager> {
                coEvery { awaitInitialized() } returns Unit
                coEvery { findAvailableExtensions() } returns Unit
                every { installedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { untrustedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { availableExtensionsFlow } returns MutableStateFlow(emptyList())
            }
            val animeManager = mockk<AnimeExtensionManager> {
                coEvery { awaitInitialized() } returns Unit
                coEvery { findAvailableExtensions() } returns Unit
                every { installedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { untrustedExtensionsFlow } returns MutableStateFlow(emptyList())
                every { availableExtensionsFlow } returns MutableStateFlow(emptyList())
            }
            val preferences = sourcePreferences()
            val mangaRepoCountFlow = MutableStateFlow(0)
            val animeRepoCountFlow = MutableStateFlow(0)
            val mangaModel = ScreenModelStore.getOrPut(mangaHolder, "manga") {
                MangaExtensionsScreenModel(
                    preferences = preferences,
                    basePreferences = basePreferences(),
                    extensionManager = mangaManager,
                    getExtensions = GetMangaExtensionsByType(preferences, mangaManager),
                    fromSyncOnly = true,
                    context = mockk<Application>(relaxed = true),
                    getExtensionStoreCount = mockk { every { subscribe() } returns mangaRepoCountFlow },
                )
            }
            val animeModel = ScreenModelStore.getOrPut(animeHolder, "anime") {
                AnimeExtensionsScreenModel(
                    preferences = preferences,
                    basePreferences = basePreferences(),
                    extensionManager = animeManager,
                    getExtensions = GetAnimeExtensionsByType(preferences, animeManager),
                    fromSyncOnly = true,
                    context = mockk<Application>(relaxed = true),
                    getExtensionStoreCount = mockk { every { subscribe() } returns animeRepoCountFlow },
                )
            }

            try {
                val mangaNoRepos = withTimeout(5_000) {
                    mangaModel.state.first { !it.isLoading && !it.isRefreshing && it.repoCount == 0 }
                }
                val animeNoRepos = withTimeout(5_000) {
                    animeModel.state.first { !it.isLoading && !it.isRefreshing && it.repoCount == 0 }
                }
                mangaNoRepos.showNoExtensionReposHint shouldBe true
                animeNoRepos.showNoExtensionReposHint shouldBe true

                mangaRepoCountFlow.value = 1
                animeRepoCountFlow.value = 1

                val mangaWithRepo = withTimeout(5_000) {
                    mangaModel.state.first { it.repoCount == 1 && !it.isRefreshing }
                }
                val animeWithRepo = withTimeout(5_000) {
                    animeModel.state.first { it.repoCount == 1 && !it.isRefreshing }
                }
                mangaWithRepo.showNoExtensionReposHint shouldBe false
                animeWithRepo.showNoExtensionReposHint shouldBe false
            } finally {
                disposeAndJoinScreenModels(mangaHolder)
                disposeAndJoinScreenModels(animeHolder)
            }
        }

    private fun sourcePreferences() = mockk<SourcePreferences> {
        every { enabledLanguages().changes() } returns MutableStateFlow(setOf("en"))
        every { showNsfwSource().changes() } returns MutableStateFlow(false)
        every { mangaExtensionUpdatesCount().changes() } returns MutableStateFlow(0)
        every { animeExtensionUpdatesCount().changes() } returns MutableStateFlow(0)
    }

    private fun basePreferences() = mockk<BasePreferences> {
        every { extensionInstaller().changes() } returns MutableStateFlow(
            BasePreferences.ExtensionInstaller.PACKAGEINSTALLER,
        )
    }

    private fun mangaRepoCount(count: Int = 1) = mockk<GetMangaExtensionStoreCount> {
        every { subscribe() } returns MutableStateFlow(count)
    }

    private fun animeRepoCount(count: Int = 1) = mockk<GetAnimeExtensionStoreCount> {
        every { subscribe() } returns MutableStateFlow(count)
    }

    private fun candidate(pkgName: String, stack: Stack) = CloudExtensionCandidate(
        artifactId = "artifact-$pkgName",
        packageName = pkgName,
        versionCode = 1,
        versionName = "1.0.0",
        name = pkgName,
        libVersion = if (stack == Stack.ANIME) 12.0 else 1.6,
        lang = "en",
        isNsfw = false,
        stacks = setOf(stack),
        signatureHashes = setOf("signer"),
        sha256 = "hash-$pkgName",
        size = 1024,
        permissionGeneration = "gen-1",
    )

    private fun availableManga(
        pkgName: String,
        versionName: String = "1.0.0",
        versionCode: Long = 1,
        apkUrl: String = "",
        repoUrl: String = "",
        cloudCandidate: CloudExtensionCandidate? = null,
    ) = MangaExtension.Available(
        name = pkgName,
        pkgName = pkgName,
        versionName = versionName,
        versionCode = versionCode,
        libVersion = 1.6,
        lang = "en",
        isNsfw = false,
        sources = listOf(
            MangaExtension.Available.MangaSource(
                id = pkgName.hashCode().toLong(),
                lang = "en",
                name = pkgName,
                baseUrl = "https://fixture.invalid",
            ),
        ),
        apkUrl = apkUrl,
        iconUrl = "",
        repoUrl = repoUrl,
        repoSigningKey = "signer",
        cloudCandidate = cloudCandidate,
    )

    private fun availableAnime(
        pkgName: String,
        versionName: String = "1.0.0",
        versionCode: Long = 1,
        apkUrl: String = "",
        repoUrl: String = "",
        cloudCandidate: CloudExtensionCandidate? = null,
    ) = AnimeExtension.Available(
        name = pkgName,
        pkgName = pkgName,
        versionName = versionName,
        versionCode = versionCode,
        libVersion = 12.0,
        lang = "en",
        isNsfw = false,
        isTorrent = false,
        sources = listOf(
            AnimeExtension.Available.AnimeSource(
                id = pkgName.hashCode().toLong(),
                lang = "en",
                name = pkgName,
                baseUrl = "https://fixture.invalid",
            ),
        ),
        apkUrl = apkUrl,
        iconUrl = "",
        repoUrl = repoUrl,
        repoSigningKey = "signer",
        cloudCandidate = cloudCandidate,
    )

    private fun installedManga(pkgName: String) = MangaExtension.Installed(
        name = pkgName,
        pkgName = pkgName,
        versionName = "1.0.0",
        versionCode = 1,
        libVersion = 1.6,
        lang = "en",
        isNsfw = false,
        pkgFactory = null,
        sources = emptyList(),
        icon = null,
        isShared = true,
    )

    private fun installedAnime(pkgName: String) = AnimeExtension.Installed(
        name = pkgName,
        pkgName = pkgName,
        versionName = "1.0.0",
        versionCode = 1,
        libVersion = 12.0,
        lang = "en",
        isNsfw = false,
        isTorrent = false,
        pkgFactory = null,
        sources = emptyList(),
        icon = null,
        isShared = true,
    )

    private fun untrustedManga(pkgName: String) = MangaExtension.Untrusted(
        name = pkgName,
        pkgName = pkgName,
        versionName = "1.0.0",
        versionCode = 1,
        libVersion = 1.6,
        signatureHash = "untrusted",
    )

    private fun untrustedAnime(pkgName: String) = AnimeExtension.Untrusted(
        name = pkgName,
        pkgName = pkgName,
        versionName = "1.0.0",
        versionCode = 1,
        libVersion = 12.0,
        signatureHash = "untrusted",
    )
}
