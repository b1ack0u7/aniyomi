package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationContinuityAffected
import aniyomi.domain.sync.causal.MigrationContinuityManifest
import aniyomi.domain.sync.causal.MigrationContinuityPair
import aniyomi.domain.sync.causal.MigrationContinuityStatus
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.migrationContinuityIdentity
import aniyomi.domain.sync.causal.migrationContinuityScope
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.ChapterUpdate
import tachiyomi.domain.items.episode.model.EpisodeUpdate

class SourceMigrationContinuityTest {
    private fun SyncSqliteFixture.legacy(): MigrationPersistence = when (stack) {
        Stack.MANGA -> MangaMigrationRepository(requireNotNull(mangaHandler))
        Stack.ANIME -> AnimeMigrationRepository(requireNotNull(animeHandler))
    }

    private suspend fun SyncSqliteFixture.migrate(
        repository: MigrationPersistence,
        from: Pair<Long, Long>,
        to: Pair<Long, Long>,
        replace: Boolean = true,
    ): String {
        val plan = repository.planMigration(
            repository.observeMigration(from.first, to.first) { true },
            MigrationChoices(replace, listOf(MigrationPair(from.second, to.second))),
        ) { true }
        repository.commitMigration(plan) { true }
        return plan.id
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `replacement records versioned pending identity and survives response loss and process restart`(stack: Stack) =
        runBlocking<Unit> {
            val f = SyncSqliteFixture(stack)
            var closed = false
            try {
                val source = f.seed("/old-name", "/old-child", 31)
                val destination = f.seed("/different-name", "/different-child", 32)
                val repository = f.legacy()
                val id = f.migrate(repository, source, destination)
                val original = MigrationLocator(31, "/old-name", "/old-child")
                val resolved = repository.resolveMigrationContinuity(original)
                resolved.destination shouldBe MigrationLocator(32, "/different-name", "/different-child")
                resolved.migrations shouldBe listOf(id)
                val before = repository.pendingMigrationContinuity()
                before.single().version shouldBe 1
                before.single().status shouldBe MigrationContinuityStatus.WAITING_FOR_SERVER
                f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
                f.closeConnection()
                closed = true
                SyncSqliteFixture(stack, f.directory, create = false).use { reopened ->
                    reopened.legacy().pendingMigrationContinuity() shouldBe before
                    reopened.legacy().resolveMigrationContinuity(original) shouldBe resolved
                    reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
                }
            } finally {
                if (!closed) f.close()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late offline completion and explicit unread follow a reviewed pair without taking the maximum`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val source = f.seed("/old", "/old-child", 31)
                val destination = f.seed("/new", "/new-child", 32)
                val repository = f.legacy()
                f.migrate(repository, source, destination)
                f.execute(
                    "UPDATE ${f.itemTable} SET ${f.completionColumn}=1, ${f.progressColumn}=7 WHERE id=${source.second}",
                )
                repository.reconcileMigrationContinuity { true }.applied shouldBe 1
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "1"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
                f.execute(
                    "UPDATE ${f.itemTable} SET ${f.completionColumn}=0, ${f.progressColumn}=0 WHERE id=${source.second}",
                )
                repository.reconcileMigrationContinuity { true }.applied shouldBe 1
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
                repository.reconcileMigrationContinuity { true }.applied shouldBe 0
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `independent destination changes preserve both sides and require durable review`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val source = f.seed("/old", "/old-child", 31)
            val destination = f.seed("/new", "/new-child", 32)
            val repository = f.legacy()
            f.migrate(repository, source, destination)
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=7 WHERE id=${source.second}")
            f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn}=13 WHERE id=${destination.second}")
            repository.reconcileMigrationContinuity { true }.needsReview shouldBe 1
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${source.second}") shouldBe "7"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "13"
            repository.pendingMigrationContinuity().single().status shouldBe MigrationContinuityStatus.NEEDS_REVIEW
            repository.reconcileMigrationContinuity { true }.needsReview shouldBe 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `replacement chains resolve while cycles forks and unknown chapter guesses are rejected`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val a = f.seed("/a", "/a-child", 31)
                val b = f.seed("/b", "/b-child", 32)
                val c = f.seed("/c", "/c-child", 33)
                val repository = f.legacy()
                f.migrate(repository, a, b)
                f.migrate(repository, b, c)
                repository.resolveMigrationContinuity(MigrationLocator(31, "/a", "/a-child")).destination shouldBe
                    MigrationLocator(33, "/c", "/c-child")
                shouldThrowAny { f.migrate(repository, c, a) }
                shouldThrowAny { f.migrate(repository, a, c) }
                val unmatched = repository.resolveMigrationContinuity(MigrationLocator(31, "/a", "/unmatched"))
                unmatched.unresolvedItem shouldBe true
                unmatched.destination shouldBe MigrationLocator(31, "/a", "/unmatched")
                f.scalar("SELECT COUNT(*) FROM sync_migration_link") shouldBe "2"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `copying progress does not redirect later independent source changes`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val source = f.seed("/old", "/old-child", 31)
            val destination = f.seed("/new", "/new-child", 32)
            val repository = f.legacy()
            f.migrate(repository, source, destination, replace = false)
            val locator = MigrationLocator(31, "/old", "/old-child")
            repository.resolveMigrationContinuity(locator).destination shouldBe locator
            f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=${source.second}")
            repository.reconcileMigrationContinuity { true }.applied shouldBe 0
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `missing catalog retains the reviewed mapping until the exact locator returns`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val source = f.seed("/old", "/old-child", 31)
            val destination = f.seed("/new", "/new-child", 32)
            val repository = f.legacy()
            f.migrate(repository, source, destination)
            f.execute(
                "CREATE TABLE continuity_catalog_saved AS SELECT * FROM ${f.itemTable} WHERE id=${destination.second}",
            )
            f.execute("DELETE FROM ${f.itemTable} WHERE id=${destination.second}")
            repository.reconcileMigrationContinuity { true }.missingCatalog shouldBe 1
            f.execute("INSERT INTO ${f.itemTable} SELECT * FROM continuity_catalog_saved")
            repository.reconcileMigrationContinuity { true }.applied shouldBe 0
            repository.pendingMigrationContinuity().single().status shouldBe
                MigrationContinuityStatus.WAITING_FOR_SERVER
            f.execute("DELETE FROM ${f.itemTable} WHERE id=${destination.second}")
            f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=${source.second}")
            repository.reconcileMigrationContinuity { true }.missingCatalog shouldBe 1
            repository.pendingMigrationContinuity().single().pairs.single().destination.itemUrl shouldBe "/new-child"
            repository.pendingMigrationContinuity().single().status shouldBe
                MigrationContinuityStatus.WAITING_FOR_CATALOG
            f.scalar("SELECT COUNT(*) FROM sync_migration_link_item") shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ordinary offline writes follow replacements while partial positions require a guarded idempotent review`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val source = f.seed("/old", "/old-child", 31)
            val destination = f.seed("/new", "/new-child", 32)
            val repository = f.legacy()
            val migration = f.migrate(repository, source, destination)
            suspend fun update(id: Long, completed: Boolean, position: Long, bookmark: Boolean = false) {
                when (stack) {
                    Stack.MANGA -> ChapterRepositoryImpl(requireNotNull(f.mangaHandler)).updateChapter(
                        ChapterUpdate(id, read = completed, bookmark = bookmark, lastPageRead = position),
                    )
                    Stack.ANIME -> EpisodeRepositoryImpl(requireNotNull(f.animeHandler)).updateEpisode(
                        EpisodeUpdate(id, seen = completed, bookmark = bookmark, lastSecondSeen = position),
                    )
                }
            }
            update(source.second, true, 7)
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "1"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
            update(source.second, false, 9, bookmark = true)
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
            f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "1"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${source.second}") shouldBe "9"
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
            repository.pendingMigrationContinuity().single().status shouldBe
                MigrationContinuityStatus.NEEDS_POSITION_REVIEW
            val review = repository.previewMigrationPositionReview(migration, "/old-child")
            review.sourcePosition shouldBe 9L
            review.destinationPosition shouldBe 0L
            repository.resolveMigrationPositionReview(review, copyPosition = true) { true }
            repository.resolveMigrationPositionReview(review, copyPosition = true) { true }
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "9"
            f.scalar("SELECT COUNT(*) FROM sync_migration_position_review") shouldBe "1"
            update(source.second, false, 10, bookmark = true)
            val stale = repository.previewMigrationPositionReview(migration, "/old-child")
            update(destination.second, false, 22, bookmark = true)
            shouldThrowAny { repository.resolveMigrationPositionReview(stale, copyPosition = true) { true } }
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "22"
            val fresh = repository.previewMigrationPositionReview(migration, "/old-child")
            repository.resolveMigrationPositionReview(fresh, copyPosition = false) { true }
            repository.pendingMigrationContinuity().single().status shouldBe
                MigrationContinuityStatus.WAITING_FOR_SERVER
            f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "22"
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped late change authors supported decisions and preserves the original outbox bytes`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val source = f.seed("/old", "/old-child", 31)
                val destination = f.seed("/new", "/new-child", 32)
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=${source.second}")
                val repository = f.repository()
                f.migrate(repository, source, destination)
                val edition = EditionKey(repository.scope.collectionId, stack, 31, "/old")
                val item = ItemKey(edition.id, "/old-child")
                val cycle = repository.state().itemCycles.getValue(item.id)
                val basis = repository.state().registers[FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle)]
                    ?.provenance.orEmpty()
                repository.author(SetCompletion(edition.id, item.id, cycle, false, true), basis)
                val before = repository.outbox().associate { it.operation.operationId to it.bytes().toList() }
                repository.reconcileMigrationContinuity { true }
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
                val after = repository.outbox().associate { it.operation.operationId to it.bytes().toList() }
                before.forEach { (id, bytes) -> after[id] shouldBe bytes }
                repository.outbox().all {
                    it.operation.payload !is ImportDecision ||
                        (it.operation.payload as ImportDecision).field != null ||
                        (it.operation.payload as ImportDecision).activity != null
                } shouldBe true
                repository.pendingMigrationContinuity().single().status shouldBe
                    MigrationContinuityStatus.WAITING_FOR_SERVER
                val count = repository.outbox().size
                repository.reconcileMigrationContinuity { true }
                repository.outbox().size shouldBe count
                val targetEdition = EditionKey(repository.scope.collectionId, stack, 32, "/new")
                val targetItem = ItemKey(targetEdition.id, "/new-child")
                repository.author(SetBookmark(targetEdition.id, targetItem.id, true))
                repository.author(SetBookmark(edition.id, item.id, true))
                repository.reconcileMigrationContinuity { true }
                repository.pendingMigrationContinuity().single().status shouldBe MigrationContinuityStatus.NEEDS_REVIEW
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `late remote progress follows a migration after the source catalogue row has been removed`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val source = f.seed("/old", "/old-child", 31)
                val destination = f.seed("/new", "/new-child", 32)
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=${source.second}")
                val repository = f.repository()
                f.migrate(repository, source, destination)
                val edition = EditionKey(repository.scope.collectionId, stack, 31, "/old")
                val item = ItemKey(edition.id, "/old-child")
                val state = repository.state()
                val cycle = state.itemCycles.getValue(item.id)
                val field = FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle)
                val context = repository.outbox().groupBy { it.operation.deviceId }
                    .mapValues { (_, records) -> records.maxOf { it.operation.sequence } }
                val remote = StoredOperation.create(
                    Operation(
                        repository.scope.collectionId, stack, repository.scope.dataEpoch, "other-device", 1,
                        "late-source-completion", SetCompletion(edition.id, item.id, cycle, false, true),
                        context, state.registers[field]?.provenance.orEmpty(),
                    ),
                )
                when (stack) {
                    Stack.MANGA -> ChapterRepositoryImpl(requireNotNull(f.mangaHandler)).syncChapters(
                        emptyList(),
                        emptyList(),
                        listOf(source.second),
                    )
                    Stack.ANIME -> EpisodeRepositoryImpl(requireNotNull(f.animeHandler)).syncEpisodes(
                        emptyList(),
                        emptyList(),
                        listOf(source.second),
                    )
                }
                f.scalar("SELECT COUNT(*) FROM ${f.itemTable} WHERE id=${source.second}") shouldBe "0"
                repository.receive(remote.bytes())
                repository.reconcileMigrationContinuity { true }
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
                repository.pendingMigrationContinuity().single().status shouldBe
                    MigrationContinuityStatus.WAITING_FOR_SERVER
                f.scalar("SELECT COUNT(*) FROM ${f.itemTable} WHERE id=${source.second}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy detached source progress follows the retained locator without recreating catalogue rows`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val source = f.seed("/old", "/old-child", 31)
                val destination = f.seed("/new", "/new-child", 32)
                f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=${source.second}")
                val repository = f.legacy()
                f.migrate(repository, source, destination)
                when (stack) {
                    Stack.MANGA -> ChapterRepositoryImpl(requireNotNull(f.mangaHandler)).syncChapters(
                        emptyList(),
                        emptyList(),
                        listOf(source.second),
                    )
                    Stack.ANIME -> EpisodeRepositoryImpl(requireNotNull(f.animeHandler)).syncEpisodes(
                        emptyList(),
                        emptyList(),
                        listOf(source.second),
                    )
                }
                f.execute("UPDATE catalog_personal_state SET completed=0 WHERE source_id=31")
                repository.reconcileMigrationContinuity { true }
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
                f.scalar("SELECT COUNT(*) FROM ${f.itemTable} WHERE id=${source.second}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an explicit destination no-op unread intent prevents later source completion from overwriting it`(
        stack: Stack,
    ) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val source = f.seed("/old", "/old-child", 31)
                val destination = f.seed("/new", "/new-child", 32)
                val repository = f.legacy()
                val migration = f.migrate(repository, source, destination)
                when (stack) {
                    Stack.MANGA -> {
                        val children = ChapterRepositoryImpl(requireNotNull(f.mangaHandler))
                        children.updateChapter(ChapterUpdate(destination.second, read = false))
                        children.updateChapter(ChapterUpdate(source.second, read = true))
                    }
                    Stack.ANIME -> {
                        val children = EpisodeRepositoryImpl(requireNotNull(f.animeHandler))
                        children.updateEpisode(EpisodeUpdate(destination.second, seen = false))
                        children.updateEpisode(EpisodeUpdate(source.second, seen = true))
                    }
                }
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${source.second}") shouldBe "1"
                repository.pendingMigrationContinuity().single().status shouldBe MigrationContinuityStatus.NEEDS_REVIEW
                val review = repository.previewMigrationPositionReview(migration, "/old-child")
                shouldThrowAny { repository.resolveMigrationPositionReview(review, copyPosition = true) { true } }
                repository.resolveMigrationPositionReview(review, copyPosition = false) { true }
                repository.resolveMigrationPositionReview(review, copyPosition = false) { true }
                repository.pendingMigrationContinuity().single().status shouldBe
                    MigrationContinuityStatus.WAITING_FOR_SERVER
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}") shouldBe "0"
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${source.second}") shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a thousand migration pairs do not load unrelated pairs or causal state for another title`(stack: Stack) =
        runBlocking<Unit> {
            val queries = mutableListOf<String>()
            SyncSqliteFixture(stack, observeQuery = queries::add).use { f ->
                f.seed("/old", "/source-0", 31)
                f.seed("/new", "/target-0", 32)
                val scope = SyncScope("collection", "epoch", "device")
                val source = MigrationLocator(31, "/old")
                val destination = MigrationLocator(32, "/new")
                val manifest = MigrationContinuityManifest(
                    migrationId = "bounded-migration",
                    scopeIdentity = migrationContinuityScope(stack, scope),
                    source = source,
                    destination = destination,
                    replacesSource = true,
                    pairs = (0 until 1000).map { index ->
                        MigrationContinuityPair(
                            source.copy(itemUrl = "/source-$index"),
                            destination.copy(itemUrl = "/target-$index"),
                            "baseline-source",
                            "baseline-destination",
                        )
                    },
                    collectionId = scope.collectionId,
                )
                val engine = mockk<DurableSyncEngine>()
                every { engine.state(any()) } returns SyncReducer.reduce(emptyList())
                every { engine.reviewedBackupStates(any(), any()) } answers {
                    secondArg<Set<EditionKey>>().associate { it.id to SyncReducer.reduce(emptyList()) }
                }
                val store = mockk<SyncStore>()
                every { store.identityAliases() } returns emptyList()
                fun exercise(rows: MigrationContinuityRows) {
                    rows.saveContinuity(manifest)
                    queries.clear()
                    val helper = MigrationContinuityEngine(stack, rows, scope, engine, store)
                    val unrelated =
                        migrationContinuityIdentity(stack, MigrationLocator(99, "/unrelated", "/other"), "collection")
                    helper.reconcile(MigrationContinuityAffected(itemIds = setOf(unrelated))) { true }.applied shouldBe
                        0
                    verify(exactly = 0) { engine.state(any()) }
                    verify(exactly = 0) { engine.reviewedBackupStates(any(), any()) }
                    queries.size shouldBe 2
                    queries.count { it.contains("SELECT EXISTS(SELECT 1 FROM sync_migration_link") } shouldBe 1
                    queries.none { it.contains("AS intent_revision") } shouldBe true
                    queries.clear()
                    val matching = migrationContinuityIdentity(stack, source.copy(itemUrl = "/source-0"), "collection")
                    helper.reconcile(MigrationContinuityAffected(itemIds = setOf(matching))) {
                        true
                    }.needsReview shouldBe
                        1
                    verify(exactly = 0) { engine.state(any()) }
                    verify(exactly = 1) { engine.reviewedBackupStates(any(), any()) }
                    queries.count { it.contains("AS intent_revision") } shouldBe 1
                    queries.count { it.contains("FROM sync_migration_link AS link") } shouldBe 1
                    queries.none { it.contains("SELECT * FROM sync_migration_link WHERE") } shouldBe true
                }
                when (stack) {
                    Stack.MANGA -> requireNotNull(f.mangaHandler).await(inTransaction = true) {
                        exercise(MangaMigrationRows(this))
                    }
                    Stack.ANIME -> requireNotNull(f.animeHandler).await(inTransaction = true) {
                        exercise(AnimeMigrationRows(this))
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `legacy reviewed destination keeps unrelated fields while new source no op intent remains observable`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val source = f.seed("/old", "/old-child", 31)
            val destination = f.seed("/new", "/new-child", 32)
            f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=${source.second}")
            val repository = f.legacy()
            val id = f.migrate(repository, source, destination)
            suspend fun update(
                item: Long,
                completion: Boolean? = null,
                bookmark: Boolean? = null,
                position: Long? = null,
            ) {
                when (stack) {
                    Stack.MANGA -> ChapterRepositoryImpl(requireNotNull(f.mangaHandler)).updateChapter(
                        ChapterUpdate(item, read = completion, bookmark = bookmark, lastPageRead = position),
                    )
                    Stack.ANIME -> EpisodeRepositoryImpl(requireNotNull(f.animeHandler)).updateEpisode(
                        EpisodeUpdate(item, seen = completion, bookmark = bookmark, lastSecondSeen = position),
                    )
                }
            }
            update(destination.second, completion = false, position = 500)
            update(source.second, completion = true)
            repository.pendingMigrationContinuity().single().status shouldBe MigrationContinuityStatus.NEEDS_REVIEW
            val review = repository.previewMigrationPositionReview(id, "/old-child")
            repository.resolveMigrationPositionReview(review, copyPosition = false) { true }
            update(source.second, bookmark = true)
            suspend fun values() = listOf(
                f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}"),
                f.scalar("SELECT ${f.progressColumn} FROM ${f.itemTable} WHERE id=${destination.second}"),
                f.scalar("SELECT user_bookmark FROM ${f.itemTable} WHERE id=${destination.second}"),
            )
            values() shouldBe listOf("0", "500", "1")
            update(source.second, completion = true)
            values() shouldBe listOf("1", "500", "1")
            update(source.second, position = 0)
            values() shouldBe listOf("1", "0", "1")
            f.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            f.scalar("PRAGMA integrity_check") shouldBe "ok"
        }
    }
}
