package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.LocalMembershipParentBinding
import aniyomi.domain.sync.causal.LocalMembershipSnapshot
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.ui.entries.anime.AnimeContentOverlay
import eu.kanade.tachiyomi.ui.entries.manga.MangaContentOverlay
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode
import java.util.stream.Stream

class CategoryEditorNavigationTest {
    enum class Origin(val private: Boolean, val globalPrivate: Boolean) {
        SOURCE_PRIVATE(true, false),
        GLOBAL_PRIVATE(true, true),
        PUBLIC(false, false),
    }

    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @MethodSource("navigationCases")
    fun `editor handoff permits durable category navigation in both public and private modes`(
        stack: Stack,
        origin: Origin,
    ) = runBlocking<Unit> {
        ContentSessions.provider = null
        val identity = SecondaryContentIdentity(7, 1, "/title")
        val writer = ReaderOnly(identity)
        val owner = CategoryMembershipDecision(stack, identity, origin.private) { true }.also { it.observe(writer) }
        val overlay = overlay(stack, origin.private)
        val dialog = owner.decision()
        val events = mutableListOf<String>()
        val allowed = leaveDetailForCategoryEditor(
            dialog,
            globalPrivateNow = { origin.globalPrivate },
            clearMemberships = {
                dialog.isCurrent shouldBe false
                events += "clear"
            },
            onBlocked = { events += "blocked" },
        )
        if (allowed) {
            dialog.isCurrent shouldBe false
            events += "navigate"
        }
        allowed shouldBe true
        events shouldBe listOf("clear", "navigate")
        dialog.isCurrent shouldBe false
        overlay.assertOtherFields()
        writer.writes shouldBe 0
        owner.close()
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy ABA in the global mode getter closes handoff without discarding other memory or navigating`(
        stack: Stack,
    ) = runBlocking<Unit> {
        ContentSessions.provider = null
        val identity = SecondaryContentIdentity(7, 1, "/title")
        val writer = ReaderOnly(identity)
        val owner = CategoryMembershipDecision(stack, identity, true) { true }.also { it.observe(writer) }
        val dialog = owner.decision()
        val overlay = overlay(stack, true)
        var clearCalls = 0
        var blocked = 0
        val allowed = leaveDetailForCategoryEditor(
            dialog,
            globalPrivateNow = {
                ContentPrivacyBoundary.invalidate()
                ContentPrivacyBoundary.invalidate()
                true
            },
            clearMemberships = {
                clearCalls++
            },
            onBlocked = { blocked++ },
        )
        allowed shouldBe false
        blocked shouldBe 1
        clearCalls shouldBe 0
        dialog.isCurrent shouldBe false
        overlay.assertOtherFields()
        writer.writes shouldBe 0
        owner.close()
    }

    private interface Overlay {
        fun assertOtherFields()
    }

    private fun overlay(stack: Stack, private: Boolean): Overlay = if (stack == Stack.MANGA) {
        val value = MangaContentOverlay()
        val title = Manga.create().copy(id = 7, source = 1, url = "/title")
        val chapter = Chapter.create().copy(id = 17, mangaId = 7, url = "/item", lastPageRead = 42)
        if (private) {
            value.completion(17, true)
            value.bookmark(17, true)
        }
        object : Overlay {
            override fun assertOtherFields() {
                value.isClosed shouldBe false
                value.apply(title) shouldBe title
                value.apply(chapter).read shouldBe private
                value.apply(chapter).bookmark shouldBe private
                value.apply(chapter).lastPageRead shouldBe 42
            }
        }
    } else {
        val value = AnimeContentOverlay()
        val title = Anime.create().copy(id = 7, source = 1, url = "/title")
        val episode = Episode.create().copy(id = 17, animeId = 7, url = "/item", lastSecondSeen = 42)
        if (private) {
            value.completion(17, true)
            value.bookmark(17, true)
            value.filler(17, true)
        }
        object : Overlay {
            override fun assertOtherFields() {
                value.isClosed shouldBe false
                value.apply(title) shouldBe title
                value.apply(episode).seen shouldBe private
                value.apply(episode).bookmark shouldBe private
                value.apply(episode).fillermark shouldBe private
                value.apply(episode).lastSecondSeen shouldBe 42
            }
        }
    }

    private class ReaderOnly(private val expected: SecondaryContentIdentity) : SecondaryContentWriter {
        var writes = 0
        override suspend fun write(mutations: List<SecondaryContentMutation>, isCurrent: () -> Boolean) {
            writes++
            error("Navigation reached durable persistence")
        }
        override suspend fun observeMemberships(
            identity: SecondaryContentIdentity,
            isCurrent: () -> Boolean,
        ): LocalMembershipSnapshot {
            check(isCurrent())
            require(identity == expected)
            return LocalMembershipSnapshot(identity, false, emptySet(), setOf(42))
        }
        override suspend fun validateMembershipParent(
            identity: SecondaryContentIdentity,
            expectedBinding: LocalMembershipParentBinding?,
            isCurrent: () -> Boolean,
        ) {
            check(isCurrent())
            require(identity == expected && expectedBinding == null)
        }
    }

    companion object {
        @JvmStatic
        fun navigationCases(): Stream<Arguments> = Stack.entries.flatMap { stack ->
            Origin.entries.map { origin -> Arguments.of(stack, origin) }
        }.stream()
    }
}
