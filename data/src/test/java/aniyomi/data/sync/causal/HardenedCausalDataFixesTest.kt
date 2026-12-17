package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ContentSessionBatchTarget
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RemoteLibraryMaterialization
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.SetMemberships
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncDisplayValue
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HardenedCausalDataFixesTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `untouched browse-cache stub auto-binds in place including trailing slash and rejects dual rows`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.approveEmpty()

            // Exact URL untouched stub with cached initialized chapter.
            val (exactLocalId, exactItemId) = fixture.seed("/stub-exact", "/ch-1")
            fixture.execute("UPDATE ${fixture.titleTable} SET state_initialized=1 WHERE id=$exactLocalId")

            // Trailing-slash alternate stub with trailing-slash cached chapter.
            val (altLocalId, altItemId) = fixture.seed("/stub-alt/", "/ch-alt/")

            // Dual-row collision: both exact and trailing-slash rows exist locally.
            fixture.seed("/stub-dual", "/ch-dual-1")
            fixture.seed("/stub-dual/", "/ch-dual-2")

            val remote = SimulatedReplica("collection", stack, "epoch", "remote")
            suspend fun sendTitle(url: String, itemUrl: String) {
                val ed = EditionKey("collection", stack, 1, url)
                val it = ItemKey(ed.id, itemUrl)
                val root = ProgressCycles.editionRoot("collection", stack, ed.id)
                val cycle = CycleRef(root, ProgressCycles.itemRoot(root, it.id))
                repository.receive(remote.author(DeclareEdition(ed, "Remote $url", "Source")).bytes())
                repository.receive(remote.author(SetFavorite(ed.id, true)).bytes())
                repository.receive(remote.author(DeclareItem(it, "Item")).bytes())
                repository.receive(remote.author(SetCompletion(ed.id, it.id, cycle, true, true)).bytes())
            }
            sendTitle("/stub-exact", "/ch-1")
            sendTitle("/stub-alt", "/ch-alt")
            sendTitle("/stub-dual", "/ch-dual")

            val result = repository.materializeRemoteLibrary(32) { true }
            result shouldBe RemoteLibraryMaterialization(
                applied = 2,
                complete = false,
                requiresReview = true,
                editionsCreated = 2,
            )

            // Reused exact stub and aligned alt stub in-place without inserting duplicate titles/items.
            fixture.scalar("SELECT id FROM ${fixture.titleTable} WHERE remote_url='/stub-exact'") shouldBe
                exactLocalId.toString()
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$exactLocalId") shouldBe "1"
            fixture.scalar("SELECT id FROM ${fixture.itemTable} WHERE ${fixture.titleTable}_id=$exactLocalId") shouldBe
                exactItemId.toString()
            fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id=$exactItemId")
                .shouldBe("1")

            fixture.scalar("SELECT id FROM ${fixture.titleTable} WHERE remote_url='/stub-alt'") shouldBe
                altLocalId.toString()
            fixture.scalar("SELECT favorite FROM ${fixture.titleTable} WHERE id=$altLocalId") shouldBe "1"
            fixture.scalar("SELECT remote_url FROM ${fixture.itemTable} WHERE id=$altItemId") shouldBe "/ch-alt"
            fixture.scalar("SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} WHERE id=$altItemId")
                .shouldBe("1")

            // Dual rows stayed unbound and untouched.
            fixture.scalar(
                "SELECT count(*) FROM ${fixture.titleTable} WHERE remote_url IN ('/stub-dual','/stub-dual/')",
            ).shouldBe("2")
            fixture.scalar("SELECT count(*) FROM sync_binding WHERE entity_kind='edition'") shouldBe "2"
        }
    }

    @Test
    fun `anime season parent or child row is never treated as an untouched browse stub`() = runBlocking<Unit> {
        SyncSqliteFixture(Stack.ANIME).use { fixture ->
            val repository = fixture.repository()
            repository.approveEmpty()
            val (parentId, _) = fixture.seed("/season-parent", "/ep-p")
            val (childId, _) = fixture.seed("/season-child", "/ep-c")
            fixture.execute("UPDATE anime SET parent_id=$parentId WHERE id=$childId")

            val remote = SimulatedReplica("collection", Stack.ANIME, "epoch", "remote")
            for (url in listOf("/season-parent", "/season-child")) {
                val ed = EditionKey("collection", Stack.ANIME, 1, url)
                repository.receive(remote.author(DeclareEdition(ed, "Remote $url", "Source")).bytes())
                repository.receive(remote.author(SetFavorite(ed.id, true)).bytes())
            }

            repository.materializeRemoteLibrary(32) { true } shouldBe RemoteLibraryMaterialization(
                applied = 0,
                complete = false,
                requiresReview = true,
                editionsCreated = 0,
            )
            fixture.scalar("SELECT count(*) FROM sync_binding WHERE entity_kind='edition'") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `re-incorporation does not synthesize a conflicting CONTINUE over a bound converged title`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (titleId, ch8Id) = fixture.seed("/yuragi", "/ch-8")
                val ch41Id = fixture.addItem(titleId, "/ch-41", "Ch 41")
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1 WHERE id=$titleId")
                fixture.execute("UPDATE ${fixture.itemTable} SET ${fixture.progressColumn}=5 WHERE id=$ch8Id")
                val repository = fixture.repository()
                repository.incorporate()

                val ed = EditionKey("collection", stack, 1, "/yuragi")
                val ch41Key = ItemKey(ed.id, "/ch-41")
                repository.author(DeclareItem(ch41Key, "Ch 41"))
                repository.bindItem(ch41Key, ch41Id)
                val root = ProgressCycles.editionRoot("collection", stack, ed.id)
                val ch41Cycle = CycleRef(root, ProgressCycles.itemRoot(root, ch41Key.id))
                val contField = FieldRef(Field.CONTINUE, ed.id, cycle = CycleRef(root, "continue"))
                val contBasis = repository.state().registers[contField]?.provenance.orEmpty()
                val zero = if (stack == Stack.MANGA) Position.Pages(0) else Position.Milliseconds(0)
                repository.author(
                    Advance(ed.id, ch41Key.id, ch41Cycle, zero, ProgressCycles.forwardBranch(ch41Cycle), contBasis),
                )
                repository.author(SetCompletion(ed.id, ch41Key.id, ch41Cycle, true, true))

                // Add a new local category and preview/incorporate again: Yuragi must NOT get a CONTINUE conflict!
                fixture.seedCategory(10, "New Cat")
                val preview = repository.previewLocalIncorporation { true }
                val entry = preview.entries.single { it.stableId == ed.id }
                entry.incorporated shouldBe true
                preview.discrepancies.none { it.field == Field.CONTINUE } shouldBe true
                repository.incorporate(preview)
                repository.state().registers.getValue(contField).conflictId shouldBe null
                repository.state().registers.getValue(contField).value shouldBe Value.NullableIdValue(ch41Key.id)
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `F-02 omits unknown MEMBERSHIP=false ops while preserving conflict detection and ORG-06`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                fixture.seedCategory(10, "Cat A")
                fixture.seedCategory(20, "Cat B")
                fixture.seedCategory(30, "Cat C")
                val (t1, _) = fixture.seed("/t1", "/i1")
                val (t2, _) = fixture.seed("/t2", "/i2")
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1")
                fixture.execute(
                    "INSERT INTO ${fixture.membershipTable} (${fixture.titleTable}_id, category_id) VALUES ($t1, 10)",
                )
                fixture.execute(
                    "INSERT INTO ${fixture.membershipTable} (${fixture.titleTable}_id, category_id) VALUES ($t2, 20)",
                )

                val repository = fixture.repository()
                repository.incorporate()
                val membershipImports = repository.outbox()
                    .mapNotNull { it.operation.payload as? ImportDecision }
                    .filter { it.field?.kind == Field.MEMBERSHIP }
                // Only the 2 positive memberships are emitted — zero unknown MEMBERSHIP=false ops!
                membershipImports.size shouldBe 2
                membershipImports.all { it.choice == Value.BooleanValue(true) } shouldBe true

                // Verify cross-device discrepancy still detects MEMBERSHIP=false when remote has MEMBERSHIP=true!
                val catAStable = repository.categoryBindings().entries.single { it.value == 10L }.key
                val t3Ed = EditionKey("collection", stack, 1, "/t3")
                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                repository.outbox().forEach(remote::receive)
                repository.receive(remote.author(DeclareEdition(t3Ed, "T3", "Source")).bytes())
                repository.receive(remote.author(SetFavorite(t3Ed.id, true)).bytes())
                repository.receive(remote.author(SetMembership(t3Ed.id, catAStable, true)).bytes())
                val (t3Local, _) = fixture.seed("/t3", "/i3")
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1 WHERE id=$t3Local")
                val preview = repository.previewLocalIncorporation { true }
                preview.discrepancies.any {
                    it.editionStableId == t3Ed.id &&
                        it.field == Field.MEMBERSHIP &&
                        it.localValue == SyncDisplayValue.BooleanVal(false)
                } shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `F-03 batched sparse catalog admission declares and mutates unbound items in one TX`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val (titleId, firstItem) = fixture.seed("/bulk-catalog", "/item-0")
                val itemIds = mutableListOf(firstItem)
                for (i in 1..15) {
                    itemIds += fixture.addItem(titleId, "/item-$i", "Item $i")
                }
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1 WHERE id=$titleId")
                val repository = fixture.repository()
                repository.incorporate()
                // None of the 16 untouched items are bound yet (sparse incorporation).
                fixture.scalar("SELECT count(*) FROM sync_binding WHERE entity_kind='item'") shouldBe "0"

                ContentSessions.provider = object : ContentSyncProvider {
                    override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
                    override suspend fun capture(
                        stack: Stack,
                        editionId: Long,
                        itemIds: List<Long>,
                        isCurrent: () -> Boolean,
                    ) = repository.captureContentSessions(editionId, itemIds, isCurrent)?.let {
                        ContentSessionBatchTarget(repository, it)
                    }
                }
                val sessions = ContentSessions.openBatch(stack, titleId, itemIds, private = false)
                    .values
                    .map { requireNotNull(it) }
                val handled = ContentSessions.commitCompletionBatch(sessions, value = true, resetPosition = false)
                handled shouldBe List(itemIds.size) { true }
                fixture.scalar("SELECT count(*) FROM sync_binding WHERE entity_kind='item'") shouldBe
                    itemIds.size.toString()
                fixture.scalar(
                    "SELECT count(*) FROM ${fixture.itemTable} WHERE ${fixture.completionColumn}=1",
                ) shouldBe itemIds.size.toString()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `F-07 watermark pruning bounds receipts and inbox while preserving counts idempotency and prior outbox`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val scope = SyncScope("collection", "epoch", "phone")
            val repository: SyncDeliveryPersistence = if (stack == Stack.MANGA) {
                MangaSyncRepository(requireNotNull(fixture.mangaHandler), scope, controlAccountId = "owner")
            } else {
                AnimeSyncRepository(requireNotNull(fixture.animeHandler), scope, controlAccountId = "owner")
            }
            repository.activateDelivery(
                SyncDeliveryCut("snap-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
            ) { true }
            val edition = EditionKey("collection", stack, 1, "/watermark")
            val authored = mutableListOf<StoredOperation>()
            authored += repository.author(DeclareEdition(edition, "Watermark", "Source"), operationId = "op-0")
            for (i in 1..300) {
                authored += repository.author(
                    DeclareItem(ItemKey(edition.id, "/ch-$i"), "Ch $i"),
                    operationId = "op-$i",
                )
            }
            // Confirm all 301 operations -> RECEIPT_TAIL=256 kept, 45 pruned!
            val proofs = authored.map { it to "receipt-${it.operation.sequence}".encodeToByteArray() }
            repository.confirmPublications(proofs) { true }
            fixture.scalar("SELECT count(*) FROM sync_delivery_receipt") shouldBe "256"
            fixture.scalar("SELECT confirmed_contiguous_sequence FROM sync_delivery_cursor") shouldBe "301"
            fixture.scalar("SELECT pruned_receipt_count FROM sync_delivery_cursor") shouldBe "45"
            repository.publicationsConfirmedThrough(301) { true } shouldBe true
            // Exact publication count = pruned_receipt_count + remaining receipts = 301.
            val progress = requireNotNull(repository.publicationProgress { true })
            progress.confirmed shouldBe 301L
            progress.pending shouldBe 0L
            // Idempotent replay of pruned sequence 1 succeeds without throwing!
            repository.confirmPublication(proofs.first().first, proofs.first().second) { true }
            repository.confirmPublications(proofs.take(10)) { true }

            // Deliver all 301 operations as echo page -> OVERLAP_TAIL=256 kept, 45 pruned!
            val records = authored.mapIndexed { idx, stored -> SyncDeliveryRecord(idx + 1L, stored) }
            repository.applyDelivery(0, 301, records) { true } shouldBe 301L
            fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "256"
            fixture.scalar("SELECT inbox_pruned_through FROM sync_delivery_cursor") shouldBe "45"
            // Overlap replay at pruned revision 1 validates against sync_event cleanly.
            repository.applyDelivery(0, 10, records.take(10)) { true } shouldBe 10L
            // Tampered record at pruned revision 1 is rejected!
            val tampered = StoredOperation.create(
                authored.first().operation.copy(
                    payload = DeclareEdition(edition, "Tampered", "Source"),
                ),
            )
            runCatching {
                repository.applyDelivery(0, 1, listOf(SyncDeliveryRecord(1L, tampered))) { true }
            }.isFailure shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `PD1-02 idle server delivery prunes legacy upgraded inbox and receipts then no-ops on next idle tick`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val observedQueries = mutableListOf<String>()
        SyncSqliteFixture(stack, observeQuery = { observedQueries += it }).use { fixture ->
            val scope = SyncScope("collection", "epoch", "phone")
            val repository: ServerDeliveryPersistence = if (stack == Stack.MANGA) {
                MangaSyncRepository(requireNotNull(fixture.mangaHandler), scope, controlAccountId = "owner")
            } else {
                AnimeSyncRepository(requireNotNull(fixture.animeHandler), scope, controlAccountId = "owner")
            }
            repository.activateDelivery(
                SyncDeliveryCut("snap-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
            ) { true }
            fixture.seedLegacyDeliveryHistory(scope, 1000)

            fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "1000"
            fixture.scalar("SELECT count(*) FROM sync_delivery_receipt") shouldBe "1000"

            repository.applyServerDelivery(1000, 1000, emptyList(), emptyList()) { true } shouldBe 1000L

            fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "256"
            fixture.scalar("SELECT count(*) FROM sync_delivery_receipt") shouldBe "256"
            fixture.scalar("SELECT inbox_pruned_through FROM sync_delivery_cursor") shouldBe "744"
            fixture.scalar("SELECT confirmed_contiguous_sequence FROM sync_delivery_cursor") shouldBe "1000"
            fixture.scalar("SELECT pruned_receipt_count FROM sync_delivery_cursor") shouldBe "744"
            val progress = requireNotNull(repository.publicationProgress { true })
            progress.confirmed shouldBe 1000L
            progress.pending shouldBe 0L

            val totalChangesBefore = requireNotNull(fixture.scalar("SELECT total_changes()")).toLong()
            observedQueries.clear()
            repository.applyServerDelivery(1000, 1000, emptyList(), emptyList()) { true } shouldBe 1000L
            val totalChangesAfter = requireNotNull(fixture.scalar("SELECT total_changes()")).toLong()

            totalChangesAfter shouldBe totalChangesBefore
            observedQueries.none { it.contains("sync_delivery_inbox") } shouldBe true
            observedQueries.none { it.contains("sync_delivery_receipt") } shouldBe true
            observedQueries.count { it.contains("sync_delivery_cursor") } shouldBe 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `PD1-02 active inbound delivery prunes legacy receipts and inbox even with empty outbox`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val scope = SyncScope("collection", "epoch", "phone")
                val repository: ServerDeliveryPersistence = if (stack == Stack.MANGA) {
                    MangaSyncRepository(requireNotNull(fixture.mangaHandler), scope, controlAccountId = "owner")
                } else {
                    AnimeSyncRepository(requireNotNull(fixture.animeHandler), scope, controlAccountId = "owner")
                }
                repository.activateDelivery(
                    SyncDeliveryCut("snap-0", "0".repeat(64), 0, 0, emptyList(), emptyList(), emptyList()),
                ) { true }
                fixture.seedLegacyDeliveryHistory(scope, 1000)

                val remote = SimulatedReplica("collection", stack, "epoch", "tablet")
                val remoteOp = remote.author(
                    DeclareEdition(
                        EditionKey("collection", stack, 1, "/remote-active"),
                        "Remote Active",
                        "Source",
                    ),
                )
                repository.applyServerDelivery(
                    1000,
                    1001,
                    listOf(SyncDeliveryRecord(1001L, remoteOp)),
                    emptyList(),
                ) { true } shouldBe 1001L

                fixture.scalar("SELECT count(*) FROM sync_delivery_inbox") shouldBe "256"
                fixture.scalar("SELECT count(*) FROM sync_delivery_receipt") shouldBe "256"
                fixture.scalar("SELECT inbox_pruned_through FROM sync_delivery_cursor") shouldBe "745"
                fixture.scalar("SELECT confirmed_contiguous_sequence FROM sync_delivery_cursor") shouldBe "1000"
                fixture.scalar("SELECT pruned_receipt_count FROM sync_delivery_cursor") shouldBe "744"
                val progress = requireNotNull(repository.publicationProgress { true })
                progress.confirmed shouldBe 1000L
                progress.pending shouldBe 0L
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `F-08 CATEGORY_DELETED preview includes only the target canonical category`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { local ->
            SyncSqliteFixture(stack).use { peer ->
                val repo = local.repository()
                val other = peer.repository(SyncScope("collection", "epoch", "tablet"))
                local.seedCategory(10, "Target")
                local.seedCategory(20, "Unrelated B")
                local.seedCategory(30, "Unrelated C")
                repo.bindCategory("cat-a", 10)
                repo.bindCategory("cat-b", 20)
                repo.bindCategory("cat-c", 30)
                val createA = repo.author(CreateCategory("cat-a", "Target"))
                val createB = repo.author(CreateCategory("cat-b", "Unrelated B"))
                val createC = repo.author(CreateCategory("cat-c", "Unrelated C"))
                other.receive(createA.bytes())
                other.receive(createB.bytes())
                other.receive(createC.bytes())
                val basis = setOf(createA.operation.operationId)
                repo.author(EditCategory("cat-a", "Target Renamed"), basis)
                repo.receive(other.author(DeleteCategory("cat-a"), basis).bytes())

                val preview = repo.previewOrganizationConflict(
                    FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-a"),
                ) { true }
                preview.categories.map { it.localId } shouldBe listOf(10L)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `migration preserves categories when destination previously had SetMemberships empty`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val source = fixture.seed("/mig-src", "/src-ch", 31L)
                val destination = fixture.seed("/mig-dst", "/dst-ch", 32L)
                fixture.seedCategory(10L, "Favorites", 1L)
                val parentCol = if (stack == Stack.MANGA) "manga_id" else "anime_id"
                fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1 WHERE id=${source.first}")
                fixture.execute(
                    "INSERT INTO ${fixture.membershipTable}($parentCol, category_id) VALUES(${source.first}, 10)",
                )
                repository.incorporate()

                val destEdition = EditionKey(repository.scope.collectionId, stack, 32L, "/mig-dst")
                val remote = SimulatedReplica(
                    repository.scope.collectionId,
                    stack,
                    repository.scope.dataEpoch,
                    "tablet",
                )
                repository.receive(remote.author(DeclareEdition(destEdition, "Dest", "Source")).bytes())
                repository.receive(remote.author(SetMemberships(destEdition.id, emptySet())).bytes())

                val plan = repository.planMigration(
                    repository.observeMigration(source.first, destination.first) { true },
                    MigrationChoices(replace = true, categories = true),
                ) { true }
                val result = repository.commitMigration(plan) { true }
                result.complete shouldBe true

                val state = repository.state()
                state.organization.categoryConflicts shouldBe emptyMap()
                state.organization.memberships(destEdition.id).size shouldBe 1
                fixture.scalar(
                    "SELECT count(*) FROM ${fixture.membershipTable} " +
                        "WHERE $parentCol=${destination.first} AND category_id=10",
                ) shouldBe "1"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `materializeRemote creates late sparse items on uninitialized stubs without duplicating initialized titles`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            repository.approveEmpty()

            val remote = SimulatedReplica(repository.scope.collectionId, stack, repository.scope.dataEpoch, "remote")
            // 1. Uninitialized remote stub: DeclareEdition + SetFavorite arrives first, items arrive later.
            val stubEd = EditionKey(repository.scope.collectionId, stack, 1L, "/uninit-stub")
            repository.receive(remote.author(DeclareEdition(stubEd, "Stub Title", "Source")).bytes())
            repository.receive(remote.author(SetFavorite(stubEd.id, true)).bytes())
            repository.materializeRemoteLibrary(32) { true }.editionsCreated shouldBe 1

            val stubLocalId = requireNotNull(
                fixture.scalar("SELECT id FROM ${fixture.titleTable} WHERE remote_url='/uninit-stub'"),
            ).toLong()
            fixture.scalar("SELECT state_initialized FROM ${fixture.titleTable} WHERE id=$stubLocalId") shouldBe "0"
            fixture.scalar("SELECT count(*) FROM ${fixture.itemTable} WHERE ${fixture.titleTable}_id=$stubLocalId")
                .shouldBe("0")

            val ch1 = ItemKey(stubEd.id, "/uninit-ch-1")
            val ch2 = ItemKey(stubEd.id, "/uninit-ch-2")
            val root = ProgressCycles.editionRoot(repository.scope.collectionId, stack, stubEd.id)
            val cycle1 = CycleRef(root, ProgressCycles.itemRoot(root, ch1.id))
            val cycle2 = CycleRef(root, ProgressCycles.itemRoot(root, ch2.id))
            val pos = if (stack == Stack.MANGA) Position.Pages(5) else Position.Milliseconds(5_000)
            repository.receive(remote.author(DeclareItem(ch1, "Ch 1")).bytes())
            repository.receive(remote.author(SetCompletion(stubEd.id, ch1.id, cycle1, true, true)).bytes())
            repository.receive(remote.author(DeclareItem(ch2, "Ch 2")).bytes())
            repository.receive(
                remote.author(
                    Advance(stubEd.id, ch2.id, cycle2, pos, ProgressCycles.forwardBranch(cycle2), emptySet()),
                ).bytes(),
            )

            val lateResult = repository.materializeRemoteLibrary(32) { true }
            lateResult.applied shouldBe 1
            lateResult.complete shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.itemTable} WHERE ${fixture.titleTable}_id=$stubLocalId")
                .shouldBe("2")
            fixture.scalar(
                "SELECT ${fixture.completionColumn} FROM ${fixture.itemTable} " +
                    "WHERE ${fixture.titleTable}_id=$stubLocalId AND remote_url='/uninit-ch-1'",
            ) shouldBe "1"
            fixture.scalar(
                "SELECT ${fixture.progressColumn} FROM ${fixture.itemTable} " +
                    "WHERE ${fixture.titleTable}_id=$stubLocalId AND remote_url='/uninit-ch-2'",
            ) shouldBe if (stack == Stack.MANGA) "5" else "5000"
            fixture.scalar("SELECT count(*) FROM sync_binding WHERE entity_kind='item' AND local_id IS NOT NULL")
                .shouldBe("2")

            // 2. Initialized bound title (CAT-02 guardrail): drifted remote URL must NOT create duplicate items.
            val (initLocalId, _) = fixture.seed("/init-title", "/local-ch-1")
            fixture.execute("UPDATE ${fixture.titleTable} SET favorite=1, state_initialized=1 WHERE id=$initLocalId")
            val initEd = EditionKey(repository.scope.collectionId, stack, 1L, "/init-title")
            repository.receive(remote.author(DeclareEdition(initEd, "Init Title", "Source")).bytes())
            repository.bindEdition(initEd, initLocalId)

            val drifted = ItemKey(initEd.id, "/drifted-ch-999")
            val initRoot = ProgressCycles.editionRoot(repository.scope.collectionId, stack, initEd.id)
            val initCycle = CycleRef(initRoot, ProgressCycles.itemRoot(initRoot, drifted.id))
            repository.receive(remote.author(DeclareItem(drifted, "Drifted 999")).bytes())
            repository.receive(remote.author(SetCompletion(initEd.id, drifted.id, initCycle, true, true)).bytes())

            repository.materializeRemoteLibrary(32) { true }.complete shouldBe true
            fixture.scalar("SELECT count(*) FROM ${fixture.itemTable} WHERE ${fixture.titleTable}_id=$initLocalId")
                .shouldBe("1")
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cold start conflictSummary runs SyncReducer off the SQLite transaction lock`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val writer = fixture.repository()
                val (localId, _) = fixture.seed("/cold-conflict", "/ch-1")
                val edition = EditionKey(writer.scope.collectionId, stack, 1L, "/cold-conflict")
                val decl = writer.author(DeclareEdition(edition, "Cold Title", "Source"))
                writer.bindEdition(edition, localId)
                val remote = SimulatedReplica(writer.scope.collectionId, stack, writer.scope.dataEpoch, "tablet")
                remote.receive(decl)
                writer.author(SetFavorite(edition.id, true))
                writer.receive(remote.author(SetFavorite(edition.id, false)).bytes())

                // Simulate cold process start with empty shared caches.
                fixture.clearSharedCaches(writer.scope)
                val cold = fixture.repository()
                val inTxDuringReduce = mutableListOf<Boolean>()
                mockkObject(SyncReducer)
                try {
                    every { SyncReducer.reduce(any(), any()) } answers {
                        inTxDuringReduce += (fixture.driver.currentTransaction() != null)
                        callOriginal()
                    }
                    val summary = cold.conflictSummary { true }
                    summary.contentConflictCount shouldBe 1
                    summary.totalConflicts shouldBe 1
                    inTxDuringReduce.isNotEmpty() shouldBe true
                    inTxDuringReduce.all { !it } shouldBe true
                } finally {
                    unmockkObject(SyncReducer)
                }
            }
        }

    private suspend fun SyncPersistence.approveEmpty() {
        val job = startLocalIncorporation(previewLocalIncorporation { true }) { true }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
    }

    private suspend fun SyncPersistence.incorporate(
        observed: LocalIncorporationPreview? = null,
    ) {
        val preview = observed ?: previewLocalIncorporation { true }
        var job = startLocalIncorporation(preview) { true }
        while (job.status == LocalIncorporationStatus.RUNNING) {
            job = resumeLocalIncorporation(job.jobId, 32) { true }
        }
        job.status shouldBe LocalIncorporationStatus.COMPLETE
    }

    private suspend fun SyncSqliteFixture.addItem(titleId: Long, url: String, name: String): Long {
        if (stack == Stack.MANGA) {
            execute(
                "INSERT INTO chapter(manga_id,remote_url,remote_name,user_read,user_bookmark," +
                    "user_last_page_read,remote_chapter_number,remote_source_order," +
                    "state_date_fetch,remote_date_upload) " +
                    "VALUES($titleId,'$url','$name',0,0,0,-1,0,0,0)",
            )
        } else {
            execute(
                "INSERT INTO episode(anime_id,remote_url,remote_name,user_seen,user_bookmark," +
                    "user_last_second_seen,remote_total_seconds,remote_episode_number,remote_source_order," +
                    "state_date_fetch,remote_date_upload,user_fillermark) " +
                    "VALUES($titleId,'$url','$name',0,0,0,0,-1,0,0,0,0)",
            )
        }
        return requireNotNull(
            scalar("SELECT id FROM $itemTable WHERE ${titleTable}_id=$titleId AND remote_url='$url'"),
        ).toLong()
    }

    private suspend fun SyncSqliteFixture.seedLegacyDeliveryHistory(
        scope: SyncScope,
        count: Int,
    ) {
        val operations = (1L..count.toLong()).map { sequence ->
            StoredOperation.create(
                Operation(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    scope.deviceId,
                    sequence,
                    "legacy-op-$sequence",
                    DeclareEdition(
                        EditionKey(scope.collectionId, stack, 1, "/legacy/$sequence"),
                        "Legacy $sequence",
                        "Source",
                    ),
                    context = if (sequence == 1L) emptyMap() else mapOf(scope.deviceId to sequence - 1),
                ),
            )
        }
        val scopeId = scopeRowId(scope.collectionId, scope.dataEpoch)
        val writerId = writerRowId(scope.deviceId)
        val insert: suspend () -> Unit = {
            for ((index, stored) in operations.withIndex()) {
                val operation = stored.operation
                val revision = index + 1L
                driver.execute(
                    null,
                    "INSERT INTO sync_event VALUES (?, ?, ?, ?, ?, ?, ?)",
                    7,
                ) {
                    bindLong(0, scopeId)
                    bindString(1, operation.operationId)
                    bindLong(2, writerId)
                    bindLong(3, operation.sequence)
                    bindString(4, stored.hash)
                    bindBytes(5, stored.bytes())
                    bindString(6, "applied")
                }.value
                driver.execute(
                    null,
                    "INSERT INTO sync_delivery_inbox VALUES (?, ?, ?, ?, ?, ?, ?)",
                    7,
                ) {
                    bindString(0, scope.dataEpoch)
                    bindString(1, scope.deviceId)
                    bindLong(2, revision)
                    bindString(3, operation.operationId)
                    bindString(4, stored.hash)
                    bindString(5, operation.deviceId)
                    bindLong(6, operation.sequence)
                }.value
                driver.execute(
                    null,
                    "INSERT INTO sync_delivery_receipt VALUES (?, ?, ?, ?, ?)",
                    5,
                ) {
                    bindString(0, scope.dataEpoch)
                    bindString(1, scope.deviceId)
                    bindString(2, operation.operationId)
                    bindString(3, stored.hash)
                    bindBytes(4, "receipt-$revision".encodeToByteArray())
                }.value
            }
            driver.execute(
                null,
                "INSERT OR REPLACE INTO sync_checkpoint VALUES (?, ?, ?, ?)",
                4,
            ) {
                bindString(0, scope.collectionId)
                bindString(1, scope.dataEpoch)
                bindString(2, scope.deviceId)
                bindLong(3, count.toLong())
            }.value
            driver.execute(
                null,
                "INSERT OR REPLACE INTO sync_scope VALUES (?, ?, ?, ?)",
                4,
            ) {
                bindString(0, scope.collectionId)
                bindString(1, scope.dataEpoch)
                bindString(2, scope.deviceId)
                bindLong(3, count + 1L)
            }.value
            driver.execute(
                null,
                "UPDATE sync_delivery_cursor " +
                    "SET applied_revision = ?, confirmed_contiguous_sequence = 0, " +
                    "pruned_receipt_count = 0, inbox_pruned_through = 0 " +
                    "WHERE data_epoch = ? AND writer_id = ?",
                3,
            ) {
                bindLong(0, count.toLong())
                bindString(1, scope.dataEpoch)
                bindString(2, scope.deviceId)
            }.value
        }
        when (stack) {
            Stack.MANGA -> requireNotNull(mangaHandler).await(inTransaction = true) { insert() }
            Stack.ANIME -> requireNotNull(animeHandler).await(inTransaction = true) { insert() }
        }
    }
}
