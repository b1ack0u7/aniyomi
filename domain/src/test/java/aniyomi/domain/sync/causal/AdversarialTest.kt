package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AdversarialTest {
    private fun operation(
        id: String,
        payload: Payload,
        basis: Set<String> = emptySet(),
        observed: List<Operation> = emptyList(),
        stack: Stack = Stack.MANGA,
    ): Operation {
        val context = observed.flatMap { listOf(it.deviceId to it.sequence) + it.context.toList() }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.max() }
        return Operation("collection", stack, "epoch", id, 1, id, payload, context, basis)
    }

    private inner class Fixture(val stack: Stack) {
        val edition = EditionKey("collection", stack, 42, "/title")
        val descriptor = operation("descriptor", DeclareEdition(edition, "Title", "Source"), stack = stack)
        val item = ItemKey(edition.id, "/child")
        val root = ProgressCycles.editionRoot("collection", stack, edition.id)
        val cycle = CycleRef(root, ProgressCycles.itemRoot(root, item.id))
        val field = FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle)
        val declaration = operation("declaration", DeclareItem(item, "Child"), stack = stack)
        val importBranch = ProgressCycles.importBranch("a".repeat(64), "progress")
        fun position(value: Long): Position = if (stack == Stack.MANGA) {
            Position.Pages(value)
        } else {
            Position.Milliseconds(value)
        }
        fun op(
            id: String,
            payload: Payload,
            basis: Set<String> = emptySet(),
            observed: List<Operation> = emptyList(),
        ) = operation(id, payload, basis, observed, stack)
        fun reduce(vararg operations: Operation) = SyncReducer.reduce(listOf(descriptor) + operations)
        fun replica(device: String) = SimulatedReplica("collection", stack, "epoch", device).also {
            it.receive(StoredOperation.create(descriptor))
        }
        fun transport() = ControlledTransport("collection", stack, "epoch").also {
            it.publish(StoredOperation.create(descriptor))
        }
        fun history() = RecordActivity("activity", item, cycle, 1, 0, emptySet(), "Title", "Child")
        fun imported(number: Long, basis: Set<String> = emptySet()) = ImportDecision(
            "a".repeat(64),
            "progress",
            basis,
            field,
            Value.PositionValue(position(number), importBranch),
        )
    }

    private fun both(test: Fixture.() -> Unit) = Stack.entries.forEach { Fixture(it).test() }

    @Test
    fun `reimporting an identical decision cannot undo an observed later favorite removal`() = both {
        val favorite = FieldRef(Field.FAVORITE, edition.id)
        val decision = ImportDecision("a".repeat(64), "favorite", emptySet(), favorite, Value.BooleanValue(true))
        val imported = op("import1", decision)
        val removed = op("remove", SetFavorite(edition.id, false), setOf(imported.operationId), listOf(imported))
        val repeated = op("import2", decision, observed = listOf(imported, removed))
        val state = reduce(imported, removed, repeated)
        state.rejected shouldBe emptyMap()
        state.registers.getValue(favorite).value shouldBe Value.BooleanValue(false)
        state.registers.getValue(favorite).provenance shouldBe setOf("remove")
        state.blockedEditions shouldBe emptySet()
    }

    @Test
    fun `snapshot activation cannot forget a history barrier already received by the replica`() = both {
        val transport = transport()
        val author = replica("phone")
        val receiver = replica("tablet")
        val start = author.author(history())
        author.acknowledge(transport.publish(start)!!)
        receiver.receive(start)
        val oldSnapshot = transport.snapshot()
        val clear = author.author(ClearHistory(HistoryScope()))
        author.acknowledge(transport.publish(clear)!!)
        receiver.receive(clear)
        receiver.state.history.eligibleActivities shouldBe emptyMap()
        receiver.activate(oldSnapshot, emptyList())
        receiver.state.history.eligibleActivities shouldBe emptyMap()
        receiver.state.history.barriers.keys shouldBe setOf(clear.operation.operationId)
    }

    @Test
    fun `protocol relative URL userinfo cannot enter a published declaration`() = both {
        val payload = DeclareEdition(
            EditionKey("collection", stack, 42, "//reader:password@example.com/title"),
            "Title",
            "Source",
        )
        assertThrows(IllegalArgumentException::class.java) {
            StoredOperation.create(op("unsafe", payload))
        }
    }

    @Test
    fun `associating categories does not silently restore an explicitly deleted category`() = both {
        val createA = op("createA", CreateCategory("categoryA", "A"))
        val createB = op("createB", CreateCategory("categoryB", "B"))
        val delete = op("deleteA", DeleteCategory("categoryA"), setOf("createA"), listOf(createA))
        val preview = setOf("deleteA", "createB")
        val associate = op(
            "associate",
            AssociateCategories(setOf("categoryA", "categoryB"), preview),
            preview,
            listOf(createA, createB, delete),
        )
        val state = reduce(createA, createB, delete, associate)
        state.rejected shouldBe emptyMap()
        val deletion = state.organization.registers.getValue(FieldRef(Field.CATEGORY_DELETED, categoryId = "categoryA"))
        deletion.candidates.map { it.value }.toSet() shouldBe setOf(Value.BooleanValue(true), Value.BooleanValue(false))
    }

    @Test
    fun `a causally known season cycle is rejected while concurrent relations keep their conflict`() {
        val firstKey = EditionKey("collection", Stack.ANIME, 42, "/seasonA")
        val secondKey = EditionKey("collection", Stack.ANIME, 42, "/seasonB")
        val descriptors = listOf(firstKey, secondKey).mapIndexed { index, key ->
            operation("descriptor$index", DeclareEdition(key, "Season", "Source"), stack = Stack.ANIME)
        }
        val first = operation("first", SetSeasonParent(firstKey.id, secondKey.id), stack = Stack.ANIME)
        val concurrent = operation("concurrent", SetSeasonParent(secondKey.id, firstKey.id), stack = Stack.ANIME)
        val cyclic = SyncReducer.reduce(descriptors + listOf(first, concurrent))
        cyclic.rejected shouldBe emptyMap()
        cyclic.organization.seasonCycles shouldBe setOf(setOf(firstKey.id, secondKey.id))
        cyclic.organization.effectiveSeasonParents shouldBe emptyMap()
        val causal = operation(
            "causal",
            SetSeasonParent(secondKey.id, firstKey.id),
            observed = listOf(first),
            stack = Stack.ANIME,
        )
        val rejected = SyncReducer.reduce(descriptors + listOf(first, causal))
        rejected.appliedOperationIds shouldBe setOf("descriptor0", "descriptor1", "first")
        rejected.rejected.keys shouldBe setOf("causal")
        rejected.organization.effectiveSeasonParents shouldBe mapOf(firstKey.id to secondKey.id)
    }

    @Test
    fun `an imported progress decision without catalogue rows projects the selected position`() = both {
        val history = op("history", history())
        val imported = op("import", imported(8), observed = listOf(history))
        val state = reduce(history, imported)
        state.rejected shouldBe emptyMap()
        state.appliedOperationIds shouldBe setOf("descriptor", "history", "import")
        state.registers[field]?.value shouldBe Value.PositionValue(position(8), importBranch)
    }

    @Test
    fun `advance validation cannot hide a regression from an imported position basis`() = both {
        val imported = op("import", imported(50), observed = listOf(declaration))
        val regressed = op(
            "advance",
            Advance(edition.id, item.id, cycle, position(20), importBranch),
            setOf("import"),
            listOf(declaration, imported),
        )
        val state = reduce(declaration, imported, regressed)
        state.rejected["advance"] shouldBe "advance-regression"
        state.registers.getValue(field).value shouldBe Value.PositionValue(position(50), importBranch)
    }

    @Test
    fun `a stale imported position choice keeps its intention against an unseen forward advance`() = both {
        val original = op(
            "original",
            Advance(edition.id, item.id, cycle, position(10), ProgressCycles.forwardBranch(cycle)),
        )
        val later = op(
            "later",
            Advance(edition.id, item.id, cycle, position(50), ProgressCycles.forwardBranch(cycle)),
            setOf("original"),
            listOf(original),
        )
        val selected = op("import", imported(5, setOf("original")), setOf("original"), listOf(original))
        val state = reduce(declaration, original, later, selected)
        state.rejected shouldBe emptyMap()
        state.registers.getValue(field).provenance shouldBe setOf("later", "import")
        val positions = state.registers.getValue(field).candidates.map {
            (it.value as Value.PositionValue).position
        }.toSet()
        positions shouldBe setOf(position(50), position(5))
        state.blockedEditions shouldBe setOf(edition.id)
        reduce(selected, later, original, declaration) shouldBe state
    }

    @Test
    fun `importing a continuation choice validates the title cycle rather than an item sentinel`() = both {
        val continuation = FieldRef(Field.CONTINUE, edition.id, cycle = CycleRef(root, "continue"))
        val imported = op(
            "import",
            ImportDecision("a".repeat(64), "continue", emptySet(), continuation, Value.NullableIdValue(item.id)),
            observed = listOf(declaration),
        )
        val state = reduce(declaration, imported)
        state.rejected shouldBe emptyMap()
        state.registers[continuation]?.value shouldBe Value.NullableIdValue(item.id)
    }

    @Test
    fun `a redacted snapshot of history without catalogue rows converges with the original replica`() = both {
        val author = replica("phone")
        val transport = transport()
        val history = author.author(history())
        transport.publish(history)
        transport.publish(author.author(ClearHistory(HistoryScope())))
        val receiver = replica("tablet")
        receiver.activate(transport.snapshot(), emptyList())
        receiver.state.history.eligibleActivities shouldBe emptyMap()
        receiver.state.normalized() shouldBe author.state.normalized()
    }

    @Test
    fun `a wrong parent reference cannot poison a later independent immutable declaration`() = both {
        val other = EditionKey("collection", stack, 42, "/other")
        val otherDescriptor = op("otherDescriptor", DeclareEdition(other, "Other", "Source"))
        val wrong = StoredOperation.create(op("wrong", SetBookmark(other.id, item.id, true)))
        val receiver = replica("receiver")
        receiver.receive(StoredOperation.create(otherDescriptor))
        receiver.receive(wrong)
        receiver.state.pendingOperationIds shouldBe setOf("wrong")
        receiver.state.appliedOperationIds shouldBe setOf("descriptor", "otherDescriptor")
        receiver.receive(StoredOperation.create(declaration))
        receiver.state.appliedOperationIds shouldBe setOf("descriptor", "otherDescriptor", "declaration")
        receiver.state.rejected["wrong"] shouldBe "wrong-item-parent"
        receiver.state.items.keys shouldBe setOf(item.id)
        receiver.state.registers.keys.any { it.kind == Field.BOOKMARK } shouldBe false
    }

    @Test
    fun `an unproven progress reference waits without consuming its prefix then applies after proof`() = both {
        val progress = StoredOperation.create(
            op(
                "progress",
                Advance(edition.id, item.id, cycle, position(8), ProgressCycles.forwardBranch(cycle)),
            ),
        )
        val receiver = SimulatedReplica("collection", stack, "epoch", "receiver")
        receiver.receive(progress)
        receiver.state.pendingOperationIds shouldBe setOf("progress")
        receiver.context() shouldBe emptyMap()
        receiver.receive(StoredOperation.create(descriptor))
        receiver.state.pendingOperationIds shouldBe setOf("progress")
        receiver.context() shouldBe mapOf("descriptor" to 1L)
        receiver.receive(StoredOperation.create(declaration))
        receiver.state.pendingOperationIds shouldBe emptySet()
        receiver.state.rejected shouldBe emptyMap()
        receiver.state.appliedOperationIds shouldBe setOf("descriptor", "declaration", "progress")
        receiver.state.registers.getValue(field).value shouldBe
            Value.PositionValue(position(8), ProgressCycles.forwardBranch(cycle))
    }

    @Test
    fun `an applied item alias supplies the full immutable keys needed by later progress`() = both {
        val oldItem = ItemKey(edition.id, "/old-child")
        val newItem = ItemKey(edition.id, "/new-child")
        val alias = op("alias", AliasItem(oldItem, newItem, "confirmed-url-change"))
        val aliasCycle = CycleRef(root, ProgressCycles.itemRoot(root, newItem.id))
        val progress = op(
            "progress",
            Advance(edition.id, newItem.id, aliasCycle, position(8), ProgressCycles.forwardBranch(aliasCycle)),
            observed = listOf(alias),
        )
        val state = reduce(alias, progress)
        state.rejected shouldBe emptyMap()
        state.pendingOperationIds shouldBe emptySet()
        state.appliedOperationIds shouldBe setOf("descriptor", "alias", "progress")
        val actual = state.registers.filterKeys { it.kind == Field.POSITION }.values.single().value
            as Value.PositionValue
        actual.position shouldBe position(8)
    }

    @Test
    fun `favorite without an edition descriptor waits then applies after the full immutable key`() = both {
        val favorite = StoredOperation.create(op("favorite", SetFavorite(edition.id, true)))
        val receiver = SimulatedReplica("collection", stack, "epoch", "receiver")
        receiver.receive(favorite)
        receiver.context() shouldBe emptyMap()
        receiver.state.pendingOperationIds shouldBe setOf("favorite")
        receiver.receive(StoredOperation.create(descriptor))
        receiver.state.pendingOperationIds shouldBe emptySet()
        receiver.state.registers.getValue(FieldRef(Field.FAVORITE, edition.id)).value shouldBe Value.BooleanValue(true)
    }

    @Test
    fun `local source cannot establish a public edition descriptor or unblock its favorite`() = both {
        val local = EditionKey("collection", stack, 0, "/local-title")
        val favorite = op("favorite", SetFavorite(local.id, true))
        val invalid = op("local", DeclareEdition(local, "Local title", "Local"))
        val state = SyncReducer.reduce(listOf(favorite, invalid))
        state.rejected.keys shouldBe setOf("local")
        state.appliedOperationIds shouldBe emptySet()
        state.pendingOperationIds shouldBe setOf("favorite")
        state.registers shouldBe emptyMap()
    }

    @Test
    fun `redacting incompatible concurrent checkpoints preserves the activity quarantine`() = both {
        val transport = transport()
        val author = replica("phone")
        val start = op("start", history())
        val first = op(
            "checkpointA",
            history().copy(occurredAtUtcMs = 2, checkpoint = 1, startOperationId = "start"),
            observed = listOf(start),
        )
        val second = op(
            "checkpointB",
            history().copy(occurredAtUtcMs = 3, checkpoint = 1, startOperationId = "start"),
            observed = listOf(start),
        )
        listOf(start, first, second).map(StoredOperation::create).forEach {
            author.receive(it)
            transport.publish(it)
        }
        author.state.history.invalidActivities shouldBe setOf("activity")
        val receiver = replica("tablet")
        receiver.activate(transport.snapshot(), emptyList())
        receiver.state.history.eligibleActivities shouldBe emptyMap()
        receiver.state.history.invalidActivities shouldBe setOf("activity")
        receiver.state.normalized() shouldBe author.state.normalized()
    }

    @Test
    fun `aliases and history redaction preserve hashes of the original import decisions`() = both {
        val keys = listOf(
            EditionKey("collection", stack, 42, "/alias-a"),
            EditionKey("collection", stack, 42, "/alias-b"),
        ).sortedBy { it.id }
        val canonical = keys.first()
        val previous = keys.last()
        val child = ItemKey(previous.id, "/child")
        val titleCycle = ProgressCycles.editionRoot("collection", stack, previous.id)
        val childCycle = CycleRef(titleCycle, ProgressCycles.itemRoot(titleCycle, child.id))
        val favoritePayload = ImportDecision(
            "a".repeat(64),
            "favorite",
            emptySet(),
            FieldRef(Field.FAVORITE, previous.id),
            Value.BooleanValue(true),
        )
        val historyPayload = ImportDecision(
            "a".repeat(64),
            "history",
            emptySet(),
            activity = RecordActivity("activity", child, childCycle, 1, 0, emptySet(), "Title", "Child"),
        )
        val source = SimulatedReplica("collection", stack, "epoch", "source")
        val transport = ControlledTransport("collection", stack, "epoch")
        val events = listOf(
            op("descriptorA", DeclareEdition(previous, "Old", "Source")),
            op("descriptorB", DeclareEdition(canonical, "New", "Source")),
            op("favoriteImport", favoritePayload),
            op("historyImport", historyPayload),
            op("alias", AliasEdition(previous, canonical, "confirmed-url-change")),
            op("clear", ClearHistory(HistoryScope())),
        )
        events.map(StoredOperation::create).forEach {
            source.receive(it)
            transport.publish(it)
        }
        val expected = mapOf(
            "a".repeat(64) to mapOf(
                "favorite" to setOf(SyncWire.payloadHash(favoritePayload)),
                "history" to setOf(SyncWire.payloadHash(historyPayload)),
            ),
        )
        source.state.history.importDecisionHashes shouldBe expected
        val receiver = SimulatedReplica("collection", stack, "epoch", "receiver")
        receiver.activate(transport.snapshot(), emptyList())
        receiver.state.history.importDecisionHashes shouldBe expected
        receiver.state.normalized() shouldBe source.state.normalized()
    }

    @Test
    fun `a late edition alias preserves child equivalence without readable history`() = both {
        val keys = listOf(
            EditionKey("collection", stack, 42, "/late-alias-a"),
            EditionKey("collection", stack, 42, "/late-alias-b"),
        ).sortedBy { it.id }
        val canonical = keys.first()
        val previous = keys.last()
        val child = ItemKey(previous.id, "/child")
        val titleCycle = ProgressCycles.editionRoot("collection", stack, previous.id)
        val childCycle = CycleRef(titleCycle, ProgressCycles.itemRoot(titleCycle, child.id))
        val source = SimulatedReplica("collection", stack, "epoch", "source")
        val transport = ControlledTransport("collection", stack, "epoch")
        val initial = listOf(
            op("descriptorA", DeclareEdition(previous, "Old", "Source")),
            op("descriptorB", DeclareEdition(canonical, "New", "Source")),
            op("history", RecordActivity("activity", child, childCycle, 1, 0, emptySet(), "Title", "Child")),
            op("clear", ClearHistory(HistoryScope())),
        )
        initial.map(StoredOperation::create).forEach {
            source.receive(it)
            transport.publish(it)
        }
        val receiver = SimulatedReplica("collection", stack, "epoch", "receiver")
        val snapshot = transport.snapshot()
        receiver.activate(snapshot, emptyList())
        receiver.state.normalized() shouldBe source.state.normalized()
        val alias = source.author(AliasEdition(previous, canonical, "confirmed-url-change"))
        transport.publish(alias)
        transport.pull(snapshot.cut).forEach(receiver::receive)
        receiver.state.normalized() shouldBe source.state.normalized()
        val counterpart = ItemKey(canonical.id, child.url).id
        val representative = minOf(child.id, counterpart)
        receiver.state.itemAliases[child.id] shouldBe representative
        receiver.state.itemAliases[counterpart] shouldBe representative
        receiver.state.history.eligibleActivities shouldBe emptyMap()
    }
}
