package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ContentSessionBatchTarget
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPair
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class MigrationAliasContinuityTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `canonical source mutations keep selecting the reviewed original pair after a URL alias`(stack: Stack) =
        runBlocking<Unit> {
            for (oldIsCanonical in listOf(false, true)) {
                SyncSqliteFixture(stack).use { f ->
                    val repository = f.repository()
                    val edition = EditionKey(repository.scope.collectionId, stack, 31, "/old")
                    val keys = listOf(ItemKey(edition.id, "/old-child"), ItemKey(edition.id, "/new-child"))
                        .sortedBy { it.id }
                    val original = keys[if (oldIsCanonical) 0 else 1]
                    val replacement = keys[if (oldIsCanonical) 1 else 0]
                    val source = f.seed(edition.url, original.url, 31)
                    val destination = f.seed("/destination", "/destination-child", 32)
                    f.execute("UPDATE ${f.itemTable} SET user_bookmark=1 WHERE id=${source.second}")
                    val plan = repository.planMigration(
                        repository.observeMigration(source.first, destination.first) { true },
                        MigrationChoices(true, listOf(MigrationPair(source.second, destination.second))),
                    ) { true }
                    repository.commitMigration(plan) { true }
                    repository.bindItem(original, source.second)
                    repository.author(AliasItem(original, replacement, "reviewed-redirect"))
                    f.replaceCatalog(source.first, source.second, replacement.url)
                    repository.reconcileCatalogProjection { true }
                    val native = requireNotNull(
                        f.scalar("SELECT id FROM ${f.itemTable} WHERE remote_url='${replacement.url}'"),
                    ).toLong()
                    f.install(repository)
                    val session = ContentSessions.open(stack, source.first, native, false)
                    try {
                        session.completion(true) shouldBe true
                        f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}")
                            .shouldBe("1")
                        session.completion(false) shouldBe true
                        f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}")
                            .shouldBe("0")
                        session.completion(true) shouldBe true
                    } finally {
                        session.close()
                    }
                    val state = repository.state()
                    val canonical = state.itemAliases[original.id] ?: original.id
                    repository.author(ResetProgress(edition.id, canonical, state.itemCycles.getValue(canonical)))
                    f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=${destination.second}")
                        .shouldBe("0")
                    repository.state().rejected shouldBe emptyMap()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a retired destination URL follows its unique verified alias without resetting reviewed intent`(stack: Stack) =
        runBlocking<Unit> {
            for (oldIsCanonical in listOf(false, true)) {
                SyncSqliteFixture(stack).use { f ->
                    val repository = f.repository()
                    val edition = EditionKey(repository.scope.collectionId, stack, 32, "/destination")
                    val keys = listOf(ItemKey(edition.id, "/old-child"), ItemKey(edition.id, "/new-child"))
                        .sortedBy { it.id }
                    val original = keys[if (oldIsCanonical) 0 else 1]
                    val replacement = keys[if (oldIsCanonical) 1 else 0]
                    val source = f.seed("/source", "/source-child", 31)
                    val destination = f.seed(edition.url, original.url, 32)
                    f.execute("UPDATE ${f.itemTable} SET user_bookmark=1 WHERE id=${source.second}")
                    val plan = repository.planMigration(
                        repository.observeMigration(source.first, destination.first) { true },
                        MigrationChoices(true, listOf(MigrationPair(source.second, destination.second))),
                    ) { true }
                    repository.commitMigration(plan) { true }
                    repository.author(AliasItem(original, replacement, "reviewed-redirect"))
                    f.replaceCatalog(destination.first, destination.second, replacement.url)
                    repository.reconcileCatalogProjection { true }
                    val native = requireNotNull(
                        f.scalar("SELECT id FROM ${f.itemTable} WHERE remote_url='${replacement.url}'"),
                    ).toLong()
                    f.install(repository)
                    val session = ContentSessions.open(stack, source.first, source.second, false)
                    try {
                        session.completion(true) shouldBe true
                        f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$native").shouldBe("1")
                        session.completion(false) shouldBe true
                        f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$native").shouldBe("0")
                    } finally {
                        session.close()
                    }
                    repository.pendingMigrationContinuity().single().pairs.single().destination.itemUrl shouldBe
                        original.url
                    repository.state().rejected shouldBe emptyMap()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `canonical alias cycles pause local following without rejecting the alias or deleting personal operations`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val a = f.seed("/a", "/child", 31)
            val b = f.seed("/b", "/child", 32)
            val c = f.seed("/c", "/child", 31)
            f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=${a.first}")
            val repository = f.repository()
            suspend fun migrate(source: Pair<Long, Long>, target: Pair<Long, Long>): String {
                val plan = repository.planMigration(
                    repository.observeMigration(source.first, target.first) { true },
                    MigrationChoices(true, listOf(MigrationPair(source.second, target.second))),
                ) { true }
                repository.commitMigration(plan) { true }
                return plan.id
            }
            val first = migrate(a, b)
            val second = migrate(b, c)
            val before = repository.outbox().associate { it.operation.operationId to it.bytes().toList() }
            val alias = repository.author(
                AliasEdition(
                    EditionKey(repository.scope.collectionId, stack, 31, "/a"),
                    EditionKey(repository.scope.collectionId, stack, 31, "/c"),
                    "reviewed-edition-return",
                ),
            )
            repository.state().appliedOperationIds.contains(alias.operation.operationId) shouldBe true
            repository.pendingMigrationContinuity().single { it.migrationId == second }.followingPaused shouldBe true
            repository.outbox().filter { it.operation.operationId in before }.forEach {
                it.bytes().toList() shouldBe before.getValue(it.operation.operationId)
            }
            (repository.outbox().size < before.size + 8) shouldBe true
            repository.stopFollowingMigration(first) { true }
            repository.pendingMigrationContinuity().single { it.migrationId == first }.followingDisabled shouldBe true
            repository.pendingMigrationContinuity().single { it.migrationId == second }.followingPaused shouldBe false
            repository.resolveMigrationContinuity(MigrationLocator(32, "/b", "/child")).destination shouldBe
                MigrationLocator(31, "/c", "/child")
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `sparse old parent identities follow the first child declared only under its verified new parent`(
        stack: Stack,
    ) = runBlocking<Unit> {
        for (sourceSide in listOf(true, false)) {
            for (oldCanonical in listOf(true, false)) {
                SyncSqliteFixture(stack).use { f ->
                    val repository = f.repository()
                    val id = if (sourceSide) 31L else 32L
                    val parents = listOf("/alias-a", "/alias-b").map {
                        EditionKey(repository.scope.collectionId, stack, id, it)
                    }.sortedBy { it.id }
                    val oldParent = parents[if (oldCanonical) 0 else 1]
                    val newParent = parents[if (oldCanonical) 1 else 0]
                    val source = f.seed(if (sourceSide) oldParent.url else "/source", "/read-source", 31)
                    val destination = f.seed(if (sourceSide) "/destination" else oldParent.url, "/read-target", 32)
                    suspend fun add(parent: Long): Long = when (stack) {
                        Stack.MANGA -> ChapterRepositoryImpl(requireNotNull(f.mangaHandler)).addAllChapters(
                            listOf(Chapter.create().copy(mangaId = parent, url = "/untouched", name = "Untouched")),
                        ).single().id
                        Stack.ANIME -> EpisodeRepositoryImpl(requireNotNull(f.animeHandler)).addAllEpisodes(
                            listOf(Episode.create().copy(animeId = parent, url = "/untouched", name = "Untouched")),
                        ).single().id
                    }
                    val sourceChild = add(source.first)
                    val destinationChild = add(destination.first)
                    f.execute("UPDATE ${f.itemTable} SET user_bookmark=1 WHERE id=${source.second}")
                    val plan = repository.planMigration(
                        repository.observeMigration(source.first, destination.first) { true },
                        MigrationChoices(
                            true,
                            listOf(
                                MigrationPair(source.second, destination.second),
                                MigrationPair(sourceChild, destinationChild),
                            ),
                        ),
                    ) { true }
                    repository.commitMigration(plan) { true }
                    val oldChild = ItemKey(oldParent.id, "/untouched")
                    repository.state().items.values.flatten().none { it.value.key == oldChild } shouldBe true
                    val replacement = f.seed(newParent.url, "/untouched", id)
                    repository.author(aniyomi.domain.sync.causal.DeclareEdition(newParent, "Title", "Source $id"))
                    repository.bindEdition(newParent, replacement.first)
                    repository.author(AliasEdition(oldParent, newParent, "reviewed-parent-redirect"))
                    if (!sourceSide) {
                        if (stack == Stack.MANGA) {
                            ChapterRepositoryImpl(requireNotNull(f.mangaHandler)).syncChapters(
                                emptyList(),
                                emptyList(),
                                listOf(destinationChild),
                            )
                        } else {
                            EpisodeRepositoryImpl(requireNotNull(f.animeHandler)).syncEpisodes(
                                emptyList(),
                                emptyList(),
                                listOf(destinationChild),
                            )
                        }
                        val newChild = ItemKey(newParent.id, "/untouched")
                        repository.author(aniyomi.domain.sync.causal.DeclareItem(newChild, "Untouched"))
                        repository.bindItem(newChild, replacement.second)
                    }
                    f.install(repository)
                    val sourceTitle = if (sourceSide) replacement.first else source.first
                    val sourceItem = if (sourceSide) replacement.second else sourceChild
                    val target = if (sourceSide) destinationChild else replacement.second
                    val session = ContentSessions.open(stack, sourceTitle, sourceItem, false)
                    try {
                        session.completion(true) shouldBe true
                        f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$target") shouldBe "1"
                        session.completion(false) shouldBe true
                        f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$target") shouldBe "0"
                    } finally {
                        session.close()
                    }
                    repository.state().rejected shouldBe emptyMap()
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ordinary mutations without migration links never query alias payloads`(stack: Stack) = runBlocking<Unit> {
        val queries = mutableListOf<String>()
        SyncSqliteFixture(stack, observeQuery = queries::add).use { f ->
            val (parent, native) = f.seed()
            val repository = f.repository()
            val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            repository.author(aniyomi.domain.sync.causal.DeclareEdition(edition, "Title", ""))
            repository.bindEdition(edition, parent)
            repository.author(aniyomi.domain.sync.causal.DeclareItem(item, "Child"))
            repository.bindItem(item, native)
            queries.clear()
            repository.author(aniyomi.domain.sync.causal.SetBookmark(edition.id, item.id, true))
            queries.none { "instr(" in it && "projection_bytes" in it } shouldBe true
        }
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
}
