package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentSessionBatchTarget
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.PersistencePoint
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class SparseContentAdmissionTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `opening a catalog-only child is read only and first completion declares it atomically`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                val repository = fixture.enrollTitle(title)
                val original = repository.outbox()
                fixture.install(repository)
                val session = ContentSessions.openBatch(stack, title, listOf(child), false).getValue(child)!!
                session.hasScope shouldBe true
                repository.outbox() shouldBe original
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
                session.completion(true) shouldBe true
                repository.outbox().drop(original.size).map { it.operation.payload::class } shouldBe
                    listOf(DeclareItem::class, SetCompletion::class)
                fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "1"
                val after = repository.outbox()
                session.bookmark(true) shouldBe true
                repository.outbox().count { it.operation.payload is DeclareItem } shouldBe 1
                repository.outbox().take(after.size) shouldBe after
                repository.state().rejected shouldBe emptyMap()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `first mutation outbox failure rolls declaration binding and local progress back`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                val normal = fixture.enrollTitle(title)
                val before = normal.outbox()
                var writes = 0
                val failing = fixture.repository { point ->
                    if (point == PersistencePoint.OUTBOX && ++writes == 2) error("Interrupted first personal mutation")
                }
                fixture.install(failing)
                val session = ContentSessions.open(stack, title, child, false)
                assertThrows<IllegalStateException> { session.completion(true) }
                normal.outbox() shouldBe before
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
                fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "0"
                fixture.install(normal)
                ContentSessions.open(stack, title, child, false).completion(true) shouldBe true
                normal.outbox().size shouldBe before.size + 2
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `first outbox write failure rolls explicit unread admission back and restart retry persists`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                val normal = fixture.enrollTitle(title)
                val before = normal.outbox()
                val beforeState = normal.state()
                val beforeSequence = fixture.scalar("SELECT next_sequence FROM sync_scope")
                val beforeEvents = fixture.rows(
                    "SELECT operation_id, original_hash, status FROM sync_event ORDER BY operation_id",
                    3,
                )
                val nativeQuery = "SELECT ${fixture.completionColumn}, ${fixture.progressColumn}, " +
                    "user_bookmark, last_modified_at, version FROM ${fixture.itemTable}"
                val beforeNative = fixture.rows(nativeQuery, 5)
                var writes = 0
                val failing = fixture.repository { point ->
                    if (point == PersistencePoint.OUTBOX) {
                        writes++
                        error("Interrupted first outbox write")
                    }
                }
                fixture.install(failing)
                val session = ContentSessions.open(stack, title, child, false)
                assertThrows<IllegalStateException> { session.completion(false, resetPosition = true) }
                writes shouldBe 1
                normal.outbox() shouldBe before
                failing.state() shouldBe beforeState
                fixture.scalar("SELECT next_sequence FROM sync_scope") shouldBe beforeSequence
                fixture.rows(
                    "SELECT operation_id, original_hash, status FROM sync_event ORDER BY operation_id",
                    3,
                ) shouldBe beforeEvents
                fixture.rows(nativeQuery, 5) shouldBe beforeNative
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.closeConnection()
                SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
                    val restored = reopened.repository()
                    restored.outbox() shouldBe before
                    reopened.install(restored)
                    ContentSessions.open(stack, title, child, false)
                        .completion(false, resetPosition = true) shouldBe true
                    val committed = restored.outbox()
                    committed.drop(before.size).map { it.operation.payload::class } shouldBe
                        listOf(DeclareItem::class, SetCompletion::class, Reposition::class)
                    val completion = committed.drop(before.size)[1].operation.payload as SetCompletion
                    completion.value shouldBe false
                    completion.manual shouldBe true
                    reopened.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "1"
                    reopened.closeConnection()
                    SyncSqliteFixture(stack, fixture.directory, create = false).use { persisted ->
                        persisted.repository().outbox() shouldBe committed
                        persisted.scalar(
                            "SELECT ${persisted.completionColumn} FROM ${persisted.itemTable}",
                        ) shouldBe "0"
                        persisted.scalar("SELECT ${persisted.progressColumn} FROM ${persisted.itemTable}") shouldBe "0"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit unread on untouched content remains an operation after restart`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, child) = fixture.seed()
            val repository = fixture.enrollTitle(title)
            fixture.install(repository)
            ContentSessions.open(stack, title, child, false).completion(false) shouldBe true
            val before = repository.outbox()
            (before.last().operation.payload as SetCompletion).value shouldBe false
            fixture.closeConnection()
            SyncSqliteFixture(stack, fixture.directory, create = false).use { reopened ->
                val restored = reopened.repository()
                restored.outbox() shouldBe before
                restored.state().rejected shouldBe emptyMap()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a stale catalog observation cannot enroll a replaced physical row`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, child) = fixture.seed()
            val repository = fixture.enrollTitle(title)
            fixture.install(repository)
            val session = ContentSessions.open(stack, title, child, false)
            val before = repository.outbox()
            fixture.execute("UPDATE ${fixture.itemTable} SET remote_url='/replaced' WHERE id=$child")
            assertThrows<IllegalArgumentException> { session.completion(true) }
            repository.outbox() shouldBe before
            fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `returning catalog applies newer causal state rather than archived personal snapshot`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed()
                val repository = fixture.enrollTitle(title)
                fixture.install(repository)
                ContentSessions.open(stack, title, child, false).let {
                    it.completion(true)
                    it.close()
                }
                fixture.replaceCatalog(title, child, "/other")
                val edition = EditionKey(SCOPE.collectionId, stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                val value = repository.state().registers.entries.single {
                    it.key.itemId == item.id && it.key.kind == aniyomi.domain.sync.causal.Field.COMPLETION
                }
                val remote = aniyomi.domain.sync.causal.SimulatedReplica("collection", stack, "epoch", "other")
                repository.outbox().forEach { remote.receive(it) }
                repository.receive(
                    remote.author(
                        SetCompletion(edition.id, item.id, requireNotNull(value.key.cycle), false, true),
                        value.value.provenance,
                    ).bytes(),
                )
                val beforeReturn = repository.outbox()
                fixture.replaceCatalog(title, null, "/item")
                repository.reconcileCatalogProjection { true }
                fixture.scalar(
                    "SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE remote_url='/item'",
                ) shouldBe "0"
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item' AND local_id IS NOT NULL")
                    .shouldBe("1")
                repository.outbox() shouldBe beforeReturn
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a restored orphan without any item binding attaches when its source catalog arrives`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, placeholder) = fixture.seed(itemUrl = "/placeholder")
                val repository = fixture.enrollTitle(title)
                val remote = aniyomi.domain.sync.causal.SimulatedReplica("collection", stack, "epoch", "other")
                repository.outbox().forEach(remote::receive)
                val edition = EditionKey(SCOPE.collectionId, stack, 1, "/title")
                val item = ItemKey(edition.id, "/item")
                val declaration = remote.author(DeclareItem(item, "Detached"))
                repository.receive(declaration.bytes())
                val cycle = aniyomi.domain.sync.causal.ProgressCycles.editionRoot("collection", stack, edition.id).let {
                    aniyomi.domain.sync.causal.CycleRef(
                        it,
                        aniyomi.domain.sync.causal.ProgressCycles.itemRoot(it, item.id),
                    )
                }
                repository.receive(remote.author(SetCompletion(edition.id, item.id, cycle, true, true)).bytes())
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"
                fixture.replaceCatalog(title, placeholder, "/item")
                repository.reconcileCatalogProjection { true }
                fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE remote_url='/item'")
                    .shouldBe("1")
                fixture.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='item' AND local_id IS NOT NULL")
                    .shouldBe("1")
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a detached conflict cannot become a false default in a user backup`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val (title, _) = fixture.seed()
            val repository = fixture.enrollTitle(title)
            val edition = EditionKey(SCOPE.collectionId, stack, 1, "/title")
            val item = ItemKey(edition.id, "/detached")
            val source = aniyomi.domain.sync.causal.SimulatedReplica("collection", stack, "epoch", "a")
            repository.outbox().forEach(source::receive)
            val declaration = source.author(DeclareItem(item, "Detached"))
            val other = aniyomi.domain.sync.causal.SimulatedReplica("collection", stack, "epoch", "b")
            repository.outbox().forEach(other::receive)
            other.receive(declaration)
            repository.receive(declaration.bytes())
            val cycle = aniyomi.domain.sync.causal.ProgressCycles.editionRoot("collection", stack, edition.id).let {
                aniyomi.domain.sync.causal.CycleRef(it, aniyomi.domain.sync.causal.ProgressCycles.itemRoot(it, item.id))
            }
            repository.receive(source.author(SetCompletion(edition.id, item.id, cycle, true, true)).bytes())
            repository.receive(other.author(SetCompletion(edition.id, item.id, cycle, false, true)).bytes())
            assertThrows<IllegalArgumentException> {
                when (stack) {
                    Stack.MANGA -> fixture.mangaHandler!!.await { detachedCausalCatalogContent(listOf(title)) }
                    Stack.ANIME -> fixture.animeHandler!!.await { detachedCausalCatalogContent(listOf(title)) }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local media remains local with an active collection and never adopts a foreign binding`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (title, child) = fixture.seed(source = 0)
                val bindings = LibrarySyncBindings(
                    fixture.mangaHandler ?: io.mockk.mockk(),
                    fixture.animeHandler ?: io.mockk.mockk(),
                )
                bindings.permitsLocalContent(stack, title, child) shouldBe true
                bindings.permitsLocalContent(stack, title, child + 999) shouldBe false
                val foreignScope = fixture.scopeRowId("foreign", "epoch")
                fixture.execute(
                    "INSERT INTO sync_binding(scope_rowid,entity_kind,stable_id,local_id,source_id," +
                        "parent_stable_id,url_fingerprint) VALUES($foreignScope,'item','foreign',$child,NULL," +
                        "'foreign-parent','fingerprint')",
                )
                bindings.permitsLocalContent(stack, title, child) shouldBe false
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `retirement waits for an active reader and its next checkpoint remains durable`(stack: Stack) =
        runBlocking<Unit> {
            for (alreadyEnrolled in listOf(false, true)) {
                SyncSqliteFixture(stack).use { fixture ->
                    val (title, child) = fixture.seed()
                    val repository = fixture.enrollTitle(title)
                    fixture.install(repository)
                    if (alreadyEnrolled) {
                        ContentSessions.open(stack, title, child, false).let {
                            it.bookmark(true)
                            it.close()
                        }
                    }
                    val session = ContentSessions.open(stack, title, child, false)
                    fixture.replaceCatalog(title, child, "/replacement")
                    fixture.scalar("SELECT COUNT(*) FROM ${fixture.itemTable} WHERE id=$child") shouldBe "1"
                    val position = if (stack == Stack.MANGA) {
                        aniyomi.domain.sync.causal.Position.Pages(9)
                    } else {
                        aniyomi.domain.sync.causal.Position.Milliseconds(9)
                    }
                    session.checkpoint(position, true, 123456, 12) shouldBe true
                    fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE id=$child")
                        .shouldBe("9")
                    val durable = repository.outbox()
                    session.close()
                    fixture.replaceCatalog(title, child, "/replacement-2")
                    fixture.scalar("SELECT COUNT(*) FROM ${fixture.itemTable} WHERE remote_url='/item'") shouldBe "0"
                    repository.outbox() shouldBe durable
                    repository.state().rejected shouldBe emptyMap()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cold catalog refresh defers replay and background hydration restores history and progress`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            SyncSqliteFixture(stack, observeQuery = queries::add).use { fixture ->
                val (title, child) = fixture.seed()
                val repository = fixture.enrollTitle(title)
                fixture.install(repository)
                val session = ContentSessions.open(stack, title, child, false)
                val position = if (stack == Stack.MANGA) {
                    aniyomi.domain.sync.causal.Position.Pages(9)
                } else {
                    aniyomi.domain.sync.causal.Position.Milliseconds(9)
                }
                session.checkpoint(position, true, 123456, 12)
                session.close()
                fixture.replaceCatalog(title, child, "/placeholder")
                fixture.execute("DELETE FROM sync_review_projection_migration")
                queries.clear()
                fixture.replaceCatalog(title, null, "/item")
                queries.count {
                    "projection_bytes" in it && "FROM sync_event" in it && "sync_review_projection_event" !in it
                } shouldBe 0
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE remote_url='/item'")
                    .shouldBe("0")
                val before = repository.outbox()
                repository.reconcileCatalogProjection { true }
                fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE remote_url='/item'")
                    .shouldBe("1")
                fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} WHERE remote_url='/item'")
                    .shouldBe("9")
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "1"
                repository.outbox() shouldBe before
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a stale hydration cut reschedules its drained catalogue without applying old state`(stack: Stack) =
        runBlocking<Unit> {
            lateinit var fixture: SyncSqliteFixture
            var armed = false
            var witnesses = 0
            var physicalId = 0L
            fixture = SyncSqliteFixture(stack, observeQuery = { sql ->
                if (armed && "AS native_revision" in sql && ++witnesses == 2) {
                    armed = false
                    val external = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver(
                        "jdbc:sqlite:${fixture.directory.resolve("${stack.name.lowercase()}.db")}",
                    )
                    try {
                        external.execute(
                            null,
                            "UPDATE ${fixture.itemTable} SET remote_name='Changed during capture' WHERE id=$physicalId",
                            0,
                        )
                    } finally {
                        external.closeConnection(external.getConnection())
                        external.close()
                    }
                }
            })
            fixture.use {
                val (title, child) = fixture.seed()
                val repository = fixture.enrollTitle(title)
                fixture.install(repository)
                ContentSessions.open(stack, title, child, false).let { session ->
                    session.completion(true)
                    session.close()
                }
                fixture.replaceCatalog(title, child, "/placeholder")
                fixture.execute("DELETE FROM sync_review_projection_migration")
                fixture.replaceCatalog(title, null, "/item")
                physicalId = requireNotNull(
                    fixture.scalar(
                        "SELECT id FROM ${fixture.itemTable} WHERE remote_url='/item'",
                    ),
                ).toLong()
                aniyomi.domain.sync.causal.CatalogProjectionChanges.takeParents(stack)
                val before = aniyomi.domain.sync.causal.CatalogProjectionChanges.changes.value.getValue(stack)
                armed = true
                repository.reconcileCatalogProjection(setOf(title)) { true }
                (aniyomi.domain.sync.causal.CatalogProjectionChanges.changes.value.getValue(stack) > before) shouldBe
                    true
                aniyomi.domain.sync.causal.CatalogProjectionChanges.takeParents(stack) shouldBe setOf(title)
                fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id=$physicalId")
                    .shouldBe("0")
                repository.reconcileCatalogProjection(setOf(title)) { true }
                fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id=$physicalId")
                    .shouldBe("1")
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a verified alias survives catalog replacement and keeps observed unread intent`(stack: Stack) =
        runBlocking<Unit> {
            for (oldIsCanonical in listOf(false, true)) {
                SyncSqliteFixture(stack).use { fixture ->
                    val repository = fixture.repository()
                    val edition = EditionKey(SCOPE.collectionId, stack, 1, "/title")
                    val keys = listOf(ItemKey(edition.id, "/old-url"), ItemKey(edition.id, "/new-url"))
                        .sortedBy { it.id }
                    val original = keys[if (oldIsCanonical) 0 else 1]
                    val replacement = keys[if (oldIsCanonical) 1 else 0]
                    val (title, child) = fixture.seed(itemUrl = original.url)
                    fixture.enrollTitle(title)
                    repository.author(DeclareItem(original, "Original"))
                    repository.bindItem(original, child)
                    val cycle = repository.state().itemCycles.getValue(original.id)
                    repository.author(SetCompletion(edition.id, original.id, cycle, true, true))
                    repository.author(aniyomi.domain.sync.causal.AliasItem(original, replacement, "verified-redirect"))
                    fixture.replaceCatalog(title, child, replacement.url)
                    repository.reconcileCatalogProjection { true }
                    fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "1"
                    val newId = fixture.scalar("SELECT id FROM ${fixture.itemTable}")!!.toLong()
                    fixture.install(repository)
                    val session = ContentSessions.open(stack, title, newId, false)
                    session.observedValues?.completion shouldBe true
                    session.completion(false) shouldBe true
                    session.permitsEffects(aniyomi.domain.sync.causal.Field.COMPLETION, false) shouldBe true
                    fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "0"
                    repository.state().rejected shouldBe emptyMap()
                    when (stack) {
                        Stack.MANGA -> fixture.mangaHandler!!.await { detachedCausalCatalogContent(listOf(title)) }
                        Stack.ANIME -> fixture.animeHandler!!.await { detachedCausalCatalogContent(listOf(title)) }
                    } shouldBe emptyList()
                    val token = session.resumeToken()
                    session.close()
                    val resumed = ContentSessions.open(stack, title, newId, false, resumeToken = token)
                    resumed.completion(true) shouldBe true
                    resumed.permitsEffects(aniyomi.domain.sync.causal.Field.COMPLETION, true) shouldBe true
                    fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "1"
                    resumed.close()
                    val identity = when (stack) {
                        Stack.MANGA -> fixture.mangaHandler!!.await {
                            catalogItemIdentities(catalogEditionIdentity(title, 1, "/title")).single()
                        }
                        Stack.ANIME -> fixture.animeHandler!!.await {
                            catalogItemIdentities(catalogEditionIdentity(title, 1, "/title")).single()
                        }
                    }
                    val view = aniyomi.domain.sync.causal.SecondaryContentSession(stack)
                    view.observe(listOf(identity))
                    val batch = view.prepare(
                        listOf(
                            aniyomi.domain.sync.causal.SecondaryContentMutation(identity, completion = false),
                        ),
                    )
                    batch.commit { error("A verified alias must not use legacy writes") }
                    batch.permitsEffects(identity) shouldBe true
                    fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable}") shouldBe "0"
                    view.close()
                }
            }
        }

    private fun SyncSqliteFixture.repository(
        failpoint: (PersistencePoint) -> Unit = {
        },
    ): SyncPersistence = when (stack) {
        Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), SCOPE, failpoint)
        Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), SCOPE, failpoint)
    }

    private suspend fun SyncSqliteFixture.enrollTitle(title: Long): SyncPersistence = repository().also { repository ->
        val edition = EditionKey(SCOPE.collectionId, stack, 1, "/title")
        repository.author(DeclareEdition(edition, "Title", "Source"))
        repository.bindEdition(edition, title)
    }

    private fun SyncSqliteFixture.install(repository: SyncPersistence) {
        val bindings = LibrarySyncBindings(mangaHandler ?: io.mockk.mockk(), animeHandler ?: io.mockk.mockk())
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? {
                val bound = bindings.find(stack, repository.scope, editionId, itemId)
                if (bound != null) return ContentSyncTarget(repository, bound.edition, bound.item)
                val catalog = repository.catalogContentTarget(editionId, itemId) { true } ?: return null
                return ContentSyncTarget(repository, catalog.edition, catalog.item, catalog.observation)
            }

            override suspend fun capture(
                stack: Stack,
                editionId: Long,
                itemIds: List<Long>,
                isCurrent: () -> Boolean,
            ) = ContentSessionBatchTarget(
                repository,
                repository.captureContentSessions(editionId, itemIds, isCurrent)!!,
            )

            override suspend fun organizationTarget(stack: Stack) = repository
        }
    }

    private suspend fun SyncSqliteFixture.replaceCatalog(title: Long, removed: Long?, url: String) {
        if (stack == Stack.MANGA) {
            ChapterRepositoryImpl(requireNotNull(mangaHandler)).syncChapters(
                listOf(Chapter.create().copy(mangaId = title, url = url, name = url)),
                emptyList(),
                listOfNotNull(removed),
            )
        } else {
            EpisodeRepositoryImpl(requireNotNull(animeHandler)).syncEpisodes(
                listOf(Episode.create().copy(animeId = title, url = url, name = url)),
                emptyList(),
                listOfNotNull(removed),
            )
        }
    }

    companion object {
        private val SCOPE = SyncScope("collection", "epoch", "phone")
    }
}
