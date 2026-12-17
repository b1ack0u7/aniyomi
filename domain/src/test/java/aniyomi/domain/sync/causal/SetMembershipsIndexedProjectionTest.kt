package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SetMembershipsIndexedProjectionTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `projectReviewedEdition matches full replay for SetMemberships SetMembership and conflicts`(stack: Stack) {
        val first = EditionKey("collection", stack, 1, "/first")
        val second = EditionKey("collection", stack, 1, "/second")
        val base = listOf(
            op(stack, "ed-1", DeclareEdition(first, "First", "Source"), device = "phone", sequence = 1),
            op(
                stack,
                "ed-2",
                DeclareEdition(second, "Second", "Source"),
                device = "phone",
                sequence = 2,
                context = mapOf("phone" to 1),
            ),
            op(
                stack,
                "cat-a",
                CreateCategory("cat-a", "Action"),
                device = "phone",
                sequence = 3,
                context = mapOf("phone" to 2),
            ),
            op(
                stack,
                "cat-b",
                CreateCategory("cat-b", "Drama"),
                device = "phone",
                sequence = 4,
                context = mapOf("phone" to 3),
            ),
            op(
                stack,
                "set-2",
                SetMemberships(second.id, setOf("cat-a")),
                device = "phone",
                sequence = 5,
                context = mapOf("phone" to 4),
            ),
        )
        SyncReducer.reviewedEditionId(SetMemberships(first.id, setOf("cat-a"))) shouldBe first.id
        SyncReducer.reviewedEditionId(SetMembership(first.id, "cat-a", true)) shouldBe first.id

        val cutoff = mapOf("phone" to 5L)
        val firstSet = op(
            stack,
            "m-1",
            SetMemberships(first.id, setOf("cat-a")),
            device = "phone",
            sequence = 6,
            context = cutoff,
        )
        val singleToggle = op(
            stack,
            "m-2",
            SetMembership(first.id, "cat-b", true),
            device = "phone",
            sequence = 7,
            context = mapOf("phone" to 6),
            basis = setOf("m-1"),
        )
        val replace = op(
            stack,
            "m-3",
            SetMemberships(first.id, setOf("cat-b")),
            device = "phone",
            sequence = 8,
            context = mapOf("phone" to 7),
            basis = setOf("m-1", "m-2"),
        )
        val additions = listOf(firstSet, singleToggle, replace)
        val expected = SyncReducer.reduceByReplay(base + additions)
        val scope = base.filter {
            SyncReducer.reviewedEditionId(it.payload) == first.id ||
                SyncReducer.reviewedOpeningCategoryDependency(it.payload)
        }
        val projected = requireNotNull(SyncReducer.projectReviewedEdition(first.id, scope, additions, cutoff))

        projected.organization.memberships(first.id) shouldBe setOf("cat-b")
        projected.organization.memberships(first.id) shouldBe expected.organization.memberships(first.id)
        projected.organization.registers shouldBe expected.organization.registers.filterKeys {
            it.kind != Field.MEMBERSHIP || it.editionId == first.id
        }
        projected.registers shouldBe expected.registers.filterKeys {
            it.editionId == null || it.editionId == first.id
        }
        projected.organization.categoryConflicts shouldBe expected.organization.categoryConflicts

        // Concurrent membership edit from a second device produces matching membership conflicts.
        val concurrent = op(
            stack,
            "m-remote",
            SetMemberships(first.id, setOf("cat-a")),
            device = "tablet",
            sequence = 1,
            context = mapOf("phone" to 8),
            basis = emptySet(),
        )
        val expectedConflict = SyncReducer.reduceByReplay(base + additions + concurrent)
        val projectedConflict = requireNotNull(
            SyncReducer.projectReviewedEdition(
                first.id,
                scope + additions,
                listOf(concurrent),
                mapOf("phone" to 8),
            ),
        )
        projectedConflict.organization.categoryConflicts shouldBe expectedConflict.organization.categoryConflicts
        projectedConflict.organization.registers shouldBe expectedConflict.organization.registers.filterKeys {
            it.kind != Field.MEMBERSHIP || it.editionId == first.id
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `projectReviewedEdition rejects SetMemberships targeting a reviewed deleted category`(stack: Stack) {
        val edition = EditionKey("collection", stack, 1, "/first")
        val base = listOf(
            op(stack, "ed-1", DeclareEdition(edition, "First", "Source"), device = "phone", sequence = 1),
            op(
                stack,
                "cat-a",
                CreateCategory("cat-a", "Action"),
                device = "phone",
                sequence = 2,
                context = mapOf("phone" to 1),
            ),
            op(
                stack,
                "del-a",
                DeleteCategory("cat-a"),
                device = "phone",
                sequence = 3,
                context = mapOf("phone" to 2),
                basis = setOf("cat-a"),
            ),
        )
        val invalid = op(
            stack,
            "m-invalid",
            SetMemberships(edition.id, setOf("cat-a")),
            device = "phone",
            sequence = 4,
            context = mapOf("phone" to 3),
            basis = setOf("del-a"),
        )
        SyncReducer.projectReviewedEdition(edition.id, base, listOf(invalid), mapOf("phone" to 3)) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `category ResolveConflict is classified as reviewed category dependency and preserves indexed projection`(
        stack: Stack,
    ) {
        val edition = EditionKey("collection", stack, 1, "/first")
        val catCreate = op(stack, "cat-a", CreateCategory("cat-a", "Action"), device = "phone", sequence = 1)
        val edDeclare = op(
            stack,
            "ed-1",
            DeclareEdition(edition, "First", "Source"),
            device = "phone",
            sequence = 2,
            context = mapOf("phone" to 1),
        )
        val editPhone = op(
            stack,
            "edit-p",
            EditCategory("cat-a", "Action-Phone"),
            device = "phone",
            sequence = 3,
            context = mapOf("phone" to 2),
            basis = setOf("cat-a"),
        )
        val editTablet = op(
            stack,
            "edit-t",
            EditCategory("cat-a", "Action-Tablet"),
            device = "tablet",
            sequence = 1,
            context = mapOf("phone" to 2),
            basis = setOf("cat-a"),
        )
        val conflictField = FieldRef(Field.CATEGORY_NAME, categoryId = "cat-a")
        val conflictState = SyncReducer.reduceByReplay(listOf(catCreate, edDeclare, editPhone, editTablet))
        val conflictId = requireNotNull(conflictState.organization.registers[conflictField]?.conflictId)
        val resolve = op(
            stack,
            "resolve-cat",
            ResolveConflict(conflictField, conflictId, Value.TextValue("Action-Phone")),
            device = "phone",
            sequence = 4,
            context = mapOf("phone" to 3, "tablet" to 1),
            basis = setOf("edit-p", "edit-t"),
        )

        SyncReducer.reviewedCategoryDependency(resolve.payload) shouldBe true
        SyncReducer.reviewedOpeningCategoryDependency(resolve.payload) shouldBe true
        SyncReducer.reviewedCategoryDependency(
            ResolveConflict(FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-a"), "c", Value.BooleanValue(false)),
        ) shouldBe true
        SyncReducer.reviewedCategoryDependency(
            ResolveConflict(FieldRef(Field.CATEGORY_ORDER), "c", Value.IdsValue(listOf("cat-a"))),
        ) shouldBe true

        val base = listOf(catCreate, edDeclare, editPhone, editTablet, resolve)
        val cutoff = mapOf("phone" to 4L, "tablet" to 1L)
        val fav = op(
            stack,
            "fav-1",
            SetFavorite(edition.id, true),
            device = "phone",
            sequence = 5,
            context = cutoff,
        )
        val expected = SyncReducer.reduceByReplay(base + fav)
        val projected = requireNotNull(SyncReducer.projectReviewedEdition(edition.id, base, listOf(fav), cutoff))
        projected.organization.registers[conflictField]?.value shouldBe Value.TextValue("Action-Phone")
        projected.organization.registers[conflictField]?.conflictId shouldBe null
        projected.registers[FieldRef(Field.FAVORITE, edition.id)]?.value shouldBe Value.BooleanValue(true)
        projected.organization.categoryConflicts shouldBe expected.organization.categoryConflicts
    }

    private fun op(
        stack: Stack,
        id: String,
        payload: Payload,
        device: String,
        sequence: Long,
        context: Map<String, Long> = emptyMap(),
        basis: Set<String> = emptySet(),
    ) = Operation("collection", stack, "epoch", device, sequence, id, payload, context, basis)
}
