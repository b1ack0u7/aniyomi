package eu.kanade.presentation.category.components

import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.AssociationMember
import aniyomi.domain.sync.causal.Candidate
import aniyomi.domain.sync.causal.ConflictOperationOrigin
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationConflictPreview
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.RegisterState
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CategoryConflictDialogsTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category deletion preview filters displayed categories and title count to target category`(stack: Stack) {
        val target = category(localId = 1L, name = "Target", memberCount = 3)
        val otherA = category(localId = 2L, name = "Other A", memberCount = 10)
        val otherB = category(localId = 3L, name = "Other B", memberCount = 10)
        val preview = preview(
            stack = stack,
            field = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-target"),
            bindings = mapOf("cat-target" to 1L, "cat-a" to 2L, "cat-b" to 3L),
            categories = listOf(target, otherA, otherB),
        )

        val displayed = displayedConflictCategories(preview)

        displayed shouldContainExactly listOf(target)
        displayed.sumOf { it.members.size } shouldBe 3
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category deletion preview resolves category alias before filtering`(stack: Stack) {
        val other = category(localId = 1L, name = "Other", memberCount = 5)
        val canonical = category(localId = 2L, name = "Canonical", memberCount = 2)
        val preview = preview(
            stack = stack,
            field = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-alias"),
            bindings = mapOf("cat-other" to 1L, "cat-canonical" to 2L),
            categories = listOf(other, canonical),
            aliases = mapOf("cat-alias" to "cat-canonical"),
        )

        val displayed = displayedConflictCategories(preview)

        displayed shouldContainExactly listOf(canonical)
        displayed.sumOf { it.members.size } shouldBe 2
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category deletion preview returns empty when target category is unbound`(stack: Stack) {
        val other = category(localId = 1L, name = "Other", memberCount = 7)
        val preview = preview(
            stack = stack,
            field = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-missing"),
            bindings = mapOf("cat-other" to 1L),
            categories = listOf(other),
        )

        val displayed = displayedConflictCategories(preview)

        displayed shouldBe emptyList()
        displayed.sumOf { it.members.size } shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `non-deletion category conflicts preserve preview categories unchanged`(stack: Stack) {
        val first = category(localId = 1L, name = "First", memberCount = 2)
        val second = category(localId = 2L, name = "Second", memberCount = 4)
        val categories = listOf(first, second)
        val bindings = mapOf("cat-1" to 1L, "cat-2" to 2L)

        listOf(
            FieldRef(Field.CATEGORY_NAME, categoryId = "cat-1"),
            FieldRef(Field.CATEGORY_ORDER),
            FieldRef(Field.MEMBERSHIP, editionId = "ed-1", categoryId = "cat-1"),
        ).forEach { field ->
            val preview = preview(
                stack = stack,
                field = field,
                bindings = bindings,
                categories = categories,
            )
            displayedConflictCategories(preview) shouldContainExactly categories
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `countResolvableCategoryConflictsByOrigin counts cross-device import conflicts and skips ambiguous ones`(
        stack: Stack,
    ) {
        val membershipA = FieldRef(Field.MEMBERSHIP, editionId = "ed-1", categoryId = "cat-1")
        val membershipB = FieldRef(Field.MEMBERSHIP, editionId = "ed-2", categoryId = "cat-1")
        val ambiguous = FieldRef(Field.CATEGORY_NAME, categoryId = "cat-1")
        val registers = mapOf(
            membershipA to RegisterState<Value>(
                candidates = listOf(
                    Candidate(Value.BooleanValue(true), setOf("op-local-imp-1")),
                    Candidate(Value.BooleanValue(false), setOf("op-remote-imp-1")),
                ),
                conflictId = "c-1",
            ),
            membershipB to RegisterState<Value>(
                candidates = listOf(
                    Candidate(Value.BooleanValue(true), setOf("op-local-imp-2")),
                    Candidate(Value.BooleanValue(false), setOf("op-remote-imp-2")),
                ),
                conflictId = "c-2",
            ),
            ambiguous to RegisterState<Value>(
                candidates = listOf(
                    Candidate(Value.TextValue("A"), setOf("op-local-imp-1", "op-remote-imp-1")),
                    Candidate(Value.TextValue("B"), setOf("op-remote-imp-1", "op-local-imp-2")),
                ),
                conflictId = "c-3",
            ),
        )
        val origins = mapOf(
            "op-local-imp-1" to ConflictOperationOrigin("device", Origin.IMPORT),
            "op-local-imp-2" to ConflictOperationOrigin("device", Origin.IMPORT),
            "op-remote-imp-1" to ConflictOperationOrigin("peer", Origin.IMPORT),
            "op-remote-imp-2" to ConflictOperationOrigin("peer", Origin.IMPORT),
        )
        val preview = preview(
            stack = stack,
            field = membershipA,
            bindings = mapOf("cat-1" to 1L),
            categories = listOf(category(localId = 1L, name = "Comedia", memberCount = 2)),
            registers = registers,
            operationOrigins = origins,
        )

        countResolvableCategoryConflictsByOrigin(preview, preferLocal = true) shouldBe 2
        countResolvableCategoryConflictsByOrigin(preview, preferLocal = false) shouldBe 2

        val ambiguousOnly = preview.copy(
            field = ambiguous,
            state = preview.state.copy(
                organization = preview.state.organization.copy(
                    registers = mapOf(ambiguous to registers.getValue(ambiguous)),
                ),
            ),
        )
        countResolvableCategoryConflictsByOrigin(ambiguousOnly, preferLocal = true) shouldBe 0
        countResolvableCategoryConflictsByOrigin(ambiguousOnly, preferLocal = false) shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `countResolvableCategoryConflictsByOrigin excludes blocked delete on active preview`(stack: Stack) {
        val deleteField = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-1")
        val registers = mapOf(
            deleteField to RegisterState<Value>(
                candidates = listOf(
                    Candidate(Value.BooleanValue(true), setOf("op-local-del")),
                    Candidate(Value.BooleanValue(false), setOf("op-remote-keep")),
                ),
                conflictId = "c-del",
            ),
        )
        val origins = mapOf(
            "op-local-del" to ConflictOperationOrigin("device", Origin.LOCAL_PUBLIC),
            "op-remote-keep" to ConflictOperationOrigin("peer", Origin.LOCAL_PUBLIC),
        )
        val preview = preview(
            stack = stack,
            field = deleteField,
            bindings = mapOf("cat-1" to 1L),
            categories = listOf(category(localId = 1L, name = "Action", memberCount = 1)),
            registers = registers,
            operationOrigins = origins,
        )

        countResolvableCategoryConflictsByOrigin(
            preview = preview,
            preferLocal = true,
            localReferences = listOf("Default category"),
        ) shouldBe 0
        countResolvableCategoryConflictsByOrigin(
            preview = preview,
            preferLocal = false,
            localReferences = listOf("Default category"),
        ) shouldBe 1
    }

    private fun preview(
        stack: Stack,
        field: FieldRef,
        bindings: Map<String, Long?>,
        categories: List<AssociationCategory>,
        aliases: Map<String, String> = emptyMap(),
        registers: Map<FieldRef, RegisterState<Value>> = emptyMap(),
        operationOrigins: Map<String, ConflictOperationOrigin> = emptyMap(),
    ): OrganizationConflictPreview {
        val base = SyncReducer.reduce(emptyList())
        val state = base.copy(
            organization = base.organization.copy(
                aliases = aliases,
                registers = registers,
            ),
        )
        return OrganizationConflictPreview(
            scope = SyncScope("collection-${stack.name}", "epoch", "device"),
            field = field,
            candidates = listOf(Value.BooleanValue(true), Value.BooleanValue(false)),
            conflictId = "conflict-1",
            basis = setOf("op-1"),
            bindings = bindings,
            state = state,
            context = emptyMap(),
            categories = categories,
            operationOrigins = operationOrigins,
        )
    }

    private fun category(localId: Long, name: String, memberCount: Int): AssociationCategory = AssociationCategory(
        localId = localId,
        name = name,
        order = localId,
        flags = 0L,
        hidden = false,
        members = (1..memberCount).map { index ->
            AssociationMember(
                localId = localId * 100L + index,
                sourceId = 1L,
                url = "/title-$localId-$index",
                title = "Title $localId-$index",
            )
        }.toSet(),
    )
}
