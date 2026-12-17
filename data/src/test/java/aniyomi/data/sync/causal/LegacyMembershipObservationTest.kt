package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.DeleteCategory
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

class LegacyMembershipObservationTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @MethodSource("legacyCases")
    fun `a category observed as enrolled never becomes a legacy selection after deletion clears its binding`(
        stack: Stack,
        private: Boolean,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            ContentSessions.provider = null
            val title = f.seed().first
            val previousScope = f.repository(SyncScope("previous-collection", "old-epoch", "retired-device"))
            previousScope.author(CreateCategory("global-a", "Same name"))
            val oldLocalId = requireNotNull(previousScope.categoryBindings().getValue("global-a"))
            f.execute("INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES($title,$oldLocalId)")
            f.scalar("SELECT COUNT(*) FROM sync_binding WHERE entity_kind='edition'") shouldBe "0"
            val writer = f.writer()
            val decision = CategoryMembershipDecision(
                stack,
                SecondaryContentIdentity(title, 1, "/title"),
                private,
            ) { true }
            val observation = runCatching { decision.observe(writer) }
            previousScope.author(DeleteCategory("global-a"), previousScope.state().appliedOperationIds)
            f.seedCategory(oldLocalId, "Same name")
            previousScope.categoryBindings().getValue("global-a") shouldBe null
            f.scalar("SELECT COUNT(*) FROM sync_category_binding WHERE local_id=$oldLocalId") shouldBe "0"
            val beforeEvents = f.scalar("SELECT COUNT(*) FROM sync_event")
            val beforeOutbox = previousScope.outbox().size
            val attempt = if (observation.isFailure) {
                observation
            } else {
                runCatching { decision.commit(setOf(oldLocalId), writer, favorite = true) }
            }
            attempt.isFailure shouldBe true
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe beforeEvents
            previousScope.outbox().size shouldBe beforeOutbox
            f.scalar("SELECT favorite || ':' || date_added FROM ${f.titleTable} WHERE id=$title") shouldBe "0:0"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id=$oldLocalId") shouldBe "0"
        }
    }

    private fun SyncSqliteFixture.writer(): SecondaryContentWriter = when (stack) {
        Stack.MANGA -> MangaSecondaryContentWriter(requireNotNull(mangaHandler))
        Stack.ANIME -> AnimeSecondaryContentWriter(requireNotNull(animeHandler))
    }

    companion object {
        @JvmStatic
        fun legacyCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            listOf(false, true).map { private -> Arguments.of(stack, private) }
        }.stream()
    }
}
