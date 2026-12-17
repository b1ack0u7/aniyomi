package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.content.SharedPreferences
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadStore
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadStore
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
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

class NotificationDownloadStoreTest {
    @BeforeEach
    fun setup() = mockkObject(NotificationDownloadRows)

    @AfterEach
    fun cleanup() = unmockkObject(NotificationDownloadRows)

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `protected restore retains owner and uses current public metadata without personal writes`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            val proof = f.add()
            f.manga = f.manga.copy(title = "Updated public title")
            f.anime = f.anime.copy(title = "Updated public title")
            f.chapter = f.chapter.copy(bookmark = true, lastPageRead = 73, name = "Updated public child")
            f.episode = f.episode.copy(
                bookmark = true,
                fillermark = true,
                lastSecondSeen = 73,
                name = "Updated public child",
            )
            f.restore().single().let {
                it.proof shouldBe proof
                it.title shouldBe "Updated public title"
                it.childName shouldBe "Updated public child"
                it.position shouldBe 73L
                it.bookmark shouldBe true
            }
            f.expired shouldBe 0
            f.published shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failure update and explicit retry retain the same proof and queue order`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        val proof = f.add()
        val before = f.record(proof).order
        f.update(proof, failed = true)
        f.record(proof).order shouldBe before
        f.record(proof).proof shouldBe proof
        f.restore().single().failed shouldBe true
        f.update(proof, failed = false)
        f.record(proof).order shouldBe before
        f.restore().single().failed shouldBe false
        f.values.keys shouldBe setOf(proof.key)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing extension preserves a valid pending command for a later restore`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        val proof = f.add()
        val before = f.values.toMap()
        f.available = false
        f.restore() shouldBe emptyList()
        f.values shouldBe before
        f.expired shouldBe 0
        f.unavailable shouldBe 1
        f.available = true
        f.restore().single().proof shouldBe proof
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired proof also retires only its captured ambiguous legacy slot and cannot revive later`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            f.addLegacy()
            val proof = f.add()
            f.valid = false
            f.restore() shouldBe emptyList()
            f.expired shouldBe 1
            f.values shouldBe emptyMap()
            f.valid = true
            f.restore() shouldBe emptyList()
            f.values.containsKey(proof.key) shouldBe false
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `protected identity wins an observed legacy duplicate without losing its proof`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            f.addLegacy()
            val proof = f.add()
            f.restore().single().proof shouldBe proof
            f.values.keys shouldBe setOf(proof.key)
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an older worker cannot update or remove a newer command for the same item`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        val old = f.add()
        f.remove(old)
        val current = f.add()
        val before = f.values.toMap()
        f.update(old, failed = true)
        f.remove(old)
        f.values shouldBe before
        f.restore().single().proof shouldBe current
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a concurrent enqueue is preserved instead of restoring or deleting the old owner`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            val old = f.add()
            var newer: NotificationDownloadProof? = null
            f.beforePublish = { newer = f.add() }
            f.restore() shouldBe emptyList()
            f.values.keys shouldBe setOf(newer!!.key)
            f.values.containsKey(old.key) shouldBe false
            f.restore().single().proof shouldBe newer
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stack clear leaves the other stack while legacy clear recognizes the new prefix`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            val proof = f.add()
            val otherStack = if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA
            val other = NotificationDownloadProof.captured(otherStack, f.identity)
            f.values[other.key] = f.encode(other)
            f.clear()
            f.values.keys shouldBe setOf(other.key)
            proof.key.startsWith("v1:${if (stack == Stack.MANGA) "manga" else "anime"}:") shouldBe true
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a malformed typed envelope never falls back to legacy ids`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        val proof = f.add()
        val fields = if (stack == Stack.MANGA) "mangaId" to "chapterId" else "animeId" to "episodeId"
        f.values[proof.key] = """{"${fields.first}":7,"${fields.second}":8,"order":0,"identityVersion":1}"""
        f.restore() shouldBe emptyList()
        f.values shouldBe emptyMap()
        f.expired shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failed expiration commit cannot publish a queue`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.add()
        f.valid = false
        f.commitSuccess = false
        shouldThrow<IllegalStateException> { f.restore() }
        f.published shouldBe 0
    }

    private data class Restored(
        val proof: NotificationDownloadProof?,
        val title: String,
        val childName: String,
        val position: Long,
        val bookmark: Boolean,
        val failed: Boolean,
    )

    private class Fixture(val stack: Stack) {
        val values = linkedMapOf<String, String>()
        val json = Json { ignoreUnknownKeys = true }
        val identity = SecondaryContentIdentity(7, 3, "/title", 8, "/item", 20, 30, emptySet(), emptySet())
        var manga = Manga.create().copy(id = 7, source = 3, url = "/title", title = "Original public title")
        var anime = Anime.create().copy(id = 7, source = 3, url = "/title", title = "Original public title")
        var chapter = Chapter.create().copy(id = 8, mangaId = 7, url = "/item")
        var episode = Episode.create().copy(id = 8, animeId = 7, url = "/item")
        var available = true
        var valid = true
        var commitSuccess = true
        var beforePublish: (() -> Unit)? = null
        var expired = 0
        var unavailable = 0
        var published = 0
        private val context = mockk<Context>()
        private val preferences = mockk<SharedPreferences>()
        private val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        private val mangaSource = mockk<HttpSource>()
        private val animeSource = mockk<AnimeHttpSource>()
        private val mangaSources = mockk<MangaSourceManager>()
        private val animeSources = mockk<AnimeSourceManager>()
        private val getManga = mockk<GetManga>()
        private val getAnime = mockk<GetAnime>()
        private val getChapters = mockk<GetChaptersByMangaId>()
        private val getEpisodes = mockk<GetEpisodesByAnimeId>()
        private val migration = mockk<DownloadQueueMigration>()

        init {
            val storageName = LibrarySyncPlatform.privateStoreName("active_downloads")
            every { context.getSharedPreferences(storageName, Context.MODE_PRIVATE) } returns preferences
            every { preferences.all } answers { values.toMap() }
            every { preferences.getString(any(), any()) } answers { values[firstArg()] ?: secondArg() }
            every { preferences.edit() } returns editor
            every { editor.putString(any(), any()) } answers {
                values[firstArg()] = secondArg()
                editor
            }
            every { editor.remove(any()) } answers {
                values.remove(firstArg<String>())
                editor
            }
            every { editor.commit() } answers { commitSuccess }
            every { mangaSources.get(3) } answers { if (available) mangaSource else null }
            every { animeSources.get(3) } answers { if (available) animeSource else null }
            coEvery { getManga.await(7) } answers { manga }
            coEvery { getAnime.await(7) } answers { anime }
            coEvery { getChapters.await(7, false) } answers { listOf(chapter) }
            coEvery { getEpisodes.await(7) } answers { listOf(episode) }
            coEvery { NotificationDownloadRows.restoreManga(any(), any()) } coAnswers {
                val proofs = firstArg<List<NotificationDownloadProof>>()
                val publish = secondArg<(Map<String, Pair<Manga, Chapter>?>) -> List<MangaDownload>>()
                beforePublish?.also { beforePublish = null }?.invoke()
                publish(proofs.associate { it.commandId to (if (valid) manga to chapter else null) })
            }
            coEvery { NotificationDownloadRows.restoreAnime(any(), any()) } coAnswers {
                val proofs = firstArg<List<NotificationDownloadProof>>()
                val publish = secondArg<(Map<String, Pair<Anime, Episode>?>) -> List<AnimeDownload>>()
                beforePublish?.also { beforePublish = null }?.invoke()
                publish(proofs.associate { it.commandId to (if (valid) anime to episode else null) })
            }
        }

        private fun mangaStore() = MangaDownloadStore(
            context,
            mangaSources,
            json,
            getManga,
            getChapters,
            migration,
            onNotificationExpired = { expired += it },
            onNotificationUnavailable = { unavailable += it },
        )
        private fun animeStore() = AnimeDownloadStore(
            context,
            animeSources,
            json,
            getAnime,
            getEpisodes,
            migration,
            onNotificationExpired = { expired += it },
            onNotificationUnavailable = { unavailable += it },
        )

        fun add(): NotificationDownloadProof {
            val proof = NotificationDownloadProof.captured(stack, identity)
            when (stack) {
                Stack.MANGA -> mangaStore().addAll(listOf(MangaDownload(mangaSource, manga, chapter, proof)))
                Stack.ANIME -> animeStore().addAll(
                    listOf(
                        AnimeDownload(animeSource, anime, episode, notificationProof = proof),
                    ),
                )
            }
            return proof
        }

        fun addLegacy() {
            when (stack) {
                Stack.MANGA -> mangaStore().addAll(listOf(MangaDownload(mangaSource, manga, chapter)))
                Stack.ANIME -> animeStore().addAll(listOf(AnimeDownload(animeSource, anime, episode)))
            }
        }

        fun update(proof: NotificationDownloadProof, failed: Boolean) {
            when (stack) {
                Stack.MANGA -> mangaStore().update(
                    MangaDownload(mangaSource, manga, chapter, proof).apply {
                        status = if (failed) MangaDownload.State.ERROR else MangaDownload.State.QUEUE
                    },
                )
                Stack.ANIME -> animeStore().update(
                    AnimeDownload(animeSource, anime, episode, notificationProof = proof).apply {
                        status = if (failed) AnimeDownload.State.ERROR else AnimeDownload.State.QUEUE
                    },
                )
            }
        }

        fun remove(proof: NotificationDownloadProof) {
            when (stack) {
                Stack.MANGA -> mangaStore().remove(MangaDownload(mangaSource, manga, chapter, proof))
                Stack.ANIME -> animeStore().remove(
                    AnimeDownload(animeSource, anime, episode, notificationProof = proof),
                )
            }
        }

        fun clear() {
            when (stack) {
                Stack.MANGA -> mangaStore().clear()
                Stack.ANIME -> animeStore().clear()
            }
        }

        suspend fun restore(): List<Restored> = when (stack) {
            Stack.MANGA -> mangaStore().restore { published += it.size }.map {
                Restored(
                    it.notificationProof,
                    it.manga.title,
                    it.chapter.name,
                    it.chapter.lastPageRead,
                    it.chapter.bookmark,
                    it.status == MangaDownload.State.ERROR,
                )
            }
            Stack.ANIME -> animeStore().restore { published += it.size }.map {
                Restored(
                    it.notificationProof,
                    it.anime.title,
                    it.episode.name,
                    it.episode.lastSecondSeen,
                    it.episode.bookmark,
                    it.status == AnimeDownload.State.ERROR,
                )
            }
        }

        fun encode(proof: NotificationDownloadProof) = json.encodeToString(
            NotificationDownloadEnvelope(NotificationDownloadRecord(proof, 0)),
        )

        fun record(proof: NotificationDownloadProof) =
            json.decodeFromString<NotificationDownloadEnvelope>(values.getValue(proof.key)).notificationDownload
    }
}
