package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.Database
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.mi.data.AnimeDatabase

class LibrarySyncBindingsBatchTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `batch target lookup preserves order missing rows and parent ownership`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, child) = fixture.seed()
            val (other, _) = fixture.seed("/other", "/other-item")
            val scope = SyncScope("collection", "epoch", "phone")
            val edition = EditionKey(scope.collectionId, stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            fixture.bind(parent, child, edition, item)
            var transactions = 0
            val manga = fixture.mangaHandler?.let { handler ->
                object : MangaDatabaseHandler by handler {
                    override suspend fun <T> await(inTransaction: Boolean, block: suspend Database.() -> T): T {
                        transactions++
                        inTransaction shouldBe true
                        return handler.await(inTransaction, block)
                    }
                }
            } ?: mockk()
            val anime = fixture.animeHandler?.let { handler ->
                object : AnimeDatabaseHandler by handler {
                    override suspend fun <T> await(inTransaction: Boolean, block: suspend AnimeDatabase.() -> T): T {
                        transactions++
                        inTransaction shouldBe true
                        return handler.await(inTransaction, block)
                    }
                }
            } ?: mockk()
            val bindings = LibrarySyncBindings(manga, anime)
            val identities = listOf(
                SecondaryContentIdentity(parent, 1, "/title", child, "/item"),
                SecondaryContentIdentity(parent, 1, "/title"),
                SecondaryContentIdentity(other, 1, "/other", child, "/item"),
            ) + (1000L..1900L).map { SecondaryContentIdentity(it, 1, "/missing/$it") } +
                SecondaryContentIdentity(parent, 1, "/title", child, "/item")
            val result = bindings.findAll(stack, scope, identities)
            transactions shouldBe 1
            result.take(3) shouldBe listOf(LibrarySyncBinding(edition, item), LibrarySyncBinding(edition, null), null)
            result.drop(3).dropLast(1).all { it == null } shouldBe true
            result.last() shouldBe result.first()
            result shouldBe identities.map { bindings.find(stack, scope, it.editionId, it.itemId) }
            bindings.findAll(stack, scope.copy(dataEpoch = "foreign"), identities).all { it == null } shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ambiguous bindings fail closed instead of choosing an arbitrary collection`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (parent, child) = fixture.seed()
            val scope = SyncScope("collection", "epoch", "phone")
            val edition = EditionKey(scope.collectionId, stack, 1, "/title")
            fixture.bind(parent, child, edition, ItemKey(edition.id, "/item"))
            val foreignScope = fixture.scopeRowId("foreign", "epoch")
            fixture.execute(
                "INSERT INTO sync_binding VALUES " +
                    "($foreignScope, 'edition', 'foreign-id', $parent, 1, NULL, 'url')",
            )
            val bindings = LibrarySyncBindings(fixture.mangaHandler ?: mockk(), fixture.animeHandler ?: mockk())
            assertThrows<IllegalStateException> {
                bindings.findAll(stack, scope, listOf(SecondaryContentIdentity(parent, 1, "/title")))
            }
        }
    }

    private suspend fun SyncSqliteFixture.bind(parent: Long, child: Long, edition: EditionKey, item: ItemKey) {
        val mainScope = scopeRowId("collection", "epoch")
        execute(
            "INSERT INTO sync_binding VALUES ($mainScope, 'edition', '${edition.id}', $parent, 1, NULL, " +
                "'${ItemKey(edition.id, edition.url).urlHash}')",
        )
        execute(
            "INSERT INTO sync_binding VALUES ($mainScope, 'item', '${item.id}', $child, NULL, " +
                "'${edition.id}', '${item.urlHash}')",
        )
    }
}
