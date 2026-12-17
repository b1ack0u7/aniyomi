package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class NotificationPhysicalDispatchTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `final dispatch accepts original title and child without writing content history or outbox`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val original = fixture.original()
                fixture.validate(listOf(original, original.parent()))
                fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "0"
                fixture.scalar("SELECT SUM(${fixture.completionColumn}) FROM ${fixture.itemTable}") shouldBe "0"
                fixture.scalar("PRAGMA integrity_check") shouldBe "ok"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reused title identifiers after main dispatch queue invalidate both navigation destinations`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val original = fixture.original()
                fixture.execute("DELETE FROM ${fixture.titleTable} WHERE id=${original.editionId}")
                fixture.seed() shouldBe (original.editionId to original.itemId)
                assertThrows<IllegalArgumentException> { fixture.validate(listOf(original.parent())) }
                assertThrows<IllegalArgumentException> { fixture.validate(listOf(original)) }
                fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
                fixture.scalar("SELECT COUNT(*) FROM ${fixture.historyTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `binding replacement on original child rejects final dispatch despite unchanged title`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val original = fixture.original()
                val otherScope = fixture.scopeRowId("other", "epoch")
                fixture.execute(
                    "INSERT INTO sync_binding VALUES($otherScope,'item','extra',${original.itemId}," +
                        "1,'parent','fingerprint')",
                )
                assertThrows<IllegalArgumentException> { fixture.validate(listOf(original)) }
                fixture.validate(listOf(original.parent()))
                fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `orphan exact source URL blocks final title and child dispatch without a provider callback`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { fixture ->
                val original = fixture.original()
                val fingerprint = ItemKey("fingerprint", original.url).urlHash
                val lostScope = fixture.scopeRowId("lost", "epoch")
                fixture.execute(
                    "INSERT INTO sync_binding VALUES($lostScope,'edition','old',NULL,1,NULL,'$fingerprint')",
                )
                assertThrows<IllegalArgumentException> { fixture.validate(listOf(original)) }
                assertThrows<IllegalArgumentException> { fixture.validate(listOf(original.parent())) }
                fixture.scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe "0"
            }
        }

    private suspend fun SyncSqliteFixture.original(): SecondaryContentIdentity {
        val (parent, child) = seed()
        val parentLife = scalar(
            "SELECT generation FROM sync_incorporation_row WHERE entity_kind='edition' AND local_id=$parent",
        )!!.toLong()
        val childLife = scalar(
            "SELECT generation FROM sync_incorporation_row WHERE entity_kind='item' AND local_id=$child",
        )!!.toLong()
        return SecondaryContentIdentity(
            parent, 1, "/title", child, "/item", parentLife, childLife, emptySet(), emptySet(),
        )
    }

    private fun SecondaryContentIdentity.parent() = copy(
        itemId = -1,
        itemUrl = null,
        itemGeneration = null,
        itemBindings = null,
    )

    private suspend fun SyncSqliteFixture.validate(values: List<SecondaryContentIdentity>) {
        when (stack) {
            Stack.MANGA -> requireNotNull(mangaHandler).await(inTransaction = true) {
                validateSecondaryPhysicalObservation(values)
            }
            Stack.ANIME -> requireNotNull(animeHandler).await(inTransaction = true) {
                validateSecondaryPhysicalObservation(values)
            }
        }
    }
}
