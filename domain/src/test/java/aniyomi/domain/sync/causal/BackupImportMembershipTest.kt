package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class BackupImportMembershipTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit empty selection removes an observed imported membership`(stack: Stack) {
        val replica = replica(stack, "phone")
        val field = seed(replica, stack)
        val imported = replica.author(imported(field, true, "first"), origin = Origin.IMPORT)
        replica.author(
            SetMemberships(requireNotNull(field.editionId), emptySet()),
            setOf(imported.operation.operationId),
        )
        replica.state.organization.registers.getValue(field).value shouldBe Value.BooleanValue(false)
        replica.state.organization.memberships(requireNotNull(field.editionId)) shouldBe emptySet()
        replica.state.blockedEditions shouldBe emptySet()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `clearing imported memberships retains an unknown concurrent imported add as a conflict`(stack: Stack) {
        val phone = replica(stack, "phone")
        val tablet = replica(stack, "tablet")
        val field = seed(phone, stack)
        val first = phone.author(imported(field, true, "first"), origin = Origin.IMPORT)
        phone.operations.forEach(tablet::receive)
        val clear = phone.author(
            SetMemberships(requireNotNull(field.editionId), emptySet()),
            setOf(first.operation.operationId),
        )
        val concurrent = tablet.author(imported(field, true, "other"), origin = Origin.IMPORT)
        phone.receive(concurrent)
        tablet.receive(clear)
        for (replica in listOf(phone, tablet)) {
            val register = replica.state.organization.registers.getValue(field)
            register.candidates.map { it.value }.toSet() shouldBe
                setOf(Value.BooleanValue(false), Value.BooleanValue(true))
            (register.conflictId != null) shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `empty selection can replace an explicitly resolved imported membership`(stack: Stack) {
        val replica = replica(stack, "phone")
        val field = seed(replica, stack)
        replica.author(imported(field, true, "first"), origin = Origin.IMPORT)
        replica.author(imported(field, false, "second"), origin = Origin.IMPORT)
        val conflict = replica.state.organization.registers.getValue(field)
        val resolution = replica.author(
            ResolveConflict(field, requireNotNull(conflict.conflictId), Value.BooleanValue(true)),
            conflict.provenance,
        )
        replica.author(
            SetMemberships(requireNotNull(field.editionId), emptySet()),
            setOf(resolution.operation.operationId),
        )
        replica.state.organization.registers.getValue(field).value shouldBe Value.BooleanValue(false)
    }

    private fun replica(stack: Stack, device: String) = SimulatedReplica("collection", stack, "epoch", device)

    private fun seed(replica: SimulatedReplica, stack: Stack): FieldRef {
        val edition = EditionKey("collection", stack, 41, "/series")
        val category = "c42c5a90-e126-4a38-a6d8-9c6281c5f800"
        replica.author(DeclareEdition(edition, "Series", "Source"))
        replica.author(CreateCategory(category, "Queue"))
        return FieldRef(Field.MEMBERSHIP, edition.id, categoryId = category)
    }

    private fun imported(field: FieldRef, value: Boolean, decision: String) = ImportDecision(
        "a".repeat(64),
        decision,
        emptySet(),
        field,
        Value.BooleanValue(value),
    )
}
