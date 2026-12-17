package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ConflictOperationOrigin
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.ResolveConflict
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.v3.AuthenticatedServerChannel
import aniyomi.domain.sync.v3.ServerConfirmation
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import aniyomi.domain.sync.v3.ServerScope
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class SyncCausalWaveFixesDataTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `membership conflicts surface in conflictSummary and resolve to unlock category`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { local ->
                SyncSqliteFixture(stack).use { peer ->
                    val repo = local.repository()
                    val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                    val (titleLocalId, _) = local.seed(url = "/kimi", itemUrl = "/kimi/1", source = 1L)
                    local.seedCategory(10, "Action")
                    local.seedCategory(11, "Drama")
                    val edition = EditionKey("collection", stack, 1L, "/kimi")
                    repo.bindEdition(edition, titleLocalId)
                    repo.bindCategory("cat-a", 10)
                    repo.bindCategory("cat-b", 11)

                    val setup = listOf(
                        repo.author(DeclareEdition(edition, "Kimi", "Source")),
                        repo.author(CreateCategory("cat-a", "Action")),
                        repo.author(CreateCategory("cat-b", "Drama")),
                    )
                    setup.forEach { other.receive(it.bytes()) }

                    val localMove = repo.author(SetMemberships(edition.id, setOf("cat-a")))
                    val remoteMove = other.author(SetMemberships(edition.id, setOf("cat-b")))
                    repo.receive(remoteMove.bytes())

                    val summary = repo.conflictSummary { true }
                    summary.categoryConflictCount shouldBe 2
                    summary.totalConflicts shouldBe 2
                    summary.membershipConflicts.size shouldBe 2
                    summary.membershipConflicts.map { it.categoryName }.toSet() shouldBe setOf("Action", "Drama")
                    summary.membershipConflicts.all { it.editionLocalId == titleLocalId } shouldBe true

                    val fieldA = FieldRef(Field.MEMBERSHIP, editionId = edition.id, categoryId = "cat-a")
                    val previewA = repo.previewOrganizationConflict(fieldA) { true }
                    previewA.membershipEditionLocalId shouldBe titleLocalId
                    previewA.membershipTitle.isNullOrEmpty() shouldBe false
                    previewA.candidates.toSet() shouldBe setOf(Value.BooleanValue(true), Value.BooleanValue(false))
                    previewA.operationOrigins[localMove.operation.operationId] shouldBe
                        ConflictOperationOrigin("phone", Origin.LOCAL_PUBLIC)
                    previewA.operationOrigins[remoteMove.operation.operationId] shouldBe
                        ConflictOperationOrigin("tablet", Origin.LOCAL_PUBLIC)

                    val resolveA = SyncCommand(
                        ResolveConflict(fieldA, previewA.conflictId, Value.BooleanValue(true)),
                        previewA.basis,
                        "resolve-membership-a",
                    )
                    repo.resolveOrganizationConflict(previewA, resolveA) { true }
                    repo.state().organization.categoryConflicts["cat-a"].isNullOrEmpty() shouldBe true

                    // Resolve the second membership conflict via ContentDecision path as well.
                    val fieldB = FieldRef(Field.MEMBERSHIP, editionId = edition.id, categoryId = "cat-b")
                    val contentSnapshot = repo.captureContentDecision(edition, titleLocalId, null, null) { true }
                    val registerB = requireNotNull(contentSnapshot.state.registers[fieldB])
                    val resolveB = SyncCommand(
                        ResolveConflict(fieldB, requireNotNull(registerB.conflictId), Value.BooleanValue(false)),
                        registerB.provenance,
                        "resolve-membership-b",
                    )
                    repo.authorContentDecision(contentSnapshot, resolveB) { true }

                    val after = repo.conflictSummary { true }
                    after.categoryConflictCount shouldBe 0
                    after.membershipConflicts shouldBe emptyList()
                    repo.state().organization.categoryConflicts.isEmpty() shouldBe true
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `continue conflict allows selecting locally present item when rejected branch is missing`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { local ->
                SyncSqliteFixture(stack).use { peer ->
                    val repo = local.repository()
                    val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                    val (titleLocalId, presentLocalId) = local.seed(url = "/kimi", itemUrl = "/kimi/1", source = 1L)
                    val (peerTitleId, peerMissingId) = peer.seed(url = "/kimi", itemUrl = "/kimi/99", source = 1L)
                    val edition = EditionKey("collection", stack, 1L, "/kimi")
                    val presentItem = ItemKey(edition.id, "/kimi/1")
                    val missingItem = ItemKey(edition.id, "/kimi/99")
                    repo.bindEdition(edition, titleLocalId)
                    repo.bindItem(presentItem, presentLocalId)
                    other.bindEdition(edition, peerTitleId)
                    other.bindItem(missingItem, peerMissingId)

                    val declEd = repo.author(DeclareEdition(edition, "Kimi", "Source"))
                    val declPresent = repo.author(DeclareItem(presentItem, "Ep 1"))
                    other.receive(declEd.bytes())
                    other.receive(declPresent.bytes())

                    val presentCycle = repo.state().itemCycles.getValue(presentItem.id)
                    val pos = if (stack == Stack.MANGA) Position.Pages(5) else Position.Milliseconds(60_000L)
                    val localAdvance = repo.author(
                        Advance(
                            edition.id,
                            presentItem.id,
                            presentCycle,
                            pos,
                            ProgressCycles.forwardBranch(presentCycle),
                        ),
                    )
                    val remoteDecl = other.author(DeclareItem(missingItem, "Ep 99"))
                    val missingCycle = other.state().itemCycles.getValue(missingItem.id)
                    val remoteAdvance = other.author(
                        Advance(
                            edition.id,
                            missingItem.id,
                            missingCycle,
                            pos,
                            ProgressCycles.forwardBranch(missingCycle),
                        ),
                    )
                    repo.receive(remoteDecl.bytes())
                    repo.receive(remoteAdvance.bytes())

                    val snapshot = repo.captureContentDecision(edition, titleLocalId, null, null) { true }
                    val continueField = snapshot.state.registers.keys.single { it.kind == Field.CONTINUE }
                    val register = snapshot.state.registers.getValue(continueField)
                    (register.conflictId != null) shouldBe true
                    snapshot.operationOrigins[localAdvance.operation.operationId] shouldBe
                        ConflictOperationOrigin("phone", Origin.LOCAL_PUBLIC)
                    snapshot.operationOrigins[remoteAdvance.operation.operationId] shouldBe
                        ConflictOperationOrigin("tablet", Origin.LOCAL_PUBLIC)

                    // Choosing the missing remote item must still be rejected.
                    val badCommand = SyncCommand(
                        ResolveConflict(
                            continueField,
                            requireNotNull(register.conflictId),
                            Value.NullableIdValue(missingItem.id),
                        ),
                        register.provenance,
                        "choose-missing",
                    )
                    runCatching { repo.authorContentDecision(snapshot, badCommand) { true } }.isFailure shouldBe true

                    // Choosing the locally present item succeeds even though the rejected branch is missing locally.
                    val goodCommand = SyncCommand(
                        ResolveConflict(
                            continueField,
                            requireNotNull(register.conflictId),
                            Value.NullableIdValue(presentItem.id),
                        ),
                        register.provenance,
                        "choose-present",
                    )
                    repo.authorContentDecision(snapshot, goodCommand) { true }
                    val resolved = repo.state().registers.getValue(continueField)
                    resolved.conflictId shouldBe null
                    resolved.value shouldBe Value.NullableIdValue(presentItem.id)
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `sparse catalog admission reuses trailing-slash remote item without authoring duplicate DeclareItem`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { local ->
            SyncSqliteFixture(stack).use { peer ->
                val repo = local.repository()
                val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                val (titleId, childId) = local.seed(
                    url = "/kimi-wa-houkago-insomnia",
                    itemUrl = "/kimi-wa-houkago-insomnia/8/",
                    source = 1L,
                )
                val edition = EditionKey("collection", stack, 1L, "/kimi-wa-houkago-insomnia")
                val remoteItem = ItemKey(edition.id, "/kimi-wa-houkago-insomnia/8")
                repo.bindEdition(edition, titleId)
                val declEd = repo.author(DeclareEdition(edition, "Kimi", "Jkanime"))
                other.receive(declEd.bytes())
                val remoteDecl = other.author(DeclareItem(remoteItem, "Episodio 8"))
                repo.receive(remoteDecl.bytes())
                while (!repo.prepareReviewedBackupProjection(128) {}) Unit

                val target = requireNotNull(repo.catalogContentTarget(titleId, childId) { true })
                target.item shouldBe remoteItem

                val bookmarkCmd = SyncCommand(
                    SetBookmark(edition.id, remoteItem.id, true),
                    emptySet(),
                    "bookmark-ep-8",
                )
                repo.authorCatalogContentBatch(listOf(target.observation), listOf(bookmarkCmd))

                local.scalar("SELECT remote_url FROM ${local.itemTable} WHERE id = $childId") shouldBe
                    "/kimi-wa-houkago-insomnia/8"
                local.scalar("SELECT user_bookmark FROM ${local.itemTable} WHERE id = $childId") shouldBe "1"
                repo.outbox().count { it.operation.payload is DeclareItem } shouldBe 0
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `concurrent offline trailing-slash DeclareItem split self-heals via deterministic AliasItem`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { pixel ->
                SyncSqliteFixture(stack).use { tablet ->
                    val pixelRepo = pixel.repository(SyncScope("collection", "epoch", "pixel"))
                    val tabletRepo = tablet.serverDelivery()
                    tabletRepo.activateDelivery(emptyCut()) { true }
                    val (pixelTitle, pixelEp) = pixel.seed(
                        url = "/kimi-wa-houkago-insomnia",
                        itemUrl = "/kimi-wa-houkago-insomnia/8/",
                        source = 1L,
                    )
                    val (tabletTitle, tabletEp) = tablet.seed(
                        url = "/kimi-wa-houkago-insomnia",
                        itemUrl = "/kimi-wa-houkago-insomnia/8",
                        source = 1L,
                    )
                    val edition = EditionKey("collection", stack, 1L, "/kimi-wa-houkago-insomnia")
                    val slashItem = ItemKey(edition.id, "/kimi-wa-houkago-insomnia/8/")
                    val trimmedItem = ItemKey(edition.id, "/kimi-wa-houkago-insomnia/8")

                    pixelRepo.bindEdition(edition, pixelTitle)
                    pixelRepo.bindItem(slashItem, pixelEp)
                    val declEd = pixelRepo.author(DeclareEdition(edition, "Kimi", "Jkanime"))
                    tabletRepo.receive(declEd.bytes())
                    tabletRepo.bindEdition(edition, tabletTitle)
                    val incPreview = tabletRepo.previewLocalIncorporation { true }
                    var incJob = tabletRepo.startLocalIncorporation(incPreview) { true }
                    while (incJob.status == LocalIncorporationStatus.RUNNING) {
                        incJob = tabletRepo.resumeLocalIncorporation(incJob.jobId, 32) { true }
                    }
                    tabletRepo.bindItem(trimmedItem, tabletEp)

                    // Concurrent offline declarations & distinct mutations on both devices.
                    val pDecl = pixelRepo.author(DeclareItem(slashItem, "Episodio 8"))
                    val pCycle = pixelRepo.state().itemCycles.getValue(slashItem.id)
                    val pComp = pixelRepo.author(SetCompletion(edition.id, slashItem.id, pCycle, true, true))

                    tabletRepo.author(DeclareItem(trimmedItem, "Episodio 8"))
                    tabletRepo.author(SetBookmark(edition.id, trimmedItem.id, true))
                    val tabletPreAliasOps = tabletRepo.outbox()
                    tabletRepo.confirmServerPublications(serverConfirmations(stack, tabletPreAliasOps)) { true }

                    tabletRepo.receive(pDecl.bytes())
                    tabletRepo.receive(pComp.bytes())
                    while (!tabletRepo.prepareReviewedBackupProjection(128) {}) Unit

                    val mat = tabletRepo.materializeRemoteLibrary(32) { true }
                    mat.complete shouldBe true

                    val tabletPostAliasOps = tabletRepo.outbox()
                    val aliasOps = tabletPostAliasOps.filter { it.operation.payload is AliasItem }
                    aliasOps.size shouldBe 1
                    val alias = aliasOps.single().operation.payload as AliasItem
                    alias.from shouldBe slashItem
                    alias.to shouldBe trimmedItem

                    // Both devices converge on bookmark + completion after exchanging the self-healing AliasItem.
                    (tabletPreAliasOps + tabletPostAliasOps)
                        .distinctBy { it.hash }
                        .forEach { pixelRepo.receive(it.bytes()) }

                    tablet.scalar(
                        "SELECT ${tablet.completionColumn} FROM ${tablet.itemTable} WHERE id = $tabletEp",
                    ) shouldBe "1"
                    tablet.scalar("SELECT user_bookmark FROM ${tablet.itemTable} WHERE id = $tabletEp") shouldBe "1"
                    pixel.scalar(
                        "SELECT ${pixel.completionColumn} FROM ${pixel.itemTable} WHERE id = $pixelEp",
                    ) shouldBe "1"
                    pixel.scalar("SELECT user_bookmark FROM ${pixel.itemTable} WHERE id = $pixelEp") shouldBe "1"
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `RecordActivity preserves indexed fast path batches delivery and recovers after ClearHistory reconciliation`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ControlledPrivacyAuthority().use { authority ->
            SyncSqliteFixture(stack).use { sender ->
                SyncSqliteFixture(stack).use { receiver ->
                    val source = sender.controlledRepository(authority)
                    val (sTitle, sItem) = sender.seed(url = "/kimi", itemUrl = "/kimi/1", source = 1L)
                    val (rTitle, rItem) = receiver.seed(url = "/kimi", itemUrl = "/kimi/1", source = 1L)
                    val edition = EditionKey("collection", stack, 1L, "/kimi")
                    val item = ItemKey(edition.id, "/kimi/1")
                    source.bindEdition(edition, sTitle)
                    source.bindItem(item, sItem)
                    val baseline = listOf(
                        source.author(DeclareEdition(edition, "Kimi", "Source")),
                        source.author(DeclareItem(item, "Ep 1")),
                    )
                    authority.enroll("account", SyncScope("collection", "epoch", "phone"), stack)
                    baseline.forEach {
                        source.acknowledge(requireNotNull(authority.publish("account", "phone", it.bytes())))
                    }

                    val target = receiver.delivery(authority.verifier("account"))
                    target.activateDelivery(emptyCut()) { true }
                    target.bindEdition(edition, rTitle)
                    target.bindItem(item, rItem)
                    target.applyDelivery(
                        0L,
                        2L,
                        baseline.mapIndexed { idx, op -> SyncDeliveryRecord(idx + 1L, op) },
                    ) { true }

                    val cycle = source.state().itemCycles.getValue(item.id)
                    val binge = buildList {
                        val pos1 = if (stack == Stack.MANGA) Position.Pages(1) else Position.Milliseconds(10_000L)
                        add(
                            source.author(
                                Advance(edition.id, item.id, cycle, pos1, ProgressCycles.forwardBranch(cycle)),
                            ),
                        )
                        val startAct = source.author(
                            RecordActivity(
                                activityId = "binge-1",
                                item = item,
                                cycle = cycle,
                                occurredAtUtcMs = 100_000L,
                                checkpoint = 0L,
                                observedBarriers = emptySet(),
                                editionName = "Kimi",
                                itemName = "Ep 1",
                            ),
                        )
                        add(startAct)
                        repeat(10) { idx ->
                            add(
                                source.author(
                                    RecordActivity(
                                        activityId = "binge-1",
                                        item = item,
                                        cycle = cycle,
                                        occurredAtUtcMs = 101_000L + idx * 1000L,
                                        checkpoint = idx + 1L,
                                        observedBarriers = emptySet(),
                                        editionName = "Kimi",
                                        itemName = "Ep 1",
                                        startOperationId = startAct.operation.operationId,
                                    ),
                                ),
                            )
                        }
                    }

                    var fullReduces = 0
                    mockkObject(SyncReducer)
                    try {
                        every { SyncReducer.reduce(any(), any()) } answers {
                            fullReduces++
                            callOriginal()
                        }
                        val records = binge.mapIndexed { idx, op -> SyncDeliveryRecord(3L + idx, op) }
                        target.applyDelivery(2L, 2L + binge.size, records) { true }
                    } finally {
                        unmockkObject(SyncReducer)
                    }
                    // Indexed delivery handles RecordActivity + checkpoints with 0 full SyncReducer.reduce calls!
                    fullReduces shouldBe 0
                    receiver.scalar(
                        "SELECT count(*) FROM sync_review_projection_event " +
                            "WHERE projection_kind = 'edition-fallback'",
                    ) shouldBe "0"

                    // Now author ClearHistory and complete privacy reconciliation -> indexed fast path recovers!
                    val clearOp = source.author(ClearHistory(HistoryScope()), operationId = "clear-all")
                    val controls = source.preparePrivacyControls()
                    controls.isNotEmpty() shouldBe true
                    for (request in controls) {
                        val receipt = authority.reconcile("account", "phone", request)
                        receipt.outcome shouldBe PrivacyControlOutcome.CANCELLED
                        source.reconcilePrivacy(request, receipt)
                    }
                    while (!source.prepareReviewedBackupProjection(128) {}) Unit

                    val requiresGlobal = when (stack) {
                        Stack.MANGA -> requireNotNull(sender.manga).syncReviewProjectionQueries
                            .requiresGlobalReplay("collection", "epoch").executeAsOne()
                        Stack.ANIME -> requireNotNull(sender.anime).syncReviewProjectionQueries
                            .requiresGlobalReplay("collection", "epoch").executeAsOne()
                    }
                    requiresGlobal shouldBe false
                    val unprepared = when (stack) {
                        Stack.MANGA -> requireNotNull(sender.manga).syncReviewProjectionQueries
                            .hasUnpreparedLocalRedactions("collection", "epoch", "phone").executeAsOne()
                        Stack.ANIME -> requireNotNull(sender.anime).syncReviewProjectionQueries
                            .hasUnpreparedLocalRedactions("collection", "epoch", "phone").executeAsOne()
                    }
                    unprepared shouldBe false
                    clearOp.operation.operationId shouldBe "clear-all"
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incorporation strips sparse snapshots clears blob on complete and new categories sort at end`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (titleId, _) = f.seed(url = "/kimi", itemUrl = "/kimi/1", source = 1L)
                f.execute("UPDATE ${f.titleTable} SET favorite = 1")
                // Add 20 unread/unbookmarked chapters that should be stripped from plan.snapshots.
                repeat(20) { idx ->
                    if (stack == Stack.MANGA) {
                        ChapterRepositoryImpl(requireNotNull(f.mangaHandler)).addAllChapters(
                            listOf(Chapter.create().copy(mangaId = titleId, url = "/kimi/u-$idx", name = "Ch $idx")),
                        )
                    } else {
                        EpisodeRepositoryImpl(requireNotNull(f.animeHandler)).addAllEpisodes(
                            listOf(Episode.create().copy(animeId = titleId, url = "/kimi/u-$idx", name = "Ep $idx")),
                        )
                    }
                }
                val repo = f.repository()
                val preview = repo.previewLocalIncorporation { true }
                var job = repo.startLocalIncorporation(preview) { true }
                val runningPlan = f.scalar("SELECT plan FROM sync_incorporation_job WHERE job_id = '${job.jobId}'")!!
                runningPlan.contains("/kimi/u-0") shouldBe false
                while (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repo.resumeLocalIncorporation(job.jobId, 4) { true }
                }
                job.status shouldBe LocalIncorporationStatus.COMPLETE
                val completedPlan = f.scalar("SELECT plan FROM sync_incorporation_job WHERE job_id = '${job.jobId}'")!!
                completedPlan.contains("\"snapshots\":[]") shouldBe true

                // Remote CreateCategory without SetCategoryOrder must append after existing max sort, not 0.
                f.seedCategory(10, "ExistingFirst")
                f.execute("UPDATE category SET sort = 3 WHERE id = 10")
                val remoteCreate = StoredOperation.create(
                    Operation("collection", stack, "epoch", "tablet", 1L, "cat-new", CreateCategory("cat-new", "New")),
                )
                repo.receive(remoteCreate.bytes())
                f.scalar("SELECT sort FROM category WHERE name = 'New'") shouldBe "4"
            }
        }

    @Test
    fun `anime position projection updates remote_total_seconds when durationMs is positive`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { local ->
            SyncSqliteFixture(Stack.ANIME).use { peer ->
                val repo = local.repository()
                val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                val (titleId, epId) = local.seed(url = "/kimi", itemUrl = "/kimi/1", source = 1L)
                val (peerTitleId, peerEpId) = peer.seed(url = "/kimi", itemUrl = "/kimi/1", source = 1L)
                val edition = EditionKey("collection", Stack.ANIME, 1L, "/kimi")
                val item = ItemKey(edition.id, "/kimi/1")
                repo.bindEdition(edition, titleId)
                repo.bindItem(item, epId)
                other.bindEdition(edition, peerTitleId)
                other.bindItem(item, peerEpId)
                val declEd = repo.author(DeclareEdition(edition, "Kimi", "Source"))
                val declEp = repo.author(DeclareItem(item, "Ep 1"))
                other.receive(declEd.bytes())
                other.receive(declEp.bytes())
                val cycle = other.state().itemCycles.getValue(item.id)
                val advance = other.author(
                    Advance(
                        edition.id,
                        item.id,
                        cycle,
                        Position.Milliseconds(positionMs = 120_000L, durationMs = 1_440_000L),
                        ProgressCycles.forwardBranch(cycle),
                    ),
                )
                repo.receive(advance.bytes())
                local.scalar("SELECT user_last_second_seen FROM episode WHERE id = $epId") shouldBe "120000"
                local.scalar("SELECT remote_total_seconds FROM episode WHERE id = $epId") shouldBe "1440000"
            }
        }
    }

    private fun SyncSqliteFixture.delivery(
        verifier: PrivacyReceiptVerifier = PrivacyReceiptVerifier.Reject,
    ): SyncDeliveryPersistence {
        val scope = SyncScope("collection", "epoch", "tablet")
        return when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, {}, "account", verifier)
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, {}, "account", verifier)
        }
    }

    private fun SyncSqliteFixture.serverDelivery(): ServerDeliveryPersistence {
        val scope = SyncScope("collection", "epoch", "tablet")
        return when (stack) {
            Stack.MANGA -> MangaSyncRepository(requireNotNull(mangaHandler), scope, {}, "owner")
            Stack.ANIME -> AnimeSyncRepository(requireNotNull(animeHandler), scope, {}, "owner")
        }
    }

    private fun serverConfirmations(
        stack: Stack,
        operations: List<StoredOperation>,
    ): List<Pair<StoredOperation, ServerConfirmation>> {
        val scope = ServerScope("production", "recovery-1", "scope", "epoch", stack, 0, "collection")
        val channel = AuthenticatedServerChannel(
            "https://sync.example.org",
            "production",
            "recovery-1",
            "owner",
        ) { true }
        return operations.map { stored ->
            val op = stored.operation
            stored to channel.accept(
                scope,
                scope,
                stored,
                op.operationId,
                op.deviceId,
                op.sequence,
                stored.hash,
                op.sequence,
                "commit-${op.sequence}",
            )
        }
    }

    private fun emptyCut() = SyncDeliveryCut("snapshot-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList())
}
