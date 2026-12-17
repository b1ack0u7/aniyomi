package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetFiller
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ProjectionTimestampStabilityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `equivalent projections retain old timestamps while actual changes still update native content`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, item) = fixture.seed()
            fixture.scalar("SELECT last_modified_at FROM ${fixture.titleTable} WHERE id = $title") shouldBe "0"
            fixture.scalar("SELECT last_modified_at FROM ${fixture.itemTable} WHERE id = $item") shouldBe "0"
            fixture.auditUpdates()
            val initial = fixture.nativeRows(title, item)

            fixture.projectValues(title, item, false, 0)
            fixture.nativeRows(title, item) shouldBe initial
            fixture.scalar("SELECT COUNT(*) FROM projection_update_audit") shouldBe "0"

            fixture.projectValues(title, item, true, 7)
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "1"
            fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id = $item") shouldBe "1"
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id = $item") shouldBe "1"
            fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id = $item") shouldBe "7"
            if (stack == Stack.ANIME) {
                fixture.scalar("SELECT user_fillermark FROM episode WHERE id = $item") shouldBe "1"
            }
            for (table in listOf(fixture.titleTable, fixture.itemTable)) {
                (fixture.scalar("SELECT last_modified_at FROM $table")!!.toLong() > 0) shouldBe true
                (fixture.scalar("SELECT version FROM $table")!!.toLong() > 0) shouldBe true
            }
            val changed = fixture.nativeRows(title, item)
            fixture.execute("DELETE FROM projection_update_audit")
            fixture.projectValues(title, item, true, 7)
            fixture.nativeRows(title, item) shouldBe changed
            fixture.scalar("SELECT COUNT(*) FROM projection_update_audit") shouldBe "0"

            fixture.projectValues(title, item, false, 0)
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id = $title") shouldBe "0"
            fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id = $item") shouldBe "0"
            fixture.scalar("SELECT user_bookmark FROM ${fixture.itemTable} WHERE id = $item") shouldBe "0"
            fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id = $item") shouldBe "0"
            if (stack == Stack.ANIME) {
                fixture.scalar("SELECT user_fillermark FROM episode WHERE id = $item") shouldBe "0"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unrelated membership and remote replay preserve native rows without discarding equivalent operations`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, _) = fixture.seed()
            val (otherTitle, otherItem) = fixture.seed("/other", "/other-item")
            val scope = SyncScope("collection", "epoch", "phone")
            val repository: SyncPersistence = if (stack == Stack.MANGA) {
                MangaSyncRepository(requireNotNull(fixture.mangaHandler), scope)
            } else {
                AnimeSyncRepository(requireNotNull(fixture.animeHandler), scope)
            }
            val edition = EditionKey("collection", stack, 1, "/title")
            val other = EditionKey("collection", stack, 1, "/other")
            val item = ItemKey(other.id, "/other-item")
            repository.bindEdition(edition, title)
            repository.bindEdition(other, otherTitle)
            repository.bindItem(item, otherItem)
            repository.author(DeclareEdition(edition, "Title", "Source"))
            repository.author(DeclareEdition(other, "Other", "Source"))
            repository.author(DeclareItem(item, "Item"))
            val cycle = repository.state().itemCycles.getValue(item.id)
            repository.author(SetFavorite(other.id, true))
            repository.author(SetBookmark(other.id, item.id, true))
            repository.author(SetCompletion(other.id, item.id, cycle, true, true))
            repository.author(
                Reposition(
                    other.id,
                    item.id,
                    cycle,
                    if (stack == Stack.MANGA) Position.Pages(7) else Position.Milliseconds(7),
                    "initial-progress",
                    emptySet(),
                ),
                operationId = "initial-progress",
            )
            if (stack == Stack.ANIME) repository.author(SetFiller(other.id, item.id, true))
            repository.author(CreateCategory("group", "Group"))
            repository.author(SetMemberships(edition.id, setOf("group")))
            val expected = fixture.nativeRows(otherTitle, otherItem)
            fixture.auditUpdates(otherTitle, otherItem)
            val beforeOutbox = repository.outbox()

            repository.author(SetMemberships(edition.id, emptySet()))
            fixture.nativeRows(otherTitle, otherItem) shouldBe expected
            repository.outbox().size shouldBe beforeOutbox.size + 1
            repository.outbox().take(beforeOutbox.size) shouldBe beforeOutbox

            val peer = SimulatedReplica("collection", stack, "epoch", "tablet")
            repository.outbox().forEach(peer::receive)
            val remote = peer.author(CreateCategory("remote-group", "Remote group"))
            repository.receive(remote.bytes())
            repository.reconcileCatalogProjection { true }
            fixture.nativeRows(otherTitle, otherItem) shouldBe expected

            val equivalent = repository.author(SetBookmark(other.id, item.id, true))
            repository.outbox().last() shouldBe equivalent
            (equivalent.operation.operationId in repository.state().appliedOperationIds) shouldBe true
            fixture.nativeRows(otherTitle, otherItem) shouldBe expected
            fixture.scalar("SELECT COUNT(*) FROM projection_update_audit") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy readmission records each real addition date but ignores repeated favorite metadata`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, _) = fixture.seed()
            val identity = SecondaryContentIdentity(title, 1, "/title")
            val writer: SecondaryContentWriter = if (stack == Stack.MANGA) {
                MangaSecondaryContentWriter(requireNotNull(fixture.mangaHandler))
            } else {
                AnimeSecondaryContentWriter(requireNotNull(fixture.animeHandler))
            }
            suspend fun favorite(value: Boolean, addedAt: Long? = null) {
                val mutation = SecondaryContentMutation(identity, favorite = value, favoriteAddedAtUtcMs = addedAt)
                writer.write(listOf(mutation)) {
                    true
                }
            }

            favorite(true, 123456)
            fixture.scalar("SELECT date_added FROM ${fixture.titleTable}") shouldBe "123456"
            val afterAddition = fixture.rows("SELECT * FROM ${fixture.titleTable}", fixture.titleColumnCount())
            fixture.auditUpdates()
            favorite(true, 999999)
            fixture.rows("SELECT * FROM ${fixture.titleTable}", fixture.titleColumnCount()) shouldBe afterAddition
            fixture.scalar("SELECT COUNT(*) FROM projection_update_audit") shouldBe "0"

            favorite(false)
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable}") shouldBe "0"
            fixture.scalar("SELECT date_added FROM ${fixture.titleTable}") shouldBe "123456"
            favorite(true, 654321)
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable}") shouldBe "1"
            fixture.scalar("SELECT date_added FROM ${fixture.titleTable}") shouldBe "654321"
            fixture.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }

    private suspend fun SyncSqliteFixture.projectValues(title: Long, item: Long, value: Boolean, position: Long) {
        if (stack == Stack.MANGA) {
            requireNotNull(mangaHandler).await(inTransaction = true) {
                syncQueries.projectFavorite(value, title)
                syncQueries.projectCompletion(value, item)
                syncQueries.projectPosition(position, item)
                syncQueries.projectBookmark(value, item)
            }
        } else {
            requireNotNull(animeHandler).await(inTransaction = true) {
                syncQueries.projectFavorite(value, title)
                syncQueries.projectCompletion(value, item)
                syncQueries.projectPosition(position, item)
                syncQueries.projectBookmark(value, item)
                syncQueries.projectFiller(value, item)
            }
        }
    }

    private suspend fun SyncSqliteFixture.auditUpdates(title: Long? = null, item: Long? = null) {
        execute("CREATE TABLE projection_update_audit (native_table TEXT NOT NULL, local_id INTEGER NOT NULL)")
        for ((table, id) in listOf(titleTable to title, itemTable to item)) {
            val condition = id?.let { "WHEN NEW.id = $it " }.orEmpty()
            execute(
                "CREATE TRIGGER audit_$table AFTER UPDATE ON $table ${condition}BEGIN " +
                    "INSERT INTO projection_update_audit VALUES ('$table', NEW.id); END",
            )
        }
    }

    private suspend fun SyncSqliteFixture.nativeRows(title: Long, item: Long): List<List<String?>> {
        val itemColumns = scalar("SELECT COUNT(*) FROM pragma_table_info('$itemTable')")!!.toInt()
        return rows("SELECT * FROM $titleTable WHERE id = $title", titleColumnCount()) +
            rows("SELECT * FROM $itemTable WHERE id = $item", itemColumns)
    }

    private suspend fun SyncSqliteFixture.titleColumnCount() =
        scalar("SELECT COUNT(*) FROM pragma_table_info('$titleTable')")!!.toInt()
}
