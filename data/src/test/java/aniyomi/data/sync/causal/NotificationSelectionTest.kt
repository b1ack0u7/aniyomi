package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class NotificationSelectionTest {
    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @MethodSource("destinations")
    fun `original completed member replaced after prepare rejects the remaining write atomically`(
        stack: Stack,
        scoped: Boolean,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val b = f.bound(scoped)
            val original = b.identities
            f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=${original.last().itemId}")
            val view = SecondaryContentSession(stack)
            view.observe(original)
            val batch = view.prepare(listOf(b.mutation(original.first())))
            f.execute(
                "UPDATE sync_incorporation_row SET generation=generation+100 " +
                    "WHERE entity_kind='item' AND local_id=${original.last().itemId}",
            )
            val outbox = b.repository.outbox()
            assertThrows<IllegalArgumentException> { batch.commit { f.writer().write(batch.mutations) { true } } }
            b.repository.outbox() shouldBe outbox
            f.scalar(
                "SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${original.first().itemId}",
            ) shouldBe "0"
            batch.permitsEffects shouldBe false
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @MethodSource("destinations")
    fun `binding changed only on omitted original member rejects the entire completion`(
        stack: Stack,
        scoped: Boolean,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val b = f.bound(scoped)
            val view = SecondaryContentSession(stack)
            view.observe(b.identities)
            val batch = view.prepare(listOf(b.mutation(b.identities.first())))
            val omitted = b.identities.last()
            val otherScope = f.scopeRowId("other", "epoch")
            f.execute(
                "INSERT INTO sync_binding VALUES($otherScope,'item','extra',${omitted.itemId}," +
                    "1,'parent','fingerprint')",
            )
            val before = b.repository.outbox()
            assertThrows<IllegalArgumentException> { batch.commit { f.writer().write(batch.mutations) { true } } }
            b.repository.outbox() shouldBe before
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @MethodSource("destinations")
    fun `projection abort rolls back selected content and retry retains exact command identity`(
        stack: Stack,
        scoped: Boolean,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val b = f.bound(scoped)
            val view = SecondaryContentSession(stack)
            view.observe(b.identities)
            val batch = view.prepare(b.identities.map(b::mutation))
            val before = b.repository.outbox()
            f.execute(
                "CREATE TRIGGER notification_abort BEFORE UPDATE OF ${f.completionColumn} ON ${f.itemTable} " +
                    "WHEN NEW.id=${b.identities.last().itemId} BEGIN SELECT RAISE(ABORT, 'notification'); END",
            )
            assertThrows<Exception> { batch.commit { f.writer().write(batch.mutations) { true } } }
            b.repository.outbox() shouldBe before
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
            batch.permitsEffects shouldBe false
            f.execute("DROP TRIGGER notification_abort")
            batch.commit { f.writer().write(batch.mutations) { true } } shouldBe true
            val committed = b.repository.outbox()
            committed.size shouldBe before.size + if (scoped) 2 else 0
            batch.commit { error("duplicate writer") } shouldBe false
            b.repository.outbox() shouldBe committed
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "2"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            f.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @ParameterizedTest
    @MethodSource("stacks")
    fun `orphan binding by exact source and URL blocks legacy notification despite null provider`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val b = f.bound(false)
            val identity = b.identities.first()
            val hash = ItemKey("fingerprint", identity.url).urlHash
            val lostScope = f.scopeRowId("lost", "epoch")
            f.execute("INSERT INTO sync_binding VALUES($lostScope,'edition','orphan',NULL,1,NULL,'$hash')")
            assertThrows<IllegalArgumentException> {
                f.writer().write(listOf(b.mutation(identity))) { true }
            }
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @MethodSource("stacks")
    fun `unseen opposite mark conflicts only its child while another original child permits public effects`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val b = f.bound(true)
            val first = b.identities.first()
            val second = b.identities.last()
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, requireNotNull(first.itemUrl))
            val view = SecondaryContentSession(stack)
            view.observe(b.identities)
            val cycle = b.repository.state().itemCycles.getValue(item.id)
            val opposite = b.repository.author(SetCompletion(edition.id, item.id, cycle, false, true))
            val before = b.repository.outbox().size
            val batch = view.prepare(b.identities.map(b::mutation))
            batch.commit { error("scoped notification used legacy fallback") } shouldBe true
            b.repository.outbox().size shouldBe before + 2
            val authored = b.repository.outbox().takeLast(2)
            authored.all { opposite.operation.operationId !in it.operation.basis } shouldBe true
            batch.permitsEffects(first) shouldBe false
            batch.permitsEffects(second) shouldBe true
            batch.permitsEffects shouldBe false
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${first.itemId}") shouldBe "0"
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${second.itemId}") shouldBe "1"
            b.repository.state().registers.getValue(
                FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle),
            ).candidates.size shouldBe 2
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            batch.commit { error("duplicate legacy fallback") } shouldBe false
            b.repository.outbox().size shouldBe before + 2
        }
    }

    private data class Bound(val repository: SyncPersistence, val identities: List<SecondaryContentIdentity>) {
        fun mutation(identity: SecondaryContentIdentity) = SecondaryContentMutation(
            identity,
            completion = true,
            observedNotificationSelection = identities,
        )
    }

    private suspend fun SyncSqliteFixture.bound(scoped: Boolean): Bound {
        val (parent, first) = seed()
        val second = if (stack == Stack.MANGA) {
            ChapterRepositoryImpl(requireNotNull(mangaHandler)).addAllChapters(
                listOf(Chapter.create().copy(mangaId = parent, url = "/second", name = "Second")),
            ).single().id
        } else {
            EpisodeRepositoryImpl(requireNotNull(animeHandler)).addAllEpisodes(
                listOf(Episode.create().copy(animeId = parent, url = "/second", name = "Second")),
            ).single().id
        }
        val repository = repository()
        val edition = EditionKey("collection", stack, 1, "/title")
        val itemUrls = mapOf(first to "/item", second to "/second")
        if (scoped) {
            repository.bindEdition(edition, parent)
            repository.author(DeclareEdition(edition, "Title", "Fixture"))
            itemUrls.forEach { (id, url) ->
                val key = ItemKey(edition.id, url)
                repository.bindItem(key, id)
                repository.author(DeclareItem(key, "Item"))
            }
            ContentSessions.provider = ContentSyncProvider { s, p, i ->
                require(s == stack && p == parent)
                ContentSyncTarget(repository, edition, itemUrls[i]?.let { ItemKey(edition.id, it) })
            }
        }
        val identities = itemUrls.map { (item, url) ->
            fun base(parentLife: Long, childLife: Long, parentBindings: Set<String>, childBindings: Set<String>) =
                SecondaryContentIdentity(
                    parent, 1, "/title", item, url, parentLife, childLife, parentBindings, childBindings,
                )
            if (stack == Stack.MANGA) {
                requireNotNull(mangaHandler).await(inTransaction = true) {
                    base(
                        syncIncorporationQueries.generation("edition", parent).executeAsOne(),
                        syncIncorporationQueries.generation("item", item).executeAsOne(),
                        syncQueries.getBindingSnapshotsForLocal("edition", parent)
                            .map { it.toString() }.toSet(),
                        syncQueries.getBindingSnapshotsForLocal("item", item).map { it.toString() }.toSet(),
                    )
                }
            } else {
                requireNotNull(animeHandler).await(inTransaction = true) {
                    base(
                        syncIncorporationQueries.generation("edition", parent).executeAsOne(),
                        syncIncorporationQueries.generation("item", item).executeAsOne(),
                        syncQueries.getBindingSnapshotsForLocal("edition", parent)
                            .map { it.toString() }.toSet(),
                        syncQueries.getBindingSnapshotsForLocal("item", item).map { it.toString() }.toSet(),
                    )
                }
            }
        }
        return Bound(repository, identities)
    }

    private fun SyncSqliteFixture.writer(): SecondaryContentWriter = when (stack) {
        Stack.MANGA -> MangaSecondaryContentWriter(requireNotNull(mangaHandler))
        Stack.ANIME -> AnimeSecondaryContentWriter(requireNotNull(animeHandler))
    }

    companion object {
        @JvmStatic
        fun destinations() = Stack.entries.flatMap { stack -> listOf(false, true).map { Arguments.of(stack, it) } }

        @JvmStatic
        fun stacks() = Stack.entries.map { Arguments.of(it) }
    }
}
