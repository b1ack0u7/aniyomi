package eu.kanade.domain.sync

import android.os.SystemClock
import android.util.AtomicFile
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.CatalogProjectionChanges
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StackConflictSummary
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupService
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsConflict
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsResolution
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import data.Chapter as SqlChapter
import data.History as SqlHistory
import data.Manga as SqlManga
import dataanime.Anime as SqlAnime
import dataanime.Anime_history as SqlAnimeHistory

class LibrarySyncConflictSummaryReactiveTest {
    @Test
    fun `remote delivery conflict and local resolution refresh conflictSummary reactively alongside settings conflicts`(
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

        val backingFiles = Collections.synchronizedMap(IdentityHashMap<AtomicFile, File>())
        val profileFileOnDisk = File(tempDir, "library-sync-profile")
        val disabledFileOnDisk = File(tempDir, "library-sync-disabled")
        var constructedCount = 0
        mockkConstructor(AtomicFile::class)
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000L }
        val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            fun fileFor(instance: AtomicFile): File = backingFiles.computeIfAbsent(instance) {
                if (constructedCount++ == 0) profileFileOnDisk else disabledFileOnDisk
            }
            every { anyConstructed<AtomicFile>().baseFile } answers { fileFor(self as AtomicFile) }
            every { anyConstructed<AtomicFile>().readFully() } answers {
                val f = fileFor(self as AtomicFile)
                if (!f.exists()) throw FileNotFoundException(f.path)
                f.readBytes()
            }
            every { anyConstructed<AtomicFile>().startWrite() } answers {
                val f = fileFor(self as AtomicFile)
                f.parentFile?.mkdirs()
                FileOutputStream(f)
            }
            every { anyConstructed<AtomicFile>().finishWrite(any()) } answers {
                firstArg<FileOutputStream>().close()
            }
            every { anyConstructed<AtomicFile>().failWrite(any()) } answers {
                runCatching { firstArg<FileOutputStream>().close() }
            }
            every { anyConstructed<AtomicFile>().delete() } answers {
                fileFor(self as AtomicFile).delete()
                Unit
            }

            val incognitoFlow = MutableStateFlow(false)
            val emptySetFlow = MutableStateFlow(emptySet<String>())
            val incognitoPref = mockk<Preference<Boolean>> {
                every { get() } returns false
                every { changes() } returns incognitoFlow
            }
            val emptySetPref = mockk<Preference<Set<String>>> {
                every { get() } returns emptySet()
                every { changes() } returns emptySetFlow
            }
            val basePrefs = mockk<BasePreferences> { every { incognitoMode() } returns incognitoPref }
            val sourcePrefs = mockk<SourcePreferences> {
                every { incognitoMangaExtensions() } returns emptySetPref
                every { incognitoAnimeExtensions() } returns emptySetPref
            }

            val collection = "col-conflict-summary"
            val epoch = "epoch-1"
            val mangaScope = SyncScope(collection, epoch, "writer-manga")
            val animeScope = SyncScope(collection, epoch, "writer-anime")

            val cloudBackupService = mockk<CloudBackupService> {
                coEvery { syncSettings(any(), any()) } answers {
                    if (secondArg<CloudSettingsResolution?>() == null) {
                        CloudSettingsSyncStatus(
                            conflicts = listOf(CloudSettingsConflict("tok-1", "theme", "dark", "light")),
                            checked = true,
                        )
                    } else {
                        CloudSettingsSyncStatus(
                            conflicts = emptyList(),
                            checked = true,
                        )
                    }
                }
            }

            val connection = object : LibrarySyncConnection {
                override val accountId = "acct-1"
                override val collectionId = collection
                override val receiptVerifier = PrivacyReceiptVerifier.Reject
                override fun isCurrent() = true
                override fun cloudBackup(runtime: LibrarySyncRuntime) = cloudBackupService
                override suspend fun open(stack: Stack, isCurrent: () -> Boolean): LibrarySyncStream {
                    val scope = if (stack == Stack.MANGA) mangaScope else animeScope
                    return object : LibrarySyncStream {
                        override val scope = scope
                        override suspend fun sync(
                            repository: SyncDeliveryPersistence,
                            publish: Boolean,
                            isCurrent: () -> Boolean,
                        ): LibrarySyncPass {
                            if (repository.deliveryRevision(isCurrent) == null) {
                                repository.activateDelivery(
                                    SyncDeliveryCut(
                                        snapshotId = "snap-${stack.name}",
                                        manifestHash = "a".repeat(64),
                                        baseline = 0L,
                                        through = 0L,
                                        snapshot = emptyList(),
                                        snapshotControls = emptyList(),
                                        replay = emptyList(),
                                    ),
                                    isCurrent,
                                )
                            }
                            if (publish) {
                                val pending = repository.nextPublications(64, Int.MAX_VALUE, isCurrent)
                                if (pending.isNotEmpty()) {
                                    repository.confirmPublications(pending.map { it to byteArrayOf(1) }, isCurrent)
                                }
                            }
                            return LibrarySyncPass(
                                appliedRevision = repository.deliveryRevision(isCurrent) ?: 0L,
                                caughtUp = true,
                            )
                        }
                    }
                }
            }

            val runtime = LibrarySyncRuntime(
                scope = runtimeScope,
                manga = mangaHandler,
                anime = animeHandler,
                preferences = basePrefs,
                sources = sourcePrefs,
                noBackupDirectory = tempDir,
                isForeground = { true },
            )
            runtime.connect(connection)
            withTimeout(5_000) { runtime.state.first { it.ready && it.authenticated } }
            runtime.enable(enabled = true, recoverEmptyDevice = true)
            withTimeout(10_000) {
                runtime.state.first {
                    it.enabled &&
                        it.stacks.values.all { status -> status == LibrarySyncStatus.CURRENT } &&
                        it.conflictSummary.settingsConflictCount == 1
                }
            }
            runtime.state.value.conflictSummary.manga.totalConflicts shouldBe 0
            runtime.state.value.conflictSummary.totalConflicts shouldBe 1

            // Now deliver concurrent remote operations directly via MangaSyncRepository (no next_sequence change).
            val mangaRepo = MangaSyncRepository(mangaHandler, mangaScope, controlAccountId = "acct-1")
            val edition = EditionKey(collection, Stack.MANGA, 1L, "/manga-1")
            val item = ItemKey(edition.id, "/ch-1")
            val editionCycle = ProgressCycles.editionRoot(collection, Stack.MANGA, edition.id)
            val cycle = CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, item.id))
            val remoteRecords = listOf(
                StoredOperation.create(
                    Operation(
                        collectionId = collection,
                        stack = Stack.MANGA,
                        dataEpoch = epoch,
                        deviceId = "peer-a",
                        sequence = 1L,
                        operationId = "op-ed",
                        context = emptyMap(),
                        basis = emptySet(),
                        origin = Origin.LOCAL_PUBLIC,
                        payload = DeclareEdition(edition, "Manga One", "Source"),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        collectionId = collection,
                        stack = Stack.MANGA,
                        dataEpoch = epoch,
                        deviceId = "peer-a",
                        sequence = 2L,
                        operationId = "op-item",
                        context = mapOf("peer-a" to 1L),
                        basis = emptySet(),
                        origin = Origin.LOCAL_PUBLIC,
                        payload = DeclareItem(item, "Chapter 1"),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        collectionId = collection,
                        stack = Stack.MANGA,
                        dataEpoch = epoch,
                        deviceId = "peer-a",
                        sequence = 3L,
                        operationId = "op-comp-a",
                        context = mapOf("peer-a" to 2L),
                        basis = emptySet(),
                        origin = Origin.LOCAL_PUBLIC,
                        payload = SetCompletion(edition.id, item.id, cycle, value = true, manual = true),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        collectionId = collection,
                        stack = Stack.MANGA,
                        dataEpoch = epoch,
                        deviceId = "peer-b",
                        sequence = 1L,
                        operationId = "op-comp-b",
                        context = mapOf("peer-a" to 2L),
                        basis = emptySet(),
                        origin = Origin.LOCAL_PUBLIC,
                        payload = SetCompletion(edition.id, item.id, cycle, value = false, manual = true),
                    ),
                ),
            ).mapIndexed { index, stored ->
                SyncDeliveryRecord(revision = (index + 1).toLong(), stored = stored)
            }

            mangaRepo.applyServerDelivery(0L, remoteRecords.size.toLong(), remoteRecords, emptyList()) { true }

            val withConflict = withTimeout(5_000) {
                runtime.state.first { it.conflictSummary.manga.contentConflictCount == 1 }
            }
            withConflict.conflictSummary.manga.contentConflicts.single().titleName shouldBe "Manga One"
            withConflict.conflictSummary.totalConflicts shouldBe 2

            // Resolve the causal conflict locally and verify conflictSummary drops back down reactively.
            val field = FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle)
            val register = mangaRepo.state().registers.getValue(field)
            val conflictId = requireNotNull(register.conflictId)
            mangaRepo.author(
                ResolveConflict(field, conflictId, Value.BooleanValue(true)),
                basis = register.candidates.flatMap { it.provenance }.toSet(),
            )
            val resolvedLocally = mangaRepo.conflictSummary { true }
            resolvedLocally.contentConflictCount shouldBe 0
            val cleared = kotlinx.coroutines.withTimeoutOrNull(5_000) {
                runtime.state.first { it.conflictSummary.manga.contentConflictCount == 0 }
            }
            if (cleared == null) {
                val actualState = runtime.state.value.conflictSummary
                val actualRepo = mangaRepo.conflictSummary { true }
                val runtimeSummary = runtime.conflictSummary(Stack.MANGA)
                error(
                    "Timed out waiting for conflictSummary=0; state=$actualState, " +
                        "repo=$actualRepo, runtimeSummary=$runtimeSummary",
                )
            }

            // Resolve the settings conflict and verify totalConflicts reaches 0.
            runtime.resolveSettings(
                CloudSettingsResolution(
                    "tok-1",
                    eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice.KEEP_DEVICE,
                ),
            )
            withTimeout(5_000) {
                runtime.state.first { !it.conflictSummary.hasConflicts }
            }
        } finally {
            runtimeScope.coroutineContext[Job]?.cancelAndJoin()
            ContentSessions.provider = null
            unmockkStatic(SystemClock::class)
            unmockkConstructor(AtomicFile::class)
            mangaDriver.close()
            animeDriver.close()
            mangaDispatcher.close()
            animeDispatcher.close()
        }
    }

    @Test
    fun `per-stack conflict refresh skips sibling and preserves valid summary across transient errors`(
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

        val backingFiles = Collections.synchronizedMap(IdentityHashMap<AtomicFile, File>())
        val profileFileOnDisk = File(tempDir, "library-sync-profile")
        val disabledFileOnDisk = File(tempDir, "library-sync-disabled")
        var constructedCount = 0
        mockkConstructor(AtomicFile::class)
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000L }
        val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            fun fileFor(instance: AtomicFile): File = backingFiles.computeIfAbsent(instance) {
                if (constructedCount++ == 0) profileFileOnDisk else disabledFileOnDisk
            }
            every { anyConstructed<AtomicFile>().baseFile } answers { fileFor(self as AtomicFile) }
            every { anyConstructed<AtomicFile>().readFully() } answers {
                val f = fileFor(self as AtomicFile)
                if (!f.exists()) throw FileNotFoundException(f.path)
                f.readBytes()
            }
            every { anyConstructed<AtomicFile>().startWrite() } answers {
                val f = fileFor(self as AtomicFile)
                f.parentFile?.mkdirs()
                FileOutputStream(f)
            }
            every { anyConstructed<AtomicFile>().finishWrite(any()) } answers {
                firstArg<FileOutputStream>().close()
            }
            every { anyConstructed<AtomicFile>().failWrite(any()) } answers {
                runCatching { firstArg<FileOutputStream>().close() }
            }
            every { anyConstructed<AtomicFile>().delete() } answers {
                fileFor(self as AtomicFile).delete()
                Unit
            }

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
            val collection = "col-conflict-isolation"
            val epoch = "epoch-1"
            val mangaScope = SyncScope(collection, epoch, "writer-manga")
            val animeScope = SyncScope(collection, epoch, "writer-anime")
            val connection = object : LibrarySyncConnection {
                override val accountId = "acct-1"
                override val collectionId = collection
                override val receiptVerifier = PrivacyReceiptVerifier.Reject
                override fun isCurrent() = true
                override suspend fun open(stack: Stack, isCurrent: () -> Boolean): LibrarySyncStream {
                    val scope = if (stack == Stack.MANGA) mangaScope else animeScope
                    return object : LibrarySyncStream {
                        override val scope = scope
                        override suspend fun sync(
                            repository: SyncDeliveryPersistence,
                            publish: Boolean,
                            isCurrent: () -> Boolean,
                        ): LibrarySyncPass {
                            if (repository.deliveryRevision(isCurrent) == null) {
                                repository.activateDelivery(
                                    SyncDeliveryCut(
                                        snapshotId = "snap-${stack.name}",
                                        manifestHash = "b".repeat(64),
                                        baseline = 0L,
                                        through = 0L,
                                        snapshot = emptyList(),
                                        snapshotControls = emptyList(),
                                        replay = emptyList(),
                                    ),
                                    isCurrent,
                                )
                            }
                            return LibrarySyncPass(appliedRevision = 0L, caughtUp = true)
                        }
                    }
                }
            }
            val runtime = LibrarySyncRuntime(
                scope = runtimeScope,
                manga = mangaHandler,
                anime = animeHandler,
                preferences = basePrefs,
                sources = sourcePrefs,
                noBackupDirectory = tempDir,
                isForeground = { true },
            )
            runtime.connect(connection)
            withTimeout(5_000) { runtime.state.first { it.ready && it.authenticated } }
            runtime.enable(enabled = true, recoverEmptyDevice = true)
            withTimeout(10_000) {
                runtime.state.first {
                    it.enabled && it.stacks.values.all { status -> status == LibrarySyncStatus.CURRENT }
                }
            }
            // Let startup debounced conflict observers drain before installing counting delegates.
            delay(250)

            val mangaCalls = AtomicInteger(0)
            val animeCalls = AtomicInteger(0)
            val failNextManga = AtomicBoolean(false)
            val mangaSummaryCount = AtomicInteger(2)
            val mangaRefreshed = CountDownLatch(1)
            val mangaFailed = CountDownLatch(1)
            val mangaRecovered = CountDownLatch(1)
            val animeRefreshed = CountDownLatch(1)

            val field = LibrarySyncRuntime::class.java.getDeclaredField("captureRepositories").apply {
                isAccessible = true
            }

            @Suppress("UNCHECKED_CAST")
            val repos = field.get(runtime) as ConcurrentHashMap<Stack, SyncDeliveryPersistence>
            val realMangaRepo = repos.getValue(Stack.MANGA)
            val realAnimeRepo = repos.getValue(Stack.ANIME)
            repos[Stack.MANGA] = object : SyncDeliveryPersistence by realMangaRepo {
                override suspend fun conflictSummary(isCurrent: () -> Boolean): StackConflictSummary {
                    mangaCalls.incrementAndGet()
                    if (failNextManga.compareAndSet(true, false)) {
                        mangaFailed.countDown()
                        throw IllegalStateException("Conflict summary transient failure")
                    }
                    val count = mangaSummaryCount.get()
                    val summary = StackConflictSummary(
                        stack = Stack.MANGA,
                        categoryConflictCount = count,
                    )
                    if (count == 2) mangaRefreshed.countDown()
                    if (count == 3) mangaRecovered.countDown()
                    return summary
                }
            }
            repos[Stack.ANIME] = object : SyncDeliveryPersistence by realAnimeRepo {
                override suspend fun conflictSummary(isCurrent: () -> Boolean): StackConflictSummary {
                    animeCalls.incrementAndGet()
                    animeRefreshed.countDown()
                    return StackConflictSummary(stack = Stack.ANIME, categoryConflictCount = 1)
                }
            }

            // 1. Refreshing Manga ONLY must not scan Anime.
            runtime.refreshConflictSummary(Stack.MANGA)
            check(mangaRefreshed.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) {
                runtime.state.first { it.conflictSummary.manga.categoryConflictCount == 2 }
            }
            delay(100)
            (mangaCalls.get() >= 1) shouldBe true
            animeCalls.get() shouldBe 0

            // 2. Transient exception keeps actor alive and preserves previous valid Manga summary.
            failNextManga.set(true)
            runtime.refreshConflictSummary(Stack.MANGA)
            check(mangaFailed.await(5, TimeUnit.SECONDS))
            delay(100)
            runtime.state.value.conflictSummary.manga.categoryConflictCount shouldBe 2

            // 3. Subsequent Manga refresh succeeds (proving actor coroutine survived!).
            mangaSummaryCount.set(3)
            runtime.refreshConflictSummary(Stack.MANGA)
            check(mangaRecovered.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) {
                runtime.state.first { it.conflictSummary.manga.categoryConflictCount == 3 }
            }
            animeCalls.get() shouldBe 0

            // 4. Refreshing Anime ONLY scans Anime and does not re-scan Manga.
            val mangaBeforeAnime = mangaCalls.get()
            runtime.refreshConflictSummary(Stack.ANIME)
            check(animeRefreshed.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) {
                runtime.state.first { it.conflictSummary.anime.categoryConflictCount == 1 }
            }
            delay(100)
            animeCalls.get() shouldBe 1
            mangaCalls.get() shouldBe mangaBeforeAnime
        } finally {
            runtimeScope.coroutineContext[Job]?.cancelAndJoin()
            ContentSessions.provider = null
            unmockkStatic(SystemClock::class)
            unmockkConstructor(AtomicFile::class)
            mangaDriver.close()
            animeDriver.close()
            mangaDispatcher.close()
            animeDispatcher.close()
        }
    }

    @Test
    fun `startup privacy state initializes without drop(1) and per-stack projection mutexes do not block siblings`(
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

        val backingFiles = Collections.synchronizedMap(IdentityHashMap<AtomicFile, File>())
        val profileFileOnDisk = File(tempDir, "library-sync-profile")
        val disabledFileOnDisk = File(tempDir, "library-sync-disabled")
        var constructedCount = 0
        mockkConstructor(AtomicFile::class)
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000L }
        val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            fun fileFor(instance: AtomicFile): File = backingFiles.computeIfAbsent(instance) {
                if (constructedCount++ == 0) profileFileOnDisk else disabledFileOnDisk
            }
            every { anyConstructed<AtomicFile>().baseFile } answers { fileFor(self as AtomicFile) }
            every { anyConstructed<AtomicFile>().readFully() } answers {
                val f = fileFor(self as AtomicFile)
                if (!f.exists()) throw FileNotFoundException(f.path)
                f.readBytes()
            }
            every { anyConstructed<AtomicFile>().startWrite() } answers {
                val f = fileFor(self as AtomicFile)
                f.parentFile?.mkdirs()
                FileOutputStream(f)
            }
            every { anyConstructed<AtomicFile>().finishWrite(any()) } answers {
                firstArg<FileOutputStream>().close()
            }
            every { anyConstructed<AtomicFile>().failWrite(any()) } answers {
                runCatching { firstArg<FileOutputStream>().close() }
            }
            every { anyConstructed<AtomicFile>().delete() } answers {
                fileFor(self as AtomicFile).delete()
                Unit
            }

            // Start with global incognito = true to verify startup combine updates status immediately (no .drop(1)!).
            val incognitoFlow = MutableStateFlow(true)
            val emptySetFlow = MutableStateFlow(emptySet<String>())
            val incognitoPref = mockk<Preference<Boolean>> {
                every { get() } answers { incognitoFlow.value }
                every { changes() } returns incognitoFlow
            }
            val emptySetPref = mockk<Preference<Set<String>>> {
                every { get() } returns emptySet()
                every { changes() } returns emptySetFlow
            }
            val basePrefs = mockk<BasePreferences> { every { incognitoMode() } returns incognitoPref }
            val sourcePrefs = mockk<SourcePreferences> {
                every { incognitoMangaExtensions() } returns emptySetPref
                every { incognitoAnimeExtensions() } returns emptySetPref
            }

            val runtime = LibrarySyncRuntime(
                scope = runtimeScope,
                manga = mangaHandler,
                anime = animeHandler,
                preferences = basePrefs,
                sources = sourcePrefs,
                noBackupDirectory = tempDir,
                isForeground = { true },
            )
            withTimeout(5_000) {
                runtime.state.first { it.ready && it.globalIncognito }
            }

            // Verify per-stack localProjections mutexes are distinct (Manga lock never starves Anime).
            val mutexField = LibrarySyncRuntime::class.java.getDeclaredField("localProjections").apply {
                isAccessible = true
            }

            @Suppress("UNCHECKED_CAST")
            val mutexes = mutexField.get(runtime) as Map<Stack, kotlinx.coroutines.sync.Mutex>
            (mutexes.getValue(Stack.MANGA) !== mutexes.getValue(Stack.ANIME)) shouldBe true

            // Leaving incognito triggers privacy change propagation cleanly.
            val beforeCatalog = CatalogProjectionChanges.changes.value
            incognitoFlow.value = false
            withTimeout(5_000) {
                runtime.state.first { !it.globalIncognito }
            }
            withTimeout(5_000) {
                CatalogProjectionChanges.changes.first {
                    (it[Stack.MANGA] ?: 0L) > (beforeCatalog[Stack.MANGA] ?: 0L) &&
                        (it[Stack.ANIME] ?: 0L) > (beforeCatalog[Stack.ANIME] ?: 0L)
                }
            }
        } finally {
            runtimeScope.coroutineContext[Job]?.cancelAndJoin()
            ContentSessions.provider = null
            unmockkStatic(SystemClock::class)
            unmockkConstructor(AtomicFile::class)
            mangaDriver.close()
            animeDriver.close()
            mangaDispatcher.close()
            animeDispatcher.close()
        }
    }
}
