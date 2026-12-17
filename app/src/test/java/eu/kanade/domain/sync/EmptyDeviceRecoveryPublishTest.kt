package eu.kanade.domain.sync

import android.os.SystemClock
import android.util.AtomicFile
import aniyomi.data.sync.causal.AnimeSyncRepository
import aniyomi.data.sync.causal.MangaSyncRepository
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.SetCategoryOrder
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import data.Chapter as SqlChapter
import data.History as SqlHistory
import data.Manga as SqlManga
import dataanime.Anime as SqlAnime
import dataanime.Anime_history as SqlAnimeHistory

class EmptyDeviceRecoveryPublishTest {

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `empty device stays read-only before approval then publishes reviewed incorporation outbox and clears flag`(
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
        val mangaHandler = AndroidMangaDatabaseHandler(mangaDb, mangaDriver)
        val animeHandler = AndroidAnimeDatabaseHandler(animeDb, animeDriver)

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
            val basePrefs = mockk<BasePreferences> {
                every { incognitoMode() } returns incognitoPref
            }
            val sourcePrefs = mockk<SourcePreferences> {
                every { incognitoMangaExtensions() } returns emptySetPref
                every { incognitoAnimeExtensions() } returns emptySetPref
            }

            val collection = "col-empty-recovery"
            val epoch = "epoch-1"
            val targetScope = SyncScope(collection, epoch, "writer-${targetStack.name.lowercase()}")
            val otherStack = if (targetStack == Stack.MANGA) Stack.ANIME else Stack.MANGA
            val otherScope = SyncScope(collection, epoch, "writer-${otherStack.name.lowercase()}")

            val remoteOps = listOf(
                StoredOperation.create(
                    Operation(
                        collectionId = collection,
                        stack = targetStack,
                        dataEpoch = epoch,
                        deviceId = "peer-a",
                        sequence = 1,
                        operationId = "op-cat-1",
                        context = emptyMap(),
                        basis = emptySet(),
                        origin = Origin.LOCAL_PUBLIC,
                        payload = CreateCategory("cat-1", "Alpha"),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        collectionId = collection,
                        stack = targetStack,
                        dataEpoch = epoch,
                        deviceId = "peer-a",
                        sequence = 2,
                        operationId = "op-cat-2",
                        context = mapOf("peer-a" to 1),
                        basis = emptySet(),
                        origin = Origin.LOCAL_PUBLIC,
                        payload = CreateCategory("cat-2", "Beta"),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        collectionId = collection,
                        stack = targetStack,
                        dataEpoch = epoch,
                        deviceId = "peer-a",
                        sequence = 3,
                        operationId = "op-order-a",
                        context = mapOf("peer-a" to 2),
                        basis = emptySet(),
                        origin = Origin.LOCAL_PUBLIC,
                        payload = SetCategoryOrder(listOf("cat-1", "cat-2")),
                    ),
                ),
                StoredOperation.create(
                    Operation(
                        collectionId = collection,
                        stack = targetStack,
                        dataEpoch = epoch,
                        deviceId = "peer-b",
                        sequence = 1,
                        operationId = "op-order-b",
                        context = mapOf("peer-a" to 2),
                        basis = emptySet(),
                        origin = Origin.LOCAL_PUBLIC,
                        payload = SetCategoryOrder(listOf("cat-2", "cat-1")),
                    ),
                ),
            )

            val publishFlagsByStack = mapOf(
                Stack.MANGA to CopyOnWriteArrayList<Boolean>(),
                Stack.ANIME to CopyOnWriteArrayList<Boolean>(),
            )
            val publishedOpIds = CopyOnWriteArrayList<String>()

            val connection = object : LibrarySyncConnection {
                override val accountId = "acct-1"
                override val collectionId = collection
                override val receiptVerifier = PrivacyReceiptVerifier.Reject
                override fun isCurrent() = true
                override suspend fun open(stack: Stack, isCurrent: () -> Boolean): LibrarySyncStream {
                    val scope = if (stack == targetStack) targetScope else otherScope
                    return object : LibrarySyncStream {
                        override val scope = scope
                        override suspend fun sync(
                            repository: SyncDeliveryPersistence,
                            publish: Boolean,
                            isCurrent: () -> Boolean,
                        ): LibrarySyncPass {
                            publishFlagsByStack.getValue(stack).add(publish)
                            if (repository.deliveryRevision(isCurrent) == null) {
                                val initial = if (stack == targetStack) remoteOps else emptyList()
                                repository.activateDelivery(
                                    SyncDeliveryCut(
                                        snapshotId = "snap-${stack.name.lowercase()}",
                                        manifestHash = "a".repeat(64),
                                        baseline = initial.size.toLong(),
                                        through = initial.size.toLong(),
                                        snapshot = initial,
                                        snapshotControls = emptyList(),
                                        replay = emptyList(),
                                    ),
                                    isCurrent,
                                )
                            }
                            if (publish) {
                                while (true) {
                                    val pending = repository.nextPublication(isCurrent) ?: break
                                    publishedOpIds.add(pending.operation.operationId)
                                    repository.confirmPublication(pending, byteArrayOf(1), isCurrent)
                                }
                            }
                            return LibrarySyncPass(appliedRevision = 1L, caughtUp = true)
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
                        it.stacks[targetStack] == LibrarySyncStatus.INCORPORATE &&
                        it.stacks[otherStack] == LibrarySyncStatus.CURRENT
                }
            }

            publishFlagsByStack.getValue(targetStack).shouldNotBeEmpty()
            publishFlagsByStack.getValue(targetStack).all { !it }.shouldBeTrue()
            publishedOpIds.isEmpty().shouldBeTrue()
            LibrarySyncProfile.decode(profileFileOnDisk.readBytes()).restoringEmptyLibraries.shouldBeTrue()

            val targetRepo = when (targetStack) {
                Stack.MANGA -> MangaSyncRepository(mangaHandler, targetScope, controlAccountId = "acct-1")
                Stack.ANIME -> AnimeSyncRepository(animeHandler, targetScope, controlAccountId = "acct-1")
            }
            val preview = targetRepo.previewLocalIncorporation { true }
            preview.canRestoreAutomatically.shouldBeFalse()
            var job = targetRepo.startLocalIncorporation(preview) { true }
            while (job.status == LocalIncorporationStatus.RUNNING) {
                job = targetRepo.resumeLocalIncorporation(job.jobId, batchSize = 32) { true }
            }
            job.status shouldBe LocalIncorporationStatus.COMPLETE
            if (targetRepo.outbox().isEmpty()) {
                targetRepo.author(CreateCategory("cat-reviewed", "Reviewed"))
            }
            targetRepo.outbox().shouldNotBeEmpty()

            runtime.requestSync()

            val cleared = withTimeoutOrNull(10_000) {
                runtime.state.first { state ->
                    state.stacks.values.all { it == LibrarySyncStatus.CURRENT } &&
                        !LibrarySyncProfile.decode(profileFileOnDisk.readBytes()).restoringEmptyLibraries &&
                        publishedOpIds.isNotEmpty()
                }
            }
            if (cleared == null) {
                error(
                    "Timed out: state=${runtime.state.value}, publishFlags=$publishFlagsByStack, " +
                        "publishedOps=$publishedOpIds, outbox=${targetRepo.outbox().size}, " +
                        "restoring=${LibrarySyncProfile.decode(profileFileOnDisk.readBytes()).restoringEmptyLibraries}",
                )
            }

            publishFlagsByStack.getValue(targetStack).last().shouldBeTrue()
            publishedOpIds.shouldNotBeEmpty()
            targetRepo.outbox().isEmpty().shouldBeTrue()
            LibrarySyncProfile.decode(profileFileOnDisk.readBytes()).restoringEmptyLibraries.shouldBeFalse()
        } finally {
            runtimeScope.cancel()
            ContentSessions.provider = null
            unmockkStatic(SystemClock::class)
            unmockkConstructor(AtomicFile::class)
            mangaDriver.close()
            animeDriver.close()
        }
    }
}
