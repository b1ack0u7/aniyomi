package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.AliasEdition
import aniyomi.domain.sync.causal.AliasItem
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.ResetProgress
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.SnapshotPhase
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SnapshotCausalStateRegressionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `durable cut and reopen preserve alias identities reset cycle conflicting candidates and anime season cycle`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val fixture = SyncSqliteFixture(stack)
        val repo = fixture.repository()
        val keys = fixture.prepare(repo)
        val renamedEdition = keys.edition.copy(url = "/renamed-title")
        val renamedItem = keys.item.copy(url = "/renamed-child")
        repo.author(
            AliasEdition(keys.edition, renamedEdition, "verified-edition-redirect"),
            operationId = "alias-edition",
        )
        repo.author(AliasItem(keys.item, renamedItem, "verified-item-redirect"), operationId = "alias-item")
        val canonicalEdition = repo.state().editionAliases[keys.edition.id] ?: keys.edition.id
        val canonicalItem = repo.state().itemAliases[keys.item.id] ?: keys.item.id
        val oldCycle = repo.state().itemCycles.getValue(canonicalItem)
        val reset = repo.author(ResetProgress(keys.edition.id, keys.item.id, oldCycle), operationId = "snapshot-reset")
        val newCycle = repo.state().itemCycles.getValue(canonicalItem)
        (newCycle != oldCycle) shouldBe true
        fun position(value: Long): Position = if (stack == Stack.MANGA) {
            Position.Pages(value)
        } else {
            Position.Milliseconds(value)
        }
        val advance = repo.author(
            Advance(
                keys.edition.id,
                keys.item.id,
                newCycle,
                position(10),
                ProgressCycles.forwardBranch(newCycle),
            ),
            operationId = "after-reset-forward",
        )
        val seasons = if (stack == Stack.ANIME) {
            listOf("/season-a", "/season-b").mapIndexed { index, url ->
                val (title, _) = fixture.seed(url, "/season-child-$index")
                EditionKey("collection", stack, 1, url).also {
                    repo.bindEdition(it, title)
                    repo.author(DeclareEdition(it, "Season $index", "Source"), operationId = "declare-season-$index")
                }
            }
        } else {
            emptyList()
        }
        val left = SimulatedReplica("collection", stack, "epoch", "left")
        val right = SimulatedReplica("collection", stack, "epoch", "right")
        repo.outbox().forEach {
            left.receive(it)
            right.receive(it)
        }
        val repositionId = "right-${stack.name.lowercase()}-2"
        val incoming = listOf(
            left.author(SetFavorite(keys.edition.id, true)),
            right.author(SetFavorite(keys.edition.id, false)),
            left.author(
                Advance(
                    keys.edition.id,
                    keys.item.id,
                    newCycle,
                    position(30),
                    ProgressCycles.forwardBranch(newCycle),
                ),
                setOf(advance.operation.operationId),
            ),
            right.author(
                Reposition(keys.edition.id, keys.item.id, newCycle, position(3), repositionId),
                setOf(advance.operation.operationId),
            ),
        ).toMutableList()
        if (stack == Stack.ANIME) {
            incoming += left.author(SetSeasonParent(seasons[0].id, seasons[1].id, "1"))
            incoming += right.author(SetSeasonParent(seasons[1].id, seasons[0].id, "2"))
        }
        incoming.forEach { repo.receive(it.bytes()) }
        val before = repo.state()
        before.rejected shouldBe emptyMap()
        before.pendingOperationIds shouldBe emptySet()
        (reset.operation.operationId in before.appliedOperationIds) shouldBe true
        before.itemCycles.getValue(canonicalItem) shouldBe newCycle
        before.editionAliases.getValue(keys.edition.id) shouldBe before.editionAliases.getValue(renamedEdition.id)
        (before.itemAliases[keys.item.id] ?: keys.item.id) shouldBe
            (before.itemAliases[renamedItem.id] ?: renamedItem.id)
        before.registers.getValue(FieldRef(Field.FAVORITE, canonicalEdition)).candidates.size shouldBe 2
        before.registers.getValue(FieldRef(Field.POSITION, canonicalEdition, canonicalItem, cycle = newCycle))
            .candidates.size shouldBe 2
        if (stack == Stack.ANIME) {
            before.organization.seasonCycles shouldBe setOf(setOf(seasons[0].id, seasons[1].id))
            fixture.scalar("SELECT count(*) FROM sync_season_projection WHERE projection_status='cycle'") shouldBe "2"
        }
        val wire = repo.outbox().map { it.bytes().toList() }
        val receipts = fixture.scalar(EVENT_RECEIPTS)
        val checkpoints = repo.checkpoints()
        val job = repo.prepareSnapshot { true }
        var phase = job.phase
        repeat(512) {
            if (phase != SnapshotPhase.VERIFIED) phase = repo.resumeSnapshot(job.snapshotId) { true }.phase
        }
        phase shouldBe SnapshotPhase.VERIFIED
        val preview = repo.previewSnapshot(job.snapshotId) { true }
        (preview.conflictIds.size >= 2) shouldBe true
        repo.activateSnapshot(preview) { true }.activationCheckpoint shouldBe checkpoints
        repo.state() shouldBe before
        repo.outbox().map { it.bytes().toList() } shouldBe wire
        fixture.scalar(EVENT_RECEIPTS) shouldBe receipts
        val directory = fixture.directory
        fixture.closeConnection()
        SyncSqliteFixture(stack, directory, create = false).use { reopened ->
            val fresh = reopened.repository()
            fresh.state() shouldBe before
            fresh.outbox().map { it.bytes().toList() } shouldBe wire
            fresh.checkpoints() shouldBe checkpoints
            fresh.snapshots().single().activationCheckpoint shouldBe checkpoints
            reopened.scalar(EVENT_RECEIPTS) shouldBe receipts
            reopened.scalar("PRAGMA integrity_check") shouldBe "ok"
            if (stack == Stack.ANIME) {
                reopened.scalar("SELECT count(*) FROM sync_season_projection WHERE projection_status='cycle'")
                    .shouldBe("2")
            }
        }
    }

    companion object {
        private const val EVENT_RECEIPTS = "SELECT group_concat(receipt, ';') FROM (SELECT operation_id || ':' || " +
            "original_hash || ':' || hex(projection_bytes) || ':' || status AS receipt FROM sync_event " +
            "ORDER BY operation_id)"
    }
}
