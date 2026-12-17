package mihon.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mihon.data.repository.anime.AnimeExtensionStoreRepositoryImpl
import mihon.data.repository.manga.MangaExtensionStoreRepositoryImpl
import mihon.domain.extensionstore.model.ExtensionStore
import mihon.domain.extensionstore.model.ExtensionStoreInsertResult
import mihon.domain.extensionstore.service.ExtensionStoreService
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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
import data.Chapter as DbChapter
import data.History as DbHistory
import data.Manga as DbManga
import dataanime.Anime as DbAnime
import dataanime.Anime_history as DbAnimeHistory

class ExtensionStoreRepositoryImplTest {

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `insert enforces signing key pinning per indexUrl while allowing mirrors and placeholder upgrades`(
        stack: String,
    ) = runBlocking<Unit> {
        val service = mockk<ExtensionStoreService>()
        RepoFixture(stack, service).use { f ->
            val primary = sampleStore(indexUrl = "https://primary.test/index.pb", signingKey = "aabbcc")
            val mirror = sampleStore(indexUrl = "https://mirror.test/index.pb", signingKey = "aabbcc")
            val spoofed = primary.copy(signingKey = "999999")

            f.insert(primary) shouldBe ExtensionStoreInsertResult.Inserted
            f.insert(primary.copy(signingKey = "AABBCC")) shouldBe ExtensionStoreInsertResult.AlreadyExists
            f.insert(spoofed) shouldBe ExtensionStoreInsertResult.SigningKeyMismatch
            f.insert(mirror) shouldBe ExtensionStoreInsertResult.Inserted

            f.getAll().map { it.indexUrl }.sorted() shouldBe listOf(
                "https://mirror.test/index.pb",
                "https://primary.test/index.pb",
            )

            // insertFromPreference sets isLegacy = true and NO_SIGNING_KEY, replaceable by insert.
            f.insertFromPreference("https://pref.test/repo/", "Pref Repo")
            val prefStore = requireNotNull(f.getStore("https://pref.test/repo/repo.json"))
            prefStore.isLegacy shouldBe true
            prefStore.signingKey shouldBe ExtensionStore.NO_SIGNING_KEY

            val upgraded = prefStore.copy(signingKey = "ffeedd", name = "Pref Upgraded")
            f.insert(upgraded) shouldBe ExtensionStoreInsertResult.Inserted
            f.getStore("https://pref.test/repo/repo.json")?.signingKey shouldBe "ffeedd"
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `refreshAll migrates legacy URLs atomically and protects against deleted stores and key collisions`(
        stack: String,
    ) = runBlocking<Unit> {
        val service = mockk<ExtensionStoreService>()
        RepoFixture(stack, service).use { f ->
            val legacy = sampleStore(
                indexUrl = "https://keiyoushi.test/repo.json",
                signingKey = "aabbcc",
                isLegacy = true,
            )
            val migrated = sampleStore(
                indexUrl = "https://keiyoushi.test/index.pb",
                signingKey = "AABBCC",
                isLegacy = false,
            )
            f.upsert(legacy)

            coEvery {
                service.fetchStore("https://keiyoushi.test/repo.json", "aabbcc", true)
            } returns Result.success(migrated)

            val swaps = f.refreshAll()
            swaps shouldBe mapOf("https://keiyoushi.test/repo.json" to "https://keiyoushi.test/index.pb")
            f.getStore("https://keiyoushi.test/repo.json") shouldBe null
            f.getStore("https://keiyoushi.test/index.pb")?.isLegacy shouldBe false

            // Reject silent signing-key change on existing store.
            coEvery {
                service.fetchStore("https://keiyoushi.test/index.pb", "AABBCC", false)
            } returns Result.success(migrated.copy(signingKey = "deadbeef", name = "Hijacked"))

            f.refreshAll().shouldBeEmpty()
            f.getStore("https://keiyoushi.test/index.pb")?.name shouldBe migrated.name
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `refreshAll does not resurrect a store deleted while refresh is in flight`(stack: String) = runBlocking<Unit> {
        val service = mockk<ExtensionStoreService>()
        RepoFixture(stack, service).use { f ->
            val store = sampleStore(indexUrl = "https://ephemeral.test/index.pb", signingKey = "112233")
            f.upsert(store)

            val fetchStarted = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()
            coEvery {
                service.fetchStore("https://ephemeral.test/index.pb", "112233", false)
            } coAnswers {
                fetchStarted.complete(Unit)
                allowFinish.await()
                Result.success(store.copy(name = "Updated"))
            }

            val refreshJob = async { f.refreshAll() }
            fetchStarted.await()
            f.delete("https://ephemeral.test/index.pb")
            allowFinish.complete(Unit)
            refreshJob.await().shouldBeEmpty()

            f.getAll() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["manga", "anime"])
    fun `refreshAll rejects URL migration when colliding target URL has a different signing key`(
        stack: String,
    ) = runBlocking<Unit> {
        val service = mockk<ExtensionStoreService>()
        RepoFixture(stack, service).use { f ->
            val sourceStore = sampleStore(
                indexUrl = "https://old.test/repo.json",
                signingKey = "111111",
                isLegacy = true,
            )
            val victimTarget = sampleStore(
                indexUrl = "https://target.test/index.pb",
                name = "Victim Store",
                signingKey = "222222",
                isLegacy = false,
            )
            f.upsert(sourceStore)
            f.upsert(victimTarget)

            coEvery {
                service.fetchStore("https://old.test/repo.json", "111111", true)
            } returns Result.success(
                sourceStore.copy(indexUrl = "https://target.test/index.pb", name = "Collision", isLegacy = false),
            )
            coEvery {
                service.fetchStore("https://target.test/index.pb", "222222", false)
            } returns Result.failure(IllegalStateException("offline"))

            f.refreshAll().shouldBeEmpty()
            f.getStore("https://old.test/repo.json")?.signingKey shouldBe "111111"
            f.getStore("https://target.test/index.pb")?.name shouldBe "Victim Store"
            f.getStore("https://target.test/index.pb")?.signingKey shouldBe "222222"
        }
    }

    private fun sampleStore(
        indexUrl: String,
        name: String = "Store",
        signingKey: String = "aabbcc",
        isLegacy: Boolean = false,
    ) = ExtensionStore(
        indexUrl = indexUrl,
        name = name,
        badgeLabel = name,
        signingKey = signingKey,
        contact = ExtensionStore.Contact(website = "https://example.test", discord = null),
        isLegacy = isLegacy,
        extensionListUrl = null,
        iconUrl = null,
    )

    private class RepoFixture(
        stack: String,
        service: ExtensionStoreService,
    ) : AutoCloseable {
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val mangaRepo: MangaExtensionStoreRepositoryImpl?
        private val animeRepo: AnimeExtensionStoreRepositoryImpl?

        init {
            if (stack == "anime") {
                AnimeDatabase.Schema.create(driver)
                val db = AnimeDatabase(
                    driver = driver,
                    animeAdapter = DbAnime.Adapter(
                        StringListColumnAdapter,
                        AnimeUpdateStrategyColumnAdapter,
                        FetchTypeColumnAdapter,
                    ),
                    anime_historyAdapter = DbAnimeHistory.Adapter(DateColumnAdapter),
                )
                val handler = AndroidAnimeDatabaseHandler(db, driver, Dispatchers.IO, Dispatchers.IO)
                animeRepo = AnimeExtensionStoreRepositoryImpl(handler, service, scope)
                mangaRepo = null
            } else {
                Database.Schema.create(driver)
                val db = Database(
                    driver = driver,
                    chapterAdapter = DbChapter.Adapter(MemoColumnAdapter),
                    historyAdapter = DbHistory.Adapter(DateColumnAdapter),
                    mangaAdapter = DbManga.Adapter(
                        StringListColumnAdapter,
                        MangaUpdateStrategyColumnAdapter,
                        MemoColumnAdapter,
                    ),
                )
                val handler = AndroidMangaDatabaseHandler(db, driver, Dispatchers.IO, Dispatchers.IO)
                mangaRepo = MangaExtensionStoreRepositoryImpl(handler, service, scope)
                animeRepo = null
            }
        }

        suspend fun getAll(): List<ExtensionStore> = mangaRepo?.getAll() ?: animeRepo!!.getAll()
        suspend fun getStore(indexUrl: String): ExtensionStore? =
            if (mangaRepo != null) mangaRepo.getStore(indexUrl) else animeRepo!!.getStore(indexUrl)
        suspend fun insert(store: ExtensionStore): ExtensionStoreInsertResult =
            mangaRepo?.insert(store) ?: animeRepo!!.insert(store)
        suspend fun insertFromPreference(indexUrl: String, name: String) =
            mangaRepo?.insertFromPreference(indexUrl, name) ?: animeRepo!!.insertFromPreference(indexUrl, name)
        suspend fun upsert(store: ExtensionStore) = mangaRepo?.upsert(store) ?: animeRepo!!.upsert(store)
        suspend fun refreshAll(): Map<String, String> = mangaRepo?.refreshAll() ?: animeRepo!!.refreshAll()
        suspend fun delete(indexUrl: String) = mangaRepo?.delete(indexUrl) ?: animeRepo!!.delete(indexUrl)

        override fun close() {
            scope.cancel()
            driver.close()
        }
    }
}
