package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SecondaryContentWriterIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `checked legacy selection commits personal fields without creating sync metadata or history`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val identities = f.identities()
            f.writer().write(
                identities.map {
                    SecondaryContentMutation(
                        it,
                        completion = true,
                        bookmark = true,
                        filler = true.takeIf {
                            stack ==
                                Stack.ANIME
                        },
                    )
                },
            ) { true }
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "2"
            f.scalar("SELECT SUM(user_bookmark) FROM ${f.itemTable}") shouldBe "2"
            if (stack == Stack.ANIME) f.scalar("SELECT SUM(user_fillermark) FROM episode") shouldBe "2"
            f.assertNoSyncMetadata()
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `second legacy projection failure rolls back all selected content and allows exact retry`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val identities = f.identities()
            f.execute(
                "CREATE TRIGGER legacy_abort BEFORE UPDATE OF ${f.completionColumn} ON ${f.itemTable} " +
                    "WHEN NEW.id=${identities.last().itemId} BEGIN SELECT RAISE(ABORT, 'second legacy item'); END",
            )
            val mutations = identities.map { SecondaryContentMutation(it, completion = true, bookmark = true) }
            assertThrows<Exception> { f.writer().write(mutations) { true } }
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT SUM(user_bookmark) FROM ${f.itemTable}") shouldBe "0"
            f.assertNoSyncMetadata()
            f.execute("DROP TRIGGER legacy_abort")
            f.writer().write(mutations) { true }
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "2"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `parent replacement after app preflight is rejected inside the legacy transaction`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val identities = f.identities()
            f.execute("UPDATE ${f.titleTable} SET remote_url='/replacement' WHERE id=${identities.last().editionId}")
            f.initializePublicConnection()
            val before = f.durableBytes()
            assertThrows<IllegalArgumentException> {
                f.writer().write(identities.map { SecondaryContentMutation(it, completion = true) }) { true }
            }
            f.durableBytes() shouldBe before
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
            f.assertNoSyncMetadata()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `child replacement after app preflight is rejected inside the legacy transaction`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val identities = f.identities()
            f.execute("UPDATE ${f.itemTable} SET remote_url='/replacement' WHERE id=${identities.last().itemId}")
            f.initializePublicConnection()
            val before = f.durableBytes()
            assertThrows<IllegalArgumentException> {
                f.writer().write(identities.map { SecondaryContentMutation(it, bookmark = true) }) { true }
            }
            f.durableBytes() shouldBe before
            f.scalar("SELECT SUM(user_bookmark) FROM ${f.itemTable}") shouldBe "0"
            f.assertNoSyncMetadata()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired context is checked inside transaction before any persistent bytes are changed`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val identities = f.identities()
            val before = f.durableBytes()
            assertThrows<IllegalStateException> {
                f.writer().write(identities.map { SecondaryContentMutation(it, completion = true) }) { false }
            }
            f.durableBytes() shouldBe before
            f.assertNoSyncMetadata()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy favorites and memberships preserve progress and local category presentation atomically`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val identities = f.identities().map { it.copy(itemId = -1, itemUrl = null) }
            f.seedCategory(9, "Local", flags = 41, hidden = true)
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=77")
            f.writer().write(
                identities.map {
                    SecondaryContentMutation(it, favorite = false, memberships = setOf(9))
                },
            ) {
                true
            }
            f.scalar("SELECT SUM(favorite) FROM ${f.titleTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id=9") shouldBe "2"
            f.scalar("SELECT SUM(${f.progressColumn}) FROM ${f.itemTable}") shouldBe "154"
            f.scalar("SELECT flags FROM category WHERE id=9") shouldBe "41"
            f.scalar("SELECT hidden FROM category WHERE id=9") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            f.assertNoSyncMetadata()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failing second legacy membership rolls back all favorite changes and memberships`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val identities = f.identities().map { it.copy(itemId = -1, itemUrl = null) }
            f.seedCategory(9, "Local")
            f.execute("UPDATE ${f.titleTable} SET favorite=1")
            f.execute(
                "CREATE TRIGGER legacy_membership_abort BEFORE INSERT ON ${f.membershipTable} " +
                    "WHEN NEW.${f.titleTable}_id=${identities.last().editionId} " +
                    "BEGIN SELECT RAISE(ABORT, 'second legacy membership'); END",
            )
            assertThrows<Exception> {
                f.writer().write(
                    identities.map {
                        SecondaryContentMutation(it, favorite = false, memberships = setOf(9))
                    },
                ) {
                    true
                }
            }
            f.scalar("SELECT SUM(favorite) FROM ${f.titleTable}") shouldBe "2"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
            f.assertNoSyncMetadata()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `previously enrolled local row cannot silently use legacy writer when provider is absent`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val identities = f.identities()
            val first = identities.first()
            f.repository().bindEdition(EditionKey("collection", stack, first.sourceId, first.url), first.editionId)
            val before = f.durableBytes()
            assertThrows<IllegalArgumentException> {
                f.writer().write(identities.map { SecondaryContentMutation(it, completion = true) }) { true }
            }
            f.durableBytes() shouldBe before
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }

    private suspend fun SyncSqliteFixture.initializePublicConnection() {
        if (stack == Stack.MANGA) {
            requireNotNull(mangaHandler).await(inTransaction = true) {
                categoryQueries.getCategory(0).executeAsOne()
            }
        } else {
            requireNotNull(animeHandler).await(inTransaction = true) {
                categoryQueries.getCategory(0).executeAsOne()
            }
        }
    }

    private suspend fun SyncSqliteFixture.identities() = (1..2).map { index ->
        val url = "/legacy-$index"
        val (parent, child) = seed(url = url)
        SecondaryContentIdentity(parent, 1, url, child, "/item")
    }

    private fun SyncSqliteFixture.writer(): SecondaryContentWriter = when (stack) {
        Stack.MANGA -> MangaSecondaryContentWriter(requireNotNull(mangaHandler))
        Stack.ANIME -> AnimeSecondaryContentWriter(requireNotNull(animeHandler))
    }

    private suspend fun SyncSqliteFixture.assertNoSyncMetadata() {
        scalar("SELECT COUNT(*) FROM sync_scope") shouldBe "0"
        scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
        scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        scalar("SELECT COUNT(*) FROM sync_checkpoint") shouldBe "0"
        scalar("SELECT COUNT(*) FROM sync_binding") shouldBe "0"
    }

    private fun SyncSqliteFixture.durableBytes() = directory.toFile().listFiles().orEmpty()
        .filter { it.name.endsWith(".db") || it.name.endsWith("-wal") }
        .associate { it.name to it.readBytes().toList() }
}
