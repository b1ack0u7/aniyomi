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
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SecondaryContentSessionIntegrationTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `bulk completion commits all selected editions in one batch without history`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            val batch = view.prepare(bound.identities.map { SecondaryContentMutation(it, completion = true) })
            var legacy = 0
            batch.commit { legacy++ } shouldBe true
            batch.commit { legacy++ } shouldBe false
            legacy shouldBe 0
            bound.repository.outbox().size shouldBe 6
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "2"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            bound.repository.checkpoints() shouldBe mapOf("phone" to 6L)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failure on second projection rolls back both titles and all outbox commands`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            val second = bound.identities.last().itemId
            f.execute(
                "CREATE TRIGGER secondary_abort BEFORE UPDATE OF ${f.completionColumn} ON ${f.itemTable} " +
                    "WHEN NEW.id=$second BEGIN SELECT RAISE(ABORT, 'second item'); END",
            )
            val before = bound.repository.outbox()
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            val batch = view.prepare(bound.identities.map { SecondaryContentMutation(it, completion = true) })
            assertThrows<Exception> { batch.commit { error("legacy escape") } }
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
            bound.repository.checkpoints() shouldBe mapOf("phone" to 4L)
            f.execute("DROP TRIGGER secondary_abort")
            batch.commit { error("legacy escape") } shouldBe true
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "2"
            bound.repository.outbox().size shouldBe 6
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `outbox failure leaves selected completion and position untouched`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            val faulty = f.repository(failpoint = { if (it == PersistencePoint.OUTBOX) error("outbox abort") })
            install(bound.copy(repository = faulty), stack)
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            val batch = view.prepare(bound.identities.map { SecondaryContentMutation(it, completion = false) })
            val before = bound.repository.outbox()
            assertThrows<IllegalStateException> { batch.commit() }
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT SUM(${f.progressColumn}) FROM ${f.itemTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a later emission does not absorb an unseen bookmark candidate into decision basis`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            val identity = bound.identities.first()
            val edition = bound.editions.first()
            val item = ItemKey(edition.id, identity.itemUrl!!)
            val remoteCandidate = bound.repository.author(SetBookmark(edition.id, item.id, false))
            view.observe(bound.identities)
            view.prepare(listOf(SecondaryContentMutation(identity, bookmark = true))).commit()
            val operation = bound.repository.outbox().last().operation
            operation.basis shouldBe emptySet()
            operation.basis.contains(remoteCandidate.operation.operationId) shouldBe false
            bound.repository.state().registers.getValue(
                FieldRef(Field.BOOKMARK, edition.id, item.id),
            ).candidates.size shouldBe
                2
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider replacement and restoration cannot revive a prepared batch`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            val oldProvider = ContentSessions.provider
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            val batch = view.prepare(bound.identities.map { SecondaryContentMutation(it, completion = true) })
            ContentSessions.provider = null
            ContentSessions.provider = oldProvider
            val before = bound.repository.outbox()
            assertThrows<IllegalStateException> { batch.commit { error("legacy escape") } }
            bound.repository.outbox() shouldBe before
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `item id reuse fails the whole scoped batch instead of falling back`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            val batch = view.prepare(bound.identities.map { SecondaryContentMutation(it, completion = true) })
            f.execute("UPDATE ${f.itemTable} SET remote_url='/replacement' WHERE id=${bound.identities.last().itemId}")
            val before = bound.repository.outbox()
            assertThrows<IllegalArgumentException> { batch.commit { error("legacy escape") } }
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public legacy batch never fabricates sync tables and duplicate does not rerun writer`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val (parent, child) = f.seed()
            ContentSessions.provider = null
            val identity = SecondaryContentIdentity(parent, 1, "/title", child, "/item")
            val view = SecondaryContentSession(stack)
            view.observe(listOf(identity))
            val batch = view.prepare(listOf(SecondaryContentMutation(identity, bookmark = true)))
            batch.isLegacy shouldBe true
            var writes = 0
            suspend fun write() {
                writes++
                f.execute("UPDATE ${f.itemTable} SET user_bookmark=1 WHERE id=$child")
            }
            batch.commit { write() } shouldBe true
            batch.commit { write() } shouldBe false
            writes shouldBe 1
            f.scalar("SELECT COUNT(*) FROM sync_scope") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `selection mixing legacy and enrolled entries fails before any commit`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            val old = ContentSessions.provider!!
            ContentSessions.provider = ContentSyncProvider { s, parent, child ->
                if (parent == bound.identities.last().editionId) null else old.target(s, parent, child)
            }
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            val before = bound.repository.outbox()
            assertThrows<IllegalArgumentException> {
                view.prepare(bound.identities.map { SecondaryContentMutation(it, completion = true) })
            }
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `closed view cannot commit and does not alter database or wal bytes`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            val batch = view.prepare(bound.identities.map { SecondaryContentMutation(it, bookmark = true) })
            val before = f.durableBytes()
            view.close()
            assertThrows<IllegalStateException> { batch.commit() }
            f.durableBytes() shouldBe before
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reopening SQLite preserves the completed bulk selection and outbox`(stack: Stack) = runBlocking<Unit> {
        val f = SyncSqliteFixture(stack)
        val bound = bind(f)
        val view = SecondaryContentSession(stack)
        view.observe(bound.identities)
        view.prepare(bound.identities.map { SecondaryContentMutation(it, completion = true) }).commit()
        val directory = f.directory
        val before = bound.repository.outbox()
        f.closeConnection()
        SyncSqliteFixture(stack, directory, create = false).use { reopened ->
            reopened.repository().outbox() shouldBe before
            reopened.scalar("SELECT SUM(${reopened.completionColumn}) FROM ${reopened.itemTable}") shouldBe "2"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `epoch replacement invalidates prepared list decision without fallback`(stack: Stack) = runBlocking<Unit> {
        assertScopeChange(stack) { it.copy(dataEpoch = "replacement-epoch") }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `device replacement invalidates prepared list decision without fallback`(stack: Stack) = runBlocking<Unit> {
        assertScopeChange(stack) { it.copy(deviceId = "replacement-device") }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `bulk favorite removal and memberships commit together preserving progress and local presentation`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            f.seedCategory(9, "Personal", flags = 41, hidden = true)
            bound.repository.bindCategory("secondary-nine", 9)
            bound.repository.createCategory("secondary-nine", "Personal")
            bound.editions.forEach { bound.repository.setFavorite(it.id, true, emptySet()) }
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=77")
            val identities = bound.identities.map { it.copy(itemId = -1, itemUrl = null) }
            val view = SecondaryContentSession(stack)
            view.observe(identities)
            val before = bound.repository.outbox().size
            view.prepare(
                identities.map {
                    SecondaryContentMutation(it, favorite = false, memberships = setOf(9))
                },
            ).commit()
            bound.repository.outbox().size shouldBe before + 4
            f.scalar("SELECT SUM(favorite) FROM ${f.titleTable}") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id=9") shouldBe "2"
            f.scalar("SELECT SUM(${f.progressColumn}) FROM ${f.itemTable}") shouldBe "154"
            f.scalar("SELECT COUNT(*) FROM ${f.historyTable}") shouldBe "0"
            f.scalar("SELECT flags FROM category WHERE id=9") shouldBe "41"
            f.scalar("SELECT hidden FROM category WHERE id=9") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `failing second membership rolls back favorites organization and outbox for entire selection`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            f.seedCategory(9, "Personal")
            bound.repository.bindCategory("secondary-nine", 9)
            bound.repository.createCategory("secondary-nine", "Personal")
            bound.editions.forEach { bound.repository.setFavorite(it.id, true, emptySet()) }
            val second = bound.identities.last().editionId
            f.execute(
                "CREATE TRIGGER membership_abort BEFORE INSERT ON ${f.membershipTable} " +
                    "WHEN NEW.${f.titleTable}_id=$second BEGIN SELECT RAISE(ABORT, 'second membership'); END",
            )
            val identities = bound.identities.map { it.copy(itemId = -1, itemUrl = null) }
            val view = SecondaryContentSession(stack)
            view.observe(identities)
            val batch = view.prepare(
                identities.map {
                    SecondaryContentMutation(it, favorite = false, memberships = setOf(9))
                },
            )
            val before = bound.repository.outbox()
            assertThrows<Exception> { batch.commit { error("legacy escape") } }
            bound.repository.outbox() shouldBe before
            f.scalar("SELECT SUM(favorite) FROM ${f.titleTable}") shouldBe "2"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable}") shouldBe "0"
            batch.permitsEffects shouldBe false
        }
    }

    private suspend fun assertScopeChange(stack: Stack, transform: (SyncScope) -> SyncScope) {
        SyncSqliteFixture(stack).use { f ->
            val bound = bind(f)
            val original = bound.repository.scope
            val changed = object : SyncPersistence by bound.repository {
                override var scope = original
            }
            install(bound.copy(repository = changed), stack)
            val view = SecondaryContentSession(stack)
            view.observe(bound.identities)
            val batch = view.prepare(bound.identities.map { SecondaryContentMutation(it, completion = true) })
            changed.scope = transform(original)
            val before = f.durableBytes()
            assertThrows<IllegalStateException> { batch.commit { error("legacy escape") } }
            f.durableBytes() shouldBe before
            batch.permitsEffects shouldBe false
            changed.scope = original
            assertThrows<IllegalStateException> { batch.commit { error("scope restore revived old callback") } }
            f.scalar("SELECT SUM(${f.completionColumn}) FROM ${f.itemTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local source title can move to synced bound category through secondary session without sync leakage`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val localParent = f.seed(url = "/local-title", source = 0L).first
            val remoteParent = f.seed(url = "/remote-title", source = 1L).first
            f.seedCategory(42, "Synced")
            val repository = f.repository()
            repository.bindCategory("synced-category", 42)
            repository.createCategory("synced-category", "Synced")
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                override suspend fun organizationTarget(stack: Stack) = repository
                override suspend fun permitsLocalContent(stack: Stack, editionId: Long, itemId: Long) =
                    editionId == localParent && itemId == -1L
            }
            val beforeOutbox = repository.outbox()
            val localIdentity = SecondaryContentIdentity(localParent, 0L, "/local-title")
            val view = SecondaryContentSession(stack)
            view.observe(listOf(localIdentity))
            val batch = view.prepare(
                listOf(SecondaryContentMutation(localIdentity, favorite = true, memberships = setOf(42L))),
            )
            batch.isLegacy shouldBe true
            batch.commit { f.writer().write(batch.mutations) { true } } shouldBe true
            f.scalar("SELECT favorite FROM ${f.titleTable} WHERE id=$localParent") shouldBe "1"
            f.scalar("SELECT category_id FROM ${f.membershipTable} WHERE ${f.titleTable}_id=$localParent") shouldBe "42"
            repository.outbox() shouldBe beforeOutbox
            f.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='edition'") shouldBe "0"

            val remoteIdentity = SecondaryContentIdentity(remoteParent, 1L, "/remote-title")
            val remoteView = SecondaryContentSession(stack)
            remoteView.observe(listOf(remoteIdentity))
            assertThrows<IllegalArgumentException> {
                remoteView.prepare(
                    listOf(SecondaryContentMutation(remoteIdentity, favorite = true, memberships = setOf(42L))),
                )
            }
            assertThrows<IllegalArgumentException> {
                f.writer().write(listOf(SecondaryContentMutation(remoteIdentity, memberships = setOf(42L)))) { true }
            }
            repository.outbox() shouldBe beforeOutbox
        }
    }

    private fun SyncSqliteFixture.writer(): SecondaryContentWriter = if (stack == Stack.MANGA) {
        MangaSecondaryContentWriter(requireNotNull(mangaHandler))
    } else {
        AnimeSecondaryContentWriter(requireNotNull(animeHandler))
    }

    private fun SyncSqliteFixture.durableBytes() = directory.toFile().listFiles().orEmpty()
        .filter { it.name.endsWith(".db") || it.name.endsWith("-wal") }
        .associate { it.name to it.readBytes().toList() }

    private suspend fun bind(f: SyncSqliteFixture): Bound {
        val repository = f.repository()
        val editions = mutableListOf<EditionKey>()
        val identities = (1..2).map { index ->
            val url = "/title-$index"
            val (parent, child) = f.seed(url = url)
            val edition = EditionKey("collection", f.stack, 1, url)
            val item = ItemKey(edition.id, "/item")
            repository.bindEdition(edition, parent)
            repository.bindItem(item, child)
            repository.author(DeclareEdition(edition, "Title $index", "Fixture"))
            repository.author(DeclareItem(item, "Item"))
            editions += edition
            SecondaryContentIdentity(parent, 1, url, child, "/item")
        }
        return Bound(repository, identities, editions).also { install(it, f.stack) }
    }

    private fun install(bound: Bound, stack: Stack) {
        ContentSessions.provider = ContentSyncProvider { requestedStack, parent, child ->
            require(requestedStack == stack)
            val identity = bound.identities.single { it.editionId == parent }
            val edition = bound.editions.single { it.url == identity.url }
            ContentSyncTarget(
                bound.repository,
                edition,
                if (child ==
                    -1L
                ) {
                    null
                } else {
                    ItemKey(edition.id, identity.itemUrl!!)
                },
            )
        }
    }

    private data class Bound(
        val repository: SyncPersistence,
        val identities: List<SecondaryContentIdentity>,
        val editions: List<EditionKey>,
    )
}
