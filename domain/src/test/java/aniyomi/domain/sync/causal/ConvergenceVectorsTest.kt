package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ConvergenceVectorsTest {
    private class Vector(val stack: Stack) {
        val edition = EditionKey("collection", stack, 123, "/title")
        val child = ItemKey(edition.id, "/child")
        val root = ProgressCycles.editionRoot("collection", stack, edition.id)
        val cycle = CycleRef(root, ProgressCycles.itemRoot(root, child.id))
        val operations = mutableListOf<Operation>()
        private val editionKeys = mutableMapOf(edition.id to edition)
        private val itemKeys = mutableMapOf(child.id to child)

        fun add(
            id: String,
            payload: Payload,
            basis: Set<String> = emptySet(),
            seen: Set<String> = basis,
        ): Operation {
            val editionTarget = when (payload) {
                is DeclareItem -> payload.key.editionId
                is SetFavorite -> payload.editionId
                is Advance -> payload.editionId
                is Reposition -> payload.editionId
                is SetCompletion -> payload.editionId
                is SetBookmark -> payload.editionId
                is SetFiller -> payload.editionId
                is SelectContinue -> payload.editionId
                is ResetProgress -> payload.editionId
                is SetMembership -> payload.editionId
                is SetMemberships -> payload.editionId
                is SetSeasonParent -> payload.editionId
                is SetSeasonOrder -> payload.parentId
                is RecordActivity -> payload.item.editionId
                is ClearHistory -> payload.scope.editionId
                is ResolveConflict -> payload.field.editionId
                else -> null
            }
            if (editionTarget != null &&
                operations.none {
                    (it.payload as? DeclareEdition)?.key?.id == editionTarget
                }
            ) {
                val key = editionKeys.getValue(editionTarget)
                add("edition-proof-${editionKeys.keys.indexOf(key.id)}", DeclareEdition(key, "Title", "Source"))
            }
            val target = when (payload) {
                is Advance -> payload.editionId to payload.itemId
                is Reposition -> payload.editionId to payload.itemId
                is SetCompletion -> payload.editionId to payload.itemId
                is SetBookmark -> payload.editionId to payload.itemId
                is SetFiller -> payload.editionId to payload.itemId
                is SelectContinue -> payload.editionId to payload.itemId
                is ResetProgress -> payload.itemId?.let { payload.editionId to it }
                is ResolveConflict -> payload.field.itemId?.let { payload.field.editionId to it }
                else -> null
            }
            if (target != null) {
                val key = itemKeys.getValue(target.second)
                require(key.editionId == target.first)
                if (operations.none { (it.payload as? DeclareItem)?.key == key }) {
                    add("proof-${itemKeys.keys.indexOf(key.id)}", DeclareItem(key, "Child"))
                }
            }
            val context = seen.flatMap { reference ->
                val previous = operations.single { it.operationId == reference }
                previous.context.toList() + (previous.deviceId to previous.sequence)
            }.groupBy({ it.first }, { it.second }).mapValues { it.value.max() }
            if (payload is DeclareEdition) editionKeys[payload.key.id] = payload.key
            if (payload is DeclareItem) itemKeys[payload.key.id] = payload.key
            return Operation("collection", stack, "epoch", id, 1, id, payload, context, basis)
                .also(operations::add)
        }

        fun position(value: Long): Position = when (stack) {
            Stack.MANGA -> Position.Pages(value)
            Stack.ANIME -> Position.Milliseconds(value * 60000)
        }

        fun advance(
            id: String,
            value: Long,
            basis: Set<String> = emptySet(),
            seen: Set<String> = basis,
            branch: String = ProgressCycles.forwardBranch(cycle),
            item: ItemKey = child,
            at: CycleRef = cycle,
        ): Operation {
            itemKeys[item.id] = item
            return add(id, Advance(edition.id, item.id, at, position(value), branch), basis, seen)
        }

        fun back(id: String, value: Long, basis: Set<String> = emptySet()) =
            add(id, Reposition(edition.id, child.id, cycle, position(value), id), basis)

        fun field(kind: Field = Field.POSITION, at: CycleRef = cycle) =
            FieldRef(kind, edition.id, child.id, cycle = at)

        fun activity(id: String, utc: Long, barriers: Set<String> = emptySet()) = RecordActivity(
            id,
            child,
            cycle,
            utc,
            0,
            barriers,
            "Title",
            "Child",
        )

        fun verify(expected: (SyncState) -> Unit) {
            val stored = operations.map(StoredOperation::create)
            DeliverySchedules.permutations(stored).forEachIndexed { scheduleIndex, delivery ->
                val phone = SimulatedReplica("collection", stack, "epoch", "phone")
                val tablet = SimulatedReplica("collection", stack, "epoch", "tablet")
                delivery.forEach(phone::receive)
                delivery.reversed().forEach(tablet::receive)
                phone.state.rejected shouldBe emptyMap()
                tablet.state.rejected shouldBe emptyMap()
                phone.state.pendingOperationIds shouldBe emptySet()
                tablet.state.pendingOperationIds shouldBe emptySet()
                phone.state.normalized() shouldBe tablet.state.normalized()
                check(scheduleIndex < DeliverySchedules.seeds.size + 2)
                expected(phone.state)
                expected(tablet.state)
            }
        }
    }

    private fun both(test: Vector.() -> Unit) = Stack.entries.forEach { Vector(it).test() }

    @Test
    fun `V01 exact edition declarations consolidate independent identities in both stacks`() = both {
        add("phone-declare", DeclareEdition(edition, "Title", "Source"))
        add("tablet-declare", DeclareEdition(edition, "Title", "Source"))
        verify { state ->
            state.editions.keys shouldBe setOf(edition.id)
            state.editions.getValue(edition.id).single().provenance shouldBe setOf("phone-declare", "tablet-declare")
        }
    }

    @Test
    fun `V02 equal child URLs under distinct editions never cross progress or history`() = both {
        val otherEdition = edition.copy(sourceId = 456)
        val otherChild = ItemKey(otherEdition.id, child.url)
        val otherRoot = ProgressCycles.editionRoot("collection", stack, otherEdition.id)
        val otherCycle = CycleRef(otherRoot, ProgressCycles.itemRoot(otherRoot, otherChild.id))
        add("other-edition", DeclareEdition(otherEdition, "Other", "Other Source"))
        add("item-one", DeclareItem(child, "First"))
        add("item-two", DeclareItem(otherChild, "Second"))
        advance("first-progress", 4)
        add(
            "second-progress",
            Advance(
                otherEdition.id,
                otherChild.id,
                otherCycle,
                position(8),
                ProgressCycles.forwardBranch(otherCycle),
            ),
        )
        add("first-history", activity("activity-one", 1))
        add(
            "second-history",
            RecordActivity("activity-two", otherChild, otherCycle, 2, 0, emptySet(), "Other", "Second"),
        )
        verify { state ->
            state.items.keys shouldBe setOf(child.id, otherChild.id)
            state.registers.getValue(field()).value shouldBe
                Value.PositionValue(position(4), ProgressCycles.forwardBranch(cycle))
            state.registers.getValue(
                FieldRef(Field.POSITION, otherEdition.id, otherChild.id, cycle = otherCycle),
            ).value shouldBe
                Value.PositionValue(position(8), ProgressCycles.forwardBranch(otherCycle))
            state.history.eligibleActivities.keys shouldBe setOf("activity-one", "activity-two")
        }
    }

    @Test
    fun `V03 compatible advances choose maximum and retain both actions`() = both {
        advance("a", 34)
        advance("b", 49)
        verify { state ->
            state.registers.getValue(field()).value shouldBe
                Value.PositionValue(position(49), ProgressCycles.forwardBranch(cycle))
            state.registers.getValue(field()).provenance shouldBe setOf("a", "b")
            state.blockedEditions shouldBe emptySet()
        }
    }

    @Test
    fun `V04 advance and explicit rewind converge to blocked conflict`() = both {
        advance("forward", 18)
        back("rewind", 5)
        verify { state ->
            state.registers.getValue(field()).candidates.map { it.value }.toSet() shouldBe setOf(
                Value.PositionValue(position(18), ProgressCycles.forwardBranch(cycle)),
                Value.PositionValue(position(5), "rewind"),
            )
            state.blockedEditions shouldBe setOf(edition.id)
        }
    }

    @Test
    fun `V05 checkpoint inherits rewind intention rather than joining compatible maximum`() = both {
        back("rewind", 5)
        advance("checkpoint", 6, setOf("rewind"), branch = "rewind")
        advance("forward", 18)
        verify { state ->
            state.registers.getValue(field()).provenance shouldBe setOf("checkpoint", "forward")
            state.registers.getValue(field()).candidates.size shouldBe 2
            state.blockedEditions shouldBe setOf(edition.id)
        }
    }

    @Test
    fun `V06 observed rewind replaces old advance`() = both {
        advance("forward", 49)
        back("rewind", 11, setOf("forward"))
        verify { state ->
            state.registers.getValue(field()).value shouldBe Value.PositionValue(position(11), "rewind")
            state.registers.getValue(field()).provenance shouldBe setOf("rewind")
            state.blockedEditions shouldBe emptySet()
        }
    }

    @Test
    fun `V07 separate children preserve positions and require continuation choice`() = both {
        val second = ItemKey(edition.id, "/second")
        val secondCycle = CycleRef(root, ProgressCycles.itemRoot(root, second.id))
        advance("first", 8)
        advance("second", 2, item = second, at = secondCycle, branch = ProgressCycles.forwardBranch(secondCycle))
        verify { state ->
            state.registers.keys.count { it.kind == Field.POSITION } shouldBe 2
            state.registers.getValue(FieldRef(Field.CONTINUE, edition.id, cycle = CycleRef(root, "continue")))
                .candidates.map { it.value }.toSet() shouldBe setOf(
                Value.NullableIdValue(child.id),
                Value.NullableIdValue(second.id),
            )
            state.blockedEditions shouldBe setOf(edition.id)
        }
    }

    @Test
    fun `V08 automatic completion never beats concurrent manual unmark`() = both {
        add("automatic", SetCompletion(edition.id, child.id, cycle, true, false))
        add("manual", SetCompletion(edition.id, child.id, cycle, false, true))
        verify { state ->
            state.registers.getValue(field(Field.COMPLETION)).candidates.map { it.value }.toSet() shouldBe
                setOf(Value.BooleanValue(true), Value.BooleanValue(false))
            state.blockedEditions shouldBe setOf(edition.id)
        }
    }

    @Test
    fun `V09 opposing bookmarks do not erase independent anime filler override`() = both {
        add("mark", SetBookmark(edition.id, child.id, true))
        add("unmark", SetBookmark(edition.id, child.id, false))
        val fillerChild = ItemKey(edition.id, "/other-child")
        if (stack == Stack.ANIME) {
            add("filler-proof", DeclareItem(fillerChild, "Other"))
            add("filler", SetFiller(edition.id, fillerChild.id, true))
        }
        verify { state ->
            state.registers.getValue(FieldRef(Field.BOOKMARK, edition.id, child.id)).candidates.size shouldBe 2
            if (stack == Stack.ANIME) {
                state.registers.getValue(FieldRef(Field.FILLER, edition.id, fillerChild.id)).value shouldBe
                    Value.BooleanValue(true)
            }
        }
    }

    @Test
    fun `V10 offline resolution remains present against previously unseen action`() = both {
        advance("forward", 18)
        back("rewind", 5)
        val conflict = SyncReducer.reduce(operations).registers.getValue(field()).conflictId!!
        add(
            "choice",
            ResolveConflict(field(), conflict, Value.PositionValue(position(5), "rewind")),
            setOf("forward", "rewind"),
        )
        advance("unseen", 20)
        verify { state ->
            state.registers.getValue(field()).provenance shouldBe setOf("choice", "unseen")
            state.registers.getValue(field()).candidates.size shouldBe 2
            state.blockedEditions shouldBe setOf(edition.id)
        }
    }

    @Test
    fun `V11 equal concurrent resolutions consolidate and a different choice conflicts`() = both {
        advance("forward", 18)
        back("rewind", 5)
        val conflict = SyncReducer.reduce(operations).registers.getValue(field()).conflictId!!
        val choice = ResolveConflict(field(), conflict, Value.PositionValue(position(5), "rewind"))
        add("choice-one", choice, setOf("forward", "rewind"))
        add("choice-two", choice, setOf("forward", "rewind"))
        verify { state ->
            state.registers.getValue(field()).candidates.size shouldBe 1
            state.registers.getValue(field()).provenance shouldBe setOf("choice-one", "choice-two")
        }
        add(
            "choice-three",
            ResolveConflict(
                field(),
                conflict,
                Value.PositionValue(position(18), ProgressCycles.forwardBranch(cycle)),
            ),
            setOf("forward", "rewind"),
        )
        verify { state ->
            state.registers.getValue(field()).candidates.size shouldBe 2
            state.registers.getValue(field()).provenance shouldBe setOf("choice-one", "choice-two", "choice-three")
        }
    }

    @Test
    fun `V12 reset retires old progress while preserving eligible old history`() = both {
        advance("old", 49)
        add("history", activity("activity", 1))
        add("reset", ResetProgress(edition.id, base = cycle))
        advance("late", 99)
        val successor = ProgressCycles.editionSuccessor("collection", stack, edition.id, root)
        val next = CycleRef(successor, ProgressCycles.itemRoot(successor, child.id))
        verify { state ->
            state.itemCycles.getValue(child.id) shouldBe next
            state.registers.getValue(field(at = next)).value shouldBe
                Value.PositionValue(position(0), ProgressCycles.forwardBranch(next))
            state.history.eligibleActivities.keys shouldBe setOf("activity")
            state.registers.keys.any { it.cycle == cycle } shouldBe false
        }
    }

    @Test
    fun `V13 late equivalent reset does not zero successor progress`() = both {
        add("reset-one", ResetProgress(edition.id, base = cycle))
        val successor = ProgressCycles.editionSuccessor("collection", stack, edition.id, root)
        val next = CycleRef(successor, ProgressCycles.itemRoot(successor, child.id))
        advance("new", 4, seen = setOf("reset-one"), at = next, branch = ProgressCycles.forwardBranch(next))
        add("reset-two", ResetProgress(edition.id, base = cycle))
        verify { state ->
            state.itemCycles.getValue(child.id) shouldBe next
            state.registers.getValue(field(at = next)).value shouldBe
                Value.PositionValue(position(4), ProgressCycles.forwardBranch(next))
            state.registers.getValue(field(at = next)).provenance shouldBe setOf("new")
        }
    }

    @Test
    fun `V14 observed nested reset creates a distinct second successor`() = both {
        advance("old", 49)
        add("reset-one", ResetProgress(edition.id, base = cycle))
        val first = ProgressCycles.editionSuccessor("collection", stack, edition.id, root)
        val next = CycleRef(first, ProgressCycles.itemRoot(first, child.id))
        add("reset-two", ResetProgress(edition.id, base = next), seen = setOf("reset-one"))
        val second = ProgressCycles.editionSuccessor("collection", stack, edition.id, first)
        verify { state ->
            state.editionCycles.getValue(edition.id) shouldBe second
            state.itemCycles.getValue(child.id).editionCycleId shouldBe second
            state.blockedEditions shouldBe emptySet()
        }
    }

    @Test
    fun `V15 removing favorite does not suppress progress or eligible history`() = both {
        add("remove", SetFavorite(edition.id, false))
        advance("read", 8)
        add("history", activity("activity", 1))
        verify { state ->
            state.registers.getValue(FieldRef(Field.FAVORITE, edition.id)).value shouldBe Value.BooleanValue(false)
            state.registers.getValue(field()).value shouldBe
                Value.PositionValue(position(8), ProgressCycles.forwardBranch(cycle))
            state.history.eligibleActivities.keys shouldBe setOf("activity")
        }
    }

    @Test
    fun `V16 concurrent explicit favorite add and removal retain both intentions`() = both {
        add("remove", SetFavorite(edition.id, false))
        add("favorite", SetFavorite(edition.id, true))
        verify { state ->
            state.registers.getValue(FieldRef(Field.FAVORITE, edition.id)).candidates.map { it.value }.toSet() shouldBe
                setOf(Value.BooleanValue(true), Value.BooleanValue(false))
        }
    }

    @Test
    fun `V17 explicit empty memberships propagate after removing last category`() = both {
        add("create", CreateCategory("category", "Pending"))
        add("member", SetMembership(edition.id, "category", true), seen = setOf("create"))
        add("empty", SetMemberships(edition.id, emptySet()), basis = setOf("member"))
        verify { state ->
            state.organization.memberships(edition.id) shouldBe emptySet()
            state.organization.registers.getValue(FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "category"))
                .value shouldBe Value.BooleanValue(false)
        }
    }

    @Test
    fun `V18 identical category names require association and later rename retains identity`() = both {
        add("create-one", CreateCategory("category-a", "Pending"))
        add("create-two", CreateCategory("category-b", "Pending"))
        verify { state ->
            state.organization.aliases shouldBe emptyMap()
            state.organization.registers.keys.count { it.kind == Field.CATEGORY_NAME } shouldBe 2
        }
        add(
            "associate",
            AssociateCategories(setOf("category-a", "category-b"), setOf("create-one", "create-two")),
            setOf("create-one", "create-two"),
        )
        add(
            "rename",
            EditCategory("category-b", "Reading"),
            setOf("create-one", "create-two"),
            setOf("create-one", "create-two", "associate"),
        )
        verify { state ->
            state.organization.aliases.values.toSet() shouldBe setOf("category-a")
            state.organization.registers.getValue(FieldRef(Field.CATEGORY_NAME, categoryId = "category-a"))
                .value shouldBe Value.TextValue("Reading")
        }
    }

    @Test
    fun `V19 rename and membership combine but concurrent delete remains a conflict`() = both {
        add("create", CreateCategory("category", "Pending"))
        add("rename", EditCategory("category", "Reading"), setOf("create"))
        add("member", SetMembership(edition.id, "category", true), seen = setOf("create"))
        verify { state ->
            state.organization.memberships(edition.id) shouldBe setOf("category")
            state.organization.registers.getValue(FieldRef(Field.CATEGORY_NAME, categoryId = "category"))
                .value shouldBe Value.TextValue("Reading")
            state.organization.categoryConflicts shouldBe emptyMap()
        }
        add("delete", DeleteCategory("category"), setOf("create"))
        verify { state ->
            state.organization.categoryConflicts.keys shouldBe setOf("category")
            state.organization.categoryDeleted("category") shouldBe false
            state.organization.memberships(edition.id) shouldBe setOf("category")
        }
    }

    @Test
    fun `V20 concurrent anime parent cycle retains relations and withholds invalid topology`() {
        Vector(Stack.ANIME).apply {
            val parent = edition.copy(url = "/parent")
            add("parent-descriptor", DeclareEdition(parent, "Parent", "Source"))
            add("parent-a", SetSeasonParent(edition.id, parent.id, "1"))
            add("parent-b", SetSeasonParent(parent.id, edition.id, "2"))
            verify { state ->
                state.organization.seasonCycles shouldBe setOf(setOf(edition.id, parent.id))
                state.organization.effectiveSeasonParents shouldBe emptyMap()
                state.organization.registers.keys.count { it.kind == Field.SEASON_PARENT } shouldBe 2
            }
        }
    }

    @Test
    fun `V21 history barrier excludes unknown offline activity even with later UTC`() = both {
        add("clear", ClearHistory(HistoryScope()))
        add("offline", activity("activity", Long.MAX_VALUE))
        advance("progress", 8)
        verify { state ->
            state.history.eligibleActivities shouldBe emptyMap()
            state.history.suppressedOperationIds shouldBe setOf("offline")
            state.registers.getValue(field()).value shouldBe
                Value.PositionValue(position(8), ProgressCycles.forwardBranch(cycle))
        }
    }

    @Test
    fun `V22 activity knowing only one concurrent history barrier stays excluded`() = both {
        add("clear-one", ClearHistory(HistoryScope()))
        add("clear-two", ClearHistory(HistoryScope(edition.id)))
        add("partial", activity("partial-activity", 3, setOf("clear-one")), seen = setOf("clear-one"))
        verify { state ->
            state.history.eligibleActivities shouldBe emptyMap()
            state.history.barriers.keys shouldBe setOf("clear-one", "clear-two")
            state.history.suppressedOperationIds shouldBe setOf("partial")
        }
    }

    @Test
    fun `V23 new activity after all history barriers is eligible without reviving old session`() = both {
        add("old", activity("old-activity", 9))
        add("clear", ClearHistory(HistoryScope()))
        add("new", activity("new-activity", 1, setOf("clear")), seen = setOf("clear"))
        verify { state ->
            state.history.eligibleActivities.keys shouldBe setOf("new-activity")
            state.history.eligibleActivities.getValue("new-activity").occurredAtUtcMs shouldBe 1
            state.history.suppressedOperationIds shouldBe setOf("old")
        }
    }
}
