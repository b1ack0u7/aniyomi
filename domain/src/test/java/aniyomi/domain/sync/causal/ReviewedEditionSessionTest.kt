package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ReviewedEditionSessionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `successive title chunks preserve replay projections and exact global checkpoints`(stack: Stack) {
        val fixture = Fixture(stack)
        val operations = buildList {
            add(fixture.operation(DeclareEdition(fixture.edition, "Title", "Source")))
            repeat(129) { index ->
                add(fixture.operation(DeclareItem(ItemKey(fixture.edition.id, "/item-$index"), "Item $index")))
            }
            repeat(129) { index ->
                val child = ItemKey(fixture.edition.id, "/item-$index")
                val cycle = fixture.cycle(child)
                add(fixture.operation(fixture.decision("completion-$index", Field.COMPLETION, child, cycle)))
                add(fixture.operation(fixture.decision("bookmark-$index", Field.BOOKMARK, child)))
                add(
                    fixture.operation(
                        ImportDecision(
                            fixture.source,
                            "position-$index",
                            emptySet(),
                            FieldRef(Field.POSITION, fixture.edition.id, child.id, cycle = cycle),
                            Value.PositionValue(
                                fixture.position(index),
                                ProgressCycles.importBranch(fixture.source, "position-$index"),
                            ),
                        ),
                    ),
                )
                if (index < 3) {
                    add(
                        fixture.operation(
                            ImportDecision(
                                fixture.source,
                                "continue-$index",
                                emptySet(),
                                FieldRef(
                                    Field.CONTINUE,
                                    fixture.edition.id,
                                    cycle = CycleRef(cycle.editionCycleId, "continue"),
                                ),
                                Value.NullableIdValue(child.id),
                            ),
                        ),
                    )
                }
            }
        }
        val session = requireNotNull(
            SyncReducer.reviewedEditionSession(fixture.edition.id, emptyList(), fixture.initialCheckpoint),
        )
        val applied = mutableListOf<Operation>()
        var checkpoint = fixture.initialCheckpoint
        operations.chunked(128).forEach { chunk ->
            session.append(chunk, checkpoint) shouldBe true
            val expected = SyncReducer.projectReviewedEdition(fixture.edition.id, applied, chunk, checkpoint)
            val projected = requireNotNull(session.project())
            projected shouldBe expected
            (session.project() === projected) shouldBe true
            applied += chunk
            checkpoint = checkpoint + ("phone" to chunk.last().sequence)
        }
        val projected = requireNotNull(session.project())
        val expected = SyncReducer.reduceByReplay(operations)
        projected shouldBe expected.copy(
            history = expected.history.copy(
                importDecisions = emptyMap(),
                importDecisionHashes = emptyMap(),
            ),
        )
        projected.registers.filterKeys { it.kind == Field.CONTINUE }.values.single().candidates.size shouldBe 3
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `invalid additions poison the session without borrowing a different checkpoint or scope`(stack: Stack) {
        val fixture = Fixture(stack, remoteCheckpoint = true)
        val title = fixture.operation(DeclareEdition(fixture.edition, "Title", "Source"))
        val child = ItemKey(fixture.edition.id, "/item")
        val item = fixture.operation(DeclareItem(child, "Item"))
        val bookmark = fixture.operation(SetBookmark(fixture.edition.id, child.id, true))
        val checkpoint = bookmark.context
        val invalid = listOf(
            bookmark.copy(context = checkpoint - "remote"),
            bookmark.copy(collectionId = "other"),
            bookmark.copy(dataEpoch = "other"),
            bookmark.copy(operationId = item.operationId),
            bookmark.copy(origin = Origin.INCOGNITO),
            bookmark.copy(payload = SetBookmark(fixture.edition.id, "unknown-item", true)),
            bookmark.copy(basis = setOf("unknown-basis")),
        )
        invalid.forEach { operation ->
            val session = requireNotNull(
                SyncReducer.reviewedEditionSession(fixture.edition.id, listOf(title, item), checkpoint),
            )
            session.append(listOf(operation), checkpoint) shouldBe false
            session.project() shouldBe null
            session.append(listOf(bookmark), checkpoint) shouldBe false
        }
        val stale = requireNotNull(
            SyncReducer.reviewedEditionSession(fixture.edition.id, listOf(title, item), checkpoint),
        )
        stale.append(listOf(bookmark), checkpoint + ("remote" to 8L)) shouldBe false
        stale.project() shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `history decision collisions are checked before another chunk can hide suppression`(stack: Stack) {
        val fixture = Fixture(stack)
        val title = fixture.operation(DeclareEdition(fixture.edition, "Title", "Source"))
        val child = ItemKey(fixture.edition.id, "/item")
        val item = fixture.operation(DeclareItem(child, "Item"))
        val history = fixture.operation(
            ImportDecision(
                fixture.source,
                "shared-decision",
                emptySet(),
                activity = RecordActivity("activity", child, fixture.cycle(child), 123, 0, emptySet(), "Title", "Item"),
            ),
        )
        val conflicting = fixture.operation(
            fixture.decision("shared-decision", Field.BOOKMARK, child),
        )
        val session = requireNotNull(
            SyncReducer.reviewedEditionSession(fixture.edition.id, listOf(title, item), history.context),
        )
        session.append(listOf(history), history.context) shouldBe true
        session.append(listOf(conflicting), conflicting.context) shouldBe false
        SyncReducer.projectReviewedEdition(
            fixture.edition.id,
            listOf(title, item, history),
            listOf(conflicting),
            conflicting.context,
        ) shouldBe null
        session.project() shouldBe null
    }

    private class Fixture(val stack: Stack, remoteCheckpoint: Boolean = false) {
        val edition = EditionKey("collection", stack, 1, "/title")
        val source = "f".repeat(64)
        val initialCheckpoint = if (remoteCheckpoint) mapOf("remote" to 7L) else emptyMap()
        private var sequence = 0L

        fun operation(payload: Payload): Operation {
            val checkpoint = initialCheckpoint + if (sequence == 0L) emptyMap() else mapOf("phone" to sequence)
            sequence++
            return Operation(
                "collection",
                stack,
                "epoch",
                "phone",
                sequence,
                "operation-$sequence",
                payload,
                checkpoint,
            )
        }

        fun cycle(child: ItemKey): CycleRef {
            val editionCycle = ProgressCycles.editionRoot("collection", stack, edition.id)
            return CycleRef(editionCycle, ProgressCycles.itemRoot(editionCycle, child.id))
        }

        fun position(value: Int): Position = when (stack) {
            Stack.MANGA -> Position.Pages(value.toLong())
            Stack.ANIME -> Position.Milliseconds(value.toLong())
        }

        fun decision(id: String, kind: Field, child: ItemKey, cycle: CycleRef? = null) = ImportDecision(
            source,
            id,
            emptySet(),
            FieldRef(kind, edition.id, child.id, cycle = cycle),
            Value.BooleanValue(false),
        )
    }
}
