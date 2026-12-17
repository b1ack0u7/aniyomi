package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Candidate
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.RegisterState
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.AbstractMap

class MigrationRegisterGroupsTest {
    @Test
    fun `one snapshot scan retains exactly the original field order and register objects across thousands of items`() {
        val registers = linkedMapOf<FieldRef, RegisterState<Value>>()
        repeat(1000) { item ->
            registers[FieldRef(Field.BOOKMARK, "edition", "item-$item")] =
                RegisterState(listOf(Candidate(Value.BooleanValue(item % 2 == 0), setOf("intent-$item"))), null)
            registers[FieldRef(Field.MEMBERSHIP, "edition", categoryId = "category-$item")] =
                RegisterState(listOf(Candidate(Value.BooleanValue(true), setOf("membership-$item"))), null)
            registers[FieldRef(Field.COMPLETION, "edition", "item-$item")] =
                RegisterState(listOf(Candidate(Value.BooleanValue(false), setOf("unread-$item"))), null)
        }
        var scans = 0
        val counted = object : AbstractMap<FieldRef, RegisterState<Value>>() {
            override val entries: MutableSet<MutableMap.MutableEntry<FieldRef, RegisterState<Value>>>
                get() {
                    scans++
                    return registers.entries
                }
        }
        val kinds = setOf(Field.BOOKMARK, Field.COMPLETION)
        val state = SyncReducer.reduce(emptyList()).copy(registers = counted)
        val groups = MigrationRegisterGroups(kinds)
        repeat(1000) { item ->
            val expected = registers.entries.filter { it.key.itemId == "item-$item" && it.key.kind in kinds }
                .map { it.key to it.value }
            val actual = groups.fields(state, "item-$item")
            actual shouldBe expected
            actual.zip(expected).all { (a, b) -> a.second === b.second } shouldBe true
        }
        scans shouldBe 1
        groups.snapshotCount shouldBe 1
    }

    @Test
    fun `equal states use identity keys and the four snapshot bound evicts the least recently used state`() {
        val empty = SyncReducer.reduce(emptyList())
        val groups = MigrationRegisterGroups(setOf(Field.COMPLETION))
        val states = List(10) { empty.copy() }
        for (state in states) {
            groups.fields(state, "item") shouldBe emptyList()
            groups.fields(states.first(), "item") shouldBe emptyList()
            (groups.snapshotCount <= 4) shouldBe true
        }
        groups.snapshotCount shouldBe 4
    }
}
