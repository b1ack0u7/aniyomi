package eu.kanade.domain.sync

import android.os.SystemClock
import android.util.AtomicFile
import aniyomi.data.sync.causal.AnimeSyncRepository
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.RemoteLibraryMaterialization
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import io.kotest.matchers.shouldBe
import io.mockk.EqMatcher
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.Preference
import tachiyomi.data.AnimeUpdateStrategyColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.FetchTypeColumnAdapter
import tachiyomi.data.MangaUpdateStrategyColumnAdapter
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.handlers.anime.AndroidAnimeDatabaseHandler
import tachiyomi.data.handlers.manga.AndroidMangaDatabaseHandler
import tachiyomi.mi.data.AnimeDatabase
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.concurrent.Executors
import data.Chapter as SqlChapter
import data.History as SqlHistory
import data.Manga as SqlManga
import dataanime.Anime as SqlAnime
import dataanime.Anime_history as SqlAnimeHistory

class LibrarySyncRemoteMaterializationTest {
    @Test
    fun `a completed empty delivery does not suppress materialization of later remote titles`() = runBlocking<Unit> {
        val repository = mockk<SyncPersistence>()
        coEvery { repository.prepareReviewedBackupProjection(any(), any()) } returns true
        coEvery { repository.materializeRemoteLibrary(any(), any()) } returnsMany listOf(
            RemoteLibraryMaterialization(0, complete = true),
            RemoteLibraryMaterialization(2, complete = true),
        )
        val progress = mutableListOf<Int>()
        materializeReceivedLibrary(repository, LibrarySyncPass(0, true), true, false, { true }, progress::add)
            ?.complete shouldBe true
        materializeReceivedLibrary(repository, LibrarySyncPass(671, true), true, false, { true }, progress::add)
            ?.applied shouldBe 2
        progress shouldBe listOf(2)
        coVerify(exactly = 2) { repository.materializeRemoteLibrary(32, any()) }
    }

    @Test
    fun `partial batches continue but collisions and protected pending never become complete`() = runBlocking<Unit> {
        val repository = mockk<SyncPersistence>()
        coEvery { repository.prepareReviewedBackupProjection(any(), any()) } returns true
        coEvery { repository.materializeRemoteLibrary(any(), any()) } returnsMany listOf(
            RemoteLibraryMaterialization(32, complete = false),
            RemoteLibraryMaterialization(1, complete = false, requiresReview = true),
            RemoteLibraryMaterialization(0, complete = false),
        )
        val progress = mutableListOf<Int>()
        val review = materializeReceivedLibrary(
            repository,
            LibrarySyncPass(100, true),
            true,
            false,
            { true },
            progress::add,
        )
        review shouldBe RemoteLibraryMaterialization(33, complete = false, requiresReview = true)
        progress shouldBe listOf(32, 33)
        materializeReceivedLibrary(repository, LibrarySyncPass(100, true), true, false, { true }) {}
            ?.complete shouldBe false
        coVerify(exactly = 3) { repository.materializeRemoteLibrary(32, any()) }
    }

    @Test
    fun `unapproved changed epoch and incomplete deliveries cannot materialize library rows`() = runBlocking<Unit> {
        val repository = mockk<SyncPersistence>()
        for ((approved, epochChanged, caughtUp) in listOf(
            Triple(false, false, true),
            Triple(true, true, true),
            Triple(true, false, false),
        )) {
            materializeReceivedLibrary(
                repository,
                LibrarySyncPass(100, caughtUp),
                approved,
                epochChanged,
                { true },
            ) {} shouldBe null
        }
        coVerify(exactly = 0) { repository.materializeRemoteLibrary(any(), any()) }
    }

    @Test
    fun `expired privacy or owner authority stops work before a completed cut is accepted`() = runBlocking<Unit> {
        val repository = mockk<SyncPersistence>()
        coEvery { repository.prepareReviewedBackupProjection(any(), any()) } returns true
        var current = true
        coEvery { repository.materializeRemoteLibrary(any(), any()) } answers {
            current = false
            RemoteLibraryMaterialization(1, complete = true)
        }
        runCatching {
            materializeReceivedLibrary(repository, LibrarySyncPass(1, true), true, false, { current }) {}
        }.isFailure shouldBe true
    }

    @Test
    fun `editionsCreated accumulates independently of item-only bindings across batches`() = runBlocking<Unit> {
        val repository = mockk<SyncPersistence>()
        coEvery { repository.prepareReviewedBackupProjection(any(), any()) } returns true
        coEvery { repository.materializeRemoteLibrary(any(), any()) } returnsMany listOf(
            RemoteLibraryMaterialization(applied = 32, complete = false, editionsCreated = 2),
            RemoteLibraryMaterialization(applied = 10, complete = true, editionsCreated = 0),
        )
        val combined = materializeReceivedLibrary(
            repository,
            LibrarySyncPass(42, true),
            incorporated = true,
            epochChanged = false,
            isCurrent = { true },
        ) {}
        combined shouldBe RemoteLibraryMaterialization(applied = 42, complete = true, editionsCreated = 2)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `offline startup materializes already-delivered remote titles without requiring network`(
        targetStack: Stack,
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val mangaDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val animeDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(mangaDriver)
        AnimeDatabase.Schema.create(animeDriver)
        val mangaDb = Database(
            mangaDriver,
            chapterAdapter = SqlChapter.Adapter(MemoColumnAdapter),
            historyAdapter = SqlHistory.Adapter(DateColumnAdapter),
            mangaAdapter = SqlManga.Adapter(
                StringListColumnAdapter,
                MangaUpdateStrategyColumnAdapter,
                MemoColumnAdapter,
            ),
        )
        val animeDb = AnimeDatabase(
            animeDriver,
            anime_historyAdapter = SqlAnimeHistory.Adapter(DateColumnAdapter),
            animeAdapter = SqlAnime.Adapter(
                StringListColumnAdapter,
                AnimeUpdateStrategyColumnAdapter,
                FetchTypeColumnAdapter,
            ),
        )
        val mangaDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val animeDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val mangaHandler = AndroidMangaDatabaseHandler(mangaDb, mangaDriver, mangaDispatcher, mangaDispatcher)
        val animeHandler = AndroidAnimeDatabaseHandler(animeDb, animeDriver, animeDispatcher, animeDispatcher)
        val targetScope = SyncScope("col-1", "epoch-1", "dev-${targetStack.name}")
        val repo = when (targetStack) {
            Stack.MANGA -> MangaSyncRepository(mangaHandler, targetScope, controlAccountId = "acct-1")
            Stack.ANIME -> AnimeSyncRepository(animeHandler, targetScope, controlAccountId = "acct-1")
        }
        repo.activateDelivery(
            SyncDeliveryCut(
                snapshotId = "snap-0",
                manifestHash = "a".repeat(64),
                baseline = 0L,
                through = 0L,
                snapshot = emptyList(),
                snapshotControls = emptyList(),
                replay = emptyList(),
            ),
        ) { true }
        val preview = repo.previewLocalIncorporation { true }
        var job = repo.startLocalIncorporation(preview) { true }
        while (job.status == LocalIncorporationStatus.RUNNING) {
            job = repo.resumeLocalIncorporation(job.jobId, batchSize = 32) { true }
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE

        // Deliver a remote favorite title into SQLite without calling materializeRemoteLibrary (simulating crash).
        val edition = EditionKey("col-1", targetStack, 1L, "/remote-title")
        val op1 = StoredOperation.create(
            Operation(
                collectionId = "col-1",
                stack = targetStack,
                dataEpoch = "epoch-1",
                deviceId = "peer",
                sequence = 1L,
                operationId = "op-declare",
                payload = DeclareEdition(edition, "Remote Title", "Source"),
                context = emptyMap(),
                origin = Origin.LOCAL_PUBLIC,
            ),
        )
        val op2 = StoredOperation.create(
            Operation(
                collectionId = "col-1",
                stack = targetStack,
                dataEpoch = "epoch-1",
                deviceId = "peer",
                sequence = 2L,
                operationId = "op-fav",
                payload = SetFavorite(edition.id, true),
                context = mapOf("peer" to 1L),
                origin = Origin.LOCAL_PUBLIC,
            ),
        )
        repo.applyDelivery(
            0L,
            2L,
            listOf(
                SyncDeliveryRecord(1L, op1, op1.hash),
                SyncDeliveryRecord(2L, op2, op2.hash),
            ),
        ) { true }

        val profileFile = File(tempDir, "library-sync-profile")
        val disabledFile = File(tempDir, "library-sync-disabled")
        profileFile.writeBytes(
            LibrarySyncProfile(
                owner = librarySyncOwner("acct-1", "col-1"),
                enabled = true,
                accountId = "acct-1",
                stacks = mapOf(targetStack to targetScope),
            ).encode(),
        )
        mockkConstructor(AtomicFile::class)
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000L }
        val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            fun stubAtomicFile(file: File) {
                every { constructedWith<AtomicFile>(EqMatcher(file)).baseFile } returns file
                every { constructedWith<AtomicFile>(EqMatcher(file)).readFully() } answers {
                    if (!file.exists()) throw FileNotFoundException(file.path)
                    file.readBytes()
                }
                every { constructedWith<AtomicFile>(EqMatcher(file)).startWrite() } answers {
                    FileOutputStream(file)
                }
                every { constructedWith<AtomicFile>(EqMatcher(file)).finishWrite(any()) } answers {
                    firstArg<FileOutputStream>().close()
                }
                every { constructedWith<AtomicFile>(EqMatcher(file)).failWrite(any()) } answers {
                    runCatching { firstArg<FileOutputStream>().close() }
                }
                every { constructedWith<AtomicFile>(EqMatcher(file)).delete() } answers {
                    file.delete()
                    Unit
                }
            }
            stubAtomicFile(profileFile)
            stubAtomicFile(disabledFile)

            val incognitoPref = mockk<Preference<Boolean>> {
                every { get() } returns false
                every { changes() } returns MutableStateFlow(false)
            }
            val emptySetPref = mockk<Preference<Set<String>>> {
                every { get() } returns emptySet()
                every { changes() } returns MutableStateFlow(emptySet())
            }
            val basePrefs = mockk<BasePreferences> { every { incognitoMode() } returns incognitoPref }
            val sourcePrefs = mockk<SourcePreferences> {
                every { incognitoMangaExtensions() } returns emptySetPref
                every { incognitoAnimeExtensions() } returns emptySetPref
            }

            val materialized = CompletableDeferred<Stack>()
            val runtime = LibrarySyncRuntime(
                scope = runtimeScope,
                manga = mangaHandler,
                anime = animeHandler,
                preferences = basePrefs,
                sources = sourcePrefs,
                noBackupDirectory = tempDir,
                isForeground = { true },
                isOnline = { false },
                onRemoteMaterialized = { stack -> materialized.complete(stack) },
            )

            val readyState = withTimeout(5_000) { runtime.state.first { it.ready } }
            readyState.profileReadFailed shouldBe false
            readyState.enabled shouldBe true
            readyState.capturingOffline shouldBe true
            withTimeout(10_000) { materialized.await() } shouldBe targetStack
            val title = when (targetStack) {
                Stack.MANGA -> mangaHandler.awaitOneOrNull {
                    mangaQueries.getMangaByUrlAndSource("/remote-title", 1L)
                }?.remote_title
                Stack.ANIME -> animeHandler.awaitOneOrNull {
                    animeQueries.getAnimeByUrlAndSource("/remote-title", 1L)
                }?.remote_title
            }
            title shouldBe "Remote Title"
        } finally {
            runtimeScope.cancel()
            ContentSessions.provider = null
            unmockkStatic(SystemClock::class)
            unmockkConstructor(AtomicFile::class)
            mangaDispatcher.close()
            animeDispatcher.close()
            mangaDriver.close()
            animeDriver.close()
        }
    }
}
