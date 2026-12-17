package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.BackupImportConstraintException
import aniyomi.domain.sync.causal.BackupImportEdition
import aniyomi.domain.sync.causal.BackupImportItem
import aniyomi.domain.sync.causal.BackupImportSource
import aniyomi.domain.sync.causal.BackupImportTitle
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.DurableReceipt
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalContentMetadata
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class WireValidationSurrogateTest {
    @Test
    fun `utf8ByteLength and WireValidation reject unpaired UTF-16 surrogates without hashing`() {
        WireValidation.utf8ByteLength("\uD83D\uDE00") shouldBe 4
        WireValidation.utf8ByteLength("abc\uD800") shouldBe -1
        WireValidation.utf8ByteLength("\uD800abc") shouldBe -1
        WireValidation.utf8ByteLength("\uDC00") shouldBe -1
        WireValidation.utf8ByteLength("\uDC00\uD800") shouldBe -1

        WireValidation.isValidText("Title \uD800") shouldBe false
        WireValidation.isValidText("Title \uDC00") shouldBe false
        WireValidation.isValidText("Title \uD83D\uDE00") shouldBe true

        WireValidation.isValidUrl("/path/\uD800") shouldBe false
        WireValidation.isValidUrl("/path/\uDC00") shouldBe false
        WireValidation.isValidUrl("/path/\uD83D\uDE00") shouldBe true

        val scope = SyncScope("collection", "epoch", "phone")
        val stack = Stack.MANGA
        WireValidation.isValidDeclareEdition(
            scope,
            stack,
            EditionKey(scope.collectionId, stack, 1L, "/bad-\uD800"),
            "Name",
        ) shouldBe false
        WireValidation.isValidDeclareEdition(
            scope,
            stack,
            EditionKey(scope.collectionId, stack, 1L, "/bad-\uDC00"),
            "Name",
        ) shouldBe false
        WireValidation.isValidDeclareEdition(
            scope,
            stack,
            EditionKey(scope.collectionId, stack, 1L, "/good"),
            "Bad \uD800",
        ) shouldBe false
        WireValidation.isValidDeclareEdition(
            scope,
            stack,
            EditionKey(scope.collectionId, stack, 1L, "/good"),
            "Name",
            "Source \uDC00",
        ) shouldBe false

        val validEdition = EditionKey(scope.collectionId, stack, 1L, "/good").id
        WireValidation.isValidDeclareItem(
            validEdition,
            ItemKey(validEdition, "/item-\uD800"),
            "Item",
            0,
        ) shouldBe false
        WireValidation.isValidDeclareItem(
            validEdition,
            ItemKey(validEdition, "/item-\uDC00"),
            "Item",
            0,
        ) shouldBe false
        WireValidation.isValidDeclareItem(
            validEdition,
            ItemKey(validEdition, "/item-good"),
            "Item \uD800",
            0,
        ) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local incorporation excludes unpaired surrogates in names and urls without throwing`(stack: Stack) =
        runBlocking<Unit> {
            val scope = SyncScope("collection", "epoch", "phone")
            val engine = DurableSyncEngine(scope, stack, {})
            val localEngine = LocalIncorporationEngine(scope, stack, engine)
            val titles = listOf(
                IncorporationLocalTitle(
                    id = 1L,
                    source = 1L,
                    url = "/good",
                    name = "Good Title",
                    favorite = true,
                    items = listOf(
                        IncorporationLocalItem(11L, "/good-item", "Good Item", false, true, 0L),
                        IncorporationLocalItem(12L, "/bad-item-\uD800", "Bad URL Item", false, true, 0L),
                        IncorporationLocalItem(13L, "/bad-item-name", "Bad \uDC00 Item", false, true, 0L),
                    ),
                    categories = emptyList(),
                ),
                IncorporationLocalTitle(
                    id = 2L,
                    source = 1L,
                    url = "/bad-\uD800",
                    name = "Bad URL Title",
                    favorite = true,
                    items = emptyList(),
                    categories = emptyList(),
                ),
                IncorporationLocalTitle(
                    id = 3L,
                    source = 1L,
                    url = "/bad-name",
                    name = "Bad \uDC00 Name",
                    favorite = true,
                    items = emptyList(),
                    categories = emptyList(),
                ),
            )
            val store = object : SyncStore {
                override var deferProjection = false
                override var deferSeasons = false
                override var projectionEditions: Set<Long>? = null
                private var seq = 1L
                private val events = mutableListOf<Event>()
                private val outbox = mutableListOf<StoredOperation>()
                private val checkpoints = mutableMapOf<String, Long>()
                private val bindings = mutableMapOf<Pair<String, String>, Binding>()
                override fun sequence() = seq
                override fun sequence(value: Long) {
                    seq = value
                }
                override fun events() = events.toList()
                override fun insert(stored: StoredOperation, originalHash: String) {
                    events += Event(stored, originalHash, "pending")
                }
                override fun insertReviewed(event: Event) {
                    events += event
                }
                override fun redact(stored: StoredOperation) = Unit
                override fun status(id: String, value: String) {
                    val idx = events.indexOfFirst { it.decoded.operationId == id }
                    if (idx >= 0) events[idx] = events[idx].copy(status = value)
                }
                override fun outbox() = outbox.toList()
                override fun firstPublishable() = outbox.firstOrNull()
                override fun publicationQueue(maxOperations: Int, maxBytes: Int) = outbox.take(maxOperations)
                override fun lastPublicationSequence() = 0L
                override fun hasUnconfirmedPublication(sequence: Long) = false
                override fun matchesAppliedPublication(operation: StoredOperation) = false
                override fun matchesAppliedDelivery(operation: StoredOperation) = false
                override val reviewedProjection = ReviewedProjectionIndex(
                    migration = { null },
                    unindexedEvents = { _, _ -> emptyList() },
                    saveMigration = { _, _ -> },
                    putEvent = { _, _, _, _, _, _ -> },
                    invalidateProjection = {},
                    invalidateAllProjections = {},
                    requiresGlobalReplay = { false },
                    requiresEditionReplay = { false },
                    hasPending = { false },
                    hasLocalRedactions = { false },
                    hasForeignImportIdentities = { _, _, _ -> false },
                    hasActivityIdentities = { false },
                    storedEditionEvents = { emptyList() },
                    readProjection = { null },
                    putProjection = { _, _ -> },
                )
                override fun enqueue(stored: StoredOperation) {
                    outbox += stored
                }
                override fun enqueueReviewed(event: Event) {
                    outbox += event.operation
                }
                override fun held() = emptyList<aniyomi.domain.sync.causal.HeldOperation>()
                override fun hold(id: String) = Unit
                override fun acknowledge(receipt: DurableReceipt) = Unit
                override fun checkpoints() = checkpoints.toMap()
                override fun checkpoint(device: String, sequence: Long) {
                    checkpoints[device] = sequence
                }
                override fun controlRequests() = emptyList<PrivacyControlRequest>()
                override fun controlReceipts() = emptyList<PrivacyControlReceipt>()
                override fun saveControl(request: PrivacyControlRequest) = Unit
                override fun saveControlReceipt(request: PrivacyControlRequest, receipt: PrivacyControlReceipt) = Unit
                override fun historyBarrierApplied() = Unit
                override fun scrubIncorporationHistory(state: SyncState) = Unit
                override fun bindings() = bindings.values.toList()
                override fun bind(binding: Binding) {
                    bindings[binding.kind to binding.stableId] = binding
                }
                override fun bindCategory(stableId: String, localId: Long) = Unit
                override fun categoryBindings() = emptyMap<String, Long?>()
                override fun associationCategory(localId: Long) = null
                override fun projectCategories(
                    state: SyncState,
                    bindings: List<Binding>,
                    events: List<Event>,
                    membershipsOnly: Boolean,
                ) = Unit
                override fun projectSeasons(state: SyncState, bindings: List<Binding>) = Unit
                override fun edition(id: Long) = titles.singleOrNull { it.id == id }?.let {
                    LocalEdition(it.source, it.url)
                }
                override fun item(id: Long) = titles.flatMap { title ->
                    title.items.filter { it.id == id }.map { LocalItem(title.id, it.url) }
                }.singleOrNull()
                override fun project(field: Field, id: Long, value: Value) = Unit
                override fun historyOwnershipConflict(edition: Long?, item: Long?) = false
                override fun clearHistory(edition: Long?, item: Long?, preservedItems: List<Long>) = Unit
                override fun contentMetadata(itemId: Long, metadata: LocalContentMetadata) = Unit
                override fun history(item: Long, timestamp: Long) = Unit
            }
            val local = object : IncorporationStore {
                private var job: IncorporationStoredJob? = null
                private val receipts = HashSet<Pair<String, Long>>()
                override fun assertScopeOwnership() = Unit
                override fun approved() = job?.status == LocalIncorporationStatus.COMPLETE.name
                override fun hasPendingBackupImport() = false
                override fun receiptIds() = receipts.mapTo(HashSet()) { it.first }
                override fun revision() = 1L
                override fun generation(kind: String, id: Long) = 0L
                override fun titles() = titles
                override fun title(id: Long) = titles.singleOrNull { it.id == id }
                override fun categories() = emptyList<IncorporationLocalCategory>()
                override fun job(id: String) = job?.takeIf { it.id == id }
                override fun jobs() = listOfNotNull(job)
                override fun saveJob(job: IncorporationStoredJob) {
                    this.job = job
                }
                override fun incorporated(stableId: String, localId: Long, kind: String) =
                    (stableId to localId) in receipts
                override fun complete(stableId: String, localId: Long, kind: String) {
                    receipts += stableId to localId
                }
                override fun materialize(edition: DeclareEdition) = 1L
                override fun materialize(item: DeclareItem, parent: Long) = 11L
            }

            val preview = localEngine.preview(store, local) { true }
            preview.entries.size shouldBe 1
            preview.entries.single().url shouldBe "/good"
            preview.entries.single().items.map { it.url } shouldBe listOf("/good-item")
            preview.exclusions shouldContain "Invalid title: Bad URL Title"
            preview.exclusions shouldContain "Invalid title: Bad \uDC00 Name"
            preview.exclusions shouldContain "Invalid child in Good Title: Bad URL Item"
            preview.exclusions shouldContain "Invalid child in Good Title: Bad \uDC00 Item"

            var job = localEngine.start(store, local, preview) { true }
            while (job.status == LocalIncorporationStatus.RUNNING) {
                job = localEngine.resume(store, local, job.jobId, 8) { true }
            }
            job.status shouldBe LocalIncorporationStatus.COMPLETE
            engine.state(store).editions.size shouldBe 1
            engine.state(store).items.size shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `backup import excludes unpaired surrogates in names urls seasons and history labels`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repository = f.repository()
                val scope = SyncScope("collection", "epoch", "phone")
                val engine = DurableSyncEngine(scope, stack, {})
                val localEngine = LocalIncorporationEngine(scope, stack, engine)
                val planner = BackupImportPlanner(
                    scope,
                    stack,
                    engine,
                    localEngine,
                    BackupImportProjectionTracker(scope, stack, engine, localEngine),
                )
                planner.historyLabel("/bad-\uD800", "stable-1") shouldBe "stable-1"
                planner.historyLabel("/bad-\uDC00", "stable-2") shouldBe "stable-2"
                planner.historyLabel("/good", "stable-3") shouldBe "/good"

                val goodTitle = BackupImportTitle(
                    sourceId = 41L,
                    url = "/good-backup",
                    name = "Good Backup",
                    favorite = true,
                    items = listOf(BackupImportItem("/good-item", "Good Item", false, false, 1L)),
                    categories = emptyList(),
                )
                val excludedParentChild = if (stack == Stack.ANIME) {
                    listOf(
                        BackupImportTitle(
                            sourceId = 41L,
                            url = "/excluded-parent-child",
                            name = "Excluded Parent Child",
                            favorite = true,
                            items = listOf(BackupImportItem("/ep-1", "Ep 1", false, false, 1L)),
                            categories = emptyList(),
                            parent = BackupImportEdition(41L, "/bad-url-\uD800"),
                            seasonNumber = "1",
                        ),
                    )
                } else {
                    emptyList()
                }
                val source = BackupImportSource(
                    importSourceId = "d".repeat(64),
                    stack = stack,
                    titles = listOf(
                        goodTitle,
                        BackupImportTitle(
                            sourceId = 41L,
                            url = "/bad-url-\uD800",
                            name = "Bad URL Backup",
                            favorite = true,
                            items = emptyList(),
                            categories = emptyList(),
                        ),
                        BackupImportTitle(
                            sourceId = 41L,
                            url = "/bad-name",
                            name = "Bad \uDC00 Backup",
                            favorite = true,
                            items = emptyList(),
                            categories = emptyList(),
                        ),
                        BackupImportTitle(
                            sourceId = 41L,
                            url = "/bad-item-url",
                            name = "Bad Item URL Parent",
                            favorite = true,
                            items = listOf(BackupImportItem("/item-\uD800", "Bad Item", false, false, 1L)),
                            categories = emptyList(),
                        ),
                        BackupImportTitle(
                            sourceId = 41L,
                            url = "/bad-item-name",
                            name = "Bad Item Name Parent",
                            favorite = true,
                            items = listOf(BackupImportItem("/item", "Item \uDC00", false, false, 1L)),
                            categories = emptyList(),
                        ),
                    ) + excludedParentChild,
                    categories = emptyList(),
                    categoriesPresent = false,
                    seasonsPresent = stack == Stack.ANIME,
                )

                val preview = repository.previewBackupImport(source) { true }
                preview.exclusions shouldContain "Excluded invalid backup title: Bad URL Backup"
                preview.exclusions shouldContain "Excluded invalid backup title: Bad \uDC00 Backup"
                preview.exclusions shouldContain "Excluded invalid backup title: Bad Item URL Parent"
                preview.exclusions shouldContain "Excluded invalid backup title: Bad Item Name Parent"
                if (stack == Stack.ANIME) {
                    preview.exclusions shouldContain "Excluded invalid backup season: Excluded Parent Child"
                    assertThrows<BackupImportConstraintException> {
                        repository.previewBackupImport(
                            source.copy(
                                titles = listOf(
                                    goodTitle.copy(
                                        parent = BackupImportEdition(41L, "/missing-\uD800"),
                                        seasonNumber = "S\uDC00",
                                    ),
                                ),
                            ),
                        ) { true }
                    }
                }

                val filtered = repository.previewBackupImport(
                    source.copy(titles = listOf(goodTitle), seasonsPresent = false),
                ) { true }
                var job = repository.startBackupImport(filtered) { true }
                while (job.status == LocalIncorporationStatus.RUNNING) {
                    job = repository.resumeBackupImport(job.jobId, 8) { true }
                }
                job.status shouldBe LocalIncorporationStatus.COMPLETE
                f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "1"
                f.scalar("SELECT COUNT(*) FROM ${f.itemTable}") shouldBe "1"
            }
        }
}
