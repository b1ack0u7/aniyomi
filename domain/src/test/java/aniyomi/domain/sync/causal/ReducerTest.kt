package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReducerTest {
    private class Fixture(val stack: Stack) {
        val editionKey = EditionKey("collection", stack, 42, "/title")
        val edition = editionKey.id
        val itemKey = ItemKey(edition, "/child")
        val item = itemKey.id
        val secondKey = ItemKey(edition, "/second")
        val secondItem = secondKey.id
        val root = ProgressCycles.editionRoot("collection", stack, edition)
        val cycle = CycleRef(root, ProgressCycles.itemRoot(root, item))
        val events = mutableListOf<Operation>()
        val fixtureOperationIds = setOf("fixture-edition", "fixture-child", "fixture-second")
        init {
            op("fixture-edition", DeclareEdition(editionKey, "Title", "Source"))
            op("fixture-child", DeclareItem(itemKey, "Child"))
            op("fixture-second", DeclareItem(secondKey, "Second child"))
        }
        fun op(id: String, payload: Payload, basis: Set<String> = emptySet(), seen: Set<String> = basis): Operation {
            val closure = seen.flatMap { known ->
                val previous = events.single { it.operationId == known }
                listOf(previous.deviceId to previous.sequence) + previous.context.toList()
            }.groupBy({ it.first }, { it.second }).mapValues { it.value.max() }
            return Operation("collection", stack, "epoch", id, 1, id, payload, closure, basis).also { events += it }
        }
        fun position(number: Long): Position = when (stack) {
            Stack.MANGA -> Position.Pages(number)
            Stack.ANIME -> Position.Milliseconds(number)
        }
        fun advance(
            id: String,
            number: Long,
            basis: Set<String> = emptySet(),
            seen: Set<String> = basis,
            branch: String = ProgressCycles.forwardBranch(cycle),
            cycleRef: CycleRef = cycle,
            child: String = item,
            continueBasis: Set<String> = emptySet(),
        ) = op(id, Advance(edition, child, cycleRef, position(number), branch, continueBasis), basis, seen)
        fun reposition(id: String, number: Long, basis: Set<String> = emptySet(), seen: Set<String> = basis) =
            op(id, Reposition(edition, item, cycle, position(number), id), basis, seen)
        fun state() = SyncReducer.reduce(events)
        fun field(kind: Field = Field.POSITION, cycleRef: CycleRef = cycle) =
            FieldRef(kind, edition, item, cycle = cycleRef)
        fun register(kind: Field = Field.POSITION) = state().registers.getValue(field(kind))
    }

    private fun both(block: Fixture.() -> Unit) = Stack.entries.forEach { Fixture(it).block() }

    @Test
    fun `compatible maximum retains provenance of all concurrent advances`() = both {
        advance("a", 34)
        advance("b", 49)
        register().value shouldBe Value.PositionValue(position(49), ProgressCycles.forwardBranch(cycle))
        register().provenance shouldBe setOf("a", "b")
        state().blockedEditions shouldBe emptySet()
        SyncReducer.reduce(events.reversed()) shouldBe state()
    }

    @Test
    fun `partial observation of a consolidated maximum cannot erase unseen source`() = both {
        advance("a", 49)
        advance("b", 49)
        reposition("c", 11, setOf("a"))
        register().provenance shouldBe setOf("b", "c")
        register().candidates.size shouldBe 2
        state().blockedEditions shouldBe setOf(edition)
    }

    @Test
    fun `equal boolean alternatives retain distinct actions for a partial later basis`() = both {
        op("a", SetFavorite(edition, false))
        op("b", SetFavorite(edition, false))
        op("c", SetFavorite(edition, true), setOf("a"))
        state().registers.getValue(FieldRef(Field.FAVORITE, edition)).candidates.size shouldBe 2
    }

    @Test
    fun `background transport knowledge does not enlarge the session intention basis`() = both {
        advance("a", 30)
        advance("b", 50)
        reposition("c", 12, setOf("a"), setOf("a", "b"))
        register().provenance shouldBe setOf("b", "c")
        register().candidates.size shouldBe 2
    }

    @Test
    fun `checkpoints after reposition preserve its incompatible branch`() = both {
        reposition("r", 5)
        advance("r1", 6, setOf("r"), branch = "r")
        advance("other", 18)
        register().provenance shouldBe setOf("r1", "other")
        register().candidates.size shouldBe 2
        state().rejected shouldBe emptyMap()
    }

    @Test
    fun `observed reposition replaces old maximum`() = both {
        advance("a", 49)
        reposition("r", 11, setOf("a"))
        register().value shouldBe Value.PositionValue(position(11), "r")
        register().provenance shouldBe setOf("r")
    }

    @Test
    fun `different children preserve positions and ask for continuation`() = both {
        advance("a", 8)
        val secondCycle = CycleRef(root, ProgressCycles.itemRoot(root, secondItem))
        advance("b", 2, child = secondItem, cycleRef = secondCycle, branch = ProgressCycles.forwardBranch(secondCycle))
        val continuation = FieldRef(Field.CONTINUE, edition, cycle = CycleRef(root, "continue"))
        state().registers.getValue(continuation).candidates.size shouldBe 2
        state().registers.filterKeys { it.kind == Field.POSITION }.size shouldBe 2
        op("pick", SelectContinue(edition, item, cycle), setOf("a", "b"))
        state().registers.getValue(continuation).value shouldBe Value.NullableIdValue(item)
    }

    @Test
    fun `automatic completed and manual uncompleted remain incompatible`() = both {
        op("auto", SetCompletion(edition, item, cycle, true, false))
        op("manual", SetCompletion(edition, item, cycle, false, true))
        register(Field.COMPLETION).candidates.size shouldBe 2
        state().blockedEditions shouldBe setOf(edition)
    }

    @Test
    fun `bookmark opposition and favorite removal are independent from reading`() = both {
        op("mark", SetBookmark(edition, item, true))
        op("unmark", SetBookmark(edition, item, false))
        op("remove", SetFavorite(edition, false))
        advance("read", 9)
        val bookmark = FieldRef(Field.BOOKMARK, edition, item)
        state().registers.getValue(bookmark).candidates.size shouldBe 2
        state().registers.getValue(FieldRef(Field.FAVORITE, edition)).value shouldBe Value.BooleanValue(false)
        if (stack == Stack.ANIME) {
            op("manual-filler", SetFiller(edition, item, false))
            op("catalogue-refresh", DeclareItem(itemKey, "Updated metadata", sourceFiller = true))
            val filler = state().registers.getValue(FieldRef(Field.FILLER, edition, item))
            filler.value shouldBe Value.BooleanValue(false)
            filler.provenance shouldBe setOf("manual-filler")
        }
    }

    @Test
    fun `offline resolution remains an alternative when an unseen branch arrives`() = both {
        advance("a", 18)
        reposition("r", 5)
        val conflict = register()
        op(
            "resolve",
            ResolveConflict(field(), conflict.conflictId!!, Value.PositionValue(position(5), "r")),
            setOf("a", "r"),
        )
        advance("unknown", 20)
        register().candidates.size shouldBe 2
        register().provenance shouldBe setOf("resolve", "unknown")
    }

    @Test
    fun `concurrent resolutions consolidate only equal choices`() = both {
        advance("a", 18)
        reposition("r", 5)
        val conflict = register()
        val chooseBack = ResolveConflict(field(), conflict.conflictId!!, Value.PositionValue(position(5), "r"))
        op("choice1", chooseBack, setOf("a", "r"))
        op("choice2", chooseBack, setOf("a", "r"))
        register().candidates.size shouldBe 1
        op(
            "choice3",
            ResolveConflict(
                field(),
                conflict.conflictId,
                Value.PositionValue(
                    position(18),
                    ProgressCycles.forwardBranch(cycle),
                ),
            ),
            setOf("a", "r"),
        )
        register().candidates.size shouldBe 2
    }

    @Test
    fun `reset excludes previous progress while a late equivalent reset preserves its successor`() = both {
        advance("old", 99)
        op("reset1", ResetProgress(edition, base = cycle))
        val title = ProgressCycles.editionSuccessor("collection", stack, edition, root)
        val next = CycleRef(title, ProgressCycles.itemRoot(title, item))
        advance("new", 4, seen = setOf("reset1"), cycleRef = next, branch = ProgressCycles.forwardBranch(next))
        op("reset2", ResetProgress(edition, base = cycle))
        advance("late", 150)
        val state = state()
        state.itemCycles.getValue(item) shouldBe next
        state.registers.getValue(field(cycleRef = next)).value shouldBe
            Value.PositionValue(position(4), ProgressCycles.forwardBranch(next))
        state.registers.keys.any { it.cycle == cycle } shouldBe false
        SyncReducer.reduce(events.reversed()) shouldBe state
    }

    @Test
    fun `nested resets make distinct generations and old child reset cannot affect current title`() = both {
        op("reset1", ResetProgress(edition, base = cycle))
        val title1 = ProgressCycles.editionSuccessor("collection", stack, edition, root)
        val next = CycleRef(title1, ProgressCycles.itemRoot(title1, item))
        op("reset2", ResetProgress(edition, base = next), seen = setOf("reset1"))
        op("old-child", ResetProgress(edition, item, cycle))
        state().editionCycles.getValue(edition) shouldBe
            ProgressCycles.editionSuccessor("collection", stack, edition, title1)
        state().rejected shouldBe emptyMap()
    }

    @Test
    fun `equivalent child resets preserve successor progress and unrelated child stays current`() = both {
        advance(
            "other",
            13,
            child = secondItem,
            cycleRef = CycleRef(root, ProgressCycles.itemRoot(root, secondItem)),
            branch = ProgressCycles.forwardBranch(CycleRef(root, ProgressCycles.itemRoot(root, secondItem))),
        )
        op("reset1", ResetProgress(edition, item, cycle))
        val next = CycleRef(root, ProgressCycles.itemSuccessor("collection", stack, edition, item, cycle))
        advance("new", 3, seen = setOf("reset1"), cycleRef = next, branch = ProgressCycles.forwardBranch(next))
        op("reset2", ResetProgress(edition, item, cycle))
        state().itemCycles.getValue(item) shouldBe next
        state().registers.getValue(field(cycleRef = next)).value shouldBe
            Value.PositionValue(position(3), ProgressCycles.forwardBranch(next))
        state().registers.keys.count { it.kind == Field.POSITION } shouldBe 2
    }

    @Test
    fun `invalid contexts and branches do not advance application prefixes`() = both {
        val invalid = Operation(
            "collection",
            stack,
            "epoch",
            "a",
            1,
            "a",
            SetFavorite(edition, true),
            context = mapOf("a" to 1),
        )
        SyncReducer.reduce(listOf(invalid)).rejected.keys shouldBe setOf("a")
        advance("bad", 2, branch = "invented")
        state().rejected.keys shouldBe setOf("bad")
        state().appliedOperationIds shouldBe fixtureOperationIds
    }

    @Test
    fun `a resolution cannot invent a choice or omit displayed provenance`() = both {
        advance("a", 18)
        reposition("r", 5)
        val conflict = register()
        op(
            "bad",
            ResolveConflict(field(), conflict.conflictId!!, Value.PositionValue(position(6), "r")),
            setOf("a", "r"),
        )
        state().rejected["bad"] shouldBe "invalid-conflict-choice"
        register().candidates.size shouldBe 2
    }

    @Test
    fun `an advance cannot encode intentional regression`() = both {
        advance("a", 50)
        advance("bad", 20, setOf("a"))
        state().rejected["bad"] shouldBe "advance-regression"
        register().value shouldBe Value.PositionValue(position(50), ProgressCycles.forwardBranch(cycle))
    }

    @Test
    fun `equal repositions retain every branch and divergent continuations conflict`() = both {
        reposition("r1", 5)
        reposition("r2", 5)
        register().candidates.size shouldBe 1
        register().candidates.single().intentBranches shouldBe setOf("r1", "r2")
        advance("after1", 6, setOf("r1"), branch = "r1")
        advance("after2", 7, setOf("r2"), branch = "r2")
        register().candidates.size shouldBe 2
        state().blockedEditions shouldBe setOf(edition)
    }

    @Test
    fun `an observed reset explicitly projects zero and incomplete for declared future children`() = both {
        op("reset", ResetProgress(edition, base = cycle))
        val key = ItemKey(edition, "/future")
        op("declare", DeclareItem(key, "Future"), seen = setOf("reset"))
        val current = state().itemCycles.getValue(key.id)
        val position = FieldRef(Field.POSITION, edition, key.id, cycle = current)
        val completion = FieldRef(Field.COMPLETION, edition, key.id, cycle = current)
        state().registers.getValue(position).value shouldBe
            Value.PositionValue(this.position(0), ProgressCycles.forwardBranch(current))
        state().registers.getValue(completion).value shouldBe Value.BooleanValue(false)
    }

    @Test
    fun `contexts must include causal ancestors and unrelated missing prefixes stay pending`() = both {
        val first = op("a", SetFavorite(edition, true))
        val second = op("b", SetFavorite(edition, false), setOf("a"))
        val invalid = Operation(
            "collection",
            stack,
            "epoch",
            "c",
            1,
            "c",
            SetFavorite(edition, true),
            context = mapOf(second.deviceId to 1),
        )
        val proofs = events.filter { it.operationId in fixtureOperationIds }
        SyncReducer.reduce(proofs + listOf(first, second, invalid)).rejected["c"] shouldBe "nonclosed-context"
        val pending = invalid.copy(operationId = "pending", deviceId = "pending", context = mapOf("absent" to 2))
        SyncReducer.reduce(proofs + listOf(first, second, pending)).pendingOperationIds shouldBe setOf("pending")
    }

    @Test
    fun `declared child cannot be written under another parent`() = both {
        val other = EditionKey("collection", stack, 42, "/other-parent")
        val key = ItemKey(edition, "/chapter")
        op("other", DeclareEdition(other, "Other", "Source"))
        op("declare", DeclareItem(key, "A child"))
        op("bad", SetBookmark(other.id, key.id, true), seen = setOf("declare"))
        state().rejected["bad"] shouldBe "wrong-item-parent"
    }

    @Test
    fun `proven edition aliases merge child cycles without losing metadata or progress`() = both {
        val key1 = EditionKey("collection", stack, 42, "/old")
        val key2 = EditionKey("collection", stack, 42, "/new")
        val child1 = ItemKey(key1.id, "/item")
        val child2 = ItemKey(key2.id, "/item")
        op("declare1", DeclareEdition(key1, "Old", "source"))
        op("declare2", DeclareEdition(key2, "New", "source"))
        op("child1", DeclareItem(child1, "Child1"))
        op("child2", DeclareItem(child2, "Child2"))
        fun write(id: String, key: EditionKey, child: ItemKey, number: Long) {
            val titleCycle = ProgressCycles.editionRoot("collection", stack, key.id)
            val itemCycle = CycleRef(titleCycle, ProgressCycles.itemRoot(titleCycle, child.id))
            op(
                id,
                Advance(key.id, child.id, itemCycle, position(number), ProgressCycles.forwardBranch(itemCycle)),
                seen = setOf("declare1", "declare2", "child1", "child2"),
            )
        }
        write("progress1", key1, child1, 5)
        write("progress2", key2, child2, 8)
        op("alias", AliasEdition(key1, key2, "confirmed-url-change"))
        val state = state()
        state.editions.size shouldBe 2
        state.editions.getValue(minOf(key1.id, key2.id)).size shouldBe 2
        state.items.size shouldBe 3
        state.registers.filterKeys { it.kind == Field.POSITION }.values.single().provenance shouldBe
            setOf("progress1", "progress2")
        state.registers.filterKeys { it.kind == Field.POSITION }.values.single().candidates.size shouldBe 1
        SyncReducer.reduce(events.reversed()) shouldBe state
    }

    @Test
    fun `a position resolution from an obsolete cycle cannot revive progress after reset`() = both {
        advance("a", 18)
        reposition("r", 5)
        val conflict = register()
        op(
            "resolve",
            ResolveConflict(field(), conflict.conflictId!!, Value.PositionValue(position(5), "r")),
            setOf("a", "r"),
        )
        op("reset", ResetProgress(edition, base = cycle))
        val state = state()
        state.registers.keys.any { it.cycle == cycle } shouldBe false
        state.blockedEditions shouldBe emptySet()
    }

    @Test
    fun `a basis from another field cannot claim observation for this field`() = both {
        op("favorite", SetFavorite(edition, true))
        op("bad", SetBookmark(edition, item, false), basis = setOf("favorite"))
        state().rejected["bad"] shouldBe "wrong-field-basis"
    }

    @Test
    fun `a causal cycle is invalid instead of a successful empty application`() = both {
        val a = Operation(
            "collection",
            stack,
            "epoch",
            "a",
            1,
            "a",
            SetFavorite(edition, true),
            context = mapOf("b" to 1),
        )
        val b = Operation(
            "collection",
            stack,
            "epoch",
            "b",
            1,
            "b",
            SetFavorite(edition, false),
            context = mapOf("a" to 1),
        )
        SyncReducer.reduce(listOf(a, b)).rejected shouldBe mapOf("a" to "causal-cycle", "b" to "causal-cycle")
    }

    @Test
    fun `unproven item references wait without acknowledging an application prefix`() = both {
        val absent = ItemKey(edition, "/not-yet-declared")
        val mutation = op("mutation", SetBookmark(edition, absent.id, true))
        val waiting = state()
        waiting.pendingOperationIds shouldBe setOf("mutation")
        waiting.appliedOperationIds shouldBe fixtureOperationIds
        waiting.rejected shouldBe emptyMap()
        op("proof", DeclareItem(absent, "Later proof"))
        state().pendingOperationIds shouldBe emptySet()
        state().appliedOperationIds shouldBe fixtureOperationIds + setOf("mutation", "proof")
        state().registers.getValue(FieldRef(Field.BOOKMARK, edition, absent.id)).value shouldBe Value.BooleanValue(true)
        SyncReducer.reduce(events.reversed()) shouldBe state()
        mutation.context shouldBe emptyMap()
    }

    @Test
    fun `a poisonous unproven mutation cannot reject its later legitimate identity declaration`() = both {
        val absent = ItemKey(edition, "/late-identity")
        val other = EditionKey("collection", stack, 42, "/wrong-parent")
        op("other", DeclareEdition(other, "Wrong parent", "Source"))
        op("poison", SetBookmark(other.id, absent.id, true))
        state().pendingOperationIds shouldBe setOf("poison")
        op("proof", DeclareItem(absent, "Real child"))
        state().rejected shouldBe mapOf("poison" to "wrong-item-parent")
        state().appliedOperationIds shouldBe fixtureOperationIds + setOf("proof", "other")
        state().items.containsKey(absent.id) shouldBe true
        state().registers.keys.any { it.itemId == absent.id } shouldBe false
        SyncReducer.reduce(events.reversed()) shouldBe state()
    }

    @Test
    fun `immutable identity proofs bind a parent even outside the mutation transport context`() = both {
        val other = EditionKey("collection", stack, 42, "/other-parent")
        op("other", DeclareEdition(other, "Other", "Source"))
        val mutation = op("wrong-parent", SetBookmark(other.id, item, true))
        mutation.context shouldBe emptyMap()
        state().rejected["wrong-parent"] shouldBe "wrong-item-parent"
    }

    @Test
    fun `history full identity can prove an item independently of catalog declarations`() = both {
        val historical = ItemKey(edition, "/history-only")
        val historicalCycle = CycleRef(root, ProgressCycles.itemRoot(root, historical.id))
        val record = RecordActivity("activity", historical, historicalCycle, 100, 0, emptySet(), "Title", "History")
        op("history", record)
        op("bookmark", SetBookmark(edition, historical.id, true))
        state().rejected shouldBe emptyMap()
        state().pendingOperationIds shouldBe emptySet()
        state().registers.getValue(FieldRef(Field.BOOKMARK, edition, historical.id)).value shouldBe
            Value.BooleanValue(true)
    }

    @Test
    fun `redacted history retains technical item binding without readable identity keys`() = both {
        val historical = ItemKey(edition, "/redacted-only")
        val marker = RedactedActivity(
            "original",
            "a".repeat(64),
            Dot("original", stack, 1),
            "activity",
            editionId = edition,
            itemId = historical.id,
            itemUrlHash = historical.urlHash,
        )
        op("original", marker)
        op("bookmark", SetBookmark(edition, historical.id, true))
        state().rejected shouldBe emptyMap()
        state().pendingOperationIds shouldBe emptySet()
        state().registers.getValue(FieldRef(Field.BOOKMARK, edition, historical.id)).value shouldBe
            Value.BooleanValue(true)
    }

    @Test
    fun `edition references wait for a validated descriptor instead of accepting scalar identity alone`() = both {
        val key = EditionKey("collection", stack, 42, "/not-yet-declared")
        op("favorite", SetFavorite(key.id, true))
        state().pendingOperationIds shouldBe setOf("favorite")
        state().appliedOperationIds shouldBe fixtureOperationIds
        op("descriptor", DeclareEdition(key, "Later descriptor", "Source"))
        state().pendingOperationIds shouldBe emptySet()
        state().registers.getValue(FieldRef(Field.FAVORITE, key.id)).value shouldBe Value.BooleanValue(true)
        SyncReducer.reduce(events.reversed()) shouldBe state()
    }

    @Test
    fun `scalar references cannot publish Local or a foreign stack through an invalid descriptor`() = both {
        val local = EditionKey("collection", stack, 0, "/local-title")
        val foreign = EditionKey("collection", if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA, 42, "/foreign")
        op("local-favorite", SetFavorite(local.id, true))
        op("foreign-favorite", SetFavorite(foreign.id, true))
        op("local-descriptor", DeclareEdition(local, "Local", "Local"))
        op("foreign-descriptor", DeclareEdition(foreign, "Foreign", "Source"))
        state().pendingOperationIds shouldBe setOf("local-favorite", "foreign-favorite")
        state().rejected.keys shouldBe setOf("local-descriptor", "foreign-descriptor")
        state().registers.keys.any { it.editionId == local.id || it.editionId == foreign.id } shouldBe false
    }

    @Test
    fun `declaring an item or recording history requires its edition descriptor`() = both {
        val key = EditionKey("collection", stack, 42, "/history-parent")
        val child = ItemKey(key.id, "/item")
        val titleCycle = ProgressCycles.editionRoot("collection", stack, key.id)
        val itemCycle = CycleRef(titleCycle, ProgressCycles.itemRoot(titleCycle, child.id))
        op("declare", DeclareItem(child, "Child"))
        op("record", RecordActivity("activity", child, itemCycle, 100, 0, emptySet(), "Parent", "Child"))
        state().pendingOperationIds shouldBe setOf("declare", "record")
        op("descriptor", DeclareEdition(key, "Parent", "Source"))
        state().pendingOperationIds shouldBe emptySet()
        state().history.eligibleActivities.keys shouldBe setOf("activity")
    }

    @Test
    fun `missing season parents remain representable after validating the child descriptor`() {
        val fixture = Fixture(Stack.ANIME)
        fixture.op("season", SetSeasonParent(fixture.edition, "not-yet-present"))
        val state = fixture.state()
        state.pendingOperationIds shouldBe emptySet()
        state.organization.pendingSeasonParents shouldBe setOf("not-yet-present")
        state.organization.registers.getValue(FieldRef(Field.SEASON_PARENT, fixture.edition)).value shouldBe
            Value.SeasonParentValue("not-yet-present", null)
    }
}
