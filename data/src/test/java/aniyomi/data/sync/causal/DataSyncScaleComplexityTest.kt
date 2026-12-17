package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.BackupImportCategory
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ContentDecision
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.MigrationContinuityManifest
import aniyomi.domain.sync.causal.MigrationContinuityPair
import aniyomi.domain.sync.causal.MigrationContinuityStatus
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.migrationContinuityScope
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.entries.anime.AnimeRepositoryImpl
import tachiyomi.data.entries.manga.MangaRepositoryImpl
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode
import java.util.Collections

class DataSyncScaleComplexityTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporation held scrub and rebuild avoid N plus 1 queries at 2000 items`(stack: Stack) =
        runBlocking<Unit> {
            val queries = Collections.synchronizedList(mutableListOf<String>())
            var capture = false
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(
                    stack = stack,
                    observeQuery = { sql -> if (capture) queries += sql },
                ).use { f ->
                    val titlesCount = 40
                    val itemsPerTitle = 50
                    val categoryCount = 10
                    for (cat in 1..categoryCount) {
                        f.seedCategory(cat.toLong(), "Cat $cat", cat.toLong())
                    }
                    seedBulkLibrary(f, stack, titlesCount, itemsPerTitle, categoryCount)

                    val repository = f.controlledRepository(authority)

                    queries.clear()
                    capture = true
                    val preview = repository.previewLocalIncorporation { true }
                    capture = false
                    val previewQueries = queries.toList()
                    previewQueries.count { it.contains("FROM ${f.itemTable} WHERE") } shouldBe 0
                    previewQueries.count { it.contains("FROM ${f.membershipTable} WHERE") } shouldBe 0
                    previewQueries.count { it.contains("FROM sync_binding WHERE kind =") } shouldBe 0
                    previewQueries.size shouldBeLessThanOrEqual 100

                    val start = repository.startLocalIncorporation(preview) { true }
                    val finished = finishLocalIncorporation(repository, start)
                    finished.status shouldBe LocalIncorporationStatus.COMPLETE

                    queries.clear()
                    capture = true
                    repository.privacyHeld() shouldBe emptyList()
                    capture = false
                    val heldQueries = queries.toList()
                    heldQueries.size shouldBeLessThanOrEqual 4

                    queries.clear()
                    capture = true
                    repository.author(ClearHistory(HistoryScope()), operationId = "global-barrier-2000")
                    capture = false
                    val rebuildQueries = queries.toList()

                    rebuildQueries.count { it.contains("FROM ${f.itemTable} WHERE id =") } shouldBe 0
                    rebuildQueries.count { it.contains("FROM ${f.titleTable} WHERE id =") } shouldBe 0
                    rebuildQueries.count { it.contains("FROM sync_binding WHERE kind =") } shouldBe 0
                    rebuildQueries.count { it.contains("UPDATE sync_incorporation_job") } shouldBe 0
                    check(rebuildQueries.size <= 120) {
                        val summary = rebuildQueries.groupingBy { it.replace(Regex("\\s+"), " ").take(95) }
                            .eachCount()
                            .entries
                            .sortedByDescending { it.value }
                            .take(15)
                        "Expected <= 120 rebuild queries, got ${rebuildQueries.size}: $summary"
                    }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `conflictSummary reports content category season and migration conflicts and hits cache`(stack: Stack) =
        runBlocking<Unit> {
            val queries = Collections.synchronizedList(mutableListOf<String>())
            var capture = false
            SyncSqliteFixture(
                stack = stack,
                observeQuery = { sql -> if (capture) queries += sql },
            ).use { f ->
                val (localA, itemA) = f.seed("/title-a", "/item-a", 1L)
                val (localB, itemB) = f.seed("/title-b", "/item-b", 1L)
                val (localC, itemC) = f.seed("/title-c", "/item-c", 1L)
                f.seedCategory(1L, "Action", 0L)

                val repository = f.repository()
                val edA = EditionKey("collection", stack, 1L, "/title-a")
                val edB = EditionKey("collection", stack, 1L, "/title-b")
                val edC = EditionKey("collection", stack, 1L, "/title-c")
                val itA = ItemKey(edA.id, "/item-a")
                val itB = ItemKey(edB.id, "/item-b")
                val itC = ItemKey(edC.id, "/item-c")

                repository.bindEdition(edA, localA)
                repository.bindEdition(edB, localB)
                repository.bindEdition(edC, localC)
                repository.bindItem(itA, itemA)
                repository.bindItem(itB, itemB)
                repository.bindItem(itC, itemC)
                repository.bindCategory("cat-1", 1L)

                val peer = SimulatedReplica("collection", stack, "epoch", "tablet")
                listOf(
                    repository.author(DeclareEdition(edA, "Alpha", "Source")),
                    repository.author(DeclareEdition(edB, "Beta", "Source")),
                    repository.author(DeclareEdition(edC, "Gamma", "Source")),
                    repository.author(DeclareItem(itA, "Item A")),
                    repository.author(DeclareItem(itB, "Item B")),
                    repository.author(DeclareItem(itC, "Item C")),
                    repository.author(CreateCategory("cat-1", "Action")),
                ).forEach(peer::receive)

                repository.author(SetFavorite(edA.id, true))
                repository.receive(peer.author(SetFavorite(edA.id, false)).bytes())

                repository.author(SetBookmark(edB.id, itB.id, true))
                repository.receive(peer.author(SetBookmark(edB.id, itB.id, false)).bytes())

                repository.author(EditCategory("cat-1", "Local Action"))
                repository.receive(peer.author(EditCategory("cat-1", "Remote Action")).bytes())

                if (stack == Stack.ANIME) {
                    repository.author(SetSeasonParent(edB.id, edA.id, "1"))
                    repository.receive(peer.author(SetSeasonParent(edB.id, edC.id, "2")).bytes())
                }

                val summary = repository.conflictSummary { true }
                summary.stack shouldBe stack
                summary.contentConflicts.map { it.editionLocalId }.toSet() shouldBe setOf(localA, localB)
                summary.categoryConflictCount shouldBe 1
                summary.migrationReviewCount shouldBe 0
                if (stack == Stack.ANIME) {
                    summary.seasonConflictCount shouldBe 1
                    summary.seasonConflicts.map { it.editionLocalId } shouldBe listOf(localB)
                } else {
                    summary.seasonConflictCount shouldBe 0
                    summary.seasonConflicts shouldBe emptyList()
                }

                queries.clear()
                capture = true
                val cached = repository.conflictSummary { true }
                capture = false
                cached shouldBe summary
                queries.count { it.contains("FROM sync_event") } shouldBe 0

                ContentSessions.provider = ContentSyncProvider { _, targetId, _ ->
                    if (targetId == localA) ContentSyncTarget(repository, edA) else null
                }
                try {
                    val decision = ContentDecision.open(stack, localA, null, false)
                    decision.resolve(FieldRef(Field.FAVORITE, edA.id), Value.BooleanValue(true))
                } finally {
                    ContentSessions.provider = null
                }

                val afterResolve = repository.conflictSummary { true }
                afterResolve.contentConflicts.map { it.editionLocalId } shouldBe listOf(localB)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `backup import scales linearly at 2000 items with bounded queries`(stack: Stack) = runBlocking<Unit> {
        val queries = Collections.synchronizedList(mutableListOf<String>())
        var capture = false
        SyncSqliteFixture(
            stack = stack,
            observeQuery = { sql -> if (capture) queries += sql },
        ).use { f ->
            val repository = f.repository()
            val categories = List(5) { idx -> BackupImportCategory(idx.toLong(), "Category $idx", idx.toLong()) }
            val titles = List(20) { titleIdx ->
                BackupImportTitle(
                    sourceId = 10L + (titleIdx % 3),
                    url = "/backup-title-$titleIdx",
                    name = "Backup Title $titleIdx",
                    favorite = true,
                    items = List(100) { itemIdx ->
                        BackupImportItem(
                            url = "/backup-title-$titleIdx/item-$itemIdx",
                            name = "Item $itemIdx",
                            completed = itemIdx % 2 == 0,
                            bookmark = itemIdx % 10 == 0,
                            position = itemIdx.toLong(),
                            historyUtcMs = if (itemIdx % 5 == 0) listOf(1_700_000_000_000L + itemIdx) else emptyList(),
                        )
                    },
                    categories = listOf((titleIdx % 5).toLong()),
                )
            }
            val source = BackupImportSource(
                importSourceId = "c".repeat(64),
                stack = stack,
                titles = titles,
                categories = categories,
                categoriesPresent = true,
                seasonsPresent = false,
            )

            queries.clear()
            capture = true
            val preview = repository.previewBackupImport(source) { true }
            preview.discrepancies shouldBe emptyList()
            var job = repository.startBackupImport(preview) { true }
            var rounds = 0
            while (job.status == LocalIncorporationStatus.RUNNING) {
                check(rounds++ < 100) { "Backup import stalled" }
                job = repository.resumeBackupImport(job.jobId, 32) { true }
            }
            capture = false

            job.status shouldBe LocalIncorporationStatus.COMPLETE
            f.scalar("SELECT COUNT(*) FROM ${f.itemTable}") shouldBe "2000"
            f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "20"
            check(queries.size <= 1600) {
                val summary = queries.groupingBy { it.replace(Regex("\\s+"), " ").take(95) }
                    .eachCount()
                    .entries
                    .sortedByDescending { it.value }
                    .take(15)
                "Expected <= 1600 backup import queries, got ${queries.size}: $summary"
            }
        }
    }

    @Test
    fun `category projector membershipsOnly and migration topology scale at 2000 entries`() {
        val scope = SyncScope("collection", "epoch", "phone")
        val stack = Stack.MANGA
        val ops = mutableListOf<Operation>()
        var seq = 1L
        val categories = List(10) { idx -> "cat-$idx" }
        categories.forEach { cat ->
            ops += Operation("collection", stack, "epoch", "phone", seq, "op-${seq++}", CreateCategory(cat, cat))
        }
        val activeEditions = List(20) { idx -> EditionKey("collection", stack, 1L, "/ed-$idx") }
        val allEditions = List(200) { idx -> EditionKey("collection", stack, 1L, "/ed-$idx") }
        allEditions.forEach { ed ->
            ops += Operation(
                "collection",
                stack,
                "epoch",
                "phone",
                seq,
                "op-${seq++}",
                DeclareEdition(ed, "T", "S"),
            )
        }
        repeat(2000) { idx ->
            val ed = allEditions[idx % allEditions.size]
            val selected = setOf(categories[idx % categories.size])
            ops += Operation(
                "collection",
                stack,
                "epoch",
                "phone",
                seq,
                "op-${seq++}",
                SetMemberships(ed.id, selected),
            )
        }
        val state = SyncReducer.reduce(ops)
        val bindings = activeEditions.mapIndexed { idx, ed ->
            Binding("edition", ed.id, idx.toLong() + 1, 1L, null, "")
        } + categories.mapIndexed { idx, cat -> Binding("category", cat, idx.toLong() + 1, null, null, "") }

        var fullScanMembersCalls = 0
        val projection = object : CategoryProjection {
            private val membershipMap = mutableMapOf<Pair<Long, Long>, Boolean>()
            override fun bindings() = categories.mapIndexed { idx, cat -> cat to (idx.toLong() + 1) }.toMap()
            override fun bind(stableId: String, localId: Long) = Unit
            override fun create(stableId: String, aliases: List<String>, name: String) = 1L
            override fun rename(localId: Long, name: String) = Unit
            override fun order(localId: Long, order: Long) = Unit
            override fun delete(localId: Long) = Unit
            override fun members(localId: Long): List<Long> {
                fullScanMembersCalls++
                return emptyList()
            }
            override fun member(editionId: Long, categoryId: Long, present: Boolean) {
                membershipMap[editionId to categoryId] = present
            }
        }
        projectCategories(projection, state, bindings, ops, membershipsOnly = true)
        fullScanMembersCalls shouldBe 0

        val migOps = mutableListOf<Operation>()
        var mSeq = 1L
        val aliases = mutableListOf<aniyomi.domain.sync.causal.Payload>()
        val continuityItems = mutableListOf<MigrationContinuityItem>()
        val links = mutableListOf<MigrationContinuityManifest>()
        for (idx in 0 until 2000) {
            val ed = EditionKey("collection", stack, 1L, "/mig-src-${idx / 20}")
            val item = ItemKey(ed.id, "/mig-item-$idx")
            if (idx % 20 == 0) {
                migOps += Operation(
                    "collection",
                    stack,
                    "epoch",
                    "phone",
                    mSeq,
                    "m-${mSeq++}",
                    DeclareEdition(ed, "Src", "Source"),
                )
            }
            migOps += Operation(
                "collection",
                stack,
                "epoch",
                "phone",
                mSeq,
                "m-${mSeq++}",
                DeclareItem(item, "Item $idx"),
            )
            migOps += Operation(
                "collection",
                stack,
                "epoch",
                "phone",
                mSeq,
                "m-${mSeq++}",
                SetBookmark(ed.id, item.id, idx % 2 == 0),
            )
            val locator = MigrationLocator(1L, ed.url, item.url)
            continuityItems += MigrationContinuityItem(
                locator = locator,
                editionId = (idx / 20).toLong() + 1,
                itemId = idx.toLong() + 1,
                title = "Src",
                name = "Item $idx",
                completed = false,
                bookmark = idx % 2 == 0,
                position = 0L,
                filler = null,
            )
            if (idx < 500) {
                val nextEd = EditionKey("collection", stack, 2L, "/mig-dst-$idx")
                val nextItem = ItemKey(nextEd.id, "/mig-item-$idx")
                aliases += AliasEdition(ed, nextEd, "ev-$idx")
                aliases += AliasItem(item, nextItem, "ev-$idx")
                val destLocator = MigrationLocator(2L, nextEd.url, nextItem.url)
                links += MigrationContinuityManifest(
                    migrationId = "mig-$idx",
                    scopeIdentity = migrationContinuityScope(stack, scope),
                    source = locator.copy(itemUrl = null),
                    destination = destLocator.copy(itemUrl = null),
                    replacesSource = true,
                    pairs = listOf(
                        MigrationContinuityPair(
                            source = locator,
                            destination = destLocator,
                            sourceBaseline = "a".repeat(64),
                            destinationBaseline = "b".repeat(64),
                            status = MigrationContinuityStatus.WAITING_FOR_SERVER,
                        ),
                    ),
                    status = MigrationContinuityStatus.WAITING_FOR_SERVER,
                )
            }
        }
        val migState = SyncReducer.reduce(migOps)
        val owner = migrationContinuityScope(stack, scope)
        val rows = object : MigrationContinuityRows {
            override fun disableFollowing(migrationId: String, scopeIdentity: String) = Unit
            override fun setFollowingPaused(migrationId: String, scopeIdentity: String, paused: Boolean) = Unit
            override fun continuity(scopeIdentity: String) = links
            override fun affectedContinuity(
                scopeIdentity: String,
                affected: aniyomi.domain.sync.causal.MigrationContinuityAffected,
            ) = emptyList<MigrationContinuityManifest>()
            override fun saveContinuity(manifest: MigrationContinuityManifest) = Unit
            override fun updateContinuity(id: String, pair: MigrationContinuityPair) = Unit
            override fun continuityItem(locator: MigrationLocator): MigrationContinuityItem? = null
            override fun applyContinuity(item: MigrationContinuityItem, source: MigrationContinuityItem) = Unit
            override fun legacyContinuityAllowed(item: MigrationContinuityItem) = false
            override fun hasPositionReview(id: String) = false
            override fun acceptPositionReview(id: String, migrationId: String) = Unit
        }
        val registerGroups = MigrationRegisterGroups(MigrationProofEvaluator.personalFields)
        val topology = MigrationTopology(stack, scope, rows, owner)
        topology.refreshFollowingPauses(links, aliases)
        val evaluator = MigrationProofEvaluator(stack, scope, topology, registerGroups)
        val summaries = continuityItems.map { evaluator.portableFingerprintSummary(it, migState) }
        summaries.size shouldBe 2000
        summaries.first().byField shouldHaveSize 4
        summaries.first().overall.length shouldBe 64
        summaries.map { it.overall }.toSet().size shouldBe 2000
    }

    private suspend fun seedBulkLibrary(
        f: SyncSqliteFixture,
        stack: Stack,
        titlesCount: Int,
        itemsPerTitle: Int,
        categoryCount: Int,
    ) {
        if (stack == Stack.MANGA) {
            val mangaRepo = MangaRepositoryImpl(requireNotNull(f.mangaHandler))
            val chapterRepo = ChapterRepositoryImpl(requireNotNull(f.mangaHandler))
            val chapters = ArrayList<Chapter>(titlesCount * itemsPerTitle)
            for (t in 0 until titlesCount) {
                val titleId = requireNotNull(
                    mangaRepo.insertManga(
                        Manga.create().copy(
                            source = 1L + (t % 3),
                            url = "/scale-title-$t",
                            title = "Scale Title $t",
                            favorite = true,
                        ),
                    ),
                )
                f.execute(
                    "INSERT INTO ${f.membershipTable}(manga_id, category_id) VALUES ($titleId, ${(t % categoryCount) + 1})",
                )
                for (i in 0 until itemsPerTitle) {
                    chapters += Chapter.create().copy(
                        mangaId = titleId,
                        url = "/scale-title-$t/item-$i",
                        name = "Chapter $i",
                        read = i % 2 == 0,
                        bookmark = i % 10 == 0,
                        lastPageRead = i.toLong(),
                    )
                }
            }
            val inserted = chapterRepo.addAllChapters(chapters)
            inserted.take(100).forEachIndexed { idx, ch ->
                f.execute(
                    "INSERT INTO history(chapter_id, last_read, time_read) VALUES (${ch.id}, ${1_700_000_000_000L + idx}, 10)",
                )
            }
        } else {
            val animeRepo = AnimeRepositoryImpl(requireNotNull(f.animeHandler))
            val episodeRepo = EpisodeRepositoryImpl(requireNotNull(f.animeHandler))
            val episodes = ArrayList<Episode>(titlesCount * itemsPerTitle)
            for (t in 0 until titlesCount) {
                val titleId = requireNotNull(
                    animeRepo.insertAnime(
                        Anime.create().copy(
                            source = 1L + (t % 3),
                            url = "/scale-title-$t",
                            title = "Scale Title $t",
                            favorite = true,
                        ),
                    ),
                )
                f.execute(
                    "INSERT INTO ${f.membershipTable}(anime_id, category_id) VALUES ($titleId, ${(t % categoryCount) + 1})",
                )
                for (i in 0 until itemsPerTitle) {
                    episodes += Episode.create().copy(
                        animeId = titleId,
                        url = "/scale-title-$t/item-$i",
                        name = "Episode $i",
                        seen = i % 2 == 0,
                        bookmark = i % 10 == 0,
                        lastSecondSeen = i.toLong(),
                    )
                }
            }
            val inserted = episodeRepo.addAllEpisodes(episodes)
            inserted.take(100).forEachIndexed { idx, ep ->
                f.execute(
                    "INSERT INTO anime_history(episode_id, last_seen) VALUES (${ep.id}, ${1_700_000_000_000L + idx})",
                )
            }
        }
    }

    private suspend fun finishLocalIncorporation(
        repository: SyncPersistence,
        initial: LocalIncorporationJob,
    ): LocalIncorporationJob {
        var job = initial
        var rounds = 0
        while (job.status == LocalIncorporationStatus.RUNNING) {
            check(rounds++ < 100) { "Local incorporation stalled" }
            job = repository.resumeLocalIncorporation(job.jobId, 32) { true }
        }
        return job
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `resumeLocalIncorporation persists plan JSON once per batch and catalogContentTargets batches unbound items`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val queries = Collections.synchronizedList(mutableListOf<String>())
        var capture = false
        SyncSqliteFixture(stack, observeQuery = { sql -> if (capture) queries += sql }).use { f ->
            f.seedCategory(1L, "Action", 1L)
            seedBulkLibrary(f, stack, titlesCount = 12, itemsPerTitle = 2, categoryCount = 1)
            val repository = f.repository()
            val preview = repository.previewLocalIncorporation { true }
            val started = repository.startLocalIncorporation(preview) { true }

            // Process 10 units in one batch without hitting completion (total > 10 because of category + 12 titles).
            queries.clear()
            capture = true
            val resumed = repository.resumeLocalIncorporation(started.jobId, 10) { true }
            capture = false
            resumed.status shouldBe LocalIncorporationStatus.RUNNING
            resumed.completed shouldBe 10
            // Plan blob is only saved once at the end of the batch (saveJob), not once per edition with history.
            val fullPlanWrites = queries.count {
                it.contains("INSERT OR REPLACE INTO sync_incorporation_job") ||
                    it.contains("SET plan =")
            }
            fullPlanWrites shouldBeLessThanOrEqual 1

            val finished = finishLocalIncorporation(repository, resumed)
            finished.status shouldBe LocalIncorporationStatus.COMPLETE

            // Verify catalogContentTargets resolves multiple unbound items in a single transaction.
            val parentId = requireNotNull(f.scalar("SELECT id FROM ${f.titleTable} ORDER BY id LIMIT 1")).toLong()
            val extraIds = (1..5).map { idx ->
                if (stack == Stack.MANGA) {
                    f.execute(
                        "INSERT INTO chapter(manga_id,remote_url,remote_name,user_read,user_bookmark," +
                            "user_last_page_read,remote_chapter_number,remote_source_order," +
                            "state_date_fetch,remote_date_upload) " +
                            "VALUES($parentId,'/unbound-$idx','Unbound $idx',0,0,0,-1,0,0,0)",
                    )
                } else {
                    f.execute(
                        "INSERT INTO episode(anime_id,remote_url,remote_name,user_seen,user_bookmark," +
                            "user_last_second_seen,remote_total_seconds,remote_episode_number," +
                            "remote_source_order,state_date_fetch,remote_date_upload,user_fillermark) " +
                            "VALUES($parentId,'/unbound-$idx','Unbound $idx',0,0,0,0,-1,0,0,0,0)",
                    )
                }
                requireNotNull(
                    f.scalar(
                        "SELECT id FROM ${f.itemTable} " +
                            "WHERE ${f.titleTable}_id=$parentId AND remote_url='/unbound-$idx'",
                    ),
                ).toLong()
            }
            val batched = repository.catalogContentTargets(parentId, extraIds) { true }
            batched shouldHaveSize 5
            for (itemId in extraIds) {
                batched[itemId] shouldBe repository.catalogContentTarget(parentId, itemId) { true }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delivery page containing ClearHistory and aliases replays in a single batch instead of per-op`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { sender ->
            SyncSqliteFixture(stack).use { receiver ->
                val source = sender.repository()
                val edA = EditionKey(source.scope.collectionId, stack, 1L, "/batch-a")
                val edB = EditionKey(source.scope.collectionId, stack, 1L, "/batch-b")
                val itemA = ItemKey(edA.id, "/ch-a")
                val itemB = ItemKey(edA.id, "/ch-b")
                val baseline = listOf(
                    source.author(DeclareEdition(edA, "Batch A", "Source")),
                    source.author(DeclareEdition(edB, "Batch B", "Source")),
                    source.author(DeclareItem(itemA, "Ch A")),
                    source.author(DeclareItem(itemB, "Ch B")),
                )
                val page = buildList {
                    repeat(18) { idx ->
                        val ch = ItemKey(edA.id, "/ch-extra-$idx")
                        add(source.author(DeclareItem(ch, "Extra $idx")))
                    }
                    add(source.author(ClearHistory(HistoryScope()), operationId = "batch-clear"))
                    add(source.author(AliasEdition(edA, edB, "verified-redirect")))
                    add(source.author(AliasItem(itemA, itemB, "verified-redirect")))
                }
                val target = when (stack) {
                    Stack.MANGA -> MangaSyncRepository(
                        requireNotNull(receiver.mangaHandler),
                        SyncScope("collection", "epoch", "tablet"),
                        controlAccountId = "owner",
                    )
                    Stack.ANIME -> AnimeSyncRepository(
                        requireNotNull(receiver.animeHandler),
                        SyncScope("collection", "epoch", "tablet"),
                        controlAccountId = "owner",
                    )
                }
                target.activateDelivery(
                    SyncDeliveryCut("snap-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
                ) { true }
                target.applyDelivery(
                    0,
                    baseline.size.toLong(),
                    baseline.mapIndexed { i, op -> SyncDeliveryRecord(i + 1L, op) },
                ) { true }

                var reductions = 0
                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        reductions++
                        callOriginal()
                    }
                    val from = baseline.size.toLong()
                    val through = from + page.size
                    val records = page.mapIndexed { i, op -> SyncDeliveryRecord(from + i + 1L, op) }
                    target.applyDelivery(from, through, records) { true } shouldBe through
                } finally {
                    unmockkObject(SyncReducer)
                }
                reductions shouldBeLessThanOrEqual 2
                target.state() shouldBe source.state()
            }
        }
    }
}
