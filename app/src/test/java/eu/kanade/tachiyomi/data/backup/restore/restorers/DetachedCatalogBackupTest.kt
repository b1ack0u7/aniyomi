package eu.kanade.tachiyomi.data.backup.restore.restorers

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.importer.BackupImportReader
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class DetachedCatalogBackupTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `backup preserves detached personal state without inventing catalog rows on restore`(stack: Stack) =
        runBlocking<Unit> {
            val options = BackupOptions(categories = false, tracking = false)
            if (stack == Stack.MANGA) {
                DuplicateBackupRestoreTest.MangaFixture().use { source ->
                    val child = BackupChapter(
                        "/missing",
                        "Missing chapter",
                        read = true,
                        bookmark = true,
                        lastPageRead = 51,
                        catalogAvailable = false,
                    )
                    source.restorer.restore(
                        BackupManga(
                            1,
                            "/title",
                            "Title",
                            favorite = false,
                            chapters = listOf(child),
                            history = listOf(BackupHistory(child.url, 123456, 78, child.historyMetadata())),
                        ),
                        emptyList(),
                    )
                    val parent = requireNotNull(source.titles.getMangaByUrlAndSourceId("/title", 1))
                    source.chapters.getChapterByMangaId(parent.id) shouldBe emptyList()
                    val saved = source.creator(options).toList().single()
                    saved.chapters.single().catalogAvailable shouldBe false
                    saved.history.single().chapter?.catalogAvailable shouldBe false
                    val bytes = ProtoBuf.encodeToByteArray(
                        Backup.serializer(),
                        Backup(backupManga = listOf(saved), isLegacy = false),
                    )
                    BackupImportReader().read(bytes).manga.titles.single().items.single().catalogAvailable shouldBe
                        false
                    DuplicateBackupRestoreTest.MangaFixture().use { target ->
                        target.restorer.restore(saved, emptyList())
                        val title = requireNotNull(target.titles.getMangaByUrlAndSourceId("/title", 1))
                        target.chapters.getChapterByMangaId(title.id) shouldBe emptyList()
                        val returned = target.chapters.syncChapters(
                            listOf(Chapter.create().copy(mangaId = title.id, url = child.url, name = "Returned")),
                            emptyList(),
                            emptyList(),
                        ).single()
                        returned.read shouldBe true
                        returned.bookmark shouldBe true
                        returned.lastPageRead shouldBe 51L
                        target.db.historyQueries.getHistoryByMangaId(title.id).executeAsOne().last_read?.time
                            .shouldBe(123456L)
                    }
                }
            } else {
                DuplicateBackupRestoreTest.AnimeFixture().use { source ->
                    val child = BackupEpisode(
                        "/missing",
                        "Missing episode",
                        seen = true,
                        bookmark = true,
                        lastSecondSeen = 51,
                        fillermark = true,
                        catalogAvailable = false,
                    )
                    source.restorer.restore(
                        BackupAnime(
                            1,
                            "/title",
                            "Title",
                            favorite = false,
                            episodes = listOf(child),
                            history = listOf(BackupAnimeHistory(child.url, 123456, episode = child.historyMetadata())),
                        ),
                        emptyList(),
                        parentId = null,
                    )
                    val parent = requireNotNull(source.titles.getAnimeByUrlAndSourceId("/title", 1))
                    source.episodes.getEpisodeByAnimeId(parent.id) shouldBe emptyList()
                    val saved = source.creator(options).toList().single()
                    saved.episodes.single().catalogAvailable shouldBe false
                    saved.history.single().episode?.catalogAvailable shouldBe false
                    val bytes = ProtoBuf.encodeToByteArray(
                        Backup.serializer(),
                        Backup(backupAnime = listOf(saved), isLegacy = false),
                    )
                    BackupImportReader().read(bytes).anime.titles.single().items.single().catalogAvailable shouldBe
                        false
                    DuplicateBackupRestoreTest.AnimeFixture().use { target ->
                        target.restorer.restore(saved, emptyList(), parentId = null)
                        val title = requireNotNull(target.titles.getAnimeByUrlAndSourceId("/title", 1))
                        target.episodes.getEpisodeByAnimeId(title.id) shouldBe emptyList()
                        val returned = target.episodes.syncEpisodes(
                            listOf(Episode.create().copy(animeId = title.id, url = child.url, name = "Returned")),
                            emptyList(),
                            emptyList(),
                        ).single()
                        returned.seen shouldBe true
                        returned.bookmark shouldBe true
                        returned.lastSecondSeen shouldBe 51L
                        returned.fillermark shouldBe true
                        target.db.anime_historyQueries.getHistoryByAnimeId(title.id).executeAsOne().last_seen?.time
                            .shouldBe(123456L)
                    }
                }
            }
        }

    @Test
    fun `missing availability flag decodes as active and old decoders retain detached progress`() {
        val old = PriorCatalogItem("/item", "Item", true, true, 51)
        val previousBytes = ProtoBuf.encodeToByteArray(PriorCatalogItem.serializer(), old)
        ProtoBuf.decodeFromByteArray(BackupChapter.serializer(), previousBytes).catalogAvailable shouldBe true
        ProtoBuf.decodeFromByteArray(BackupEpisode.serializer(), previousBytes).catalogAvailable shouldBe true
        val chapter =
            BackupChapter("/item", "Item", read = true, bookmark = true, lastPageRead = 51, catalogAvailable = false)
        val episode =
            BackupEpisode("/item", "Item", seen = true, bookmark = true, lastSecondSeen = 51, catalogAvailable = false)
        val chapterBytes = ProtoBuf.encodeToByteArray(BackupChapter.serializer(), chapter)
        val episodeBytes = ProtoBuf.encodeToByteArray(BackupEpisode.serializer(), episode)
        ProtoBuf.decodeFromByteArray(PriorCatalogItem.serializer(), chapterBytes) shouldBe old
        ProtoBuf.decodeFromByteArray(PriorCatalogItem.serializer(), episodeBytes) shouldBe old
    }

    @Serializable
    private data class PriorCatalogItem(
        @ProtoNumber(1) val url: String,
        @ProtoNumber(2) val name: String,
        @ProtoNumber(4) val completed: Boolean,
        @ProtoNumber(5) val bookmark: Boolean,
        @ProtoNumber(6) val position: Long,
    )
}
