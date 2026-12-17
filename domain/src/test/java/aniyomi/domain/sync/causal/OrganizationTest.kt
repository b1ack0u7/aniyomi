package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

class OrganizationTest {
    @Test
    fun `renaming and adding a member are independent in both stacks`() = bothStacks { stack ->
        val create = op(stack, "create", CreateCategory(id("category"), "Pending"))
        val rename = op(stack, "rename", EditCategory(id("category"), "Reading"), create)
        val add = op(stack, "add", SetMembership(edition(stack).id, id("category"), true), create)
        val state = OrganizationReducer.reduce(listOf(add, rename, create))
        state.registers[nameField()]?.value shouldBe Value.TextValue("Reading")
        state.memberships(edition(stack).id) shouldBe setOf(id("category"))
        state.categoryConflicts shouldBe emptyMap()
    }

    @Test
    fun `deleting a category cannot silently cascade concurrent membership`() = bothStacks { stack ->
        val create = op(stack, "create", CreateCategory(id("category"), "Pending"))
        val delete = op(stack, "delete", DeleteCategory(id("category")), create)
        val add = op(stack, "add", SetMembership(edition(stack).id, id("category"), true), create)
        val state = OrganizationReducer.reduce(listOf(create, delete, add))
        state.categoryDeleted(id("category")) shouldBe false
        state.categoryConflicts.keys shouldBe setOf(id("category"))
        state.memberships(edition(stack).id) shouldBe setOf(id("category"))
    }

    @Test
    fun `observed deletion hides memberships without deleting the title`() = bothStacks { stack ->
        val create = op(stack, "create", CreateCategory(id("category"), "Pending"))
        val add = op(stack, "add", SetMembership(edition(stack).id, id("category"), true), create)
        val delete = op(stack, "delete", DeleteCategory(id("category")), create, add)
        val state = OrganizationReducer.reduce(listOf(delete, add, create))
        state.categoryDeleted(id("category")) shouldBe true
        state.memberships(edition(stack).id) shouldBe emptySet()
        state.categoryConflicts shouldBe emptyMap()
    }

    @Test
    fun `explicit empty membership propagates and unknown concurrent add becomes a discrepancy`() =
        bothStacks { stack ->
            val add = op(stack, "add", SetMembership(edition(stack).id, id("category"), true))
            val clear = op(stack, "clear", SetMemberships(edition(stack).id, emptySet()), add)
            val noConcurrentAdd = OrganizationReducer.reduce(listOf(clear, add))
            noConcurrentAdd.memberships(edition(stack).id) shouldBe emptySet()
            val other = op(stack, "other", SetMembership(edition(stack).id, id("other-category"), true), add)
            val state = OrganizationReducer.reduce(listOf(clear, add, other))
            val field = FieldRef(Field.MEMBERSHIP, editionId = edition(stack).id, categoryId = id("other-category"))
            state.registers[field]?.candidates?.map { it.value }?.toSet() shouldBe
                setOf(Value.BooleanValue(false), Value.BooleanValue(true))
        }

    @Test
    fun `same names stay separate until explicit association preserves all provenance`() = bothStacks { stack ->
        val first = op(stack, "first", CreateCategory(id("category"), "Pending"))
        val second = op(stack, "second", CreateCategory(id("other-category"), "Pending"))
        OrganizationReducer.reduce(listOf(first, second)).aliases shouldBe emptyMap()
        val association = op(
            stack,
            "associate",
            AssociateCategories(
                setOf(id("category"), id("other-category")),
                setOf(first.operationId, second.operationId),
            ),
            first,
            second,
        )
        val state = OrganizationReducer.reduce(listOf(first, second, association))
        val canonical = minOf(id("category"), id("other-category"))
        state.aliases.values.toSet() shouldBe setOf(canonical)
        val field = FieldRef(Field.CATEGORY_NAME, categoryId = canonical)
        state.registers[field]?.candidates?.single()?.provenance shouldBe setOf(first.operationId, second.operationId)
    }

    @Test
    fun `association does not choose between independently renamed categories`() = bothStacks { stack ->
        val first = op(stack, "first", CreateCategory(id("category"), "Pending"))
        val second = op(stack, "second", CreateCategory(id("other-category"), "Finished"))
        val association = op(
            stack,
            "associate",
            AssociateCategories(
                setOf(id("category"), id("other-category")),
                setOf(first.operationId, second.operationId),
            ),
            first,
            second,
        )
        val state = OrganizationReducer.reduce(listOf(association, second, first))
        state.categoryConflicts.keys shouldBe setOf(minOf(id("category"), id("other-category")))
    }

    @Test
    fun `independent reorders conflict while aliases remove duplicate positions`() = bothStacks { stack ->
        val first = op(stack, "first-order", SetCategoryOrder(listOf(id("category"), id("other-category"))))
        val second = op(stack, "second-order", SetCategoryOrder(listOf(id("other-category"), id("category"))))
        val register = OrganizationReducer.reduce(listOf(first, second)).registers[FieldRef(Field.CATEGORY_ORDER)]
        register?.candidates?.size shouldBe 2
        (register?.conflictId != null) shouldBe true
    }

    @Test
    fun `season cycles preserve candidates while withholding invalid topology`() {
        val first = op(Stack.ANIME, "first", SetSeasonParent(edition(Stack.ANIME).id, id("parent"), "1"))
        val second = op(Stack.ANIME, "second", SetSeasonParent(id("parent"), edition(Stack.ANIME).id, "2"))
        val state = OrganizationReducer.reduce(listOf(second, first))
        state.seasonCycles shouldBe setOf(setOf(edition(Stack.ANIME).id, id("parent")))
        state.effectiveSeasonParents shouldBe emptyMap()
        state.registers.size shouldBe 2
    }

    @Test
    fun `missing season parent remains a representable reference`() {
        val relation = op(Stack.ANIME, "parent", SetSeasonParent(edition(Stack.ANIME).id, id("parent"), "3"))
        val state = OrganizationReducer.reduce(listOf(relation))
        state.pendingSeasonParents shouldBe setOf(id("parent"))
        state.effectiveSeasonParents shouldBe mapOf(edition(Stack.ANIME).id to id("parent"))
    }

    @Test
    fun `history ignores wall clock priority and requires every concurrent barrier`() = bothStacks { stack ->
        val old = op(stack, "old", activity(stack, "activity", 9000L))
        val first = op(stack, "first-clear", ClearHistory(HistoryScope()))
        val second = op(stack, "second-clear", ClearHistory(HistoryScope(edition(stack).id)))
        val oneBarrier = op(stack, "one-barrier", activity(stack, "one", 9001L, setOf(first.operationId)), first)
        val both = op(
            stack,
            "both-barriers",
            activity(stack, "both", 1L, setOf(first.operationId, second.operationId)),
            first,
            second,
        )
        val state = HistoryReducer.reduce(listOf(old, first, second, oneBarrier, both))
        state.eligibleActivities.keys shouldBe setOf(id("both"))
        state.suppressedOperationIds shouldBe setOf(old.operationId, oneBarrier.operationId)
        state.barriers.keys shouldBe setOf(first.operationId, second.operationId)
    }

    @Test
    fun `checkpoint cannot resurrect an activity started before the barrier`() = bothStacks { stack ->
        val first = op(stack, "start", activity(stack, "activity", 1L))
        val clear = op(stack, "clear", ClearHistory(HistoryScope()))
        val checkpoint = op(
            stack,
            "checkpoint",
            activity(stack, "activity", 2L, setOf(clear.operationId), checkpoint = 1L),
            first,
            clear,
        )
        val state = HistoryReducer.reduce(listOf(first, clear, checkpoint))
        state.eligibleActivities shouldBe emptyMap()
        state.invalidActivities shouldBe setOf(id("activity"))
        state.suppressedOperationIds shouldBe setOf(first.operationId, checkpoint.operationId)
    }

    @Test
    fun `activity stays visible without any catalogue declaration and duplicate checkpoints do not add sessions`() =
        bothStacks { stack ->
            val first = op(stack, "start", activity(stack, "activity", 5L))
            val checkpoint = op(stack, "checkpoint", activity(stack, "activity", 8L, checkpoint = 1L), first)
            val state = HistoryReducer.reduce(listOf(checkpoint, first, checkpoint))
            state.eligibleActivities.size shouldBe 1
            state.eligibleActivities[id("activity")]?.occurredAtUtcMs shouldBe 8L
            state.eligibleActivities[id("activity")]?.provenance shouldBe
                setOf(first.operationId, checkpoint.operationId)
        }

    @Test
    fun `history barriers cover aliases of the same edition and item`() = bothStacks { stack ->
        val record = op(stack, "record", activity(stack, "activity", 1L))
        val barrier = op(stack, "clear", ClearHistory(HistoryScope(id("old-edition"), id("old-item"))))
        val state = HistoryReducer.reduce(
            listOf(record, barrier),
            editionAliases = mapOf(id("old-edition") to edition(stack).id),
            itemAliases = mapOf(id("old-item") to item(stack).id),
        )
        state.eligibleActivities shouldBe emptyMap()
        state.suppressedOperationIds shouldBe setOf(record.operationId)
    }

    @Test
    fun `backup activity needs explicit current-barrier recovery and keeps original date`() = bothStacks { stack ->
        val clear = op(stack, "clear", ClearHistory(HistoryScope()))
        val historical = activity(stack, "historical", 100L)
        val denied = op(
            stack,
            "denied",
            ImportDecision(
                importSourceId = "a".repeat(64),
                decisionId = id("decision"),
                previewBasis = emptySet(),
                activity = historical,
            ),
        )
        HistoryReducer.reduce(listOf(clear, denied)).eligibleActivities shouldBe emptyMap()
        val recovery = op(
            stack,
            "recovery",
            ImportDecision(
                importSourceId = "a".repeat(64),
                decisionId = id("recovery"),
                previewBasis = setOf(clear.operationId),
                activity = historical,
                recoverHistory = true,
            ),
            clear,
        )
        val state = HistoryReducer.reduce(listOf(clear, denied, recovery))
        state.eligibleActivities[id("historical")]?.occurredAtUtcMs shouldBe 100L
        state.eligibleActivities[id("historical")]?.importSources shouldBe setOf("a".repeat(64))
    }

    @Test
    fun `redaction marker never manufactures history`() = bothStacks { stack ->
        val record = op(stack, "record", activity(stack, "activity", 1L))
        val redaction = record.copy(
            payload = RedactedActivity(
                record.operationId,
                "a".repeat(64),
                record.dot,
                id("activity"),
            ),
        )
        val state = HistoryReducer.reduce(listOf(redaction))
        state.eligibleActivities shouldBe emptyMap()
        state.redactedOperationIds shouldBe setOf(record.operationId)
    }

    @Test
    fun `redacted inception cannot be bypassed by a new checkpoint or another start`() = bothStacks { stack ->
        val original = op(stack, "start", activity(stack, "activity", 1L))
        val marker = original.copy(
            payload = RedactedActivity(
                original.operationId,
                "a".repeat(64),
                original.dot,
                id("activity"),
            ),
        )
        val clear = op(stack, "clear", ClearHistory(HistoryScope()))
        val checkpoint = op(
            stack,
            "checkpoint",
            activity(
                stack,
                "activity",
                3L,
                setOf(clear.operationId),
                checkpoint = 1L,
            ),
            original,
            clear,
        )
        val restart = op(stack, "restart", activity(stack, "activity", 4L, setOf(clear.operationId)), clear)
        val state = HistoryReducer.reduce(listOf(marker, clear, checkpoint, restart))
        state.eligibleActivities shouldBe emptyMap()
        state.redactedActivityIds shouldBe setOf(id("activity"))
        state.suppressedOperationIds shouldBe setOf(original.operationId, checkpoint.operationId, restart.operationId)
    }

    @Test
    fun `explicit recovery can restore a tombstoned activity without inventing its date`() = bothStacks { stack ->
        val original = op(stack, "start", activity(stack, "activity", 1L))
        val marker = original.copy(
            payload = RedactedActivity(
                original.operationId,
                "a".repeat(64),
                original.dot,
                id("activity"),
            ),
        )
        val clear = op(stack, "clear", ClearHistory(HistoryScope()))
        val recovery = op(
            stack,
            "recovery",
            ImportDecision(
                importSourceId = "a".repeat(64),
                decisionId = id("recovery"),
                previewBasis = setOf(clear.operationId),
                activity = activity(stack, "activity", 1L),
                recoverHistory = true,
            ),
            clear,
        )
        val state = HistoryReducer.reduce(listOf(marker, clear, recovery))
        state.eligibleActivities[id("activity")]?.occurredAtUtcMs shouldBe 1L
        state.eligibleActivities[id("activity")]?.provenance shouldBe setOf(recovery.operationId)
    }

    @Test
    fun `redaction preserves import receipt identity and detects incompatible decision reuse`() = bothStacks { stack ->
        val payload = ImportDecision(
            "a".repeat(64),
            id("decision"),
            emptySet(),
            activity = activity(stack, "activity", 5L),
        )
        val imported = op(stack, "import", payload)
        val marker = imported.copy(
            payload = RedactedActivity(
                imported.operationId,
                "b".repeat(64),
                imported.dot,
                id("activity"),
                payload.importSourceId,
                payload.decisionId,
                SyncWire.payloadHash(payload),
            ),
        )
        val replay = op(stack, "replay", payload)
        val same = HistoryReducer.reduce(listOf(marker, replay))
        same.importDecisions shouldBe mapOf("a".repeat(64) to setOf(id("decision")))
        same.importConflicts shouldBe emptySet()
        same.eligibleActivities shouldBe emptyMap()
        val changed = op(stack, "changed", payload.copy(activity = activity(stack, "another-activity", 6L)))
        val conflicting = HistoryReducer.reduce(listOf(marker, changed))
        conflicting.importConflicts.size shouldBe 1
        conflicting.eligibleActivities shouldBe emptyMap()
    }

    @Test
    fun `replayed import decisions share a manifest and incompatible reuse stays a conflict`() = bothStacks { stack ->
        val payload = ImportDecision(
            "a".repeat(64),
            id("decision"),
            emptySet(),
            field = FieldRef(Field.FAVORITE, editionId = edition(stack).id),
            choice = Value.BooleanValue(true),
        )
        val first = op(stack, "first-import", payload)
        val duplicate = op(stack, "second-import", payload)
        val distinct = op(stack, "third-import", payload.copy(choice = Value.BooleanValue(false)))
        val identical = HistoryReducer.reduce(listOf(first, duplicate))
        identical.importDecisions shouldBe mapOf("a".repeat(64) to setOf(id("decision")))
        identical.importConflicts shouldBe emptySet()
        HistoryReducer.reduce(listOf(first, distinct)).importConflicts.size shouldBe 1
    }

    @Test
    fun `resolve conflict for season parent and season order canonicalizes pre-alias parent and edition ids`() {
        val stack = Stack.ANIME
        val child = EditionKey("collection", stack, 123L, "/season-child")
        val p1 = EditionKey("collection", stack, 123L, "/parent-1")
        val p2 = EditionKey("collection", stack, 123L, "/parent-2")
        val other = EditionKey("collection", stack, 123L, "/other-parent")
        val (canonP, nonCanonP) = if (p1.id < p2.id) p1 to p2 else p2 to p1

        val declChild = op(stack, "decl-child", DeclareEdition(child, "Child", "Source"))
        val declCanon = op(stack, "decl-canon", DeclareEdition(canonP, "Parent", "Source"))
        val declNonCanon = op(stack, "decl-noncanon", DeclareEdition(nonCanonP, "Parent Alt", "Source"))
        val declOther = op(stack, "decl-other", DeclareEdition(other, "Other", "Source"))

        val sp1 = op(stack, "sp-1", SetSeasonParent(child.id, nonCanonP.id, "1"))
        val sp2 = op(stack, "sp-2", SetSeasonParent(child.id, other.id, "2"))
        val preAliasParentState = SyncReducer.reduce(listOf(declChild, declNonCanon, declOther, sp1, sp2))
        val parentConflictId = preAliasParentState.registers
            .getValue(FieldRef(Field.SEASON_PARENT, child.id)).conflictId!!

        val so1 = op(stack, "so-1", SetSeasonOrder(nonCanonP.id, listOf(child.id, other.id)))
        val so2 = op(stack, "so-2", SetSeasonOrder(nonCanonP.id, listOf(other.id, child.id)))
        val preAliasOrderState = SyncReducer.reduce(listOf(declChild, declNonCanon, declOther, so1, so2))
        val orderConflictId = preAliasOrderState.registers
            .getValue(FieldRef(Field.SEASON_ORDER, nonCanonP.id)).conflictId!!

        val alias = op(stack, "alias-parent", AliasEdition(canonP, nonCanonP, "evidence"))

        val resolveParent = Operation(
            collectionId = "collection",
            stack = stack,
            dataEpoch = "epoch",
            deviceId = id("device-resolve-parent"),
            sequence = 1L,
            operationId = id("resolve-parent"),
            payload = ResolveConflict(
                FieldRef(Field.SEASON_PARENT, child.id),
                parentConflictId,
                Value.SeasonParentValue(nonCanonP.id, "1"),
            ),
            context = listOf(declChild, declNonCanon, declOther, sp1, sp2).associate { it.deviceId to it.sequence },
            basis = setOf(sp1.operationId, sp2.operationId),
        )
        val resolveOrder = Operation(
            collectionId = "collection",
            stack = stack,
            dataEpoch = "epoch",
            deviceId = id("device-resolve-order"),
            sequence = 1L,
            operationId = id("resolve-order"),
            payload = ResolveConflict(
                FieldRef(Field.SEASON_ORDER, nonCanonP.id),
                orderConflictId,
                Value.IdsValue(listOf(child.id, other.id)),
            ),
            context = listOf(declChild, declNonCanon, declOther, so1, so2).associate { it.deviceId to it.sequence },
            basis = setOf(so1.operationId, so2.operationId),
        )

        val allOps = listOf(
            declChild,
            declCanon,
            declNonCanon,
            declOther,
            sp1,
            sp2,
            so1,
            so2,
            alias,
            resolveParent,
            resolveOrder,
        )
        val state = SyncReducer.reduce(allOps)
        state.rejected shouldBe emptyMap()
        state shouldBe SyncReducer.reduceByReplay(allOps)
        state.organization.effectiveSeasonParents[child.id] shouldBe canonP.id
        state.registers.getValue(FieldRef(Field.SEASON_PARENT, child.id)).value shouldBe
            Value.SeasonParentValue(canonP.id, "1")
        state.registers.getValue(FieldRef(Field.SEASON_ORDER, canonP.id)).value shouldBe
            Value.IdsValue(listOf(child.id, other.id))

        // Also test ResolveConflict(SEASON_ORDER) whose choice contains an aliased editionId.
        val s1 = EditionKey("collection", stack, 123L, "/s1")
        val s2 = EditionKey("collection", stack, 123L, "/s2")
        val declS1 = op(stack, "decl-s1", DeclareEdition(s1, "S1", "Source"))
        val declS2 = op(stack, "decl-s2", DeclareEdition(s2, "S2", "Source"))
        val sOrder1 = op(stack, "s-order-1", SetSeasonOrder(canonP.id, listOf(nonCanonP.id, s1.id, s2.id)))
        val sOrder2 = op(stack, "s-order-2", SetSeasonOrder(canonP.id, listOf(s2.id, nonCanonP.id, s1.id)))
        val sOrderConflictId = SyncReducer.reduce(listOf(declCanon, declNonCanon, declS1, declS2, sOrder1, sOrder2))
            .registers.getValue(FieldRef(Field.SEASON_ORDER, canonP.id)).conflictId!!
        val resolveOrderWithAlias = Operation(
            collectionId = "collection",
            stack = stack,
            dataEpoch = "epoch",
            deviceId = id("device-resolve-order-alias"),
            sequence = 1L,
            operationId = id("resolve-order-alias"),
            payload = ResolveConflict(
                FieldRef(Field.SEASON_ORDER, canonP.id),
                sOrderConflictId,
                Value.IdsValue(listOf(nonCanonP.id, s1.id, s2.id)),
            ),
            context = listOf(declCanon, declNonCanon, declS1, declS2, sOrder1, sOrder2)
                .associate { it.deviceId to it.sequence },
            basis = setOf(sOrder1.operationId, sOrder2.operationId),
        )
        val orderAliasOps =
            listOf(declCanon, declNonCanon, declS1, declS2, sOrder1, sOrder2, alias, resolveOrderWithAlias)
        val orderAliasState = SyncReducer.reduce(orderAliasOps)
        orderAliasState.rejected shouldBe emptyMap()
        orderAliasState shouldBe SyncReducer.reduceByReplay(orderAliasOps)
        orderAliasState.registers.getValue(FieldRef(Field.SEASON_ORDER, canonP.id)).value shouldBe
            Value.IdsValue(listOf(canonP.id, s1.id, s2.id))
    }

    @Test
    fun `pre-alias season parent conflict resolution cannot bypass cycle detection after edition alias`() {
        val stack = Stack.ANIME
        val child = EditionKey("collection", stack, 123L, "/cycle-child")
        val p1 = EditionKey("collection", stack, 123L, "/cycle-p1")
        val p2 = EditionKey("collection", stack, 123L, "/cycle-p2")
        val other = EditionKey("collection", stack, 123L, "/cycle-other")
        val (canonP, nonCanonP) = if (p1.id < p2.id) p1 to p2 else p2 to p1

        val declChild = op(stack, "c-decl-child", DeclareEdition(child, "Child", "Source"))
        val declCanon = op(stack, "c-decl-canon", DeclareEdition(canonP, "Parent", "Source"))
        val declNonCanon = op(stack, "c-decl-noncanon", DeclareEdition(nonCanonP, "Parent Alt", "Source"))
        val declOther = op(stack, "c-decl-other", DeclareEdition(other, "Other", "Source"))

        val sp1 = op(stack, "c-sp-1", SetSeasonParent(child.id, nonCanonP.id, "1"))
        val sp2 = op(stack, "c-sp-2", SetSeasonParent(child.id, other.id, "2"))
        val conflictId = SyncReducer.reduce(listOf(declChild, declNonCanon, declOther, sp1, sp2))
            .registers.getValue(FieldRef(Field.SEASON_PARENT, child.id)).conflictId!!

        val resolve = Operation(
            collectionId = "collection",
            stack = stack,
            dataEpoch = "epoch",
            deviceId = id("device-c-resolve"),
            sequence = 1L,
            operationId = id("c-resolve"),
            payload = ResolveConflict(
                FieldRef(Field.SEASON_PARENT, child.id),
                conflictId,
                Value.SeasonParentValue(nonCanonP.id, "1"),
            ),
            context = listOf(declChild, declNonCanon, declOther, sp1, sp2).associate { it.deviceId to it.sequence },
            basis = setOf(sp1.operationId, sp2.operationId),
        )
        val alias = op(stack, "c-alias", AliasEdition(canonP, nonCanonP, "evidence"))
        val cycleClose = Operation(
            collectionId = "collection",
            stack = stack,
            dataEpoch = "epoch",
            deviceId = id("device-c-close"),
            sequence = 1L,
            operationId = id("c-close"),
            payload = SetSeasonParent(canonP.id, child.id, "3"),
            context = listOf(declChild, declCanon, declNonCanon, declOther, sp1, sp2, resolve, alias)
                .associate { it.deviceId to it.sequence },
        )

        val ops = listOf(declChild, declCanon, declNonCanon, declOther, sp1, sp2, resolve, alias, cycleClose)
        val state = SyncReducer.reduce(ops)
        state.rejected[cycleClose.operationId] shouldBe "known-season-cycle"
        state shouldBe SyncReducer.reduceByReplay(ops)
    }

    @Test
    fun `resolve conflict for category order canonicalizes aliased category ids`() = bothStacks { stack ->
        val c1 = id("cat-1")
        val c2 = id("cat-2")
        val c3 = id("cat-3")
        val canonCat = minOf(c1, c2)
        val create1 = op(stack, "co-create-1", CreateCategory(c1, "Action"))
        val create2 = op(stack, "co-create-2", CreateCategory(c2, "Action"))
        val create3 = op(stack, "co-create-3", CreateCategory(c3, "Comedy"))
        val order1 = op(stack, "co-order-1", SetCategoryOrder(listOf(c1, c2, c3)))
        val order2 = op(stack, "co-order-2", SetCategoryOrder(listOf(c3, c1, c2)))
        val conflictId = SyncReducer.reduce(listOf(create1, create2, create3, order1, order2))
            .registers.getValue(FieldRef(Field.CATEGORY_ORDER)).conflictId!!

        val assoc = Operation(
            collectionId = "collection",
            stack = stack,
            dataEpoch = "epoch",
            deviceId = id("device-co-assoc"),
            sequence = 1L,
            operationId = id("co-assoc"),
            payload = AssociateCategories(setOf(c1, c2), setOf(create1.operationId, create2.operationId)),
            context = listOf(create1, create2).associate { it.deviceId to it.sequence },
            basis = setOf(create1.operationId, create2.operationId),
        )
        val resolve = Operation(
            collectionId = "collection",
            stack = stack,
            dataEpoch = "epoch",
            deviceId = id("device-co-resolve"),
            sequence = 1L,
            operationId = id("co-resolve"),
            payload = ResolveConflict(
                FieldRef(Field.CATEGORY_ORDER),
                conflictId,
                Value.IdsValue(listOf(c1, c2, c3)),
            ),
            context = listOf(create1, create2, create3, order1, order2).associate { it.deviceId to it.sequence },
            basis = setOf(order1.operationId, order2.operationId),
        )

        val ops = listOf(create1, create2, create3, order1, order2, assoc, resolve)
        val state = SyncReducer.reduce(ops)
        state.rejected shouldBe emptyMap()
        state shouldBe SyncReducer.reduceByReplay(ops)
        state.registers.getValue(FieldRef(Field.CATEGORY_ORDER)).value shouldBe
            Value.IdsValue(listOf(canonCat, c3))
    }

    private fun bothStacks(test: (Stack) -> Unit) = Stack.entries.forEach(test)

    private fun nameField() = FieldRef(Field.CATEGORY_NAME, categoryId = id("category"))

    private fun edition(stack: Stack) = EditionKey("collection", stack, 123L, "/title")

    private fun item(stack: Stack) = ItemKey(edition(stack).id, "/child")

    private fun activity(
        stack: Stack,
        label: String,
        utc: Long,
        barriers: Set<String> = emptySet(),
        checkpoint: Long = 0L,
    ) = RecordActivity(
        id(label), item(stack), CycleRef("root", "root"), utc, checkpoint, barriers, "Title", "Child",
        startOperationId = if (checkpoint == 0L) null else id("start"),
    )

    private fun op(stack: Stack, label: String, payload: Payload, vararg observed: Operation) = Operation(
        collectionId = "collection",
        stack = stack,
        dataEpoch = "epoch",
        deviceId = id("device-$label"),
        sequence = 1L,
        operationId = id(label),
        payload = payload,
        basis = observed.map { it.operationId }.toSet(),
    )

    private fun id(label: String) = UUID.nameUUIDFromBytes(label.toByteArray()).toString()
}
