package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.OrganizationSession
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SeasonOrganizationDecisionTest {
    @Test
    fun `unchanged fields do not create relationship activity when only order changes`() = runBlocking<Unit> {
        val decision = decision()
        decision.changes(decision.rows.reversed()) shouldBe emptyList()
        val edited = decision.rows.mapIndexed { index, row ->
            if (index == 0) row.copy(number = "Special 02.500") else row
        }
        decision.changes(edited).single().descriptiveNumber shouldBe "Special 02.500"
        decision.changes(
            decision.rows.mapIndexed { index, row ->
                if (index == 0) row.copy(applyRelationship = true) else row
            },
        ).single().parent shouldBe decision.parent
        decision.session.close()
    }

    @Test
    fun `cycles and substituted identities reject before submission`() = runBlocking<Unit> {
        val decision = decision()
        val first = decision.rows.first()
        val last = decision.rows.last()
        listOf(
            listOf(first.copy(parent = first.identity), last),
            listOf(first.copy(parent = last.identity), last.copy(parent = first.identity)),
            listOf(first.copy(identity = first.identity.copy(url = "/reused")), last),
            listOf(first, first),
            listOf(first.copy(parent = SecondaryContentIdentity(99, 1, "/unknown")), last),
        ).forEach { rows -> assertThrows<IllegalArgumentException> { decision.changes(rows) } }
        decision.session.close()
    }

    @Test
    fun `detach and reparent retain exact child identity and never manufacture a title`() = runBlocking<Unit> {
        val decision = decision()
        val first = decision.rows.first()
        val last = decision.rows.last()
        val changes = decision.changes(listOf(first.copy(parent = null), last.copy(parent = first.identity)))
        changes.map { it.child } shouldBe listOf(first.identity, last.identity)
        changes.map { it.parent } shouldBe listOf(null, first.identity)
        decision.session.close()
    }

    @Test
    fun `reparenting a child without reordering untouched siblings does not emit order change`() {
        val parent = SecondaryContentIdentity(1, 1, "/root")
        val childX = SecondaryContentIdentity(2, 1, "/season-x")
        val childY = SecondaryContentIdentity(3, 1, "/season-y")
        val childZ = SecondaryContentIdentity(4, 1, "/season-z")
        val session = mockk<OrganizationSession> {
            every { hasScope } returns true
            every { snapshotState } returns null
        }
        val decision = SeasonOrganizationDecision(
            session,
            parent,
            "Root",
            listOf(
                SeasonOrganizationRow(childX, "Season X", parent, "1"),
                SeasonOrganizationRow(childY, "Season Y", parent, "2"),
                SeasonOrganizationRow(childZ, "Season Z", parent, "3"),
            ),
            emptyList(),
        )

        val reparented = listOf(
            decision.rows[0].copy(parent = childY, number = "1"),
            decision.rows[1],
            decision.rows[2],
        )
        val changes = decision.changes(reparented)
        val changedOrder = decision.changedOrder(reparented)

        changes.map { it.child to it.parent } shouldBe listOf(childX to childY)
        changedOrder shouldBe null
        decision.validateChangedOrder(changes, changedOrder)

        val detached = listOf(
            decision.rows[0].copy(parent = null),
            decision.rows[1],
            decision.rows[2],
        )
        decision.changedOrder(detached) shouldBe null
        decision.validateChangedOrder(decision.changes(detached), null)
    }

    @Test
    fun `reordering remaining siblings still enforces explicit relationship decision`() {
        val parent = SecondaryContentIdentity(1, 1, "/root")
        val childX = SecondaryContentIdentity(2, 1, "/season-x")
        val childY = SecondaryContentIdentity(3, 1, "/season-y")
        val childZ = SecondaryContentIdentity(4, 1, "/season-z")
        val session = mockk<OrganizationSession> {
            every { hasScope } returns true
            every { snapshotState } returns null
        }
        val decision = SeasonOrganizationDecision(
            session,
            parent,
            "Root",
            listOf(
                SeasonOrganizationRow(childX, "Season X", parent, "1"),
                SeasonOrganizationRow(childY, "Season Y", parent, "2"),
                SeasonOrganizationRow(childZ, "Season Z", parent, "3"),
            ),
            emptyList(),
        )

        val reparentedAndReordered = listOf(
            decision.rows[0].copy(parent = childY, number = "1"),
            decision.rows[2],
            decision.rows[1],
        )
        val changes = decision.changes(reparentedAndReordered)
        val changedOrder = decision.changedOrder(reparentedAndReordered)

        changedOrder shouldBe listOf(childZ, childY)
        assertThrows<IllegalArgumentException> {
            decision.validateChangedOrder(changes, changedOrder)
        }

        val explicitRows = listOf(
            decision.rows[0].copy(parent = childY, number = "1"),
            decision.rows[2].copy(applyRelationship = true),
            decision.rows[1].copy(applyRelationship = true),
        )
        val explicitChanges = decision.changes(explicitRows)
        val explicitOrder = decision.changedOrder(explicitRows)
        explicitOrder shouldBe listOf(childZ, childY)
        decision.validateChangedOrder(explicitChanges, explicitOrder)
    }

    private suspend fun decision(): SeasonOrganizationDecision {
        val parent = SecondaryContentIdentity(1, 1, "/parent")
        return SeasonOrganizationDecision(
            OrganizationSessions.open(Stack.ANIME, true),
            parent,
            "Parent",
            listOf(
                SeasonOrganizationRow(SecondaryContentIdentity(2, 1, "/child-a"), "Same name", parent, "1"),
                SeasonOrganizationRow(SecondaryContentIdentity(3, 1, "/child-b"), "Same name", parent, "2"),
            ),
            emptyList(),
        )
    }
}
