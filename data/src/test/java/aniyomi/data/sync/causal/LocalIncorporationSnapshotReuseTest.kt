package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.IncorporationEntry
import aniyomi.domain.sync.causal.IncorporationItem
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncReducer
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LocalIncorporationSnapshotReuseTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `automatic incorporation verifies and plans from one fresh full snapshot preserving preview order`(
        stack: Stack,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val repository = fixture.repository()
            val events = incoming(stack)
            events.forEach { repository.receive(it.bytes()) }
            while (!repository.prepareReviewedBackupProjection(128) {}) Unit
            val expected = SyncReducer.reduce(events.map { it.operation })
            val preview = repository.previewLocalIncorporation { true }
            val entries = expected.editions.keys.sorted().map { id ->
                val declaration = expected.editions.getValue(id).map { it.value }
                    .sortedWith(compareBy({ it.name }, { it.sourceName })).first()
                val items = expected.items.values.flatten().map { it.value }
                    .filter { it.key.editionId == id }.distinctBy { it.key.id }
                val details = buildList {
                    expected.registers.filterKeys { it.editionId == id }.forEach { (field, register) ->
                        add("${field.kind}: ${register.candidates.map { it.value }}")
                    }
                    val historyCount = expected.history.eligibleActivities.values.count { it.item.editionId == id }
                    add("Eligible history: $historyCount")
                    expected.organization.registers.filterKeys { it.editionId == id }.forEach { (field, register) ->
                        add("${field.kind}: ${register.candidates.map { it.value }}")
                    }
                }
                IncorporationEntry(
                    id,
                    declaration.name,
                    declaration.key.sourceId,
                    declaration.key.url,
                    null,
                    false,
                    items.map { IncorporationItem(it.key.id, it.name, it.key.url) },
                    details,
                )
            }
            preview.entries shouldBe entries
            preview.canRestoreAutomatically shouldBe true
            val replays = mutableListOf<Int>()
            mockkObject(SyncReducer)
            val job = try {
                every { SyncReducer.reduce(any(), any()) } answers {
                    replays += firstArg<Collection<Operation>>().size
                    callOriginal()
                }
                repository.startLocalIncorporation(preview) { true }.also {
                    replays shouldBe listOf(events.size)
                }
            } finally {
                unmockkObject(SyncReducer)
            }
            var progress = repository.resumeLocalIncorporation(job.jobId, 1) { true }
            progress.completed shouldBe 1
            progress.status shouldBe LocalIncorporationStatus.RUNNING
            while (progress.status == LocalIncorporationStatus.RUNNING) {
                progress = repository.resumeLocalIncorporation(job.jobId, 32) { true }
            }
            progress.status shouldBe LocalIncorporationStatus.COMPLETE
            repository.state() shouldBe expected
            repository.outbox() shouldBe emptyList()
            fixture.scalar("SELECT count(*) FROM ${fixture.titleTable}") shouldBe "3"
            fixture.scalar("SELECT count(*) FROM ${fixture.itemTable} WHERE user_bookmark=1") shouldBe "3"
            fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "3"
            fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            fixture.scalar("PRAGMA foreign_key_check") shouldBe null
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a remote change after preview still rejects incorporation before creating a job`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val repository = fixture.repository()
                val events = incoming(stack)
                events.dropLast(1).forEach { repository.receive(it.bytes()) }
                val preview = repository.previewLocalIncorporation { true }
                repository.receive(events.last().bytes())
                runCatching { repository.startLocalIncorporation(preview) { true } }.isFailure shouldBe true
                repository.localIncorporationJobs() shouldBe emptyList()
                fixture.scalar("SELECT count(*) FROM sync_binding") shouldBe "0"
                repository.state() shouldBe SyncReducer.reduce(events.map { it.operation })
                repository.outbox() shouldBe emptyList()
            }
        }

    private fun incoming(stack: Stack): List<StoredOperation> {
        val payloads = buildList<Payload> {
            repeat(3) { index ->
                val edition = EditionKey("collection", stack, 11, "/remote/$index")
                val item = ItemKey(edition.id, "/item/$index")
                val titleCycle = ProgressCycles.editionRoot("collection", stack, edition.id)
                add(DeclareEdition(edition, "Title $index", "Source"))
                add(DeclareItem(item, "Child $index"))
                add(SetFavorite(edition.id, true))
                add(SetBookmark(edition.id, item.id, true))
                add(
                    RecordActivity(
                        "activity-$index",
                        item,
                        CycleRef(titleCycle, ProgressCycles.itemRoot(titleCycle, item.id)),
                        1_790_000_000_000L + index,
                        0,
                        emptySet(),
                        "Title $index",
                        "Child $index",
                    ),
                )
            }
        }
        return payloads.mapIndexed { index, payload ->
            StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "epoch",
                    "remote",
                    index.toLong() + 1,
                    "event-$index",
                    payload,
                    if (index == 0) emptyMap() else mapOf("remote" to index.toLong()),
                ),
            )
        }
    }
}
