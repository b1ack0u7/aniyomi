package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.content.SharedPreferences
import aniyomi.data.sync.causal.getBindingSnapshotsForLocal
import aniyomi.domain.sync.causal.CatalogMutationPolicy
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.sync.CategoryReferenceUse
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.PublicNotificationActions
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadStore
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadStore
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.data.library.LibraryUpdateRun
import eu.kanade.tachiyomi.data.library.LibraryUpdateSummary
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import mihon.domain.items.chapter.interactor.FilterChaptersForDownload
import mihon.domain.items.episode.interactor.FilterEpisodesForDownload
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.AnimeUpdateStrategyColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.FetchTypeColumnAdapter
import tachiyomi.data.MangaUpdateStrategyColumnAdapter
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.category.anime.AnimeCategoryRepositoryImpl
import tachiyomi.data.category.manga.MangaCategoryRepositoryImpl
import tachiyomi.data.entries.anime.AnimeRepositoryImpl
import tachiyomi.data.entries.manga.MangaRepositoryImpl
import tachiyomi.data.handlers.anime.AndroidAnimeDatabaseHandler
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.AndroidMangaDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.mi.data.AnimeDatabase
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import data.Chapter as DbChapter
import data.History as DbHistory
import data.Manga as DbManga
import dataanime.Anime as DbAnime
import dataanime.Anime_history as DbAnimeHistory

class NotificationQueueRestoreTest {
    private val originalInjekt = Injekt

    @BeforeEach
    fun prepare() {
        Injekt = InjektScope(DefaultRegistrar())
        ContentSessions.provider = null
    }

    @AfterEach
    fun cleanup() {
        Injekt = originalInjekt
        ContentSessions.provider = null
        Stack.entries.forEach { CategoryReferenceSafety.setAllowed(it, false) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a binding on a sibling after filtering blocks a new automatic order at the durable queue`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/new-item")
            f.enableAutomatic(ids)
            val observed = f.identity(ids)
            val selected = f.filterAutomatic(ids)
            selected shouldBe listOf(ids.second)
            val referenceToken = CategoryReferenceSafety.token(stack)
            f.bindSibling(ids.first)
            ContentSessions.provider shouldBe null
            CategoryReferenceSafety.token(stack) shouldBe referenceToken
            f.identity(ids) shouldBe observed

            var starts = 0
            val run = LibraryUpdateRun({ starts++ }, {})
            run.execute {
                queueDownloads { f.enqueueAutomatic(ids, observed, isCurrent = it) }
                LibraryUpdateSummary(1, 0)
            }

            starts shouldBe 0
            f.values shouldBe emptyMap()
            f.restore() shouldBe emptyList()
            f.scalar("SELECT COUNT(*) FROM sync_binding") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a legitimately started automatic order survives a later binding but cannot restore a replacement life`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/new-item")
            f.enableAutomatic(ids)
            val observed = f.identity(ids)
            f.filterAutomatic(ids) shouldBe listOf(ids.second)
            var starts = 0
            val run = LibraryUpdateRun({ starts++ }, {})
            run.execute {
                queueDownloads { f.enqueueAutomatic(ids, observed, isCurrent = it) }
                LibraryUpdateSummary(1, 0)
            }
            starts shouldBe 1
            f.restore() shouldBe listOf(ids.second)
            val raw = f.values.values.single()
            val old = Json { ignoreUnknownKeys = true }
            val acceptedByLegacyDecoder = runCatching {
                if (stack == Stack.MANGA) {
                    old.decodeFromString<LegacyManga>(raw)
                } else {
                    old.decodeFromString<LegacyAnime>(raw)
                }
            }.isSuccess
            acceptedByLegacyDecoder shouldBe false
            f.bindSibling(ids.first)
            f.restore() shouldBe listOf(ids.second)
            f.values.values.single() shouldBe raw
            f.delete(ids.first)
            f.seed(3, "/original-title", "/new-item") shouldBe ids
            f.restore() shouldBe emptyList()
            f.values shouldBe emptyMap()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `the queue sink rejects provider ABA and stricter download eligibility after filtering`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/new-item")
            f.enableAutomatic(ids)
            val observed = f.identity(ids)
            f.filterAutomatic(ids) shouldBe listOf(ids.second)
            val policy = CatalogMutationPolicy.capture()
            val references = requireNotNull(CategoryReferenceUse.capture(stack))
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            ContentSessions.provider = null
            f.enqueueAutomatic(ids, observed) {
                policy.permitsAutomaticDownloads && references.isCurrent()
            } shouldBe false

            f.setAutomaticEnabled(false)
            f.enqueueAutomatic(ids, observed) { true } shouldBe false
            f.setAutomaticEnabled(true)
            f.completeSelected(ids.second)
            f.enqueueAutomatic(ids, observed) { true } shouldBe false
            f.values shouldBe emptyMap()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed preference persistence rolls back the queue cache and allows a valid retry`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                val ids = f.seed(3, "/original-title", "/new-item")
                f.enableAutomatic(ids)
                val observed = f.identity(ids)
                f.failCommitOnce = true
                shouldThrow<IllegalStateException> { f.enqueueAutomatic(ids, observed) { true } }
                f.values shouldBe emptyMap()
                f.restore() shouldBe emptyList()

                f.enqueueAutomatic(ids, observed) { true } shouldBe true
                f.restore() shouldBe listOf(ids.second)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expiring a notification does not delete an admitted automatic order or revive an old alias`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/new-item")
            val oldNotification = f.enqueuePublicNotification(ids)
            f.enableAutomatic(ids)
            val observed = f.identity(ids)
            f.enqueueAutomatic(ids, observed) { true } shouldBe true
            val canonical = "v1:${stack.name.lowercase()}:${ids.second}"
            val raw = f.values.getValue(canonical)
            f.legacyAlias(ids)
            f.execute(
                "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES('collection','epoch') " +
                    "ON CONFLICT(collection_id, data_epoch) DO NOTHING",
            )
            f.execute(
                "INSERT INTO sync_binding VALUES(" +
                    "(SELECT id FROM sync_scope_key WHERE collection_id='collection' AND data_epoch='epoch')," +
                    "'edition','changed',${ids.first},3,NULL,'fingerprint')",
            )

            f.restore() shouldBe listOf(ids.second)
            f.restoredProofs() shouldBe listOf(null)
            f.expired shouldBe 1
            f.values shouldBe mapOf(canonical to raw)
            f.values.containsKey(oldNotification.proof.key) shouldBe false
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an update restriction writer cannot interleave between validation and persistence`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/new-item")
            f.enableAutomatic(ids)
            val observed = f.identity(ids)
            f.filterAutomatic(ids) shouldBe listOf(ids.second)
            val original = 0
            val restrictions = AtomicInteger(original)
            val validated = CountDownLatch(1)
            val changed = CountDownLatch(1)
            val writer = thread(isDaemon = true) {
                if (validated.await(5, TimeUnit.SECONDS)) {
                    synchronized(CategoryPreferenceWitness.lock) {
                        restrictions.set(original + 1)
                    }
                    changed.countDown()
                }
            }

            try {
                var restrictionsAtSink: Int? = null
                f.enqueueAutomatic(
                    ids,
                    observed,
                    validateEdition = {
                        check(restrictions.get() == original)
                        validated.countDown()
                        if (!Thread.holdsLock(CategoryPreferenceWitness.lock)) {
                            check(changed.await(5, TimeUnit.SECONDS))
                        }
                    },
                    beforePersist = { restrictionsAtSink = restrictions.get() },
                ) { true } shouldBe true
                restrictionsAtSink shouldBe original
                changed.await(5, TimeUnit.SECONDS) shouldBe true
                f.enqueueAutomatic(ids, observed, validateEdition = { check(restrictions.get() == original) }) {
                    true
                } shouldBe false
                f.restore() shouldBe listOf(ids.second)
            } finally {
                validated.countDown()
                writer.join(TimeUnit.SECONDS.toMillis(5))
            }
        }
    }

    @ParameterizedTest
    @MethodSource("replacements")
    fun `a public notification order cannot restore a replacement parent and child that reused its local ids`(
        stack: Stack,
        identicalUrls: Boolean,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/original-item")
            val observed = f.identity(ids)
            f.enqueuePublicNotification(ids)
            f.values.size shouldBe 1
            f.delete(ids.first)
            val replacement = if (identicalUrls) {
                f.seed(3, "/original-title", "/original-item")
            } else {
                f.seed(4, "/replacement-title", "/replacement-item")
            }
            replacement shouldBe ids
            val current = f.identity(replacement)
            current.editionGeneration shouldNotBe observed.editionGeneration
            current.itemGeneration shouldNotBe observed.itemGeneration
            if (identicalUrls) {
                current.sourceId shouldBe observed.sourceId
                current.url shouldBe observed.url
                current.itemUrl shouldBe observed.itemUrl
            }
            val published = mutableListOf<Long>()
            f.restore { published += it }.size shouldBe 0
            published shouldBe emptyList()
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            f.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an original public command survives store recreation with the same proof and fresh metadata`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/original-item")
            val original = f.identity(ids)
            val queued = f.enqueuePublicNotification(ids)
            val record = f.record(queued)
            f.restore() shouldBe listOf(ids.second)
            f.restoredProofs() shouldBe listOf(queued.proof)
            f.changeMetadata()
            f.identity(ids).editionGeneration shouldBe original.editionGeneration
            f.identity(ids).itemGeneration shouldBe original.itemGeneration
            f.restore() shouldBe listOf(ids.second)
            f.restoredNames() shouldBe listOf("Updated public metadata" to "Updated public child")
            f.restoredProofs() shouldBe listOf(queued.proof)
            f.record(queued) shouldBe record
            f.expired shouldBe 0
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `URL identity changes expire a command even without a row lifetime change`(stack: Stack) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/original-item")
            val original = f.identity(ids)
            f.enqueuePublicNotification(ids)
            f.changeUrls()
            f.identity(ids).editionGeneration shouldBe original.editionGeneration
            f.identity(ids).itemGeneration shouldBe original.itemGeneration
            f.restore() shouldBe emptyList()
            f.values shouldBe emptyMap()
            f.expired shouldBe 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a changed binding prevents queue restoration with unchanged ids URLs and lifetimes`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                val ids = f.seed(3, "/original-title", "/original-item")
                f.enqueuePublicNotification(ids)
                f.execute(
                    "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES('collection','epoch') " +
                        "ON CONFLICT(collection_id, data_epoch) DO NOTHING",
                )
                f.execute(
                    "INSERT INTO sync_binding VALUES(" +
                        "(SELECT id FROM sync_scope_key WHERE collection_id='collection' AND data_epoch='epoch')," +
                        "'edition','changed',${ids.first},3,NULL,'fingerprint')",
                )
                f.restore() shouldBe emptyList()
                f.values shouldBe emptyMap()
                f.expired shouldBe 1
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an orphan exact source URL binding cannot be bypassed by a null provider on restore`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                val ids = f.seed(3, "/original-title", "/original-item")
                val queued = f.enqueuePublicNotification(ids)
                f.execute(
                    "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES('other','epoch') " +
                        "ON CONFLICT(collection_id, data_epoch) DO NOTHING",
                )
                f.execute(
                    "INSERT INTO sync_binding VALUES(" +
                        "(SELECT id FROM sync_scope_key WHERE collection_id='other' AND data_epoch='epoch')," +
                        "'edition','orphan',NULL,3,NULL,'${queued.proof.parentUrlHash}')",
                )
                f.restore() shouldBe emptyList()
                f.values shouldBe emptyMap()
                f.expired shouldBe 1
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a missing extension retains the valid command instead of expiring or replacing its identity`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/original-item")
            val queued = f.enqueuePublicNotification(ids)
            val stored = f.values.toMap()
            f.sourceAvailable = false
            f.restore() shouldBe emptyList()
            f.values shouldBe stored
            f.expired shouldBe 0
            (f.unavailable > 0) shouldBe true
            f.sourceAvailable = true
            f.restore() shouldBe listOf(ids.second)
            f.restoredProofs() shouldBe listOf(queued.proof)
            f.values shouldBe stored
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `protected public queue encoding rejects the old decoder and omits raw URLs and transient context`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/original-item")
            val queued = f.enqueuePublicNotification(ids)
            val raw = f.values.getValue(queued.proof.key)
            val root = Json.parseToJsonElement(raw).jsonObject
            root.containsKey("notificationDownload") shouldBe true
            listOf("mangaId", "chapterId", "animeId", "episodeId").any(root::containsKey) shouldBe false
            listOf(
                "/original-title", "/original-item", "Public fixture", "Public item", "providerGeneration",
                "privateSession", "basis", "category", "favorite",
            ).any(raw::contains) shouldBe false
            val old = Json { ignoreUnknownKeys = true }
            val accepted = runCatching {
                if (stack == Stack.MANGA) {
                    old.decodeFromString<LegacyManga>(raw)
                } else {
                    old.decodeFromString<LegacyAnime>(raw)
                }
            }.isSuccess
            accepted shouldBe false
            queued.proof.key.startsWith("v1:${stack.name.lowercase()}:") shouldBe true
            f.restore() shouldBe listOf(ids.second)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private and expired public origins cannot create a persisted notification command`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                val ids = f.seed(3, "/original-title", "/original-item")
                f.withOrigin(ids, MutableStateFlow(true)) { it shouldBe null }
                val mode = MutableStateFlow(false)
                f.withOrigin(ids, mode) { origin ->
                    requireNotNull(origin)
                    ContentPrivacyBoundary.change { mode.value = true }
                    NotificationDownloadProof.capture(origin) shouldBe null
                    ContentPrivacyBoundary.change { mode.value = false }
                    NotificationDownloadProof.capture(origin) shouldBe null
                }
                f.values shouldBe emptyMap()
                f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a record updated during validation is not deleted by an older expiration snapshot`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                val ids = f.seed(3, "/original-title", "/original-item")
                val queued = f.enqueuePublicNotification(ids)
                f.delete(ids.first)
                f.seed(4, "/replacement-title", "/replacement-item") shouldBe ids
                val entered = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                f.nextReadEntered = entered
                f.nextReadResume = resume
                val restoring = async(start = CoroutineStart.UNDISPATCHED) { f.restore() }
                try {
                    withTimeout(5000) { entered.await() }
                    val old = f.values.getValue(queued.proof.key)
                    f.markFailed(queued)
                    val updated = f.values.getValue(queued.proof.key)
                    updated shouldNotBe old
                    resume.complete(Unit)
                    restoring.await() shouldBe emptyList()
                    f.values[queued.proof.key] shouldBe updated
                    f.expired shouldBe 0
                    f.restore() shouldBe emptyList()
                    f.values shouldBe emptyMap()
                    f.expired shouldBe 1
                } finally {
                    resume.complete(Unit)
                    restoring.cancelAndJoin()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failure updates preserve proof and an old worker cannot remove or rewrite a newer command`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/original-item")
            val old = f.enqueuePublicNotification(ids)
            val order = f.record(old).order
            f.markFailed(old)
            f.record(old).proof shouldBe old.proof
            f.record(old).order shouldBe order
            f.record(old).failed shouldBe true
            f.restore() shouldBe listOf(ids.second)
            f.restoredFailed() shouldBe listOf(true)
            val fresh = f.enqueuePublicNotification(ids)
            fresh.proof.commandId shouldNotBe old.proof.commandId
            val freshRaw = f.values.getValue(fresh.proof.key)
            f.remove(old)
            f.markFailed(old)
            f.values[fresh.proof.key] shouldBe freshRaw
            f.values.containsKey(old.proof.key) shouldBe false
            f.restore() shouldBe listOf(ids.second)
            f.restoredProofs() shouldBe listOf(fresh.proof)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a new public order supersedes an unavailable pending owner so it cannot return after completion`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/original-item")
            val old = f.enqueuePublicNotification(ids)
            f.sourceAvailable = false
            f.restore() shouldBe emptyList()
            f.values.containsKey(old.proof.key) shouldBe true
            f.sourceAvailable = true
            val current = f.enqueuePublicNotification(ids)
            current.proof.commandId shouldNotBe old.proof.commandId
            f.values.keys shouldBe setOf(current.proof.key)
            f.remove(current)
            f.markFailed(old)
            f.restore() shouldBe emptyList()
            f.values shouldBe emptyMap()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an expired protected command cannot fall back to a captured legacy duplicate on a later restore`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(stack).use { f ->
            val ids = f.seed(3, "/original-title", "/original-item")
            f.enqueuePublicNotification(ids)
            f.legacy(ids)
            f.delete(ids.first)
            f.seed(4, "/replacement-title", "/replacement-item") shouldBe ids
            f.restore() shouldBe emptyList()
            f.values shouldBe emptyMap()
            (f.expired > 0) shouldBe true
            f.restore() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a valid protected command retains its proof when a legacy duplicate is merged`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(stack).use { f ->
                val ids = f.seed(3, "/original-title", "/original-item")
                val queued = f.enqueuePublicNotification(ids)
                f.legacy(ids)
                f.restore() shouldBe listOf(ids.second)
                f.restoredProofs() shouldBe listOf(queued.proof)
                f.values.keys shouldBe setOf(queued.proof.key)
                f.restore() shouldBe listOf(ids.second)
                f.restoredProofs() shouldBe listOf(queued.proof)
            }
        }

    @Test
    fun `manga and anime protected records with the same local ids remain independent in the shared file`() =
        runBlocking<Unit> {
            val values = linkedMapOf<String, String>()
            Fixture(Stack.MANGA, values).use { manga ->
                Fixture(Stack.ANIME, values).use { anime ->
                    val mangaIds = manga.seed(3, "/original-title", "/original-item")
                    val animeIds = anime.seed(3, "/original-title", "/original-item")
                    mangaIds shouldBe animeIds
                    val m = manga.enqueuePublicNotification(mangaIds)
                    val a = anime.enqueuePublicNotification(animeIds)
                    val animeRaw = values.getValue(a.proof.key)
                    manga.restore() shouldBe listOf(mangaIds.second)
                    manga.restoredProofs() shouldBe listOf(m.proof)
                    values[a.proof.key] shouldBe animeRaw
                    manga.remove(m)
                    values.keys shouldBe setOf(a.proof.key)
                    anime.restore() shouldBe listOf(animeIds.second)
                    anime.restoredProofs() shouldBe listOf(a.proof)
                }
            }
        }

    @Serializable
    private data class LegacyManga(val mangaId: Long, val chapterId: Long, val order: Int)

    @Serializable
    private data class LegacyAnime(val animeId: Long, val episodeId: Long, val order: Int)

    private data class Queued(val model: Any, val proof: NotificationDownloadProof)

    private class Fixture(
        val stack: Stack,
        val values: LinkedHashMap<String, String> = linkedMapOf(),
    ) : AutoCloseable {
        var expired = 0
        var unavailable = 0
        var sourceAvailable = true
        var failCommitOnce = false
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        private val context = mockk<Context>()
        private val preferences = mockk<SharedPreferences>()
        private val downloadPreferences = DownloadPreferences(
            mockk<PreferenceStore> {
                val booleans = mutableMapOf<String, InMemoryPreference<Boolean>>()
                every { getBoolean(any(), any()) } answers {
                    booleans.getOrPut(firstArg()) { InMemoryPreference(firstArg(), null, secondArg<Boolean>()) }
                }
                every { getStringSet(any(), any()) } answers {
                    InMemoryPreference(firstArg(), null, secondArg<Set<String>>())
                }
            },
        )
        private val json = Json { ignoreUnknownKeys = true }
        private val mangaSource = mockk<HttpSource>()
        private val animeSource = mockk<AnimeHttpSource>()
        private val mangaReplacementSource = mockk<HttpSource>()
        private val animeReplacementSource = mockk<AnimeHttpSource>()
        private val mangaSources = mockk<MangaSourceManager>()
        private val animeSources = mockk<AnimeSourceManager>()
        private val mangaHandler: AndroidMangaDatabaseHandler?
        private val animeHandler: AndroidAnimeDatabaseHandler?
        var nextReadEntered: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var nextReadResume: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var lastManga = emptyList<MangaDownload>()
        var lastAnime = emptyList<AnimeDownload>()
        private val mangaRepository: MangaRepositoryImpl?
        private val animeRepository: AnimeRepositoryImpl?
        private val chapterRepository: ChapterRepositoryImpl?
        private val episodeRepository: EpisodeRepositoryImpl?
        val historyTable = if (stack == Stack.MANGA) "history" else "anime_history"
        private val titleTable = if (stack == Stack.MANGA) "manga" else "anime"

        init {
            driver.execute(null, "PRAGMA foreign_keys=ON", 0)
            val storageName = LibrarySyncPlatform.privateStoreName("active_downloads")
            every { context.getSharedPreferences(storageName, Context.MODE_PRIVATE) } returns preferences
            every { preferences.all } answers { values.toMap() }
            every { preferences.getString(any(), any()) } answers { values[firstArg()] ?: secondArg() }
            every { preferences.edit() } answers {
                val pending = linkedMapOf<String, String?>()
                var clear = false
                val editor = mockk<SharedPreferences.Editor>()
                fun apply() {
                    if (clear) values.clear()
                    pending.forEach { (key, value) ->
                        if (value == null) values.remove(key) else values[key] = value
                    }
                    pending.clear()
                }
                every { editor.putString(any(), any()) } answers {
                    pending[firstArg()] = secondArg()
                    editor
                }
                every { editor.remove(any()) } answers {
                    pending[firstArg()] = null
                    editor
                }
                every { editor.clear() } answers {
                    clear = true
                    editor
                }
                every { editor.apply() } answers { apply() }
                every { editor.commit() } answers {
                    apply()
                    val succeeded = !failCommitOnce
                    failCommitOnce = false
                    succeeded
                }
                editor
            }
            every { mangaSource.id } returns 3
            every { animeSource.id } returns 3
            every { mangaReplacementSource.id } returns 4
            every { animeReplacementSource.id } returns 4
            every { mangaSources.get(3) } answers { mangaSource.takeIf { sourceAvailable } }
            every { mangaSources.get(4) } answers { mangaReplacementSource.takeIf { sourceAvailable } }
            every { animeSources.get(3) } answers { animeSource.takeIf { sourceAvailable } }
            every { animeSources.get(4) } answers { animeReplacementSource.takeIf { sourceAvailable } }
            if (stack == Stack.MANGA) {
                val database = Database(
                    driver,
                    chapterAdapter = DbChapter.Adapter(MemoColumnAdapter),
                    historyAdapter = DbHistory.Adapter(DateColumnAdapter),
                    mangaAdapter = DbManga.Adapter(
                        StringListColumnAdapter,
                        MangaUpdateStrategyColumnAdapter,
                        MemoColumnAdapter,
                    ),
                )
                Database.Schema.create(driver)
                mangaHandler = AndroidMangaDatabaseHandler(database, driver, awaitReady = { awaitRead() })
                Injekt.addSingleton<MangaDatabaseHandler>(mangaHandler)
                mangaRepository = MangaRepositoryImpl(mangaHandler)
                chapterRepository = ChapterRepositoryImpl(mangaHandler)
                animeHandler = null
                animeRepository = null
                episodeRepository = null
            } else {
                val database = AnimeDatabase(
                    driver,
                    animeAdapter = DbAnime.Adapter(
                        StringListColumnAdapter,
                        AnimeUpdateStrategyColumnAdapter,
                        FetchTypeColumnAdapter,
                    ),
                    anime_historyAdapter = DbAnimeHistory.Adapter(DateColumnAdapter),
                )
                AnimeDatabase.Schema.create(driver)
                animeHandler = AndroidAnimeDatabaseHandler(database, driver, awaitReady = { awaitRead() })
                Injekt.addSingleton<AnimeDatabaseHandler>(animeHandler)
                animeRepository = AnimeRepositoryImpl(animeHandler)
                episodeRepository = EpisodeRepositoryImpl(animeHandler)
                mangaHandler = null
                mangaRepository = null
                chapterRepository = null
            }
        }

        suspend fun seed(source: Long, titleUrl: String, itemUrl: String): Pair<Long, Long> =
            if (stack == Stack.MANGA) {
                val parent = requireNotNull(
                    requireNotNull(mangaRepository).insertManga(
                        Manga.create().copy(source = source, url = titleUrl, title = "Public fixture"),
                    ),
                )
                val child = requireNotNull(chapterRepository).addAllChapters(
                    listOf(Chapter.create().copy(mangaId = parent, url = itemUrl, name = "Public item")),
                ).single().id
                parent to child
            } else {
                val parent = requireNotNull(
                    requireNotNull(animeRepository).insertAnime(
                        Anime.create().copy(source = source, url = titleUrl, title = "Public fixture"),
                    ),
                )
                val child = requireNotNull(episodeRepository).addAllEpisodes(
                    listOf(Episode.create().copy(animeId = parent, url = itemUrl, name = "Public item")),
                ).single().id
                parent to child
            }

        fun enableAutomatic(ids: Pair<Long, Long>) {
            execute("UPDATE $titleTable SET favorite=1 WHERE id=${ids.first}")
            setAutomaticEnabled(true)
            CategoryReferenceSafety.setAllowed(stack, true)
        }

        fun setAutomaticEnabled(enabled: Boolean) {
            if (stack == Stack.MANGA) {
                downloadPreferences.downloadNewChapters().set(enabled)
            } else {
                downloadPreferences.downloadNewEpisodes().set(enabled)
            }
        }

        suspend fun filterAutomatic(ids: Pair<Long, Long>): List<Long> = if (stack == Stack.MANGA) {
            val parent = requireNotNull(requireNotNull(mangaRepository).getMangaById(ids.first))
            val child = requireNotNull(requireNotNull(chapterRepository).getChapterById(ids.second))
            FilterChaptersForDownload(
                GetChaptersByMangaId(chapterRepository),
                downloadPreferences,
                GetMangaCategories(MangaCategoryRepositoryImpl(requireNotNull(mangaHandler))),
            ).await(parent, listOf(child)).map { it.id }
        } else {
            val parent = requireNotNull(requireNotNull(animeRepository).getAnimeById(ids.first))
            val child = requireNotNull(requireNotNull(episodeRepository).getEpisodeById(ids.second))
            FilterEpisodesForDownload(
                GetEpisodesByAnimeId(episodeRepository),
                downloadPreferences,
                GetAnimeCategories(AnimeCategoryRepositoryImpl(requireNotNull(animeHandler))),
            ).await(parent, listOf(child)).map { it.id }
        }

        suspend fun enqueueAutomatic(
            ids: Pair<Long, Long>,
            observed: SecondaryContentIdentity,
            validateEdition: () -> Unit = {},
            beforePersist: () -> Unit = {},
            isCurrent: () -> Boolean,
        ): Boolean {
            val authorization = CatalogDownloadAuthorization(downloadPreferences)
            val proof = CatalogDownloadOrder.from(observed)
            return if (stack == Stack.MANGA) {
                val parent = requireNotNull(requireNotNull(mangaRepository).getMangaById(ids.first))
                val item = requireNotNull(requireNotNull(chapterRepository).getChapterById(ids.second))
                authorization.enqueueManga(
                    requireNotNull(mangaHandler),
                    listOf(observed),
                    isCurrent,
                    { validateEdition() },
                ) {
                    beforePersist()
                    mangaStore().addAll(listOf(MangaDownload(mangaSource, parent, item, catalogOrder = proof)))
                    true
                }
            } else {
                val parent = requireNotNull(requireNotNull(animeRepository).getAnimeById(ids.first))
                val item = requireNotNull(requireNotNull(episodeRepository).getEpisodeById(ids.second))
                authorization.enqueueAnime(
                    requireNotNull(animeHandler),
                    listOf(observed),
                    isCurrent,
                    { validateEdition() },
                ) {
                    beforePersist()
                    animeStore().addAll(listOf(AnimeDownload(animeSource, parent, item, catalogOrder = proof)))
                    true
                }
            }
        }

        suspend fun bindSibling(parentId: Long) {
            val sibling = if (stack == Stack.MANGA) {
                requireNotNull(chapterRepository).addAllChapters(
                    listOf(Chapter.create().copy(mangaId = parentId, url = "/sibling", name = "Sibling")),
                ).single().id
            } else {
                requireNotNull(episodeRepository).addAllEpisodes(
                    listOf(Episode.create().copy(animeId = parentId, url = "/sibling", name = "Sibling")),
                ).single().id
            }
            execute(
                "INSERT INTO sync_scope_key(collection_id, data_epoch) VALUES('collection','epoch') " +
                    "ON CONFLICT(collection_id, data_epoch) DO NOTHING",
            )
            execute(
                "INSERT INTO sync_binding VALUES(" +
                    "(SELECT id FROM sync_scope_key WHERE collection_id='collection' AND data_epoch='epoch')," +
                    "'item','sibling',$sibling,3,'parent','hash')",
            )
        }

        fun completeSelected(itemId: Long) {
            if (stack == Stack.MANGA) {
                downloadPreferences.downloadNewUnreadChaptersOnly().set(true)
                execute("UPDATE chapter SET user_read=1, remote_chapter_number=1 WHERE id=$itemId")
            } else {
                downloadPreferences.downloadNewUnseenEpisodesOnly().set(true)
                execute("UPDATE episode SET user_seen=1, remote_episode_number=1 WHERE id=$itemId")
            }
        }

        suspend fun enqueuePublicNotification(ids: Pair<Long, Long>): Queued = withOrigin(ids) { origin ->
            val proof = requireNotNull(NotificationDownloadProof.capture(requireNotNull(origin)))[ids.second]!!
            val download: Any = if (stack == Stack.MANGA) {
                val parent = requireNotNull(requireNotNull(mangaRepository).getMangaById(ids.first))
                val item = requireNotNull(chapterRepository).getChapterById(ids.second)!!
                val source = if (parent.source == 3L) mangaSource else mangaReplacementSource
                MangaDownload(source, parent, item, notificationProof = proof).also {
                    mangaStore().addAll(listOf(it))
                }
            } else {
                val parent = requireNotNull(requireNotNull(animeRepository).getAnimeById(ids.first))
                val item = requireNotNull(episodeRepository).getEpisodeById(ids.second)!!
                val source = if (parent.source == 3L) animeSource else animeReplacementSource
                AnimeDownload(source, parent, item, notificationProof = proof).also {
                    animeStore().addAll(listOf(it))
                }
            }
            Queued(download, proof)
        }

        suspend fun <T> withOrigin(
            ids: Pair<Long, Long>,
            mode: MutableStateFlow<Boolean> = MutableStateFlow(false),
            block: suspend (PublicNotificationActions.Origin?) -> T,
        ): T = coroutineScope {
            val identity = identity(ids)
            val registry = PublicNotificationActions()
            val field = if (stack == Stack.MANGA) "ACTION_DOWNLOAD_CHAPTER" else "ACTION_DOWNLOAD_EPISODE"
            val action = NotificationReceiver::class.java.getDeclaredField(field).apply { isAccessible = true }
                .get(null) as String
            val token = registry.captureContent(
                stack, ids.first, identity.sourceId, identity.url, { mode.value }, mode, this,
                listOf(identity), action,
            )
            val origin = registry.take(token, stack, ids.first, setOf(requireNotNull(identity.itemUrl)), action)
            try {
                block(origin)
            } finally {
                origin?.close()
            }
        }

        suspend fun restore(publish: (List<Long>) -> Unit = {}): List<Long> = if (stack == Stack.MANGA) {
            mangaStore().restore { publish(it.map { download -> download.chapter.id }) }
                .also { lastManga = it }.map { it.chapter.id }
        } else {
            animeStore().restore { publish(it.map { download -> download.episode.id }) }
                .also { lastAnime = it }.map { it.episode.id }
        }

        private suspend fun awaitRead() {
            val entered = nextReadEntered ?: return
            val resume = requireNotNull(nextReadResume)
            nextReadEntered = null
            nextReadResume = null
            entered.complete(Unit)
            resume.await()
        }

        fun markFailed(queued: Queued) {
            if (stack == Stack.MANGA) {
                val download = queued.model as MangaDownload
                download.status = MangaDownload.State.ERROR
                mangaStore().update(download)
            } else {
                val download = queued.model as AnimeDownload
                download.status = AnimeDownload.State.ERROR
                animeStore().update(download)
            }
        }

        fun remove(queued: Queued) {
            if (stack == Stack.MANGA) {
                mangaStore().remove(queued.model as MangaDownload)
            } else {
                animeStore().remove(queued.model as AnimeDownload)
            }
        }

        fun record(queued: Queued) = json.decodeFromString<NotificationDownloadEnvelope>(
            values.getValue(queued.proof.key),
        ).notificationDownload

        fun restoredProofs() = if (stack == Stack.MANGA) {
            lastManga.map { it.notificationProof }
        } else {
            lastAnime.map { it.notificationProof }
        }

        fun restoredNames() = if (stack == Stack.MANGA) {
            lastManga.map { it.manga.title to it.chapter.name }
        } else {
            lastAnime.map { it.anime.title to it.episode.name }
        }

        fun restoredFailed() = if (stack == Stack.MANGA) {
            lastManga.map { it.status == MangaDownload.State.ERROR }
        } else {
            lastAnime.map { it.status == AnimeDownload.State.ERROR }
        }

        fun execute(sql: String) {
            driver.execute(null, sql, 0)
        }

        fun legacy(ids: Pair<Long, Long>) {
            val parent = if (stack == Stack.MANGA) "mangaId" else "animeId"
            val child = if (stack == Stack.MANGA) "chapterId" else "episodeId"
            values["v1:${stack.name.lowercase()}:${ids.second}"] =
                """{"$parent":${ids.first},"$child":${ids.second},"order":9,"identityVersion":1}"""
        }

        fun legacyAlias(ids: Pair<Long, Long>) {
            val parent = if (stack == Stack.MANGA) "mangaId" else "animeId"
            val child = if (stack == Stack.MANGA) "chapterId" else "episodeId"
            values[ids.second.toString()] =
                """{"$parent":${ids.first},"$child":${ids.second},"order":0,"identityVersion":1}"""
        }

        fun changeMetadata() {
            execute("UPDATE $titleTable SET remote_title='Updated public metadata'")
            val item = if (stack == Stack.MANGA) "chapter" else "episode"
            execute("UPDATE $item SET remote_name='Updated public child'")
        }

        fun changeUrls() {
            execute("UPDATE $titleTable SET remote_url='/updated-identity'")
            val item = if (stack == Stack.MANGA) "chapter" else "episode"
            execute("UPDATE $item SET remote_url='/updated-child-identity'")
        }

        private fun mangaStore() = MangaDownloadStore(
            context,
            mangaSources,
            json,
            GetManga(requireNotNull(mangaRepository)),
            GetChaptersByMangaId(requireNotNull(chapterRepository)),
            DownloadQueueMigration(mangaHandler = mangaHandler),
            onNotificationExpired = { expired += it },
            onNotificationUnavailable = { unavailable += it },
        )

        private fun animeStore() = AnimeDownloadStore(
            context,
            animeSources,
            json,
            GetAnime(requireNotNull(animeRepository)),
            GetEpisodesByAnimeId(requireNotNull(episodeRepository)),
            DownloadQueueMigration(animeHandler = animeHandler),
            onNotificationExpired = { expired += it },
            onNotificationUnavailable = { unavailable += it },
        )

        suspend fun identity(ids: Pair<Long, Long>): SecondaryContentIdentity = if (stack == Stack.MANGA) {
            requireNotNull(mangaHandler).await(inTransaction = true) {
                val parent = mangaQueries.getMangaById(ids.first).executeAsOne()
                val child = chapterQueries.getChapterById(ids.second).executeAsOne()
                SecondaryContentIdentity(
                    ids.first, parent.source_id, parent.remote_url, ids.second, child.remote_url,
                    syncIncorporationQueries.generation("edition", ids.first).executeAsOne(),
                    syncIncorporationQueries.generation("item", ids.second).executeAsOne(),
                    syncQueries.getBindingSnapshotsForLocal("edition", ids.first).map { it.toString() }.toSet(),
                    syncQueries.getBindingSnapshotsForLocal("item", ids.second).map { it.toString() }.toSet(),
                )
            }
        } else {
            requireNotNull(animeHandler).await(inTransaction = true) {
                val parent = animeQueries.getAnimeById(ids.first).executeAsOne()
                val child = episodeQueries.getEpisodeById(ids.second).executeAsOne()
                SecondaryContentIdentity(
                    ids.first, parent.source_id, parent.remote_url, ids.second, child.remote_url,
                    syncIncorporationQueries.generation("edition", ids.first).executeAsOne(),
                    syncIncorporationQueries.generation("item", ids.second).executeAsOne(),
                    syncQueries.getBindingSnapshotsForLocal("edition", ids.first).map { it.toString() }.toSet(),
                    syncQueries.getBindingSnapshotsForLocal("item", ids.second).map { it.toString() }.toSet(),
                )
            }
        }

        fun delete(id: Long) {
            driver.execute(null, "DELETE FROM $titleTable WHERE id=$id", 0)
        }

        fun scalar(sql: String): String? = driver.executeQuery(null, sql, { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null)
        }, 0).value

        override fun close() = driver.close()
    }

    companion object {
        @JvmStatic
        fun replacements() = Stack.entries.flatMap { stack ->
            listOf(false, true).map { Arguments.of(stack, it) }
        }
    }
}
