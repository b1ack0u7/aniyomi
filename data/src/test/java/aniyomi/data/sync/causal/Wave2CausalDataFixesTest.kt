package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationJob
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCategoryOrder
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDiscrepancySource
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.v3.AuthenticatedServerChannel
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import aniyomi.domain.sync.v3.ServerScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class Wave2CausalDataFixesTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `U-04a remote-only pre-incorporation category emits zero false membership conflicts on unbound titles`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val (titleAId, _) = f.seed("/title-a", "/ep-1", source = 41L)
            val (titleBId, _) = f.seed("/title-b", "/ep-1", source = 41L)
            f.execute("UPDATE ${f.titleTable} SET favorite = 1")

            val edA = EditionKey("collection", stack, 41L, "/title-a")
            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            repo.receive(remote.author(DeclareEdition(edA, "Title A", "Source 41")).bytes())
            repo.receive(remote.author(CreateCategory("cat-remote", "Remote Queue")).bytes())
            repo.receive(remote.author(SetMembership(edA.id, "cat-remote", true)).bytes())

            val remoteLocalCatId = repo.categoryBindings().getValue("cat-remote")

            val preview = repo.previewLocalIncorporation { true }
            preview.discrepancies.none { it.field == Field.MEMBERSHIP } shouldBe true

            f.execute(
                "INSERT INTO ${f.membershipTable}(${f.titleTable}_id, category_id) " +
                    "VALUES($titleBId, $remoteLocalCatId)",
            )
            val updatedPreview = repo.previewLocalIncorporation { true }
            updatedPreview.discrepancies.none { it.field == Field.MEMBERSHIP } shouldBe true

            repo.finish(repo.startLocalIncorporation(updatedPreview) { true })

            val state = repo.state()
            state.organization.categoryConflicts shouldBe emptyMap()
            state.organization.memberships(edA.id) shouldBe setOf("cat-remote")
            val edB = EditionKey("collection", stack, 41L, "/title-b")
            state.organization.memberships(edB.id) shouldBe setOf("cat-remote")

            val membershipImports = repo.outbox()
                .mapNotNull { it.operation.payload as? ImportDecision }
                .filter { it.field?.kind == Field.MEMBERSHIP }
            membershipImports.none {
                it.field?.editionId == edA.id && it.choice == Value.BooleanValue(false)
            } shouldBe true
            f.scalar(
                "SELECT COUNT(*) FROM ${f.membershipTable} WHERE ${f.titleTable}_id = $titleAId " +
                    "AND category_id = $remoteLocalCatId",
            ) shouldBe "1"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `U-04b 1-to-1 normalized name match collapses pre-materialized remote category without collision`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val (localTitleId, _) = f.seed("/local-title", "/ep-1", source = 41L)
            f.execute("UPDATE ${f.titleTable} SET favorite = 1")
            f.seedCategory(10L, "  action  ", order = 0L)
            f.execute("INSERT INTO ${f.membershipTable}(${f.titleTable}_id, category_id) VALUES($localTitleId, 10)")

            val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
            val remoteEd = EditionKey("collection", stack, 41L, "/remote-title")
            repo.receive(remote.author(DeclareEdition(remoteEd, "Remote Title", "Source 41")).bytes())
            repo.receive(remote.author(CreateCategory("cat-action", "Action")).bytes())
            repo.receive(remote.author(SetCategoryOrder(listOf("cat-action"))).bytes())
            repo.receive(remote.author(SetMembership(remoteEd.id, "cat-action", true)).bytes())

            f.scalar("SELECT COUNT(*) FROM category WHERE id > 0") shouldBe "2"

            val preview = repo.previewLocalIncorporation { true }
            preview.categoryIdentities.getValue(10L) shouldBe "cat-action"
            preview.categories.count { it.stableId == "cat-action" && it.localId == 10L } shouldBe 1

            repo.finish(repo.startLocalIncorporation(preview) { true })

            f.scalar("SELECT COUNT(*) FROM category WHERE id > 0") shouldBe "1"
            repo.categoryBindings().getValue("cat-action") shouldBe 10L
            val localEd = EditionKey("collection", stack, 41L, "/local-title")
            repo.state().organization.memberships(localEd.id) shouldBe setOf("cat-action")
            repo.state().organization.memberships(remoteEd.id) shouldBe setOf("cat-action")
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id = 10") shouldBe "2"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `U-04b skips auto-match when local names are ambiguous or remote category is deleted`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                f.seedCategory(10L, "Action", order = 0L)
                f.seedCategory(11L, " action ", order = 1L)
                f.seedCategory(12L, "Archived", order = 2L)

                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                repo.receive(remote.author(CreateCategory("cat-action", "Action")).bytes())
                val delCat = remote.author(CreateCategory("cat-archived", "Archived"))
                repo.receive(delCat.bytes())
                repo.receive(remote.author(DeleteCategory("cat-archived"), setOf(delCat.operation.operationId)).bytes())

                val preview = repo.previewLocalIncorporation { true }
                (preview.categoryIdentities.getValue(10L) == "cat-action") shouldBe false
                (preview.categoryIdentities.getValue(11L) == "cat-action") shouldBe false
                (preview.categoryIdentities.getValue(10L) == preview.categoryIdentities.getValue(11L)) shouldBe false
                (preview.categoryIdentities.getValue(12L) == "cat-archived") shouldBe false
            }
        }

    @Test
    fun `C-03 and C-04 anime fallback incorporates multi-episode season via DeferredAuthorSession`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val repo = f.repository()
                val (parentId, _) = f.seed("/series-parent", "/ep-0", source = 41L)
                val (childId, _) = f.seed("/series-s2", "/ep-1", source = 41L)
                f.execute("UPDATE anime SET favorite = 1")
                f.execute("UPDATE anime SET parent_id = $parentId, remote_season_number = 2.0 WHERE id = $childId")
                val episodes = (0 until 24).map { idx ->
                    Episode.create().copy(
                        animeId = childId,
                        url = "/ep-extra-$idx",
                        name = "Episode ${idx + 2}",
                        seen = true,
                        lastSecondSeen = (idx + 1) * 1000L,
                    )
                }
                EpisodeRepositoryImpl(requireNotNull(f.animeHandler)).addAllEpisodes(episodes)

                val preview = repo.previewLocalIncorporation { true }
                repo.finish(repo.startLocalIncorporation(preview) { true })

                val childEd = EditionKey("collection", Stack.ANIME, 41L, "/series-s2")
                val state = repo.state()
                val completedCount = state.registers.entries.count { (ref, reg) ->
                    ref.editionId == childEd.id &&
                        ref.kind == Field.COMPLETION &&
                        reg.value == Value.BooleanValue(true)
                }
                completedCount shouldBe 24
                state.organization.effectiveSeasonParents[childEd.id] shouldBe
                    EditionKey("collection", Stack.ANIME, 41L, "/series-parent").id
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-05 backup import preview compares exact local fields without cloning all chapter details`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (titleId, firstItemId) = f.seed("/big-series", "/ch-0", source = 41L)
                f.execute("UPDATE ${f.titleTable} SET favorite = 1 WHERE id = $titleId")
                f.execute("UPDATE ${f.itemTable} SET ${f.progressColumn} = 5 WHERE id = $firstItemId")
                if (stack == Stack.MANGA) {
                    val chapters = (1 until 100).map { n ->
                        Chapter.create().copy(mangaId = titleId, url = "/ch-$n", name = "Chapter $n", lastPageRead = 5L)
                    }
                    ChapterRepositoryImpl(requireNotNull(f.mangaHandler)).addAllChapters(chapters)
                } else {
                    val episodes = (1 until 100).map { n ->
                        Episode.create().copy(
                            animeId = titleId,
                            url = "/ch-$n",
                            name = "Episode $n",
                            lastSecondSeen = 5L,
                        )
                    }
                    EpisodeRepositoryImpl(requireNotNull(f.animeHandler)).addAllEpisodes(episodes)
                }
                val backupItems = (0 until 100).map { idx ->
                    BackupImportItem("/ch-$idx", "Item $idx", false, false, 12L)
                }
                val source = BackupImportSource(
                    "d".repeat(64),
                    stack,
                    listOf(BackupImportTitle(41L, "/big-series", "Big Series", true, backupItems, emptyList())),
                    emptyList(),
                    categoriesPresent = false,
                    seasonsPresent = false,
                )
                val repo = f.repository()
                val preview = repo.previewBackupImport(source) { true }
                val backupDiscrepancies = preview.discrepancies.filter {
                    it.source == SyncDiscrepancySource.BACKUP_CONTRIBUTION
                }
                backupDiscrepancies.size shouldBe 100
                backupDiscrepancies.all { it.sharedValues.size == 1 } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-06 BackupImportProjectionCache caches projections across rebuilds and stays rollback-safe`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                val source = BackupImportSource(
                    "e".repeat(64),
                    stack,
                    listOf(
                        BackupImportTitle(
                            41L,
                            "/cached-series",
                            "Cached Series",
                            true,
                            listOf(BackupImportItem("/ch-1", "Ch 1", true, true, 9L)),
                            emptyList(),
                        ),
                    ),
                    emptyList(),
                    categoriesPresent = false,
                    seasonsPresent = false,
                )
                repo.finishBackup(repo.startBackupImport(repo.previewBackupImport(source) { true }) { true })

                val handler: Any = if (stack == Stack.MANGA) {
                    requireNotNull(f.mangaHandler)
                } else {
                    requireNotNull(f.animeHandler)
                }
                val cache = HistoryBarrierRegistry.state(handler, repo.scope, stack).backupProjectionCache
                val warmed = cache.get()
                (warmed != null && warmed.entries.isNotEmpty()) shouldBe true
                warmed!!.hasFieldKeys shouldBe true

                val beforeCount = warmed.entries.size
                runCatching {
                    if (stack == Stack.MANGA) {
                        requireNotNull(f.mangaHandler).await(inTransaction = true) {
                            val store = CausalBackupImportStore(MangaDatabaseSession(this), repo.scope, cache)
                            store.projected("field:rolled-back", "bad")
                            error("force rollback")
                        }
                    } else {
                        requireNotNull(f.animeHandler).await(inTransaction = true) {
                            val store = CausalBackupImportStore(AnimeDatabaseSession(this), repo.scope, cache)
                            store.projected("field:rolled-back", "bad")
                            error("force rollback")
                        }
                    }
                }
                cache.get()!!.entries.size shouldBe beforeCount
                ("field:rolled-back" in cache.get()!!.entries) shouldBe false

                val ed = EditionKey("collection", stack, 41L, "/cached-series")
                val item = ItemKey(ed.id, "/ch-1")
                repo.author(SetBookmark(ed.id, item.id, false))
                cache.get()!!.entries.isNotEmpty() shouldBe true
            }
        }

    @Test
    fun `C-14 anime enrichIncorporationTitle resolves bound parent edition identically to bulk titles`() =
        runBlocking<Unit> {
            SyncSqliteFixture(Stack.ANIME).use { f ->
                val repo = f.repository()
                val (parentId, _) = f.seed("/parent-anime", "/ep-p", source = 41L)
                val (childId, _) = f.seed("/child-season", "/ep-c", source = 41L)
                val parentEdition = EditionKey("collection", Stack.ANIME, 41L, "/parent-anime")
                val childEdition = EditionKey("collection", Stack.ANIME, 41L, "/child-season")
                repo.bindEdition(parentEdition, parentId)
                repo.bindEdition(childEdition, childId)
                f.execute("UPDATE anime SET parent_id = $parentId, remote_season_number = -1.0 WHERE id = $childId")
                f.execute(
                    "INSERT INTO sync_season_projection(" +
                        "collection_id, data_epoch, edition_id, local_id, parent_edition_id, " +
                        "descriptive_number, projection_status" +
                        ") VALUES('collection', 'epoch', '${childEdition.id}', $childId, " +
                        "'${parentEdition.id}', 'Special A', 'applied')",
                )

                val (single, bulk) = requireNotNull(f.animeHandler).await(inTransaction = false) {
                    val store = CausalIncorporationStore(AnimeDatabaseSession(this), repo.scope)
                    store.title(childId) to store.titles().single { it.id == childId }
                }
                requireNotNull(single)
                single.seasonNumber shouldBe "Special A"
                single.seasonNumber shouldBe bulk.seasonNumber
                single.parent shouldBe bulk.parent
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `C-15 publicationQueue enforces MAX_OPERATION_BYTES and offline activity plus ClearHistory unblocks`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.serverRepository()
            repo.activateDelivery(
                SyncDeliveryCut("empty", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
            ) { true }

            assertThrows<IllegalArgumentException> {
                repo.nextPublications(16, SyncWire.MAX_OPERATION_BYTES - 1) { true }
            }
            repo.nextPublications(16, SyncWire.MAX_OPERATION_BYTES) { true } shouldBe emptyList()

            val keys = f.prepare(repo)
            val channel = AuthenticatedServerChannel(
                "https://sync.example.org",
                "production",
                "rec-1",
                "owner",
            ) { true }
            val fence = ServerScope("production", "rec-1", "scope", "epoch", stack, 0, "collection")
            var commit = 0L
            for (op in repo.nextPublications(16, SyncWire.MAX_OPERATION_BYTES) { true }) {
                commit++
                val confirmation = channel.accept(
                    fence,
                    fence,
                    op,
                    op.operation.operationId,
                    "phone",
                    op.operation.sequence,
                    op.hash,
                    commit,
                    "c-$commit",
                )
                repo.confirmServerPublications(listOf(op to confirmation)) { true }
            }

            repo.author(keys.activity("offline-act"), operationId = "offline-act")
            val bookmark = repo.author(SetBookmark(keys.edition.id, keys.item.id, true), operationId = "offline-bm")
            val clear = repo.author(ClearHistory(HistoryScope()), operationId = "offline-clear")

            repo.nextPublications(16, SyncWire.MAX_OPERATION_BYTES * 4) { true } shouldBe emptyList()

            val request = repo.prepareDeliveryPrivacy { true }.single()
            val privacyFence = fence.copy(privacyGeneration = 1)
            val confirmation = channel.acceptPrivacy(
                privacyFence,
                privacyFence,
                request,
                request.digest,
                PrivacyControlOutcome.CANCELLED,
                "privacy-c15",
            )
            repo.reconcileServerPrivacy(request, confirmation) { true }

            val unblocked = repo.nextPublications(16, SyncWire.MAX_OPERATION_BYTES * 4) { true }
            unblocked.map { it.operation.operationId } shouldBe listOf(
                bookmark.operation.operationId,
                clear.operation.operationId,
            )
        }
    }

    private fun SyncSqliteFixture.serverRepository(): ServerDeliveryPersistence {
        val scope = SyncScope("collection", "epoch", "phone")
        return when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, controlAccountId = "owner")
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, controlAccountId = "owner")
        }
    }

    private suspend fun SyncPersistence.finish(initial: LocalIncorporationJob) {
        var job = initial
        while (job.status == LocalIncorporationStatus.RUNNING) {
            job = resumeLocalIncorporation(job.jobId, 8) { true }
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
    }

    private suspend fun SyncPersistence.finishBackup(initial: LocalIncorporationJob) {
        var job = initial
        while (job.status == LocalIncorporationStatus.RUNNING) {
            job = resumeBackupImport(job.jobId, 8) { true }
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
    }
}
