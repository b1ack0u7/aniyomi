package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class HistoryOwnershipTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `persisted overlap of current and retired epoch cannot report a successful local deletion`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val current = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(current)
                    current.author(keys.activity("current-owner-history"), operationId = "current-history")
                    current.author(keys.advance(61), operationId = "current-progress")
                    val title = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                    val child = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.itemTable}")).toLong()
                    val targets = listOf(title to child, title to null, null to null)
                    val before = targets.map { (edition, item) -> current.previewHistoryClear(edition, item) { true } }
                    val mainScope = fixture.scopeRowId("collection", "epoch")
                    val retiredScope = fixture.scopeRowId("collection", "retired-epoch")
                    fixture.execute(
                        "INSERT INTO sync_binding " +
                            "SELECT $retiredScope,entity_kind,stable_id,local_id,source_id," +
                            "parent_stable_id,url_fingerprint FROM sync_binding " +
                            "WHERE scope_rowid=$mainScope",
                    )
                    for ((index, target) in targets.withIndex()) {
                        runCatching {
                            current.previewHistoryClear(target.first, target.second) { true }
                        }.isFailure shouldBe true
                        runCatching {
                            current.clearHistory(before[index], "must-not-confirm-$index") { true }
                        }.isFailure shouldBe true
                    }
                    fixture.scalar(
                        "SELECT count(*) FROM sync_event WHERE operation_id LIKE 'must-not-confirm-%'",
                    ) shouldBe "0"
                    fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                    fixture.scalar("SELECT ${fixture.progressColumn} FROM ${fixture.itemTable}") shouldBe "61"
                    current.state().history.eligibleActivities.keys shouldBe setOf("current-owner-history")
                }
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `full deletion rejects foreign visible history while a narrow own title clear preserves it`(stack: Stack) =
        runBlocking<Unit> {
            ControlledPrivacyAuthority().use { authority ->
                SyncSqliteFixture(stack).use { fixture ->
                    val current = fixture.controlledRepository(authority)
                    val keys = fixture.prepare(current)
                    current.author(keys.activity("own-current-history"), operationId = "own-record")
                    val ownTitle = requireNotNull(fixture.scalar("SELECT id FROM ${fixture.titleTable}")).toLong()
                    val before = current.previewHistoryClear(null, null) { true }
                    val (foreignTitle, foreignChild) = fixture.seed("/foreign-title", "/foreign-child")
                    val foreignScope = SyncScope("foreign-collection", "foreign-epoch", "foreign-device")
                    val foreign: SyncPersistence = if (stack == Stack.MANGA) {
                        MangaSyncRepository(requireNotNull(fixture.mangaHandler), foreignScope)
                    } else {
                        AnimeSyncRepository(requireNotNull(fixture.animeHandler), foreignScope)
                    }
                    val edition = EditionKey(foreignScope.collectionId, stack, 1, "/foreign-title")
                    val item = ItemKey(edition.id, "/foreign-child")
                    foreign.bindEdition(edition, foreignTitle)
                    foreign.bindItem(item, foreignChild)
                    foreign.author(DeclareEdition(edition, "Foreign legitimate title", "Source"))
                    foreign.author(DeclareItem(item, "Foreign legitimate child"))
                    val root = ProgressCycles.editionRoot(foreignScope.collectionId, stack, edition.id)
                    foreign.author(
                        PrivacyKeys(stack, edition, item).activity("foreign-history").copy(
                            cycle = CycleRef(root, ProgressCycles.itemRoot(root, item.id)),
                        ),
                        operationId = "foreign-record",
                    )
                    runCatching { current.previewHistoryClear(null, null) { true } }.isFailure shouldBe true
                    runCatching {
                        current.clearHistory(before, "must-not-clear-foreign-stack") { true }
                    }.isFailure shouldBe true
                    fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "2"
                    val narrow = current.previewHistoryClear(ownTitle, null) { true }
                    current.clearHistory(narrow, "own-title-only") { true }
                    fixture.scalar("SELECT count(*) FROM ${fixture.historyTable}") shouldBe "1"
                    current.state().history.eligibleActivities shouldBe emptyMap()
                    foreign.state().history.eligibleActivities.keys shouldBe setOf("foreign-history")
                    fixture.scalar(
                        "SELECT count(*) FROM sync_event WHERE operation_id='must-not-clear-foreign-stack'",
                    ) shouldBe "0"
                }
            }
        }
}
