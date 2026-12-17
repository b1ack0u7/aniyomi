package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.OrganizationEdition
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class SyncLatencyAndSessionFixesTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `captureContentSessions recovers from transient witness mismatches and exhausts bounded retries`(
        stack: Stack,
    ) = runBlocking<Unit> {
        var armed = false
        var tx1Seen = false
        SyncSqliteFixture(
            stack = stack,
            observeQuery = { sql ->
                if (armed && sql.contains("sync_binding") && sql.contains("local_id =")) {
                    tx1Seen = true
                }
            },
        ).use { fixture ->
            val repo = fixture.deliveryRepo()
            val (titleId, itemId) = fixture.seed(url = "/title", itemUrl = "/title/1", source = 1L)
            val edition = EditionKey("collection", stack, 1L, "/title")
            val item = ItemKey(edition.id, "/title/1")
            repo.bindEdition(edition, titleId)
            repo.bindItem(item, itemId)
            repo.author(DeclareEdition(edition, "Title", "Source"))
            repo.author(DeclareItem(item, "Item 1"))
            while (!repo.prepareReviewedBackupProjection(128) {}) Unit

            val testThread = Thread.currentThread()

            // Single transient concurrent write between Tx 1 and Tx 2 recovers cleanly with fresh state.
            var remainingWrites = 1
            armed = true
            tx1Seen = false
            val recovered = requireNotNull(
                repo.captureContentSessions(titleId, listOf(-1L, itemId)) {
                    if (tx1Seen && remainingWrites > 0 && Thread.currentThread() == testThread) {
                        tx1Seen = false
                        remainingWrites--
                        runBlocking {
                            repo.author(SetBookmark(edition.id, item.id, true), operationId = "race-bookmark-1")
                        }
                    }
                    true
                },
            )
            armed = false
            remainingWrites shouldBe 0
            recovered.edition shouldBe edition
            recovered.items[itemId] shouldBe item
            val bookmarkField = FieldRef(Field.BOOKMARK, edition.id, item.id)
            recovered.state?.registers?.get(bookmarkField)?.value shouldBe Value.BooleanValue(true)

            // Three consecutive mismatches succeed on the 4th attempt.
            var multiWrites = 3
            var toggle = false
            repo.author(SetBookmark(edition.id, item.id, false), basis = setOf("race-bookmark-1"))
            armed = true
            tx1Seen = false
            val recoveredMulti = requireNotNull(
                repo.captureContentSessions(titleId, listOf(-1L, itemId)) {
                    if (tx1Seen && multiWrites > 0 && Thread.currentThread() == testThread) {
                        tx1Seen = false
                        multiWrites--
                        toggle = !toggle
                        val fav = if (toggle) 1 else 0
                        runBlocking {
                            fixture.execute("UPDATE ${fixture.titleTable} SET favorite = $fav WHERE id = $titleId")
                        }
                    }
                    true
                },
            )
            armed = false
            multiWrites shouldBe 0
            recoveredMulti.edition shouldBe edition

            // Four consecutive mismatches exhaust retries and propagate the witness mismatch error.
            var persistentWrites = 4
            repo.author(SetFavorite(edition.id, true))
            armed = true
            tx1Seen = false
            val error = assertThrows<IllegalStateException> {
                repo.captureContentSessions(titleId, listOf(-1L, itemId)) {
                    if (tx1Seen && persistentWrites > 0 && Thread.currentThread() == testThread) {
                        tx1Seen = false
                        persistentWrites--
                        runBlocking {
                            fixture.execute(
                                "UPDATE ${fixture.titleTable} " +
                                    "SET favorite = CASE WHEN favorite = 0 THEN 1 ELSE 0 END WHERE id = $titleId",
                            )
                        }
                    }
                    true
                }
            }
            armed = false
            persistentWrites shouldBe 0
            error.message shouldBe "Library selection changed since observation"

            // Caller expiry fails immediately without retrying.
            var expiredCalls = 0
            assertThrows<IllegalStateException> {
                repo.captureContentSessions(titleId, listOf(itemId)) {
                    expiredCalls++
                    false
                }
            }
            expiredCalls shouldBe 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SetMemberships and SetMembership use indexed fast path for local authoring and remote delivery`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { senderFixture ->
            SyncSqliteFixture(stack).use { receiverFixture ->
                val sender = senderFixture.deliveryRepo(SyncScope("collection", "epoch", "phone"))
                val receiver = receiverFixture.deliveryRepo(SyncScope("collection", "epoch", "tablet"))
                receiver.activateDelivery(emptyCut()) { true }

                val (sTitle1, _) = senderFixture.seed(url = "/one", itemUrl = "/one/1", source = 1L)
                val (sTitle2, _) = senderFixture.seed(url = "/two", itemUrl = "/two/1", source = 1L)
                val (rTitle1, _) = receiverFixture.seed(url = "/one", itemUrl = "/one/1", source = 1L)
                val (rTitle2, _) = receiverFixture.seed(url = "/two", itemUrl = "/two/1", source = 1L)
                senderFixture.seedCategory(10L, "Action", order = 0L)
                senderFixture.seedCategory(11L, "Drama", order = 1L)
                receiverFixture.seedCategory(20L, "Action", order = 0L)
                receiverFixture.seedCategory(21L, "Drama", order = 1L)

                val ed1 = EditionKey("collection", stack, 1L, "/one")
                val ed2 = EditionKey("collection", stack, 1L, "/two")
                sender.bindEdition(ed1, sTitle1)
                sender.bindEdition(ed2, sTitle2)
                sender.bindCategory("cat-a", 10L)
                sender.bindCategory("cat-b", 11L)
                receiver.bindEdition(ed1, rTitle1)
                receiver.bindEdition(ed2, rTitle2)
                receiver.bindCategory("cat-a", 20L)
                receiver.bindCategory("cat-b", 21L)

                val baseline = buildList {
                    add(sender.author(DeclareEdition(ed1, "One", "Source")))
                    add(sender.author(DeclareEdition(ed2, "Two", "Source")))
                    add(sender.author(CreateCategory("cat-a", "Action")))
                    add(sender.author(CreateCategory("cat-b", "Drama")))
                    repeat(32) { idx ->
                        val bg = EditionKey("collection", stack, 1L, "/bg-$idx")
                        add(sender.author(DeclareEdition(bg, "Bg $idx", "Source")))
                    }
                }
                receiver.deliver(0L, baseline) shouldBe baseline.size.toLong()
                while (!sender.prepareReviewedBackupProjection(128) {}) Unit
                while (!receiver.prepareReviewedBackupProjection(128) {}) Unit

                val fastOps = mutableListOf<StoredOperation>()
                var senderReduces = 0
                var receiverReduces = 0
                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        senderReduces++
                        callOriginal()
                    }

                    // Local authoring via authorBatch (ContentSession / SecondaryContentSession path).
                    fastOps += sender.authorBatch(
                        listOf(
                            SyncCommand(SetMemberships(ed1.id, setOf("cat-a")), emptySet(), "local-m-1"),
                        ),
                    )
                    // Local authoring via authorOrganizationBatch (Detail screen CategoryMembershipDecision path).
                    fastOps += sender.authorOrganizationBatch(
                        listOf(
                            SyncCommand(SetFavorite(ed1.id, true), emptySet(), "local-fav-1"),
                            SyncCommand(SetMemberships(ed1.id, setOf("cat-b")), setOf("local-m-1"), "local-m-2"),
                        ),
                        expectedCategories = mapOf("cat-a" to 10L, "cat-b" to 11L),
                        editions = listOf(OrganizationEdition(ed1, sTitle1)),
                    ) { true }
                    // Multi-edition batch via authorBatch.
                    fastOps += sender.authorBatch(
                        listOf(
                            SyncCommand(SetMemberships(ed1.id, emptySet()), setOf("local-m-2"), "local-m-3"),
                            SyncCommand(SetMemberships(ed2.id, setOf("cat-a", "cat-b")), emptySet(), "local-m-4"),
                        ),
                    )
                } finally {
                    unmockkObject(SyncReducer)
                }
                senderReduces shouldBe 0

                // Also include singular SetMembership to verify remote indexed delivery handles both payloads.
                fastOps += sender.author(
                    SetMembership(ed1.id, "cat-a", true),
                    basis = setOf("local-m-3"),
                    operationId = "local-m-5",
                )

                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        receiverReduces++
                        callOriginal()
                    }
                    receiver.deliver(baseline.size.toLong(), fastOps) shouldBe (baseline.size + fastOps.size).toLong()
                } finally {
                    unmockkObject(SyncReducer)
                }
                receiverReduces shouldBe 0

                val expected = SyncReducer.reduce((baseline + fastOps).map { it.operation })
                sender.state() shouldBe expected
                receiver.state() shouldBe expected

                val col = "${senderFixture.titleTable}_id"
                val senderTable = senderFixture.membershipTable
                val receiverTable = receiverFixture.membershipTable
                senderFixture.rows(
                    "SELECT category_id FROM $senderTable WHERE $col = $sTitle1 ORDER BY category_id",
                    1,
                ) shouldBe listOf(listOf("10"))
                senderFixture.rows(
                    "SELECT category_id FROM $senderTable WHERE $col = $sTitle2 ORDER BY category_id",
                    1,
                ) shouldBe listOf(listOf("10"), listOf("11"))
                receiverFixture.rows(
                    "SELECT category_id FROM $receiverTable WHERE $col = $rTitle1 ORDER BY category_id",
                    1,
                ) shouldBe listOf(listOf("20"))
                receiverFixture.rows(
                    "SELECT category_id FROM $receiverTable WHERE $col = $rTitle2 ORDER BY category_id",
                    1,
                ) shouldBe listOf(listOf("20"), listOf("21"))
                receiverFixture.scalar(
                    "SELECT favorite FROM ${receiverFixture.titleTable} WHERE id = $rTitle1",
                ) shouldBe "1"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SetMemberships falls back safely to full replay on deleted category conflict and category alias`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { deviceA ->
            SyncSqliteFixture(stack).use { deviceB ->
                val repoA = deviceA.deliveryRepo(SyncScope("collection", "epoch", "phone"))
                val repoB = deviceB.deliveryRepo(SyncScope("collection", "epoch", "tablet"))
                repoA.activateDelivery(emptyCut()) { true }
                repoB.activateDelivery(emptyCut()) { true }

                val (aTitle, _) = deviceA.seed(url = "/one", itemUrl = "/one/1", source = 1L)
                val (bTitle, _) = deviceB.seed(url = "/one", itemUrl = "/one/1", source = 1L)
                deviceA.seedCategory(10L, "Action", order = 0L)
                deviceB.seedCategory(20L, "Action", order = 0L)
                val ed = EditionKey("collection", stack, 1L, "/one")
                repoA.bindEdition(ed, aTitle)
                repoA.bindCategory("cat-a", 10L)
                repoB.bindEdition(ed, bTitle)
                repoB.bindCategory("cat-a", 20L)

                val setup = listOf(
                    repoA.author(DeclareEdition(ed, "One", "Source")),
                    repoA.author(CreateCategory("cat-a", "Action")),
                )
                repoB.deliver(0L, setup) shouldBe 2L

                // Device A deletes cat-a; Device B concurrently assigns ed to cat-a -> resurrection conflict.
                val deleteOp = repoA.author(DeleteCategory("cat-a"), basis = setOf(setup[1].operation.operationId))
                val concurrentMember = repoB.author(SetMemberships(ed.id, setOf("cat-a")))
                repoA.deliver(0L, setup + deleteOp) shouldBe 3L
                while (!repoA.prepareReviewedBackupProjection(128) {}) Unit

                // Receiving concurrent SetMemberships on Device A must fall back to full replay and restore cat-a.
                deviceA.scalar("SELECT count(*) FROM category WHERE id > 0") shouldBe "0"
                repoA.deliver(3L, listOf(concurrentMember)) shouldBe 4L
                val conflictStream = setup + deleteOp + concurrentMember
                repoA.state() shouldBe SyncReducer.reduce(conflictStream.map { it.operation })
                val deletedField = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-a")
                (repoA.state().organization.registers[deletedField]?.conflictId != null) shouldBe true
                deviceA.scalar("SELECT count(*) FROM category WHERE id > 0") shouldBe "1"

                // Category alias case: AssociateCategories present forces safe full-replay fallback.
                val catX = repoA.author(CreateCategory("cat-x", "Sci-Fi"))
                val catY = repoA.author(CreateCategory("cat-y", "SciFi"))
                val assocBasis = setOf(catX.operation.operationId, catY.operation.operationId)
                val assoc = repoA.author(AssociateCategories(setOf("cat-x", "cat-y"), assocBasis), basis = assocBasis)
                val memberAlias = repoA.author(SetMemberships(ed.id, setOf("cat-y")))
                repoB.deliver(2L, listOf(deleteOp, concurrentMember, catX, catY, assoc)) shouldBe 7L
                while (!repoB.prepareReviewedBackupProjection(128) {}) Unit
                repoB.deliver(7L, listOf(memberAlias)) shouldBe 8L
                val fullStream = conflictStream + catX + catY + assoc + memberAlias
                repoB.state() shouldBe SyncReducer.reduce(fullStream.map { it.operation })
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped indexed delivery preserves eligible history under edition barrier and avoids full-library scans`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val observedQueries = mutableListOf<String>()
        var recordQueries = false
        SyncSqliteFixture(stack).use { senderFixture ->
            SyncSqliteFixture(
                stack = stack,
                observeQuery = { sql -> if (recordQueries) observedQueries += sql },
            ).use { receiverFixture ->
                val sender = senderFixture.deliveryRepo(SyncScope("collection", "epoch", "phone"))
                val receiver = receiverFixture.deliveryRepo(SyncScope("collection", "epoch", "tablet"))
                receiver.activateDelivery(emptyCut()) { true }

                val (sTitle, sFirst) = senderFixture.seed(url = "/long", itemUrl = "/long/0", source = 1L)
                val (rTitle, rFirst) = receiverFixture.seed(url = "/long", itemUrl = "/long/0", source = 1L)
                senderFixture.seedCategory(10L, "Reading", order = 0L)
                receiverFixture.seedCategory(20L, "Reading", order = 0L)

                val edition = EditionKey("collection", stack, 1L, "/long")
                sender.bindEdition(edition, sTitle)
                sender.bindCategory("cat-r", 10L)
                receiver.bindEdition(edition, rTitle)
                receiver.bindCategory("cat-r", 20L)

                val sItemIds = mutableListOf(sFirst)
                val rItemIds = mutableListOf(rFirst)
                // Create 20 additional items (> 16 threshold) so unscoped delivery would trigger full-library scans.
                repeat(20) { idx ->
                    val url = "/long/${idx + 1}"
                    if (stack == Stack.MANGA) {
                        sItemIds += ChapterRepositoryImpl(requireNotNull(senderFixture.mangaHandler)).addAllChapters(
                            listOf(Chapter.create().copy(mangaId = sTitle, url = url, name = "Ch ${idx + 1}")),
                        ).single().id
                        rItemIds += ChapterRepositoryImpl(requireNotNull(receiverFixture.mangaHandler)).addAllChapters(
                            listOf(Chapter.create().copy(mangaId = rTitle, url = url, name = "Ch ${idx + 1}")),
                        ).single().id
                    } else {
                        sItemIds += EpisodeRepositoryImpl(requireNotNull(senderFixture.animeHandler)).addAllEpisodes(
                            listOf(Episode.create().copy(animeId = sTitle, url = url, name = "Ep ${idx + 1}")),
                        ).single().id
                        rItemIds += EpisodeRepositoryImpl(requireNotNull(receiverFixture.animeHandler)).addAllEpisodes(
                            listOf(Episode.create().copy(animeId = rTitle, url = url, name = "Ep ${idx + 1}")),
                        ).single().id
                    }
                }

                val itemKeys = (0..20).map { ItemKey(edition.id, "/long/$it") }
                itemKeys.forEachIndexed { idx, key ->
                    sender.bindItem(key, sItemIds[idx])
                    receiver.bindItem(key, rItemIds[idx])
                }

                val setup = mutableListOf<StoredOperation>()
                setup += sender.author(DeclareEdition(edition, "Long Title", "Source"))
                setup += sender.author(CreateCategory("cat-r", "Reading"))
                itemKeys.forEachIndexed { idx, key ->
                    setup += sender.author(DeclareItem(key, "Item $idx"))
                }
                val barrier = sender.author(ClearHistory(HistoryScope(editionId = edition.id)), operationId = "clr-ed")
                setup += barrier
                val cycle0 = sender.state().itemCycles.getValue(itemKeys[0].id)
                setup += sender.author(
                    RecordActivity(
                        activityId = "post-barrier-act",
                        item = itemKeys[0],
                        cycle = cycle0,
                        occurredAtUtcMs = 500_000L,
                        checkpoint = 0L,
                        observedBarriers = setOf("clr-ed"),
                        editionName = "Long Title",
                        itemName = "Item 0",
                    ),
                )
                receiver.deliver(0L, setup) shouldBe setup.size.toLong()
                while (!receiver.prepareReviewedBackupProjection(128) {}) Unit

                val bookmarkOp = sender.author(SetBookmark(edition.id, itemKeys[5].id, true))
                val membershipOp = sender.author(SetMemberships(edition.id, setOf("cat-r")))

                var fullReduces = 0
                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        fullReduces++
                        callOriginal()
                    }
                    observedQueries.clear()
                    recordQueries = true
                    receiver.deliver(setup.size.toLong(), listOf(bookmarkOp)) shouldBe (setup.size + 1L)
                    recordQueries = false
                    // Single-item delivery must not trigger full-library item binding scans.
                    observedQueries.none { sql -> sql.contains("AS local_parent_id") } shouldBe true

                    receiver.deliver(setup.size + 1L, listOf(membershipOp)) shouldBe (setup.size + 2L)
                } finally {
                    recordQueries = false
                    unmockkObject(SyncReducer)
                }

                fullReduces shouldBe 0
                receiver.state() shouldBe SyncReducer.reduce(
                    (setup + bookmarkOp + membershipOp).map { it.operation },
                )
                receiverFixture.scalar(
                    "SELECT user_bookmark FROM ${receiverFixture.itemTable} WHERE id = ${rItemIds[5]}",
                ) shouldBe "1"
                val col = "${receiverFixture.titleTable}_id"
                receiverFixture.rows(
                    "SELECT category_id FROM ${receiverFixture.membershipTable} WHERE $col = $rTitle",
                    1,
                ) shouldBe listOf(listOf("20"))
                // Eligible history on item 0 must remain intact after SetMemberships under the edition barrier.
                val historyItemCol = if (stack == Stack.MANGA) "chapter_id" else "episode_id"
                receiverFixture.scalar(
                    "SELECT count(*) FROM ${receiverFixture.historyTable} WHERE $historyItemCol = ${rItemIds[0]}",
                ) shouldBe "1"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `single-op hot path stays zero full-replay after category ResolveConflict and ClearHistory`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { senderFixture ->
            SyncSqliteFixture(stack).use { receiverFixture ->
                val senderScope = SyncScope("collection", "epoch", "phone")
                val receiverScope = SyncScope("collection", "epoch", "tablet")
                // Mirror production: separate transport and capture repository instances sharing one DB handler.
                val senderCapture = senderFixture.deliveryRepo(senderScope)
                val senderTransport = senderFixture.deliveryRepo(senderScope)
                val receiverCapture = receiverFixture.deliveryRepo(receiverScope)
                val receiverTransport = receiverFixture.deliveryRepo(receiverScope)
                senderTransport.activateDelivery(emptyCut()) { true }
                receiverTransport.activateDelivery(emptyCut()) { true }

                val (sTitle, sItem1) = senderFixture.seed(url = "/main", itemUrl = "/main/1", source = 1L)
                val (rTitle, rItem1) = receiverFixture.seed(url = "/main", itemUrl = "/main/1", source = 1L)
                val sItem2 = if (stack == Stack.MANGA) {
                    ChapterRepositoryImpl(requireNotNull(senderFixture.mangaHandler)).addAllChapters(
                        listOf(Chapter.create().copy(mangaId = sTitle, url = "/main/2", name = "Ch 2")),
                    ).single().id
                } else {
                    EpisodeRepositoryImpl(requireNotNull(senderFixture.animeHandler)).addAllEpisodes(
                        listOf(Episode.create().copy(animeId = sTitle, url = "/main/2", name = "Ep 2")),
                    ).single().id
                }
                val rItem2 = if (stack == Stack.MANGA) {
                    ChapterRepositoryImpl(requireNotNull(receiverFixture.mangaHandler)).addAllChapters(
                        listOf(Chapter.create().copy(mangaId = rTitle, url = "/main/2", name = "Ch 2")),
                    ).single().id
                } else {
                    EpisodeRepositoryImpl(requireNotNull(receiverFixture.animeHandler)).addAllEpisodes(
                        listOf(Episode.create().copy(animeId = rTitle, url = "/main/2", name = "Ep 2")),
                    ).single().id
                }
                senderFixture.seedCategory(10L, "Action", order = 0L)
                receiverFixture.seedCategory(20L, "Action", order = 0L)

                val edition = EditionKey("collection", stack, 1L, "/main")
                val item1 = ItemKey(edition.id, "/main/1")
                val item2 = ItemKey(edition.id, "/main/2")
                senderCapture.bindEdition(edition, sTitle)
                senderCapture.bindItem(item1, sItem1)
                senderCapture.bindCategory("cat-a", 10L)
                receiverCapture.bindEdition(edition, rTitle)
                receiverCapture.bindItem(item1, rItem1)
                receiverCapture.bindCategory("cat-a", 20L)

                // Seed baseline including a category name conflict + ResolveConflict(CATEGORY_NAME) + global ClearHistory.
                val op1 = senderCapture.author(DeclareEdition(edition, "Main", "Source"))
                val op2 = senderCapture.author(DeclareItem(item1, "Item 1"))
                val op3 = senderCapture.author(CreateCategory("cat-a", "Action"))
                val op4 = senderCapture.author(ClearHistory(HistoryScope()), operationId = "clr-global")
                val baseOps = listOf(op1, op2, op3, op4)
                receiverTransport.deliver(0L, baseOps) shouldBe 4L

                // Create concurrent category name conflict and resolve it via ResolveConflict(CATEGORY_NAME).
                val editSender = senderCapture.author(
                    EditCategory("cat-a", "Action-Phone"),
                    basis = setOf(op3.operation.operationId),
                )
                val editReceiver = receiverCapture.author(
                    EditCategory("cat-a", "Action-Tablet"),
                    basis = setOf(op3.operation.operationId),
                )
                senderTransport.deliver(0L, baseOps + editSender + editReceiver) shouldBe 6L
                val conflictField = FieldRef(Field.CATEGORY_NAME, categoryId = "cat-a")
                val conflictId = requireNotNull(senderCapture.state().organization.registers[conflictField]?.conflictId)
                val resolveCat = senderCapture.author(
                    ResolveConflict(conflictField, conflictId, Value.TextValue("Action-Phone")),
                    basis = setOf(editSender.operation.operationId, editReceiver.operation.operationId),
                )
                val allSetup = baseOps + editSender + editReceiver + resolveCat
                senderTransport.deliver(6L, listOf(resolveCat)) shouldBe 7L
                receiverTransport.deliver(4L, listOf(editSender, editReceiver, resolveCat)) shouldBe 7L

                // Confirm initial setup ops, then approve local incorporation and exchange any incorporation ops.
                senderTransport.confirmPublications(
                    listOf(op1, op2, op3, op4, editSender, resolveCat).map { it to byteArrayOf(1) },
                ) { true }
                receiverTransport.confirmPublications(listOf(editReceiver to byteArrayOf(1))) { true }
                suspend fun approve(repo: BaseCausalSyncRepository) {
                    val preview = repo.previewLocalIncorporation { true }
                    var job = repo.startLocalIncorporation(preview) { true }
                    while (job.status.name == "RUNNING") {
                        job = repo.resumeLocalIncorporation(job.jobId, 32) { true }
                    }
                    job.status.name shouldBe "COMPLETE"
                }
                approve(senderTransport)
                approve(receiverTransport)
                val extraSenderOps = senderTransport.nextPublications(64, 1024 * 1024) { true }
                if (extraSenderOps.isNotEmpty()) {
                    senderTransport.confirmPublications(extraSenderOps.map { it to byteArrayOf(1) }) { true }
                }
                val extraReceiverOps = receiverTransport.nextPublications(64, 1024 * 1024) { true }
                if (extraReceiverOps.isNotEmpty()) {
                    receiverTransport.confirmPublications(extraReceiverOps.map { it to byteArrayOf(1) }) { true }
                }
                val extraOps = extraSenderOps + extraReceiverOps
                var rev = allSetup.size.toLong()
                if (extraOps.isNotEmpty()) {
                    senderTransport.deliver(rev, extraOps) shouldBe rev + extraOps.size
                    receiverTransport.deliver(rev, extraOps) shouldBe rev + extraOps.size
                    rev += extraOps.size
                }
                while (!senderTransport.prepareReviewedBackupProjection(128) {}) Unit
                while (!receiverTransport.prepareReviewedBackupProjection(128) {}) Unit

                // Verify ResolveConflict(CATEGORY_NAME) is NOT indexed as global-fallback.
                senderFixture.scalar(
                    "SELECT COUNT(*) FROM sync_review_projection_event WHERE projection_kind = 'global-fallback'",
                ) shouldBe "0"
                receiverFixture.scalar(
                    "SELECT COUNT(*) FROM sync_review_projection_event WHERE projection_kind = 'global-fallback'",
                ) shouldBe "0"

                // Warm remote materialization watermark and conflict summary cache once.
                senderTransport.materializeRemoteLibrary(32) { true }.complete shouldBe true
                receiverTransport.materializeRemoteLibrary(32) { true }.complete shouldBe true
                senderCapture.conflictSummary { true }.totalConflicts shouldBe 0
                receiverCapture.conflictSummary { true }.totalConflicts shouldBe 0

                val initialState = senderCapture.state()
                val item1Cycle = requireNotNull(initialState.itemCycles[item1.id])
                fun basisFor(field: FieldRef) = initialState.registers[field]?.provenance.orEmpty()
                val membershipBasis = initialState.organization.registers
                    .filterKeys { it.kind == Field.MEMBERSHIP && it.editionId == edition.id }
                    .values
                    .flatMapTo(mutableSetOf()) { it.provenance }
                lateinit var conflictingRemote: StoredOperation
                lateinit var senderLocalConflict: StoredOperation
                var fullReduces = 0
                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        fullReduces++
                        callOriginal()
                    }

                    // 1. Single-op author on sender capture repo (Bookmark, Completion, Favorite, SetMemberships).
                    val singleOps = listOf(
                        SyncCommand(
                            SetBookmark(edition.id, item1.id, true),
                            basisFor(FieldRef(Field.BOOKMARK, edition.id, item1.id)),
                            "hot-bm-1",
                        ),
                        SyncCommand(
                            SetCompletion(edition.id, item1.id, item1Cycle, true, manual = true),
                            basisFor(FieldRef(Field.COMPLETION, edition.id, item1.id, cycle = item1Cycle)),
                            "hot-comp-1",
                        ),
                        SyncCommand(
                            SetFavorite(edition.id, true),
                            basisFor(FieldRef(Field.FAVORITE, edition.id)),
                            "hot-fav-1",
                        ),
                        SyncCommand(
                            SetMemberships(edition.id, setOf("cat-a")),
                            membershipBasis,
                            "hot-mem-1",
                        ),
                    )
                    for (cmd in singleOps) {
                        val authored = senderCapture.authorBatch(listOf(cmd)).single()
                        // 2. Sender transport flush: confirm publication + self-ack delivery + materializeRemote.
                        senderTransport.confirmPublications(listOf(authored to byteArrayOf(1))) { true }
                        senderTransport.deliver(rev, listOf(authored)) shouldBe rev + 1L
                        senderTransport.materializeRemoteLibrary(32) { true }.complete shouldBe true
                        // 3. Sender capture post-edit work: conflictSummary + open-screen capture + continuation.
                        senderCapture.conflictSummary { true }.totalConflicts shouldBe 0
                        requireNotNull(senderCapture.captureContentSessions(sTitle, listOf(-1L, sItem1)) { true })
                        requireNotNull(senderCapture.captureContinuation(sTitle) { true })

                        // 4. Receiver transport apply + materializeRemote.
                        receiverTransport.deliver(rev, listOf(authored)) shouldBe rev + 1L
                        receiverTransport.materializeRemoteLibrary(32) { true }.complete shouldBe true
                        // 5. Receiver capture post-apply work: conflictSummary + open-screen capture + continuation.
                        receiverCapture.conflictSummary { true }.totalConflicts shouldBe 0
                        requireNotNull(receiverCapture.captureContentSessions(rTitle, listOf(-1L, rItem1)) { true })
                        requireNotNull(receiverCapture.captureContinuation(rTitle) { true })
                        rev++
                    }

                    // Verify zero full SyncReducer.reduce calls across all 4 single-op rounds
                    // (Bookmark, Completion, Favorite, SetMemberships) covering author + confirm + self-ack +
                    // receive + materializeRemoteLibrary + conflictSummary + captureContentSessions + captureContinuation.
                    fullReduces shouldBe 0

                    // Concurrent conflicting remote bookmark: surfaces accurately in conflictSummary without stale cache.
                    conflictingRemote = receiverCapture.authorBatch(
                        listOf(SyncCommand(SetBookmark(edition.id, item1.id, false), emptySet(), "hot-bm-conflict")),
                    ).single()
                    senderLocalConflict = senderCapture.authorBatch(
                        listOf(SyncCommand(SetBookmark(edition.id, item1.id, true), setOf("hot-bm-1"), "hot-bm-2")),
                    ).single()
                    senderTransport.confirmPublications(listOf(senderLocalConflict to byteArrayOf(1))) { true }
                    senderTransport.deliver(rev, listOf(senderLocalConflict, conflictingRemote)) shouldBe rev + 2L
                    val patchedSummary = senderCapture.conflictSummary { true }
                    patchedSummary.contentConflictCount shouldBe 1
                    patchedSummary.contentConflicts.single().editionStableId shouldBe edition.id
                } finally {
                    unmockkObject(SyncReducer)
                }

                // Verify an incoming remote DeclareItem + SetBookmark for an UNBOUND local item still materializes!
                val declareItem2 = senderCapture.author(DeclareItem(item2, "Item 2"))
                senderCapture.bindItem(item2, sItem2)
                val bookmarkItem2 = senderCapture.authorBatch(
                    listOf(SyncCommand(SetBookmark(edition.id, item2.id, true), emptySet(), "hot-item2-bm")),
                ).single()
                val receiverPending = receiverTransport.nextPublications(16, 1024 * 1024) { true }
                receiverTransport.confirmPublications(receiverPending.map { it to byteArrayOf(1) }) { true }
                val senderPending = senderTransport.nextPublications(16, 1024 * 1024) { true }
                senderTransport.confirmPublications(senderPending.map { it to byteArrayOf(1) }) { true }
                val rRev = requireNotNull(receiverTransport.deliveryRevision { true })
                val toDeliver = listOf(senderLocalConflict, conflictingRemote, declareItem2, bookmarkItem2)
                receiverTransport.deliver(rRev, toDeliver) shouldBe rRev + toDeliver.size
                receiverTransport.materializeRemoteLibrary(32) { true }.complete shouldBe true
                receiverFixture.scalar(
                    "SELECT user_bookmark FROM ${receiverFixture.itemTable} WHERE id = $rItem2",
                ) shouldBe "1"
            }
        }
    }

    private fun SyncSqliteFixture.deliveryRepo(
        scope: SyncScope = SyncScope("collection", "epoch", "phone"),
    ): BaseCausalSyncRepository = when (stack) {
        Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, {}, "account")
        Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, {}, "account")
    }

    private suspend fun BaseCausalSyncRepository.deliver(
        fromExclusive: Long,
        operations: List<StoredOperation>,
    ): Long = applyDelivery(
        fromExclusive,
        fromExclusive + operations.size,
        operations.mapIndexed { idx, stored -> SyncDeliveryRecord(fromExclusive + idx + 1L, stored) },
    ) { true }

    private fun emptyCut() = SyncDeliveryCut("snapshot-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())
}
