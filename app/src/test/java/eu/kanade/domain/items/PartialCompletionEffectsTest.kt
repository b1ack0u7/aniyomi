package eu.kanade.domain.items

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import eu.kanade.domain.download.anime.interactor.DeleteEpisodeDownload
import eu.kanade.domain.download.manga.interactor.DeleteChapterDownload
import eu.kanade.domain.items.chapter.interactor.SetReadStatus
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.repository.EpisodeRepository

class PartialCompletionEffectsTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `real central producer deletes only accepted completed child in a partially conflicting batch`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val replica = SimulatedReplica("collection", stack, "epoch", "phone")
        val repository = mockk<SyncPersistence>()
        val authored = mutableListOf<StoredOperation>()
        val submitted = mutableListOf<SyncCommand>()
        val edition = EditionKey("collection", stack, 1, "/title")
        val itemKeys = listOf("/first", "/second").map { ItemKey(edition.id, it) }
        replica.author(DeclareEdition(edition, "Title", "Fixture"))
        itemKeys.forEach { replica.author(DeclareItem(it, "Item")) }
        every { repository.scope } returns SyncScope("collection", "epoch", "phone")
        coEvery { repository.state() } answers { replica.state }
        coEvery { repository.categoryBindings() } returns emptyMap()
        coEvery { repository.authorBatch(any(), any()) } coAnswers {
            val commands = firstArg<List<SyncCommand>>()
            submitted += commands
            commands.map { command ->
                val context = replica.context()
                StoredOperation.create(
                    Operation(
                        "collection", stack, "epoch", "phone", context.getValue("phone") + 1,
                        command.operationId, command.payload, context, command.basis,
                    ),
                ).also {
                    replica.receive(it)
                    authored += it
                }
            }
        }
        ContentSessions.provider = ContentSyncProvider { _, _, child ->
            ContentSyncTarget(repository, edition, itemKeys[if (child == 8L) 0 else 1])
        }
        val identities = itemKeys.mapIndexed { index, item ->
            SecondaryContentIdentity(7, 1, "/title", 8L + index, item.url)
        }
        val view = SecondaryContentSession(stack)
        view.observe(identities)
        val root = ProgressCycles.editionRoot("collection", stack, edition.id)
        replica.author(
            SetCompletion(
                edition.id,
                itemKeys.first().id,
                CycleRef(root, ProgressCycles.itemRoot(root, itemKeys[0].id)),
                false,
                true,
            ),
        )
        fun projectedCompletion(url: String): Boolean {
            val item = itemKeys.single { it.url == url }
            val field = FieldRef(
                Field.COMPLETION,
                edition.id,
                item.id,
                cycle = CycleRef(root, ProgressCycles.itemRoot(root, item.id)),
            )
            return (replica.state.registers[field]?.value as? Value.BooleanValue)?.value == true
        }
        val batch = view.prepare(identities.map { SecondaryContentMutation(it, completion = true) })
        val preferences = mockk<DownloadPreferences>()
        every { preferences.removeAfterMarkedAsRead().get() } returns true
        if (stack == Stack.MANGA) {
            val parent = Manga.create().copy(id = 7, source = 1, url = "/title")
            val children = itemKeys.mapIndexed { index, item ->
                Chapter.create().copy(id = 8L + index, mangaId = 7, url = item.url)
            }
            val manga = mockk<MangaRepository>()
            val chapters = mockk<ChapterRepository>(relaxed = true)
            val deletion = mockk<DeleteChapterDownload>(relaxed = true)
            coEvery { manga.getMangaById(7) } returns parent
            coEvery { chapters.getChapterById(any()) } answers {
                children.single { it.id == firstArg<Long>() }.let { it.copy(read = projectedCompletion(it.url)) }
            }
            val producer = SetReadStatus(preferences, deletion, manga, chapters, getIncognitoState = { false })
            producer.await(true, *children.toTypedArray(), decision = batch) shouldBe SetReadStatus.Result.Success
            coVerify(exactly = 1) { deletion.awaitAll(parent, children.last().copy(read = true)) }
            coVerify(exactly = 1) { deletion.awaitAll(any(), any()) }
            coVerify(exactly = 0) { chapters.updateAllChapters(any()) }
        } else {
            val parent = Anime.create().copy(id = 7, source = 1, url = "/title")
            val children = itemKeys.mapIndexed { index, item ->
                Episode.create().copy(id = 8L + index, animeId = 7, url = item.url)
            }
            val anime = mockk<AnimeRepository>()
            val episodes = mockk<EpisodeRepository>(relaxed = true)
            val deletion = mockk<DeleteEpisodeDownload>(relaxed = true)
            val privacy = mockk<GetAnimeIncognitoState>()
            every { privacy.await(any()) } returns false
            coEvery { anime.getAnimeById(7) } returns parent
            coEvery { episodes.getEpisodeById(any()) } answers {
                children.single { it.id == firstArg<Long>() }.let { it.copy(seen = projectedCompletion(it.url)) }
            }
            val producer = SetSeenStatus(preferences, deletion, anime, episodes, privacy)
            producer.await(true, *children.toTypedArray(), decision = batch) shouldBe SetSeenStatus.Result.Success
            coVerify(exactly = 1) { deletion.awaitAll(parent, children.last().copy(seen = true)) }
            coVerify(exactly = 1) { deletion.awaitAll(any(), any()) }
            coVerify(exactly = 0) { episodes.updateAllEpisodes(any()) }
        }
        coVerify(exactly = 1) { repository.authorBatch(any(), any()) }
        val outgoing = replica.outbox + authored
        outgoing.size shouldBe 6
        outgoing.map { it.operation.operationId }.distinct().size shouldBe 6
        replica.operations.map { it.operation.operationId }.toSet() shouldBe
            outgoing.map { it.operation.operationId }.toSet()
        submitted.size shouldBe 2
        authored.map { it.operation.operationId } shouldBe submitted.map { it.operationId }
        authored.all { it.operation.operationId in replica.state.appliedOperationIds } shouldBe true
        batch.permitsEffects(identities.first()) shouldBe false
        batch.permitsEffects(identities.last()) shouldBe true
    }
}
